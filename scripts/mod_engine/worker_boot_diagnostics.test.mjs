import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

const transportJava = readFileSync(
    new URL("../../target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerTransport.java", import.meta.url),
    "utf8"
);

function extractJsBody(methodDecl) {
    const methodIdx = transportJava.indexOf(methodDecl);
    assert.ok(methodIdx > 0, `missing ${methodDecl}`);
    const bodyIdx = transportJava.lastIndexOf("@JSBody(", methodIdx);
    assert.ok(bodyIdx >= 0, `missing @JSBody for ${methodDecl}`);
    const block = transportJava.slice(bodyIdx, methodIdx);
    const paramsMatch = block.match(/params\s*=\s*\{([^}]*)\}/);
    const params = paramsMatch ? [...paramsMatch[1].matchAll(/"([^"]+)"/g)].map(m => m[1]) : [];
    const scriptIdx = block.indexOf("script =");
    assert.ok(scriptIdx >= 0, `missing script = for ${methodDecl}`);
    const script = block.slice(scriptIdx).match(/"(?:[^"\\]|\\.)*"/g).map(x => JSON.parse(x)).join("");
    return {params, script};
}

function extractJavaStringMethod(signature) {
    const start = transportJava.indexOf(signature);
    assert.ok(start >= 0, `missing ${signature}`);
    const bodyStart = transportJava.indexOf("{", start);
    let depth = 0, end = bodyStart;
    for (; end < transportJava.length; end++) {
        const ch = transportJava[end];
        if (ch === "{") depth++;
        else if (ch === "}" && --depth === 0) break;
    }
    return transportJava.slice(bodyStart, end + 1);
}

function assembleBootstrap(methodSig, {
    baseHref = "https://example.test/game/",
    debug = false,
    moduleUrl = "https://example.test/game/classes263_server_wasm.js",
} = {}) {
    const helpers = extractJavaStringMethod("private static String workerBootHelpers()")
        .match(/"(?:[^"\\]|\\.)*"/g).map(x => JSON.parse(x)).join("");
    const passthrough = extractJavaStringMethod("private static String compilePassthroughShim()")
        .match(/"(?:[^"\\]|\\.)*"/g).map(x => JSON.parse(x)).join("");
    const webeng = extractJavaStringMethod("private static String webengNoopHelper()")
        .match(/"(?:[^"\\]|\\.)*"/g).map(x => JSON.parse(x)).join("");
    const pageFlags = [
        "self.__minecraftGenWorkers = 0;\n",
        'self.__minecraftFixedSeed = "";\n',
        "self.__minecraftServerDrainMs = 40;\n",
        'self.__minecraftQuery = "";\n',
        "self.__minecraftPageCores = 4;\n",
    ].join("");
    const body = extractJavaStringMethod(methodSig);
    const expr = body.slice(body.indexOf("return ") + 7, body.lastIndexOf(";"));
    const parts = [];
    const tokenRe = /"(?:[^"\\]|\\.)*"|quote\(([^)]+)\)|pageChunkTransportDebugRequested\(\)|pageFlagsForWorker\(\)|workerBootHelpers\(\)|compilePassthroughShim\(\)|webengNoopHelper\(\)/g;
    for (const m of expr.matchAll(tokenRe)) {
        const tok = m[0];
        if (tok.startsWith('"')) parts.push(JSON.parse(tok));
        else if (tok === "pageChunkTransportDebugRequested()") parts.push(String(debug));
        else if (tok === "pageFlagsForWorker()") parts.push(pageFlags);
        else if (tok === "workerBootHelpers()") parts.push(helpers);
        else if (tok === "compilePassthroughShim()") parts.push(passthrough);
        else if (tok === "webengNoopHelper()") parts.push(webeng);
        else if (tok.startsWith("quote(")) {
            const arg = m[1].trim();
            parts.push(JSON.stringify(arg === "baseHref()" ? baseHref : moduleUrl));
        }
    }
    return parts.join("");
}

function decodeBootMessage(msg) {
    assert.equal(msg.ch, "BOOT");
    const u = new Uint8Array(msg.dat);
    return {op: u[0], text: new TextDecoder().decode(u.subarray(1))};
}

