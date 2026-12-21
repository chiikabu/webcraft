import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const read = file => readFileSync(new URL("../target_teavm_263/wasm-gc/" + file, import.meta.url), "utf8");
const noop = () => {};
function browser(overrides = {}) {
	const ctx = vm.createContext({
		console: { log: noop, info: noop, warn: noop, error: noop },
		location: new URL("file:///webcraft.html"), navigator: {}, URL: class extends URL {}, URLSearchParams,
		document: { addEventListener: noop, querySelector: () => null, getElementById: () => null },
		addEventListener: noop, performance: { now: () => 0 }, setTimeout: noop, clearTimeout: noop,
		...overrides
	});
	ctx.window = ctx;
	return ctx;
}
function run(ctx, name, transform = text => text) {
	const filename = "minecraft-web-" + name + ".js";
	vm.runInContext(transform(read(filename)), ctx, { filename });
}

function mesh(search = "") {
	const workers = [];
	class Worker {
		messages = [];
		constructor() { workers.push(this); }
		postMessage(msg, transfer) { this.messages.push(structuredClone(msg, { transfer })); }
		receive(data) { this.onmessage({ data }); }
	}
	const ctx = browser({ Worker, ArrayBuffer, Uint8Array, location: new URL("https://example.invalid/" + search) });
	run(ctx, "mesh");
	const api = ctx.__twitMesh;
	api.ensureWorkers();
	for (const worker of workers) worker.receive({ ready: true, tags: true });
	const memory = new ArrayBuffer(4096);
	function post(id, epoch = 7, kind = 2) {
		new Int32Array(memory).set([kind, id, epoch]);
		api.post(memory, 0, 64);
	}
	function complete(id, size = 64, epoch = 7) {
		const buf = new ArrayBuffer(size);
		new Int32Array(buf).set([2, id, epoch, 0]);
		workers[0].receive({ buf, len: 64 });
	}
	function take() {
		assert.equal(api.peek(), 64);
		api.take(memory, 0);
		return [...new Int32Array(memory, 0, 4)];
	}
	return { api, workers, post, complete, take, reset: () => post(8, 0, 3) };
}

test("mesh reset keeps completions and declines each outstanding section once", () => {
	const m = mesh();
	m.post(1);
	m.post(2);
	m.post(3);
	m.complete(2);
	m.reset();
	m.reset();
	m.complete(1);
	assert.deepEqual(m.take(), [2, 2, 7, 0]);
	assert.deepEqual(m.take(), [2, 1, 7, 1]);
	assert.deepEqual(m.take(), [2, 3, 7, 1]);
	assert.equal(m.api.peek(), -1);
	const verify = mesh("?meshverify");
	verify.post(1);
	verify.reset();
	assert.equal(verify.api.peek(), -1);
});

test("mesh capacity counts queued results and retained slabs, and resumes on take", () => {
	const m = mesh("?meshinflight=2");
	m.post(1);
	m.complete(1);
	assert.equal(m.api.capacity(), 1);
	m.post(2);
	m.complete(2);
	assert.equal(m.api.capacity(), 0);
	m.take();
	assert.equal(m.api.capacity(), 1);
	m.take();
	m.post(3);
	m.complete(3, 16 * 1024 * 1024); // Only 64 bytes of the slab are payload.
	m.reset();
	assert.equal(m.api.capacity(), 0);
	m.take();
	assert.equal(m.api.capacity(), 2);
	m.post(4);
	m.complete(4, 16 * 1024 * 1024);
	m.api.dispose();
	assert.equal(m.api.capacity(), 2);
});

test("mesh reuses the smallest fitting pooled buffer", () => {
	const m = mesh();
	for (const id of [1, 2, 3]) m.post(id);
	for (const [id, size] of [[1, 8192], [2, 131072], [3, 4096]]) {
		m.complete(id, size);
		m.take();
	}
	m.post(4);
	assert.equal(m.workers[0].messages.at(-1).buf.byteLength, 4096);
});

