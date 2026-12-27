import { strict as assert } from "node:assert";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const translatorSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url),
    "utf8"
);
const indexHtmlSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/index.html", import.meta.url),
    "utf8"
);
const makeOfflineSrc = readFileSync(
    new URL("../make_offline.py", import.meta.url),
    "utf8"
);

const translatorScript = new vm.Script(translatorSrc);
const SESSION_KEY = "minecraft.webmods.session";
const RELOAD_COUNT_KEY = "minecraft.webmods.reloadCount";
const RELOAD_TS_KEY = "minecraft.webmods.reloadTs";

function makeStorage() {
    const map = new Map();
    return {
        _map: map,
        getItem: k => (map.has(k) ? map.get(k) : null),
        setItem: (k, v) => { map.set(k, String(v)); },
        removeItem: k => { map.delete(k); },
        clear: () => { map.clear(); }
    };
}

function buildTinyZip(entries) {
    const enc = new TextEncoder();
    const parts = [], central = [];
    let offset = 0;
    const u16 = n => Uint8Array.of(n & 255, (n >> 8) & 255);
    const u32 = n => Uint8Array.of(n & 255, (n >> 8) & 255, (n >> 16) & 255, (n >>> 24) & 255);
    for (const e of entries) {
        const name = enc.encode(e.name);
        const data = typeof e.data === "string" ? enc.encode(e.data) : e.data;
        const local = Buffer.concat([
            Buffer.from([0x50, 0x4b, 0x03, 0x04]), u16(20), u16(0), u16(0), u16(0), u16(0),
            u32(0), u32(data.length), u32(data.length), u16(name.length), u16(0), name, data
        ]);
        const cd = Buffer.concat([
            Buffer.from([0x50, 0x4b, 0x01, 0x02]), u16(20), u16(20), u16(0), u16(0), u16(0), u16(0),
            u32(0), u32(data.length), u32(data.length), u16(name.length), u16(0), u16(0), u16(0), u16(0),
            u32(0), u32(offset), name
        ]);
        parts.push(local);
        central.push(cd);
        offset += local.length;
    }
    const cdBuf = Buffer.concat(central);
    const eocd = Buffer.concat([
        Buffer.from([0x50, 0x4b, 0x05, 0x06]), u16(0), u16(0),
        u16(entries.length), u16(entries.length), u32(cdBuf.length), u32(offset), u16(0)
    ]);
    return new Uint8Array(Buffer.concat([...parts, cdBuf, eocd]));
}

function makeModJar(id, name) {
    return buildTinyZip([{
        name: "fabric.mod.json",
        data: JSON.stringify({ schemaVersion: 1, id, name: name || id, version: "1.0.0", environment: "client" })
    }]);
}

/**
 * Writable mock IndexedDB for /config/mods/ that optionally defers commit of readwrite
 * transactions so tests can prove location.reload() awaits IDB flush.
 */
function makeWritableIdb(filesMap, { deferWrite = false } = {}) {
    const pendingCommits = [];
    const reply = result => {
        const req = { result };
        queueMicrotask(() => { if (req.onsuccess) req.onsuccess(); });
        return req;
    };
    const indexedDB = {
        open() {
            const req = {};
            queueMicrotask(() => {
                req.result = {
                    close() {},
                    transaction(_storeName, mode) {
                        const tx = {};
                        const os = {
                            getAllKeys(range) {
                                const lower = typeof range === "string" ? range : range.lower;
                                const upper = typeof range === "string" ? lower.slice(0, -1) + "0" : range.upper;
                                const keys = [...filesMap.keys()].filter(k => k >= lower && k < upper);
                                return reply(keys);
                            },
                            getAll(range) {
                                const lower = typeof range === "string" ? range : range.lower;
                                const upper = typeof range === "string" ? lower.slice(0, -1) + "0" : range.upper;
                                const vals = [...filesMap.entries()]
                                    .filter(([k]) => k >= lower && k < upper)
                                    .map(([, v]) => v);
                                return reply(vals);
                            },
                            get(key) {
                                return reply(filesMap.has(key) ? filesMap.get(key) : undefined);
                            },
                            put(val, key) {
                                const bytes = val instanceof ArrayBuffer
                                    ? new Uint8Array(val)
                                    : new Uint8Array(val.buffer, val.byteOffset || 0, val.byteLength || val.length || 0);
                                const commit = () => {
                                    filesMap.set(key, bytes);
                                    if (tx.oncomplete) tx.oncomplete();
                                };
                                if (mode === "readwrite" && deferWrite) {
                                    pendingCommits.push(commit);
                                } else {
                                    queueMicrotask(commit);
                                }
                                return reply(key);
                            }
                        };
                        tx.objectStore = () => os;
                        return tx;
                    }
                };
                if (req.onsuccess) req.onsuccess();
            });
            return req;
        }
    };
    return {
        indexedDB,
        pendingCommits,
        flushWrites() {
            while (pendingCommits.length) pendingCommits.shift()();
        }
    };
}

