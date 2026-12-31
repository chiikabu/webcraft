// minecraft-web by chiikabu (https://github.com/chiikabu)
//
// Precomputes the offline incremental Mixin cache for a mod set. Run it against an offline HTML
// build that has the same engine (and without an embedded Mixin cache), then pass the result to
// make_offline.py --mixin-cache <file> so the first launch restores the transformed classes from
// the embedded seed instead of applying every Mixin again.
//
//   node scripts/capture_mixin_cache.mjs --url <offline.html> --out cache.json.gz
//        --jar <mod.jar> [--jar <mod2.jar> ...] [--chrome <chrome>] [--timeout 300]
//
// Mods already stored in the browser profile are not visible in the throwaway profile this uses;
// pass every stored mod JAR (Fabric API bundled in the engine is added automatically only if it is
// not passed). The cache key binds the engine bytes, exact JAR filenames and hashes, and build stamp.
import { spawn } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const args = process.argv.slice(2);
const opt = (name, fallback) => { const i = args.indexOf("--" + name); return i < 0 ? fallback : args[i + 1]; };
const optAll = (name) => { const out = []; for (let i = 0; i < args.length; i++) { if (args[i] === "--" + name && args[i + 1]) { out.push(args[++i]); } } return out; };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const urlArg = opt("url", null);
const outFile = opt("out", null);
const jarFiles = optAll("jar");
const timeoutSec = Number(opt("timeout", "300")) || 300;
const chromePath = opt("chrome", process.env.CHROME_PATH || process.env.BENCH_CHROME || (process.platform === "win32"
	? "C:/Program Files/Google/Chrome/Application/chrome.exe"
	: process.platform === "darwin" ? "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" : "google-chrome"));
if (!urlArg || !outFile) { console.error("--url <offline.html> and --out <cache.json.gz> are required"); process.exit(2); }
if (!jarFiles.length) { console.error("at least one --jar is required"); process.exit(2); }
if (!existsSync(chromePath)) { console.error("Chrome not found: " + chromePath + " (pass --chrome)"); process.exit(2); }
const targetUrl = /^[a-z][a-z0-9+.-]*:/i.test(urlArg) ? urlArg : pathToFileURL(resolve(urlArg)).href;
const outResolved = resolve(outFile);
for (const p of jarFiles) { if (!existsSync(p)) { console.error("missing JAR: " + p); process.exit(2); } }

const profile = mkdtempSync(join(tmpdir(), "mixin-cache-"));
const port = 9600 + Math.floor(Math.random() * 300);
const seedFile = join(profile, "seed.html");
writeFileSync(seedFile, "<!doctype html><meta charset=\"utf-8\"><title>seed</title>\n");
const chrome = spawn(chromePath, [`--user-data-dir=${profile}`, `--remote-debugging-port=${port}`, "--headless=new",
	"--no-sandbox", "--disable-dev-shm-usage", "--no-first-run", "--no-default-browser-check", "--disable-extensions",
	"--enable-unsafe-swiftshader", "--use-gl=angle", "--use-angle=swiftshader", "--ignore-gpu-blocklist",
	"--autoplay-policy=no-user-gesture-required", "--mute-audio", "--window-size=854,480", "about:blank"], { stdio: "ignore" });