test("mesh tag transfers leave a valid copy for resets with a dead trailing worker", () => {
	const m = mesh("?meshworkers=3");
	m.workers[2].onerror({ message: "stopped" });
	const tags = new Int32Array([4, 1, 1, 0, 12, 13]);
	m.api.setTags(new Uint8Array(tags.buffer));
	m.reset();
	for (const worker of m.workers.slice(0, 2)) {
		for (const msg of [worker.messages.at(-3), worker.messages.at(-1)]) {
			assert.deepEqual([...new Int32Array(msg)], [...tags]);
		}
	}
});

test("LAN send failure on any fragment closes once, clears partial input and rejects later frames", () => {
	for (const failAt of [1, 2]) {
		let sends = 0, closes = 0, notifications = 0, partialTimer;
		const ctx = browser({
			setTimeout(fn) { partialTimer = fn; return 1; },
			clearTimeout() { partialTimer = null; }
		});
		// Access the private framing function only in this VM, without a signaling server.
		run(ctx, "net", src => src.replace("function wireChunkedChannel(",
			"window.wire = wireChunkedChannel; function wireChunkedChannel("));
		const dc = {
			readyState: "open",
			send() { if (++sends === failAt) throw new Error("buffer full"); },
			close() { closes++; this.onclose(); }
		};
		const send = ctx.wire(dc, 65536, assert.fail, noop, () => notifications++);
		dc.onmessage({ data: new Uint8Array([0, 17]).buffer });
		assert.ok(partialTimer);
		assert.equal(send(new Uint8Array(32000)), false);
		assert.equal(partialTimer, null);
		dc.onerror();
		dc.onclose();
		dc.onmessage({ data: new Uint8Array([1, 18]).buffer });
		assert.equal(send(new Uint8Array([19])), false);
		assert.deepEqual([sends, closes, notifications], [failAt, 1, 1]);
	}
});

test("relay probe times one health request", async () => {
	let now = 10;
	const requests = [];
	const ctx = browser({
		performance: { now: () => now }, RTCPeerConnection: class {},
		async fetch(url) {
			requests.push(url);
			now += 17;
			return { ok: true, json: async () => ({ ok: true, webrtc: true }) };
		}
	});
	run(ctx, "net");
	const relay = ctx[Symbol.for("net.minecraft.client.n")];
	const url = "wss://example.invalid/socket/";
	relay.p(url);
	await new Promise(resolve => setImmediate(resolve));
	assert.deepEqual(requests, ["https://example.invalid/health"]);
	assert.equal(relay.t(url), 17);
});

test("relay memoization stays private and invalidates on table replacement", () => {
	let decodes = 0;
	const ctx = browser({ atob(value) { decodes++; return atob(value); } });
	run(ctx, "net", src => src.replace("var T = [];", 'var T = ["AA=="]; window.resetTable = () => { T = T.slice(); };'));
	const relay = ctx[Symbol.for("net.minecraft.client.n")];
	for (let i = 0; i < 2; i++) relay.a("wss://example.invalid/");
	assert.equal(decodes, 1);
	ctx.resetTable();
	relay.a("wss://example.invalid/");
	assert.equal(decodes, 2);
});

function shell(overrides = {}) {
	const ctx = browser({ requestAnimationFrame: noop, cancelAnimationFrame: noop, ...overrides });
	run(ctx, "auth-vault");
	run(ctx, "shell");
	return ctx;
}

test("shell preserves omitted and explicit lengths on padded WebGL uploads", () => {
	class GL {
		bindBufferRange() {}
		bufferData(...args) { this.allocation = args; }
		bufferSubData(...args) { this.upload = args; }
	}
	shell({ WebGL2RenderingContext: GL });
	const gl = new GL(), src = new Uint16Array(8), target = 0x8f37;
	gl.bufferData(target, src, 0, 2);
	assert.deepEqual(gl.allocation, [target, 16, 0]);
	assert.deepEqual(gl.upload, [target, 0, src, 2]);
	gl.bufferData(target, src, 0, 2, 3);
	assert.deepEqual(gl.upload, [target, 0, src, 2, 3]);
});