function flushMicrotasks() {
    return new Promise(resolve => setImmediate(resolve));
}

test("attachError distinguishes onerror (with message/file/line + scrubbing) from onmessageerror", () => {
    const {params, script} = extractJsBody("private static native void attachError(");
    const worker = {};
    const events = [];
    const logged = [];
    const fn = vm.runInNewContext("(function(" + params.join(",") + "){" + script + "})", {
        console: {error(...args) { logged.push(args); }},
    });
    fn(worker, (kind, detail) => events.push({kind, detail}));

    let prevented = false;
    worker.onerror({
        preventDefault() { prevented = true; },
        message: "Uncaught ReferenceError: foo is not defined",
        filename: "https://example.test/game/wasm-gc/classes263.wasm-runtime.js?token=secret123#top",
        lineno: 42,
    });
    assert.equal(prevented, true);
    assert.equal(events.length, 1);
    assert.equal(events[0].kind, "onerror");
    assert.equal(events[0].detail, "Worker script error: Uncaught ReferenceError: foo is not defined (classes263.wasm-runtime.js:42)");
    assert.ok(!events[0].detail.includes("secret123"));

    worker.onerror({
        preventDefault() {},
        message: "",
        error: Object.assign(new RangeError("Out of memory"), {name: "RangeError"}),
        filename: "blob:https://example.test/1234-5678",
        lineno: 19,
    });
    assert.equal(events[1].kind, "onerror");
    assert.equal(events[1].detail, "Worker script error: RangeError: Out of memory (worker-blob:19)");

    worker.onerror({preventDefault() {}, message: "Script error."});
    assert.equal(events[2].kind, "onerror");
    assert.equal(events[2].detail, "Worker script error: Script error.");

    worker.onmessageerror({type: "messageerror"});
    assert.equal(events[3].kind, "onmessageerror");
    assert.equal(events[3].detail, "Worker message deserialization failed");
    assert.equal(logged.length, 4);
});

test("selfAttach reports worker-side onmessageerror on BOOT channel", () => {
    const {params, script} = extractJsBody("private static native void selfAttach(");
    const posted = [];
    const ctx = vm.createContext({
        Uint8Array,
        console: {error() {}},
        postMessage(msg) { posted.push(msg); },
    });
    ctx.self = ctx;
    const fn = vm.runInContext("(function(" + params.join(",") + "){" + script + "})", ctx);
    fn(() => {});
    ctx.self.onmessageerror({type: "messageerror"});
    assert.equal(posted.length, 1);
    const decoded = decodeBootMessage(posted[0]);
    assert.equal(decoded.op, 2);
    assert.equal(decoded.text, "Message deserialization failed in server worker");
});