let code = 1;
try {
	let version = null;
	for (let i = 0; i < 100 && !version; i++) { await sleep(150); try { version = await (await fetch(`http://127.0.0.1:${port}/json/version`)).json(); } catch (e) { /* starting */ } }
	if (!version) { throw new Error("Chrome did not open its debugging port"); }
	const ws = new WebSocket(version.webSocketDebuggerUrl);
	await new Promise((resolveOpen, rejectOpen) => { ws.addEventListener("open", resolveOpen); ws.addEventListener("error", rejectOpen); });
	let next = 1;
	const pending = new Map();
	const consoleLines = [];
	ws.addEventListener("message", (ev) => {
		const msg = JSON.parse(ev.data);
		if (msg.id && pending.has(msg.id)) {
			const p = pending.get(msg.id); pending.delete(msg.id);
			if (msg.error) { p.reject(new Error(msg.error.message)); } else { p.resolve(msg.result); }
		} else if (msg.method === "Runtime.consoleAPICalled") {
			const text = msg.params.args.map((a) => a.value !== undefined ? String(a.value) : (a.description || "")).join(" ");
			consoleLines.push(text);
			const line = text.split("\n")[0].slice(0, 180);
			if (/mixin timing|mixin cache hit|Mixins into|ERROR|Exception|pageerror/.test(line)) { console.log(line); }
		}
	});
	const send = (method, params = {}, sessionId) => new Promise((resolveSend, rejectSend) => {
		const id = next++; pending.set(id, { resolve: resolveSend, reject: rejectSend });
		ws.send(JSON.stringify(sessionId ? { id, method, params, sessionId } : { id, method, params }));
	});
	const target = (await send("Target.getTargets")).targetInfos.find((t) => t.type === "page");
	const { sessionId } = await send("Target.attachToTarget", { targetId: target.targetId, flatten: true });
	await send("Runtime.enable", {}, sessionId);
	await send("Page.enable", {}, sessionId);
	const evaluate = async (expression, awaitPromise = true) => {
		const r = await send("Runtime.evaluate", { expression, awaitPromise, returnByValue: true }, sessionId);
		if (r.exceptionDetails) { throw new Error(r.exceptionDetails.text + ": " + (r.exceptionDetails.exception && r.exceptionDetails.exception.description || "")); }
		return r.result && r.result.value;
	};
	// Same-origin file page: seed the throwaway profile's /config/mods before loading the game.
	await send("Page.navigate", { url: pathToFileURL(seedFile).href }, sessionId);
	await sleep(500);
	const jars = jarFiles.map((p) => ({ name: p.split(/[\\/]/).pop(), b64: readFileSync(p).toString("base64") }));
	const seeded = await evaluate(`(async () => {
		const jars = ${JSON.stringify(jars)};
		const dec = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
		const db = await new Promise((ok, bad) => {
			const r = indexedDB.open("minecraft_web263", 1);
			r.onupgradeneeded = () => r.result.createObjectStore("files");
			r.onsuccess = () => ok(r.result);
			r.onerror = () => bad(r.error);
		});
		const tx = db.transaction("files", "readwrite");
		for (const j of jars) { tx.objectStore("files").put(dec(j.b64).buffer, "/config/mods/" + j.name); }
		await new Promise((ok, bad) => { tx.oncomplete = ok; tx.onerror = () => bad(tx.error); });
		db.close();
		localStorage.setItem("minecraft.webmods.hasJavaMods", "1");
		return jars.map((j) => j.name);
	})()`);
	console.log("seeded mods: " + seeded.join(", "));
	const started = Date.now();
	await send("Page.navigate", { url: targetUrl }, sessionId);
	let timed = false;
	const end = started + timeoutSec * 1000;
	while (Date.now() < end) {
		if (consoleLines.some((t) => /\[mods\] client mixin timing|\[mods\] client mixin cache hit/.test(t))) { timed = true; break; }
		if (consoleLines.some((t) => /\[mods\] client .*started with|no mods to start|failed to prepare/.test(t))) { break; }
		await sleep(250);
	}
	if (!timed) { throw new Error("no Mixin timing log within " + timeoutSec + "s (see lines above)"); }
	// Let the asynchronous IndexedDB transaction from flushCache commit.
	let rowCount = 0;
	for (let i = 0; i < 40 && !rowCount; i++) {
		await sleep(250);
		rowCount = await evaluate(`(async () => {
			const r = await new Promise((ok) => { const q = indexedDB.open("minecraft_web263_mxcache", 1); q.onsuccess = () => ok(q.result); q.onerror = () => ok(null); });
			if (!r) return 0;
			const keys = await new Promise((ok) => { const q = r.transaction("entries").objectStore("entries").getAllKeys(); q.onsuccess = () => ok(q.result); q.onerror = () => ok([]); });
			const key = keys.find((k) => String(k).startsWith("v16:client:"));
			if (!key) { r.close(); return 0; }
			const n = await new Promise((ok) => { const q = r.transaction("entries").objectStore("entries").get(key); q.onsuccess = () => ok(q.result && q.result.byKey ? q.result.byKey.length : 0); q.onerror = () => ok(0); });
			r.close();
			return n;
		})()`);
	}
	if (!rowCount) { throw new Error("Mixin cache was not saved to IndexedDB"); }
	const packedB64 = await evaluate(`(async () => {
		const b64 = (u8) => { let s = ""; const CH = 0x8000; for (let i = 0; i < u8.length; i += CH) s += String.fromCharCode.apply(null, u8.subarray(i, i + CH)); return btoa(s); };
		const enc = (v) => {
			if (v instanceof Uint8Array) return { __u8: b64(v) };
			if (Array.isArray(v)) return v.map(enc);
			if (v && typeof v === "object") { const o = {}; for (const k of Object.keys(v)) o[k] = enc(v[k]); return o; }
			return v;
		};
		const r = await new Promise((ok) => { const q = indexedDB.open("minecraft_web263_mxcache", 1); q.onsuccess = () => ok(q.result); q.onerror = () => ok(null); });
		if (!r) throw new Error("no mxcache db");
		const keys = await new Promise((ok) => { const q = r.transaction("entries").objectStore("entries").getAllKeys(); q.onsuccess = () => ok(q.result); q.onerror = () => ok([]); });
		const key = keys.find((k) => String(k).startsWith("v16:client:"));
		if (!key) throw new Error("no v16 client entry");
		const entry = await new Promise((ok) => { const q = r.transaction("entries").objectStore("entries").get(key); q.onsuccess = () => ok(q.result); q.onerror = () => ok(null); });
		r.close();
		const json = JSON.stringify({ key, entry: enc(entry) });
		const cs = new CompressionStream("gzip");
		const w = cs.writable.getWriter(); w.write(new TextEncoder().encode(json)).catch(() => {}); w.close().catch(() => {});
		return b64(new Uint8Array(await new Response(cs.readable).arrayBuffer()));
	})()`);
	const gz = Buffer.from(packedB64, "base64");
	writeFileSync(outResolved, gz);
	console.log(`wrote ${outFile} (${(gz.length / 1e6).toFixed(2)} MB, ${rowCount} rows, ${((Date.now() - started) / 1000).toFixed(1)} s)`);
	try { await send("Browser.close"); } catch (e) { /* closing */ }
	code = 0;
} catch (e) {
	console.error("capture_mixin_cache: " + (e && e.message || e));
} finally {
	await sleep(1000);
	try { chrome.kill(); } catch (e) { /* gone */ }
	try { rmSync(profile, { recursive: true, force: true }); } catch (e) { /* Chrome may still hold it */ }
}
process.exit(code);