function makeHarness({ protocol = "https:", deferWrite = false, ss = makeStorage(), ls = makeStorage(), files = new Map() } = {}) {
    const reports = [];
    const idb = makeWritableIdb(files, { deferWrite });
    const ctx = vm.createContext({
        console: { log() {}, warn() {}, error() {} },
        TextEncoder, TextDecoder, Uint8Array, ArrayBuffer, performance, URL, atob, btoa,
        setTimeout, clearTimeout,
        sessionStorage: ss,
        localStorage: ls,
        location: { protocol, search: "", href: protocol === "file:" ? "file:///game.html" : "https://example.test/" },
        indexedDB: idb.indexedDB,
        IDBKeyRange: { bound: (lower, upper) => ({ lower, upper }) },
        MinecraftWeb: { modFailure: issue => reports.push(issue) }
    });
    ctx.window = ctx.self = ctx.globalThis = ctx;
    translatorScript.runInContext(ctx);
    ctx.__minecraftEngineParts = { wasm: "wasm-gc/classes263m.wasm" };
    return { ctx, T: ctx.EaglerJvmTranslator, ss, ls, files, reports, idb };
}

function extractFunctionSource(source, signature) {
    const start = source.indexOf(signature);
    assert.ok(start >= 0, "Could not find " + signature);
    let depth = 0, i = source.indexOf("{", start);
    assert.ok(i >= 0, "Could not find opening brace for " + signature);
    for (; i < source.length; i++) {
        const ch = source[i];
        if (ch === "{") depth++;
        else if (ch === "}") {
            depth--;
            if (depth === 0) return source.slice(start, i + 1);
        }
    }
    throw new Error("Unclosed function " + signature);
}

test("unattributed failure never triggers an infinite reload loop (both online and offline)", async () => {
    const { ctx, T, ss, ls, files } = makeHarness();
    files.set("/config/mods/alpha.jar", makeModJar("alpha", "Alpha"));
    files.set("/config/mods/beta.jar", makeModJar("beta", "Beta"));

    // Online (in-place vanilla fallback): no culprit -> immediately returns action="vanilla", no reload.
    ctx.__minecraftEngineSite = {
        side: "client", mode: "engine",
        asked: { "alpha.jar": true, "beta.jar": true },
        engine: { records: [] }
    };
    const recOnline = T.engineRecoverFromFailure(new Error("Unknown compile failure"), "Starting game with mods");
    assert.equal(recOnline.action, "vanilla");
    assert.equal(recOnline.isolated, false);
    assert.equal(recOnline.persisted, false);
    assert.equal(ss.getItem(SESSION_KEY), null);

    // Offline (persistHeld: true) even if sessionStorage is wiped on every reload:
    // stops persisting after cap (2) and engineBegin enters safe mode cleanly.
    const persistResults = [];
    for (let attempt = 0; attempt < 4; attempt++) {
        ctx.__minecraftEngineSite = {
            side: "client", mode: "engine",
            asked: { "alpha.jar": true, "beta.jar": true },
            engine: { records: [] }
        };
        const r = T.engineRecoverFromFailure(new Error("Unknown compile failure"), "Starting game with mods", { persistHeld: true });
        persistResults.push({ persisted: r.persisted, reloadCapped: r.reloadCapped });
        // Simulate file:// reload wiping sessionStorage so held session is lost.
        ss.clear();
        ls.removeItem(SESSION_KEY + ".fb");
    }
    assert.deepEqual(persistResults, [
        { persisted: true, reloadCapped: false },
        { persisted: true, reloadCapped: false },
        { persisted: false, reloadCapped: true },
        { persisted: false, reloadCapped: true }
    ]);

    // On the next boot without a recovery session, engineBegin sees the cap and enters safe mode (returns null).
    const res = await T.engineBegin({
        parts: { wasm: "wasm-gc/classes263m.wasm" },
        raw: { table: new TextEncoder().encode("{}"), classes: Uint8Array.of(1), mixins: Uint8Array.of(2) }
    });
    assert.equal(res, null);
    assert.equal(T.engineSite().mode, "safe");
});