test("sharedModuleBootstrap reports onmessageerror, script load error, WASM compile/instantiation errors, and Safari wasmUrl fallback", async () => {
    const bootSource = assembleBootstrap("private static String sharedModuleBootstrap()");

    function runWorker(overrides = {}) {
        const posted = [];
        const ctx = vm.createContext({
            URL,
            Uint8Array,
            TextEncoder,
            Promise,
            console: {error() {}, warn() {}, log() {}},
            WebAssembly: {
                Module: class FakeModule {},
                compile: async () => new ctx.WebAssembly.Module(),
                compileStreaming: async () => { throw new Error("compileStreaming unsupported"); },
            },
            postMessage(msg) { posted.push(msg); },
            importScripts() {},
            addEventListener() {},
            removeEventListener() {},
            ...overrides,
        });
        ctx.self = ctx;
        new vm.Script(bootSource).runInContext(ctx);
        return {ctx, posted: () => posted.map(decodeBootMessage)};
    }

    // 1. Worker-side onmessageerror (e.g. WebKit rejects deserializing WebAssembly.Module)
    {
        const {ctx, posted} = runWorker();
        ctx.self.onmessageerror({type: "messageerror"});
        const msgs = posted();
        assert.deepEqual(msgs[0], {op: 6, text: "waiting for boot payload"});
        assert.deepEqual(msgs[1], {op: 2, text: "Message deserialization failed in server worker"});
    }

    // 2. importScripts failure (e.g. sandboxed iframe / CSP / network error)
    {
        const {ctx, posted} = runWorker({
            importScripts(url) {
                if (url.includes("wasm-runtime.js")) {
                    const err = new Error("Failed to load script");
                    err.name = "NetworkError";
                    throw err;
                }
            },
        });
        ctx.self.onmessage({data: {__minecraftWebSharedBoot: true, module: {}}});
        await flushMicrotasks();
        const msgs = posted();
        const fail = msgs.find(m => m.op === 2);
        assert.ok(fail, "expected BOOT FAILED");
        assert.match(fail.text, /^Worker script load failed \(classes263\.wasm-runtime\.js\): NetworkError: Failed to load script$/);
    }

    // 3. WebAssembly instantiation OOM (iPhone Safari memory limit)
    {
        const {ctx, posted} = runWorker({
            importScripts(url) {
                if (url.includes("wasm-runtime.js")) {
                    ctx.TeaVM = {
                        wasmGC: {
                            load: () => Promise.reject(new RangeError("Out of memory")),
                        },
                    };
                }
            },
        });
        ctx.self.onmessage({data: {__minecraftWebSharedBoot: true, module: {}}});
        await flushMicrotasks();
        const msgs = posted();
        assert.ok(msgs.some(m => m.op === 6 && m.text === "instantiating WebAssembly"));
        const fail = msgs.find(m => m.op === 2);
        assert.ok(fail);
        assert.equal(fail.text, "WebAssembly instantiation failed: RangeError: Out of memory");
    }

    // 4. Safari DataCloneError fallback: d.module is null, d.wasmUrl compiles via compileStreaming->compile fallback
    {
        let mainRan = false;
        let compileFallbackCalled = false;
        const fakeMod = {};
        const {ctx, posted} = runWorker({
            fetch: async url => ({ok: true, status: 200, arrayBuffer: async () => new ArrayBuffer(8)}),
            WebAssembly: {
                Module: class FakeModule {},
                compileStreaming: async () => { throw new TypeError("builtins not supported in compileStreaming"); },
                compile: async (_buf, opts) => {
                    compileFallbackCalled = true;
                    assert.deepEqual(Array.from(opts.builtins), ["js-string"]);
                    return fakeMod;
                },
            },
            importScripts(url) {
                if (url.includes("wasm-runtime.js")) {
                    ctx.TeaVM = {
                        wasmGC: {
                            load: async mod => {
                                assert.equal(mod, fakeMod);
                                return {exports: {main: () => { mainRan = true; }}};
                            },
                        },
                    };
                }
            },
        });
        ctx.self.onmessage({data: {__minecraftWebSharedBoot: true, module: null, wasmUrl: "https://example.test/game/wasm-gc/classes263.wasm"}});
        await flushMicrotasks();
        await flushMicrotasks();
        assert.equal(compileFallbackCalled, true);
        assert.equal(mainRan, true, JSON.stringify(posted()));
        const msgs = posted();
        assert.equal(msgs.some(m => m.op === 2), false);
        assert.ok(msgs.some(m => m.op === 6 && m.text === "compiling WebAssembly"));
        assert.ok(msgs.some(m => m.op === 6 && m.text === "starting server main"));
    }

    // 5. WebAssembly compilation failure on fallback wasmUrl
    {
        const {ctx, posted} = runWorker({
            fetch: async () => ({ok: true, status: 200, arrayBuffer: async () => new ArrayBuffer(4)}),
            WebAssembly: {
                Module: class FakeModule {},
                compileStreaming: async () => { throw new Error("stream rejected"); },
                compile: async () => {
                    const err = new Error("invalid magic word");
                    err.name = "CompileError";
                    throw err;
                },
            },
            importScripts(url) {
                if (url.includes("wasm-runtime.js")) {
                    ctx.TeaVM = {wasmGC: {load: async () => ({exports: {main() {}}})}};
                }
            },
        });
        ctx.self.onmessage({data: {__minecraftWebSharedBoot: true, module: null, wasmUrl: "https://example.test/game/wasm-gc/classes263.wasm"}});
        await flushMicrotasks();
        await flushMicrotasks();
        const fail = posted().find(m => m.op === 2);
        assert.ok(fail);
        assert.equal(fail.text, "WebAssembly compilation failed: CompileError: invalid magic word");
    }
});