test("shell cancels both halves of a boosted frame and restores native scheduling", () => {
	const frames = new Map(), timers = new Map();
	let next = 0, calls = 0, now = 0;
	function request(fn) { frames.set(++next, fn); return next; }
	function cancel(id) { frames.delete(id); }
	const ctx = shell({
		requestAnimationFrame: request, cancelAnimationFrame: cancel, performance: { now: () => now },
		setTimeout(fn, ms) { if (ms === 20) timers.set(++next, fn); return next; },
		clearTimeout(id) { timers.delete(id); }
	});
	const id = ctx.requestAnimationFrame(() => calls++);
	const stale = [...timers.values()][0];
	ctx.cancelAnimationFrame(id);
	stale();
	assert.deepEqual([frames.size, timers.size, calls], [0, 0, 0]);
	const pending = ctx.requestAnimationFrame(() => calls++);
	now = 250000;
	ctx.requestAnimationFrame(noop);
	assert.equal(ctx.requestAnimationFrame, request);
	assert.equal(ctx.cancelAnimationFrame, cancel);
	assert.equal(timers.size, 0);
	frames.get(pending)(now);
	assert.equal(calls, 1);
});

test("shell accepts text positioning before a field exists", () => {
	assert.doesNotThrow(() => shell().MinecraftWeb.positionTextInput(1, 2, 16));
});

test("locked console forwards only scrubbed error text to the shell", () => {
	const ctx = shell();
	const desc = Object.getOwnPropertyDescriptor(ctx.console, "error");
	assert.equal(desc.writable, false);
	assert.equal(desc.configurable, false);
	const token = "abcdefghijklmnopqrstuvwxyz0987654321";
	ctx.console.info("java.lang.AssertionError: ignored");
	assert.equal(ctx.__minecraftLastConsoleError, undefined);
	ctx.console.error("boot", "Caused by: java.lang.AssertionError Bearer " + token);
	assert.match(ctx.__minecraftLastConsoleError, /Caused by: java.lang.AssertionError/);
	assert.match(ctx.__minecraftLastConsoleError, /REDACTED/);
	assert.ok(!ctx.__minecraftLastConsoleError.includes(token));
});

function audioContext() {
	const nodes = [];
	const ctx = {
		nodes, currentTime: 0, sampleRate: 48000,
		createGain: node, createPanner: node, createConvolver: node, createBiquadFilter: node
	};
	function node() {
		const n = {
			context: ctx, gain: {}, frequency: {}, outputs: new Set(),
			connect(target) {
				if (target.context !== ctx) throw new Error("InvalidAccessError");
				this.outputs.add(target);
			},
			disconnect() { this.outputs.clear(); }
		};
		nodes.push(n);
		return n;
	}
	ctx.destination = node();
	return ctx;
}

test("OpenAL replaces the audio graph and keeps source settings across context swaps", () => {
	const ctx = browser();
	run(ctx, "openal");
	const al = ctx.WebcraftOpenAL, old = audioContext(), fresh = audioContext();
	const { AL10: A, EXTEfx: E } = al.constants;
	al.setContext(old);
	const d = al.get(), id = d.gen("Source"), channel = d.register(old.createGain(), old.createPanner(), noop);
	const filter = d.gen("Filter"), slot = d.gen("AuxiliaryEffectSlot");
	d.set("Filter", filter, E.AL_FILTER_TYPE, false, [E.AL_FILTER_LOWPASS]);
	d.set("Source", id, A.AL_GAIN, true, [0.4]);
	for (const source of [id, channel]) {
		d.set("Source", source, E.AL_DIRECT_FILTER, false, [filter]);
		d.set("Source", source, E.AL_AUXILIARY_SEND_FILTER, false, [slot, 0, filter], true);
	}
	assert.ok(old.nodes.some(n => n.outputs.size === 2));
	al.setContext(fresh);
	for (const source of [id, channel]) d.set("Source", source, A.AL_SOURCE_RELATIVE, false, [1]);
	assert.ok(old.nodes.every(n => !n.outputs.size));
	assert.ok(fresh.nodes.some(n => n.gain.value === 0.4 && n.outputs.size === 2));
	assert.equal(d.error(), 0);
});