test("re-failing with the same culprit never reloads; distinct culprits stop auto-reloading after cap and fall back to vanilla", () => {
    const { ctx, T, ss, ls } = makeHarness();

    // 1. Same culprit already in site.failedMods or site.set[fn] === false -> refuses to reload.
    ctx.__minecraftEngineSite = {
        side: "client", mode: "engine",
        asked: { "broken.jar": true, "good.jar": true },
        failedMods: { "broken.jar": { id: "broken", mod: "Broken", detail: "prior failure" } },
        set: { "broken.jar": false, "good.jar": true },
        engine: { records: [{ filename: "broken.jar", id: "broken", name: "Broken", errors: ["compile error"] }] }
    };
    const sameAgain = T.engineRecoverFromFailure(new Error("compile error"), "Starting game with mods");
    assert.equal(sameAgain.action, "vanilla");
    assert.equal(sameAgain.isolated, false);
    assert.equal(sameAgain.persisted, false);
    assert.equal(ss.getItem(SESSION_KEY), null);
    assert.equal(ls.getItem(RELOAD_COUNT_KEY), null);

    // 2. Three distinct broken mods + one good mod: only 2 automatic reloads allowed, 3rd stops and falls back to vanilla.
    const makeSite = (askedList, failedMods = {}, recoverTries = 0, failingId) => {
        ctx.__minecraftEngineSite = {
            side: "client", mode: "engine",
            asked: Object.fromEntries(askedList.map(fn => [fn, true])),
            failedMods,
            recoverTries,
            engine: {
                records: [{ filename: failingId + ".jar", id: failingId, name: failingId.toUpperCase(), errors: ["compile failed"] }]
            }
        };
    };

    makeSite(["a.jar", "b.jar", "c.jar", "good.jar"], {}, 0, "a");
    const r1 = T.engineRecoverFromFailure(new Error("compile failed"), "Starting game with mods");
    assert.equal(r1.action, "reload");
    assert.equal(r1.filename, "a.jar");
    assert.equal(r1.reloadCapped, false);
    assert.equal(ls.getItem(RELOAD_COUNT_KEY), "1");

    makeSite(["b.jar", "c.jar", "good.jar"], r1.failedMods, 1, "b");
    const r2 = T.engineRecoverFromFailure(new Error("compile failed"), "Starting game with mods");
    assert.equal(r2.action, "reload");
    assert.equal(r2.filename, "b.jar");
    assert.equal(r2.reloadCapped, false);
    assert.equal(ls.getItem(RELOAD_COUNT_KEY), "2");

    makeSite(["c.jar", "good.jar"], r2.failedMods, 2, "c");
    const r3 = T.engineRecoverFromFailure(new Error("compile failed"), "Starting game with mods");
    assert.equal(r3.action, "vanilla");
    assert.equal(r3.isolated, false);
    assert.equal(r3.persisted, false);
    assert.equal(r3.reloadCapped, true);
    assert.equal(ss.getItem(SESSION_KEY), null);
});