test("embeddedBootstrapFor distinguishes compile vs instantiation errors and handles onmessageerror", async () => {
    const bootSource = assembleBootstrap("public static String embeddedBootstrapFor(final String moduleUrl)");

    function runEmbedded(wasmImpl) {
        const posted = [];
        const ctx = vm.createContext({
            Uint8Array,
            TextEncoder,
            Promise,
            console: {error() {}, warn() {}},
            WebAssembly: wasmImpl,
            postMessage(msg) { posted.push(msg); },
        });
        ctx.self = ctx;
        new vm.Script(bootSource).runInContext(ctx);
        return {ctx, posted: () => posted.map(decodeBootMessage)};
    }

    // The translator reads the target once, as soon as the embedded runtime executes.
    {
        const {params, script} = extractJsBody("public static native JSObject spawnWithEmbeddedAssets(");
        const {ctx, posted} = runEmbedded({Module: class {}, compile: async () => ({})});
        const target = {version: "26.4.1", assetIndex: "36"};
        const spawn = vm.runInNewContext("(function(" + params.join(",") + "){" + script + "})", {
            Blob, URL: {createObjectURL: () => "blob:test"},
            Worker: class { postMessage(data) { ctx.self.onmessage({data: structuredClone(data)}); } },
            __minecraftWebTargetVersion: target,
            __minecraftWorkerAssetsRaw: new Uint8Array(0), __minecraftWorkerAssetsIndex: {},
            __minecraftWorkerServerWasm: new Uint8Array(8),
            __minecraftWorkerServerRuntime: `self.runtimeTarget = self.__minecraftWebTargetVersion;
                self.TeaVM = {wasmGC: {load: async () => ({exports: {main() {}}})}};`,
        });
        spawn(bootSource);
        await flushMicrotasks();
        assert.deepEqual(ctx.runtimeTarget, target);
        assert.ok(posted().some(m => m.text === "starting server main"));
    }

    // CompileError during WebAssembly.compile
    {
        const {ctx, posted} = runEmbedded({
            Module: class FakeModule {},
            compile: () => Promise.reject(Object.assign(new Error("bad wasm"), {name: "CompileError"})),
        });
        ctx.self.onmessage({
            data: {
                __minecraftWorkerAssets: true,
                index: {},
                assets: new Uint8Array(0),
                serverRuntime: "self.TeaVM = { wasmGC: { load: function() { return Promise.resolve({ exports: { main: function() {} } }); } } };",
                serverWasm: new Uint8Array(8),
            },
        });
        await flushMicrotasks();
        const fail = posted().find(m => m.op === 2);
        assert.ok(fail);
        assert.equal(fail.text, "WebAssembly compilation failed: CompileError: bad wasm");
    }

    // Instantiation failure during TeaVM.wasmGC.load
    {
        const {ctx, posted} = runEmbedded({
            Module: class FakeModule {},
            compile: () => Promise.resolve({}),
        });
        ctx.self.onmessage({
            data: {
                __minecraftWorkerAssets: true,
                index: {},
                assets: new Uint8Array(0),
                serverRuntime: "self.TeaVM = { wasmGC: { load: function() { return Promise.reject(new RangeError('OOM')); } } };",
                serverWasm: new Uint8Array(8),
            },
        });
        await flushMicrotasks();
        const fail = posted().find(m => m.op === 2);
        assert.ok(fail);
        assert.equal(fail.text, "WebAssembly instantiation failed: RangeError: OOM");
    }
});