test("OpenAL errors clear on read while cumulative telemetry survives reads and device closure", () => {
	const ctx = browser();
	run(ctx, "openal");
	const al = ctx.WebcraftOpenAL, d = al.get();
	d.invalid();
	assert.equal(d.error(), al.constants.AL10.AL_INVALID_VALUE);
	assert.equal(d.error(), 0);
	assert.equal(al.totalErrors, 1);
	d.state(-1, 0);
	assert.equal(d.error(), al.constants.AL10.AL_INVALID_NAME);
	al.close();
	assert.equal(al.totalErrors, 2);
	assert.equal(al.lastError, al.constants.AL10.AL_INVALID_NAME);
});

test("WGSL post failure terminates the worker and reassigns all its jobs once", async () => {
	const workers = [];
	class Worker {
		jobs = [];
		constructor() { workers.push(this); }
		postMessage(msg) {
			if (msg.type === "init") {
				queueMicrotask(() => this.onmessage({ data: { type: "ready" } }));
			} else if (this === workers[0] && this.jobs.length) {
				throw new Error("worker stopped");
			} else this.jobs.push(msg);
		}
		terminate() { this.terminated = true; }
	}
	const ctx = browser({
		Worker, Blob, Uint8Array, __minecraftWgslTranslatorBytes: new Uint8Array([1]),
		WebAssembly: { compile: async () => ({}) }
	});
	run(ctx, "wgsl");
	const api = ctx.__mcwgsl, done = [];
	await new Promise(api.ensureReady);
	for (const id of [1, 2, 3]) api.translateProgram(id, "vs", "fs", i => done.push(i));
	const [failed, live] = workers;
	assert.equal(failed.terminated, true);
	assert.equal(failed.onmessage, null);
	assert.equal(failed.onerror, null);
	assert.equal(live.jobs.length, 3);
	for (const job of live.jobs) live.onmessage({ data: { type: "result", seq: job.seq, json: "{}" } });
	assert.deepEqual(done.sort(), [1, 2, 3]);
	api.releaseWorkers();
});

test("WGSL compilation skips response cloning and refetches only after streaming failure", async () => {
	for (const mode of ["stream", "retry", "bytes"]) {
		let fetches = 0, reads = 0, clones = 0;
		const ctx = browser({
			async fetch() {
				fetches++;
				return { ok: true, clone() { clones++; }, async arrayBuffer() { reads++; return new ArrayBuffer(8); } };
			},
			WebAssembly: {
				compile: async () => ({}), Instance: class { exports = {}; },
				compileStreaming: mode === "bytes" ? undefined : async () => {
					if (mode === "retry") throw new TypeError("wrong MIME type");
					return {};
				}
			}
		});
		run(ctx, "wgsl");
		await new Promise(ctx.__mcwgsl.ensureReady);
		assert.deepEqual([fetches, reads, clones], [mode === "retry" ? 2 : 1, mode === "stream" ? 0 : 1, 0]);
	}
});

test("concurrent forced update checks share the pending promise and reopen an ignored update once", async () => {
	let requests = 0;
	const response = Promise.withResolvers();
	const ctx = browser({
		__webcraftVersion: "26.3.1", localStorage: { getItem: () => "26.3.2" },
		fetch() { requests++; return response.promise; }
	});
	run(ctx, "updater");
	const api = ctx.WebcraftUpdater, pending = api.checkNow(false);
	assert.equal(api.checkNow(true), pending);
	assert.equal(api.checkNow(false), pending);
	assert.equal(api.takePromptRequest(), false);
	assert.equal(api.getStatus().checking, true);
	response.resolve({ ok: true, json: async () => ({ version: "26.3.2" }) });
	assert.equal(await pending, true);
	assert.equal(requests, 1);
	assert.equal(api.getStatus().checking, false);
	assert.equal(api.getStatus().ignored, true);
	assert.equal(api.takePromptRequest(), true);
	assert.equal(api.takePromptRequest(), false);
});