test("index.html fallbackToVanilla awaits culprit quarantine in IndexedDB before location.reload() and falls back cleanly at cap", async () => {
    const files = new Map([
        ["/config/mods/broken.jar", makeModJar("broken", "Broken Mod")],
        ["/config/mods/good.jar", makeModJar("good", "Good Mod")]
    ]);
    const ss = makeStorage(), ls = makeStorage();
    const { ctx, T, idb } = makeHarness({ deferWrite: true, ss, ls, files });

    // Extract the real fallbackToVanilla function from index.html and run it against our translator.
    const fbSrc = extractFunctionSource(indexHtmlSrc, "function fallbackToVanilla(reason)");
    let allowUnloadCalls = 0, reloadCalls = 0;
    const notices = [];
    const timers = [];
    ctx.setTimeout = (fn, ms) => { timers.push({ fn, ms }); return timers.length; };
    ctx.location.reload = () => { reloadCalls++; };
    ctx.shell = {
        bootRecovery: (_profile, msg) => notices.push(msg),
        allowUnload: () => { allowUnloadCalls++; },
        modBootFailure: () => {}
    };
    ctx.stage = msg => notices.push(msg);
    ctx.requestedProfile = "";
    ctx.MOD_PROFILE_LS_KEY = "minecraft.modprofile.selected";
    ctx.fallbackTriggered = false;
    ctx.engineMods = { wasm: "wasm-gc/classes263m.wasm" };
    ctx.__minecraftEngineSite = {
        side: "client", mode: "engine",
        asked: { "broken.jar": true, "good.jar": true },
        engine: {
            records: [{ filename: "broken.jar", id: "broken", name: "Broken Mod", errors: ["bytecode compile error"] }]
        }
    };
    vm.runInContext(fbSrc, ctx);

    const action = ctx.fallbackToVanilla(new Error("bytecode compile error"));
    assert.equal(action, "reloading");
    assert.equal(notices.length, 1);
    assert.match(notices[0], /Broken Mod failed to load/);

    // Let microtasks run so persistDisabledModInStore reaches os.put() and waits for commit.
    await new Promise(r => setImmediate(r));
    // Fire only the 450ms visual delay timer (NOT the 1500ms safety timeout, and NOT IDB commit).
    for (const t of timers.filter(t => t.ms === 450)) t.fn();
    await new Promise(r => setImmediate(r));

    assert.equal(reloadCalls, 0, "location.reload() must wait for IDB culprit quarantine to commit");
    assert.equal(files.has("/config/mods/state.txt"), false);

    // Now commit the IDB transaction -> state.txt must contain disabled=broken.jar and reload fires.
    idb.flushWrites();
    await new Promise(r => setImmediate(r));

    assert.equal(allowUnloadCalls, 1);
    assert.equal(reloadCalls, 1);
    const stateText = new TextDecoder().decode(files.get("/config/mods/state.txt"));
    assert.ok(stateText.includes("disabled=broken.jar"), "state.txt must disable broken.jar: " + stateText);

    // Even if sessionStorage is completely wiped after reload, storedMods() skips broken.jar permanently.
    ss.clear();
    ls.removeItem(SESSION_KEY + ".fb");
    const nextJars = await T.storedMods(null);
    assert.deepEqual(Array.from(nextJars, j => j.filename), ["good.jar"]);

    // Verify cap enforcement inside fallbackToVanilla: once reloadCount >= 2, it returns "vanilla" and does NOT reload.
    ls.setItem(RELOAD_COUNT_KEY, "2");
    ls.setItem(RELOAD_TS_KEY, String(Date.now()));
    ctx.fallbackTriggered = false;
    ctx.engineMods = { wasm: "wasm-gc/classes263m.wasm" };
    ctx.__minecraftEngineSite = {
        side: "client", mode: "engine",
        asked: { "good.jar": true, "other.jar": true },
        engine: { records: [{ filename: "other.jar", id: "other", name: "Other Mod", errors: ["compile failed"] }] }
    };
    const cappedAction = ctx.fallbackToVanilla(new Error("compile failed"));
    assert.equal(cappedAction, "vanilla");
    assert.equal(reloadCalls, 1, "must not reload once cap is reached");
    assert.match(notices[notices.length - 1], /auto-restart limit reached/i);
});

test("offline HTML recoverOfflineModCrash awaits IDB quarantine, survives file:// sessionStorage loss, and enforces cap", async () => {
    const files = new Map([
        ["/config/mods/broken.jar", makeModJar("broken", "Broken Mod")],
        ["/config/mods/good.jar", makeModJar("good", "Good Mod")]
    ]);
    const ss = makeStorage(), ls = makeStorage();
    const { ctx, T, idb, reports } = makeHarness({ protocol: "file:", deferWrite: true, ss, ls, files });

    const recOfflineSrc = extractFunctionSource(makeOfflineSrc, "function recoverOfflineModCrash(err)");
    let reloadCalls = 0, allowUnloadCalls = 0;
    const timers = [];
    ctx.setTimeout = (fn, ms) => { timers.push({ fn, ms }); return timers.length; };
    ctx.location.reload = () => { reloadCalls++; };
    ctx.clearOtaPending = () => {};
    ctx.pendingEngineCacheEntry = {};
    ctx.offlineModRecovering = false;
    ctx.engineMods = { wasm: "wasm-gc/classes263m.wasm" };
    ctx.stage = () => {};
    ctx.shell = {
        bootRecovery: () => {},
        allowUnload: () => { allowUnloadCalls++; },
        modBootFailure: () => {}
    };
    ctx.__minecraftEngineSite = {
        side: "client", mode: "engine",
        asked: { "broken.jar": true, "good.jar": true },
        engine: {
            records: [{ filename: "broken.jar", id: "broken", name: "Broken Mod", errors: ["compile crash"] }]
        }
    };
    vm.runInContext(recOfflineSrc, ctx);

    assert.equal(ctx.recoverOfflineModCrash(new Error("compile crash")), true);
    await new Promise(r => setImmediate(r));
    for (const t of timers.filter(t => t.ms === 500)) t.fn();
    await new Promise(r => setImmediate(r));
    assert.equal(reloadCalls, 0, "offline reload must await IDB write");

    // On file:// protocol, session must also be mirrored into localStorage (.fb) before reload.
    assert.ok(ls.getItem(SESSION_KEY + ".fb"), "file:// recovery must mirror session to localStorage.fb");

    idb.flushWrites();
    await new Promise(r => setImmediate(r));
    assert.equal(allowUnloadCalls, 1);
    assert.equal(reloadCalls, 1);
    assert.ok(JSON.parse(ls.getItem(SESSION_KEY + ".fb")).quarantined["broken.jar"] === true);

    // Simulate file:// reload wiping sessionStorage completely while localStorage + IDB survive.
    ss.clear();
    reports.length = 0;
    const nextBoot = await T.engineBegin({
        parts: { wasm: "wasm-gc/classes263m.wasm" },
        raw: { table: new TextEncoder().encode("{}"), classes: Uint8Array.of(1), mixins: Uint8Array.of(2) }
    });
    assert.ok(nextBoot, "good.jar should still boot after broken.jar is quarantined");
    const nextSite = T.engineSite();
    assert.deepEqual(Object.keys(nextSite.asked), ["good.jar"]);
    assert.equal(nextSite.failedMods["broken.jar"].mod, "Broken Mod");
    assert.equal(reports.length, 1);
    assert.equal(reports[0].mod, "Broken Mod");
});