test("spawnWithSharedModule records Worker constructor SecurityError and retries DataCloneError via wasmUrl", () => {
    const {params, script} = extractJsBody("private static native JSObject spawnWithSharedModule(");
    const {params: spawnParams, script: spawnScript} = extractJsBody("public static native JSObject spawn(");

    // 1. Worker constructor throws SecurityError (e.g. sandboxed iframe)
    {
        const revoked = [];
        const ctx = vm.createContext({
            Blob: class FakeBlob { constructor(parts) { this.parts = parts; } },
            URL: {
                createObjectURL: () => "blob:https://example.test/abc",
                revokeObjectURL: u => revoked.push(u),
            },
            WebAssembly: {Module: class FakeModule {}},
            Worker: function () {
                const err = new Error("Operation is insecure");
                err.name = "SecurityError";
                throw err;
            },
            location: {search: "", href: "https://example.test/game/index.html"},
            Uint8Array, Int32Array, ArrayBuffer,
            console: {warn() {}, error() {}},
        });
        ctx.globalThis = ctx;
        ctx.__minecraftWebSharedModule = new ctx.WebAssembly.Module();
        const spawnShared = vm.runInContext("(function(" + params.join(",") + "){" + script + "})", ctx);
        assert.throws(() => spawnShared("self.onmessage=null;"), /Operation is insecure/);
        assert.deepEqual(revoked, ["blob:https://example.test/abc"]);
        assert.equal(ctx.__minecraftWorkerStartError, "Worker constructor failed (SecurityError: Operation is insecure)");

        // Also check plain spawn()
        ctx.__minecraftWorkerStartError = "";
        const spawnPlain = vm.runInContext("(function(" + spawnParams.join(",") + "){" + spawnScript + "})", ctx);
        assert.throws(() => spawnPlain("self.onmessage=null;"), /Operation is insecure/);
        assert.equal(ctx.__minecraftWorkerStartError, "Worker constructor failed (SecurityError: Operation is insecure)");
    }

    // 2. Safari DataCloneError on WebAssembly.Module postMessage falls back to wasmUrl retry
    {
        const sent = [];
        let terminated = false;
        const ctx = vm.createContext({
            Blob: class FakeBlob { constructor(parts) { this.parts = parts; } },
            URL: Object.assign(URL, {
                createObjectURL: () => "blob:https://example.test/def",
                revokeObjectURL() {},
            }),
            WebAssembly: {Module: class FakeModule {}},
            Worker: function () {
                return {
                    postMessage(msg) {
                        sent.push({...msg});
                        if (msg.module) {
                            const err = new Error("The object can not be cloned.");
                            err.name = "DataCloneError";
                            throw err;
                        }
                    },
                    terminate() { terminated = true; },
                };
            },
            location: {search: "", href: "https://example.test/game/index.html"},
            Uint8Array, Int32Array, ArrayBuffer,
            console: {warn() {}, error() {}},
        });
        ctx.globalThis = ctx;
        ctx.__minecraftWebSharedModule = new ctx.WebAssembly.Module();
        const spawnShared = vm.runInContext("(function(" + params.join(",") + "){" + script + "})", ctx);
        const w = spawnShared("self.onmessage=null;");
        assert.ok(w);
        assert.equal(terminated, false);
        assert.equal(sent.length, 2);
        assert.ok(sent[0].module);
        assert.equal(sent[1].module, null);
        assert.equal(sent[1].wasmUrl, "https://example.test/game/wasm-gc/classes263.wasm");
    }

    // 3. Embedded build DataCloneError records structured serialization error
    {
        let terminated = false;
        const ctx = vm.createContext({
            Blob: class FakeBlob { constructor(parts) { this.parts = parts; } },
            URL: {
                createObjectURL: () => "blob:https://example.test/ghi",
                revokeObjectURL() {},
            },
            WebAssembly: {Module: class FakeModule {}},
            Worker: function () {
                return {
                    postMessage() {
                        const err = new Error("The object can not be cloned.");
                        err.name = "DataCloneError";
                        throw err;
                    },
                    terminate() { terminated = true; },
                };
            },
            location: {search: "", href: "file:///game.html"},
            Uint8Array, Int32Array, ArrayBuffer,
            console: {warn() {}, error() {}},
        });
        ctx.globalThis = ctx;
        ctx.__minecraftWebSharedModule = new ctx.WebAssembly.Module();
        ctx.__minecraftWorkerServerRuntime = "/* embedded */";
        const spawnShared = vm.runInContext("(function(" + params.join(",") + "){" + script + "})", ctx);
        assert.throws(() => spawnShared("self.onmessage=null;"), /can not be cloned/);
        assert.equal(terminated, true);
        assert.equal(ctx.__minecraftWorkerStartError, "Worker message serialization failed (DataCloneError: The object can not be cloned.)");
    }
});