test("offline updates explain how to keep saves and Microsoft login", async () => {
	let clicked = false;
	const ctx = browser({
		location: new URL("file:///webcraft.html?testupdate=1"),
		document: {
			body: { appendChild: noop, removeChild: noop },
			createElement: () => ({ click() { clicked = true; } })
		}
	});
	run(ctx, "updater");
	assert.equal(await ctx.WebcraftUpdater.checkNow(false), true);
	ctx.WebcraftUpdater.applyUpdate();
	assert.equal(clicked, true);
	const { note } = ctx.WebcraftUpdater.getStatus();
	assert.match(note, /replace the existing HTML file/i);
	assert.match(note, /same name and folder/i);
	assert.match(note, /saves and Microsoft login/i);
});

test("hosted updates clear only asset caches before allowing navigation", async () => {
	const removed = [], actions = [];
	const ctx = browser({
		location: {
			href: "https://example.invalid/game?testupdate=1", protocol: "https:", search: "?testupdate=1",
			replace(url) { actions.push(new URL(url).searchParams.get("updated")); }
		},
		MinecraftWeb: { allowUnload() { actions.push("allow"); } },
		localStorage: { getItem: noop, removeItem: key => removed.push(key) },
		indexedDB: { deleteDatabase(name) {
			actions.push(name);
			const req = {};
			queueMicrotask(() => req.onsuccess());
			return req;
		} }
	});
	run(ctx, "updater");
	const api = ctx.WebcraftUpdater;
	assert.equal(await api.checkNow(false), true);
	api.applyUpdate();
	await new Promise(setImmediate);
	assert.deepEqual(removed, ["minecraft-web.shards_v1", "minecraft-offline-cache.shards_v1", "webcraft.updater.ignoredVersion"]);
	assert.deepEqual(actions, ["minecraft-web", "minecraft-offline-cache", "allow", api.getAvailableVersion()]);
});

test("offline update failure settles the shared check and permits a later retry", async () => {
	const ctx = browser({ fetch() { throw new TypeError("offline"); } });
	run(ctx, "updater");
	const api = ctx.WebcraftUpdater, pending = api.checkNow(false);
	assert.equal(api.checkNow(true), pending);
	assert.equal(await pending, false);
	assert.equal(api.getStatus().checking, false);
	assert.equal(api.takePromptRequest(), false);
	ctx.fetch = async () => ({ ok: true, json: async () => ({ version: "26.3.2" }) });
	assert.equal(await api.checkNow(true), true);
	assert.equal(api.takePromptRequest(), true);
});

function inlineSection(ctx, start, end) {
	const html = read("index.html");
	const from = html.indexOf(start), to = html.indexOf(end, from);
	assert.ok(from >= 0 && to > from);
	vm.runInContext(html.slice(from, to), ctx, { filename: "index.html" });
}

test("shader warm-up deadline terminates a stuck worker and releases its URL", () => {
	let deadline, stopped = 0, revoked = 0;
	const ctx = browser({
		location: new URL("https://example.invalid/"), Blob, OffscreenCanvas: class {},
		Worker: class { postMessage() {} terminate() { stopped++; } },
		setTimeout(fn, ms) { deadline = { fn, ms }; return 1; }
	});
	ctx.URL.createObjectURL = () => "blob:worker";
	ctx.URL.revokeObjectURL = url => { assert.equal(url, "blob:worker"); revoked++; };
	inlineSection(ctx, "var shaderWarmStarted", "if (!earlyGpuWanted)");
	ctx.__minecraftStartShaderWarm();
	assert.equal(deadline.ms, 15000);
	deadline.fn();
	assert.deepEqual([stopped, revoked], [1, 1]);
});