test("culprit ID vs filename mismatch resolves to canonical asked filename and disables it", async () => {
    const files = new Map([
        ["/config/mods/MyBrokenMod-1.0.jar", makeModJar("my_broken_mod", "My Broken Mod")],
        ["/config/mods/good.jar", makeModJar("good", "Good Mod")]
    ]);
    const { ctx, T } = makeHarness({ files });
    // _modLoader is intentionally absent (e.g. failure during early setup); only engine.records has metadata.
    ctx.__minecraftEngineSite = {
        side: "client", mode: "engine",
        asked: { "MyBrokenMod-1.0.jar": true, "good.jar": true },
        engine: {
            records: [
                { filename: "MyBrokenMod-1.0.jar", id: "my_broken_mod", name: "My Broken Mod", errors: [] },
                { filename: "good.jar", id: "good", name: "Good Mod", errors: [] }
            ]
        }
    };
    const err = {
        __cls: "java/lang/RuntimeException",
        detailMessage: "Failed to compile mixin",
        _culpritModId: "my-broken-mod" // dashed ID vs underscored mod id vs CamelCase .jar filename
    };
    const rec = T.engineRecoverFromFailure(err, "Starting game with mods");
    assert.equal(rec.action, "reload");
    assert.equal(rec.filename, "MyBrokenMod-1.0.jar");
    assert.equal(await rec.persistPromise, true);
    const stateText = new TextDecoder().decode(files.get("/config/mods/state.txt"));
    assert.ok(stateText.includes("disabled=MyBrokenMod-1.0.jar"), stateText);
});

test("successful boot reaching TitleScreen (engineTitle) resets the reload retry counter", () => {
    const { ctx, T, ss, ls } = makeHarness();

    // Burn both automatic reload attempts.
    for (let i = 0; i < 2; i++) {
        ctx.__minecraftEngineSite = {
            side: "client", mode: "engine",
            asked: { ["bad" + i + ".jar"]: true, "good.jar": true },
            engine: { records: [{ filename: "bad" + i + ".jar", id: "bad" + i, name: "Bad " + i, errors: ["err"] }] }
        };
        const r = T.engineRecoverFromFailure(new Error("err"), "Starting game with mods");
        assert.equal(r.action, "reload");
    }
    assert.equal(ss.getItem(RELOAD_COUNT_KEY), "2");
    assert.equal(ls.getItem(RELOAD_COUNT_KEY), "2");

    // Reaching TitleScreen resets both engineTries and reloadCount.
    ctx.__minecraftEngineSite = { side: "client", mode: "engine", asked: { "good.jar": true } };
    T.engineTitle();
    assert.equal(ss.getItem(RELOAD_COUNT_KEY), null);
    assert.equal(ls.getItem(RELOAD_COUNT_KEY), null);
    assert.equal(ss.getItem(RELOAD_TS_KEY), null);
    assert.equal(ls.getItem(RELOAD_TS_KEY), null);

    // A future unrelated failure is allowed to isolate cleanly again.
    ctx.__minecraftEngineSite = {
        side: "client", mode: "engine",
        asked: { "newbad.jar": true, "good.jar": true },
        engine: { records: [{ filename: "newbad.jar", id: "newbad", name: "New Bad", errors: ["err"] }] }
    };
    const afterReset = T.engineRecoverFromFailure(new Error("err"), "Starting game with mods");
    assert.equal(afterReset.action, "reload");
    assert.equal(afterReset.reloadCapped, false);
    assert.equal(ls.getItem(RELOAD_COUNT_KEY), "1");
});