test("XHR cache hits deliver handler properties and respect listener removal", () => {
	class XHR extends EventTarget {
		set onload(fn) { this.addEventListener("load", fn); }
		set onreadystatechange(fn) { this.addEventListener("readystatechange", fn); }
	}
	const ctx = browser({ XMLHttpRequest: XHR, Event, __minecraftFiles: { "foo.txt": "cached" } });
	inlineSection(ctx, "function installObjectShim(", "function loadScript(");
	ctx.installObjectShim(null, {});
	const xhr = new XHR(), calls = [];
	xhr.onload = () => calls.push("load property");
	xhr.onreadystatechange = () => calls.push("state property");
	for (const name of ["load", "readystatechange"]) {
		xhr.addEventListener(name, event => calls.push(event.type));
		xhr.addEventListener(name, assert.fail);
		xhr.removeEventListener(name, assert.fail);
	}
	xhr.open("GET", "foo.txt", false);
	xhr.send();
	assert.equal(xhr.responseText, "cached");
	assert.deepEqual(calls, ["state property", "readystatechange", "load property", "load"]);
});

function touchControls() {
	const icons = [], listeners = new Set();
	let tick;
	function element() {
		return {
			style: {}, classList: { add: noop, toggle: noop }, addEventListener: noop,
			setAttribute(name, value) { this[name] = value; },
			appendChild(child) { this.firstChild ??= child; return child; }
		};
	}
	const ctx = browser({
		location: new URL("file:///webcraft.html?touch=1"),
		setInterval(fn, ms) { assert.equal(ms, 500); tick = fn; return 1; },
		clearInterval(id) { assert.equal(id, 1); tick = null; },
		MinecraftWeb: {
			el: element, ready: fn => fn(),
			on: (_, fn) => listeners.add(fn), off: (_, fn) => listeners.delete(fn)
		}
	});
	Object.assign(ctx.document, {
		body: element(), documentElement: element(),
		createElementNS(ns, tag) {
			assert.equal(ns, "http://www.w3.org/2000/svg");
			const node = element();
			if (tag === "svg") icons.push(node);
			return node;
		}
	});
	run(ctx, "touch");
	assert.equal(listeners.size, 1);
	return { ctx, icons, listeners, get tick() { return tick; } };
}

test("touch builds namespaced icons and hands off status tracking to the engine observer", () => {
	const controls = touchControls();
	const { ctx, icons, listeners } = controls;
	assert.equal(icons.length, 13);
	assert.ok(icons.every(icon => icon.firstChild && icon["aria-hidden"] === "true"));
	const forward = { style: { display: "none" } };
	let onChange;
	ctx.document.querySelector = () => forward;
	ctx.MutationObserver = class {
		constructor(fn) { onChange = fn; }
		observe(node) { assert.equal(node, forward); }
	};
	controls.tick();
	assert.equal(controls.tick, null);
	assert.equal(listeners.size, 0);
	assert.equal(ctx.MinecraftWeb.touchPlaying, false);
	forward.style.display = "";
	onChange();
	assert.equal(ctx.MinecraftWeb.touchPlaying, true);
});

test("touch stops polling after 121 retries and still follows gameplay status", () => {
	const controls = touchControls();
	const game = controls.ctx.MinecraftWeb;
	for (let i = 0; i < 121; i++) controls.tick();
	assert.equal(controls.tick, null);
	assert.equal(controls.listeners.size, 1);
	game.inWorld = true;
	game.screen = "-";
	for (const listener of controls.listeners) listener();
	assert.equal(game.touchPlaying, true);
	game.screen = "InventoryScreen";
	for (const listener of controls.listeners) listener();
	assert.equal(game.touchPlaying, false);
});
