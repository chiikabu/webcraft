import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";
import {inflateSync} from "node:zlib";

const read = name => readFileSync(new URL("../../target_teavm_263/" + name, import.meta.url), "utf8");
const scripts = ["translator", "bridge"].map(name =>
    new vm.Script(read("wasm-gc/minecraft-web-jvm-" + name + ".js"), {filename: name + ".js"}));
const java = read("vendor/lwjgl/org/lwjgl/sdl/SDLBrowser.java");
const sdl = "org/lwjgl/sdl/", glfw = "org/lwjgl/glfw/", memory = "org/lwjgl/system/MemoryUtil";
const type = "com/mojang/blaze3d/platform/cursor/CursorType", ct = "L" + type + ";";
const surface = "L" + sdl + "SDL_Surface;", info = sdl + "SDL_CursorFrameInfo", frames = "L" + info + "$Buffer;";
const bb = "Ljava/nio/ByteBuffer;", fb = "Ljava/nio/FloatBuffer;", rgba = 0x16762004;

// Exercise the actual TeaVM hooks, including the handoff from vanilla-only startup.
function jsBody(env, name) {
    const end = java.search(new RegExp("native (?:boolean|int) " + name + "\\("));
    assert.ok(end > 0, name);
    const src = java.slice(java.lastIndexOf("@JSBody(", end), end);
    const args = src.match(/params = \{([^}]+)}/)?.[1].replaceAll('"', "") ?? "";
    const code = src.slice(src.indexOf("script = ")).match(/"[^"]*"/g).map(JSON.parse).join("");
    return vm.runInContext("(function(" + args + "){" + code + "})", env);
}

function runtime(engine) {
    const events = new EventTarget(), timers = new Set(), canvas = {style: {}, width: 800, height: 600};
    const env = vm.createContext({console, TextEncoder, TextDecoder, performance, URL, setTimeout, clearTimeout,
        atob, btoa, Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Float32Array, Float64Array,
        BigInt64Array, DataView, ArrayBuffer, addEventListener: events.addEventListener.bind(events)});
    env.self = env.window = env;
    for (const script of scripts) script.runInContext(env);
    const rt = env.EaglerJvmTranslator.createRuntime({engine}), bridge = env.EaglerJvmBridge;
    const ctx = bridge.install(rt);
    env.document = {getElementById: id => id === "game_frame" ? canvas : null};
    env.setTimeout = (fn, ms) => { const t = {fn, ms}; timers.add(t); return t; };
    env.clearTimeout = t => timers.delete(t);
    const call = (cls, name, desc, ...args) => rt.invokeStatic(cls, name, desc, args);
    const invoke = (obj, name, desc, ...args) => rt.invokeVirtual(obj, name, desc, args);
    const mouse = (name, ...args) => call(sdl + "SDLMouse", "SDL_" + name, ...args);
    const from = (w, h, fmt, data, pitch) => call(sdl + "SDLSurface", "SDL_CreateSurfaceFrom",
        "(III" + bb + "I)" + surface, w, h, fmt, data, pitch);
    const color = (s, x = 0, y = 0) => mouse("CreateColorCursor", "(" + surface + "II)J", s, x, y);
    const free = s => call(sdl + "SDLSurface", "SDL_DestroySurface", "(" + surface + ")V", s);
    const set = h => mouse("SetCursor", "(J)Z", h);
    const css = () => canvas.style.cursor;
    return {rt, bridge, ctx, env, canvas, events, timers, call, invoke, mouse, from, color, free, set, css};
}

test("SDLBrowser and mods share visibility and selection across lock changes and canvas replacement", () => {
    const {mouse, env, canvas, set, css, color, from} = runtime();
    const update = jsBody(env, "updateCursor"), visible = jsBody(env, "cursorVisible"), handle = jsBody(env, "cursorHandle");
    const hasBridge = jsBody(env, "hasCursorBridge");
    assert.equal(update(canvas, 4, 0), true);
    assert.equal(env.__mcWebCursor.update, undefined, "vanilla startup has no mod registry");
    assert.equal(hasBridge(), false);
    assert.equal(mouse("GetCursor", "()J"), 4n);
    assert.equal(hasBridge(), true);
    assert.equal(mouse("CursorVisible", "()Z"), 0);
    assert.equal(mouse("ShowCursor", "()Z"), 1);
    assert.equal(css(), "crosshair");
    const id = color(from(1, 1, rgba, new Uint8Array([7, 8, 9, 255]), 4));
    assert.equal(set(id), 1);
    const custom = css();
    assert.match(custom, /^url\("data:image\/png;base64,/);
    assert.equal(handle(), Number(id));
    env.document.pointerLockElement = canvas;
    assert.equal(mouse("HideCursor", "()Z"), 1);
    assert.equal(css(), "none");
    assert.equal(visible(), false);
    assert.equal(update(canvas, 0, -1), true);
    assert.equal(css(), "none");
    assert.equal(env.document.pointerLockElement, canvas);
    update(canvas, 0, 1);
    assert.equal(css(), custom);
    assert.equal(mouse("CursorVisible", "()Z"), 1);
    mouse("HideCursor", "()Z");
    update(canvas, 12, -1);
    assert.equal(css(), "none");
    mouse("ShowCursor", "()Z");
    assert.equal(css(), "pointer");
    const fresh = {style: {}};
    update(fresh, Number(id), -1);
    assert.equal(fresh.style.cursor, custom);
    mouse("DestroyCursor", "(J)V", id);
    assert.equal(fresh.style.cursor, "default");
    assert.equal(set(id), 0);
});

test("invalid handles never change the pre-bridge selection, visibility or active canvas", () => {
    const {env, canvas, mouse, set, from, color, css} = runtime();
    const update = jsBody(env, "updateCursor"), handle = jsBody(env, "cursorHandle");
    const invalid = [-1n, 21n, 999n, 0x1_0000_0000n, 0x1_0000_000cn, 0x7fff_ffff_ffff_ffffn];
    assert.equal(update(canvas, 20, 1), true);
    for (const h of [...invalid, 1000n]) {
        assert.equal(update(canvas, Number(h), 0), false);
        assert.equal(handle(), 20);
        assert.equal(jsBody(env, "cursorVisible")(), true);
    }
    const custom = color(from(1, 1, rgba, new Uint8Array(4).fill(255), 4));
    assert.equal(update(canvas, Number(custom), -1), true);
    const image = css();
    for (const h of [...invalid, custom + 0x1_0000_0000n]) {
        assert.equal(set(h), 0);
        assert.equal(update(canvas, Number(h), -1), false);
        assert.equal(mouse("GetCursor", "()J"), custom);
        assert.equal(css(), image);
    }
    mouse("DestroyCursor", "(J)V", custom);
    assert.equal(update(canvas, Number(custom), -1), false);
    assert.equal(handle(), 1);
    assert.equal(css(), "default");
});

test("the Java SDL setter checks the full long before narrowing and returns the hook result", () => {
    const javaMouse = read("vendor/lwjgl/org/lwjgl/sdl/SDLMouse.java");
    assert.match(javaMouse, /boolean SDL_SetCursor\(long cursor\)\s*\{\s*return SDLBrowser\.setCursor\(cursor\);/);
    const setter = java.match(/static boolean setCursor\(long cursor\) \{([\s\S]*?)\n\t\}/)?.[1];
    assert.ok(setter);
    assert.match(setter, /cursor < 0L? \|\| cursor > Integer\.MAX_VALUE[\s\S]*return false;[\s\S]*return applyCursor\(canvas, \(int\) cursor, -1\);/);
    assert.match(java, /boolean applyCursor\([^{]+\{\s*if \(!updateCursor\(target, handle, visibility\)\) \{\s*return false;/);
});

test("unrecognized system cursor state falls back to default CSS on refresh", () => {
    const {env, mouse, set, css} = runtime();
    env.__mcWebCursor = {handle: 404, visible: false};
    assert.equal(mouse("ShowCursor", "()Z"), 1);
    assert.equal(mouse("GetCursor", "()J"), 1n);
    assert.equal(css(), "default");
    assert.equal(set(12n), 1);
    assert.equal(css(), "pointer");
    env.__mcWebCursor.handle = 404;
    assert.equal(set(0n), 1);
    assert.equal(css(), "default");
});

test("SDLPixels exposes SDL3's BGRA8888 constant", () => {
    const {rt} = runtime();
    assert.equal(rt.getStatic(sdl + "SDLPixels", "SDL_PIXELFORMAT_BGRA8888", "I"), 0x16862004);
});

test("frame allocation distinguishes MemoryStack from a numeric capacity", () => {
    const {call, invoke} = runtime();
    const stackClass = "org/lwjgl/system/MemoryStack", stackType = "L" + stackClass + ";";
    const stack = call(stackClass, "stackPush", "()" + stackType);
    for (const method of ["malloc", "calloc"]) {
        const frame = call(info, method, "(" + stackType + ")L" + info + ";", stack);
        assert.equal(frame.__cls, info);
        assert.equal(invoke(frame, "duration", "()I"), 0);
        const buf = call(info, method, "(I" + stackType + ")" + frames, 2, stack);
        assert.equal(buf.__cls, info + "$Buffer");
        assert.equal(invoke(buf, "remaining", "()I"), 2);
    }
    invoke(stack, "close", "()V");
});

test("packed words, pitch and ByteBuffer offsets survive destruction of source and surface", () => {
    const {call, invoke, from, color, free, set, css, mouse} = runtime();
    for (const [format, bytes] of [
        [rgba, [10, 20, 30, 40]], [0x16462004, [40, 30, 20, 10]], [0x16362004, [30, 20, 10, 40]],
        [0x16562004, [40, 10, 20, 30]], [0x16862004, [40, 10, 20, 30]], [0x17101803, [10, 20, 30]]
    ]) {
        const buf = call(memory, "memAlloc", "(I)" + bb, 17);
        buf._u8.fill(88);
        buf._u8.set(bytes, 3);
        buf._u8.set(bytes.map(n => n + 1), 11);
        invoke(buf, "position", "(I)" + bb, 2);
        const slice = invoke(buf, "slice", "()" + bb);
        invoke(slice, "position", "(I)" + bb, 1);
        const s = from(1, 2, format, slice, 8);
        assert.equal(invoke(slice, "position", "()I"), 1);
        assert.deepEqual(["w", "h", "pitch", "format"].map(k => invoke(s, k, "()I")), [1, 2, 8, format]);
        buf._u8.fill(0);
        const id = color(s, -5, 30);
        assert.ok(id >= 1000n);
        free(s);
        call(memory, "memFree", "(" + bb + ")V", buf);
        assert.equal(invoke(s, "pixels", "()" + bb), null);
        assert.equal(color(s), 0n);
        assert.equal(set(id), 1);
        const encoded = css().match(/^url\("data:image\/png;base64,([^"]+)"\) 0 1, auto$/);
        assert.ok(encoded);
        // The headless NativeImage writer emits one IDAT and unfiltered rows.
        const png = Buffer.from(encoded[1], "base64");
        assert.equal(png.toString("ascii", 37, 41), "IDAT");
        const pixels = inflateSync(png.subarray(41, 41 + png.readUInt32BE(33)));
        assert.deepEqual([...pixels], [0, 10, 20, 30, bytes.length === 3 ? 255 : 40,
            0, 11, 21, 31, bytes.length === 3 ? 255 : 41]);
        mouse("DestroyCursor", "(J)V", id);
    }
});

test("writable surface pixels, heap buffers, typed arrays, mapped addresses and bounds", () => {
    const {ctx, call, invoke, from, color, free} = runtime();
    const create = (w, h) => call(sdl + "SDLSurface", "SDL_CreateSurface", "(III)" + surface, w, h, rgba);
    const s = create(1, 1);
    const view = invoke(s, "pixels", "()" + bb);
    const before = ctx._getMemArenaSize();
    call(memory, "memAddress", "(" + bb + ")J", view);
    assert.equal(ctx._getMemArenaSize(), before + 1);
    invoke(view, "put", "(IB)" + bb, 0, 75);
    assert.equal(s._pixels[0], 75);
    const raw = new Int8Array([99, -1, 10, 20, 30]);
    const heap = call("java/nio/ByteBuffer", "wrap", "([BII)" + bb, raw, 1, 4);
    assert.equal(invoke(s, "pixels", "(" + bb + ")" + surface, heap), s);
    const addr = call(memory, "memAddress", "(" + bb + ")J", heap);
    for (const source of [s, from(1, 1, rgba, heap, 4), from(1, 1, rgba, raw.subarray(1), 4),
        from(1, 1, rgba, raw.buffer.slice(1), 4),
        call(sdl + "SDLSurface", "SDL_CreateSurfaceFrom", "(IIIJ)" + surface, 1, 1, rgba, addr),
        call(sdl + "SDLSurface", "SDL_CreateSurfaceFrom", "(IIIJI)" + surface, 1, 1, rgba, addr, 4)]) {
        assert.deepEqual([...source._pixels], [255, 10, 20, 30]);
        free(source);
    }
    call(memory, "nmemFree", "(J)V", addr);
    assert.equal(ctx._getMemArenaSize(), before);
    const direct = call(memory, "memAlloc", "(I)" + bb, 8);
    const base = call(memory, "memAddress", "(" + bb + ")J", direct);
    assert.equal(ctx._getMemArenaSize(), before + 1);
    const row = call(memory, "memByteBuffer", "(JI)" + bb, base + 4n, 4);
    assert.ok(from(1, 1, rgba, row, 4));
    call(memory, "memFree", "(" + bb + ")V", direct);
    assert.equal(ctx._getMemArenaSize(), before);
    assert.equal(call(sdl + "SDLSurface", "SDL_CreateSurfaceFrom", "(IIIJ)" + surface, 1, 1, rgba, addr), null);
    assert.equal(create(0, 1), null);
    assert.equal(create(1025, 1), null);
    assert.equal(from(1, 1, 0, raw, 4), null);
    assert.equal(from(1, 1, rgba, raw, 3), null);
    assert.equal(from(1, 2, rgba, raw, 4), null);
    assert.equal(from(1, 1, rgba, raw, 0x7fffffff), null);
    assert.equal(color(null), 0n);
});

test("browser PNG path scales only oversized cursors and clamps the scaled hotspot", () => {
    const {env, color, from, css, set} = runtime();
    const draws = [], encodes = [];
    env.document.createElement = tag => {
        assert.equal(tag, "canvas");
        return {
            getContext(kind) {
                assert.equal(kind, "2d");
                return {
                    createImageData: (w, h) => ({data: new Uint8ClampedArray(w * h * 4)}),
                    putImageData(image) { assert.equal(image.data[0], 123); },
                    drawImage(src, x, y, w, h) { draws.push([src.width, src.height, x, y, w, h]); }
                };
            },
            toDataURL(type) {
                encodes.push([type, this.width, this.height]);
                return "data:image/png;base64,YQ==";
            }
        };
    };
    const create = (w, h) => color(from(w, h, rgba, new Uint8Array(w * h * 4).fill(123), w * 4), 60, 400);
    const large = create(256, 80);
    set(large);
    assert.equal(css(), 'url("data:image/png;base64,YQ==") 30 39, auto');
    set(create(128, 24));
    assert.equal(css(), 'url("data:image/png;base64,YQ==") 60 23, auto');
    set(large);
    assert.deepEqual(draws, [[256, 80, 0, 0, 128, 40]]);
    assert.deepEqual(encodes, [["image/png", 128, 40], ["image/png", 128, 24]]);
    env.document.createElement = () => { throw new Error("canvas unavailable"); };
    assert.equal(create(1, 1), 0n);
});

test("Cursors Extended Buffer overload, explicit frame count and one cancellable timer", () => {
    const {mouse, from, invoke, call, css, free, timers, set} = runtime();
    const buf = call(info, "malloc", "(I)" + frames, 3);
    const surfaces = [];
    for (const i of [1, 2]) {
        const f = invoke(buf, "get", "(I)Lorg/lwjgl/system/Struct;", i);
        const s = from(2, 1, rgba, new Uint8Array(8).fill(i * 55), 8);
        surfaces.push(s);
        invoke(f, "surface", "(" + surface + ")L" + info + ";", s);
        invoke(f, "duration", "(I)L" + info + ";", i === 1 ? 1 : 51);
    }
    invoke(buf, "position", "(I)Lorg/lwjgl/system/StructBuffer;", 1);
    const id = mouse("CreateAnimatedCursor", "(" + frames + "II)J", buf, 1, 0);
    const single = mouse("CreateAnimatedCursor", "(" + frames + "III)J", buf, 1, 0, 0);
    assert.equal(mouse("CreateAnimatedCursor", "(" + frames + "III)J", buf, 3, 0, 0), 0n);
    assert.equal(invoke(buf, "position", "()I"), 1);
    surfaces.forEach(free);
    invoke(buf, "free", "()V");
    const tick = ms => {
        assert.equal(timers.size, 1);
        const [t] = timers;
        assert.equal(t.ms, ms);
        timers.delete(t);
        t.fn();
        return t.fn;
    };
    set(id);
    const first = css();
    assert.match(first, / 1 0, auto$/);
    const advance = tick(16);
    assert.notEqual(css(), first);
    const [pending] = timers;
    set(id);
    assert.ok(timers.has(pending));
    assert.equal(tick(51), advance);
    assert.equal(css(), first);
    mouse("HideCursor", "()Z");
    assert.equal(timers.size, 0);
    mouse("ShowCursor", "()Z");
    tick(16);
    set(single);
    assert.match(css(), / 0 0, auto$/);
    assert.equal(timers.size, 0);
    set(id);
    assert.equal(timers.size, 1);
    mouse("DestroyCursor", "(J)V", id);
    assert.equal(css(), "default");
    assert.equal(timers.size, 0);
    assert.equal(set(id), 0);
});

test("system IDs, named CursorTypes, mutable handles, fallback selection and screen exit", () => {
    const {rt, ctx, bridge, mouse, invoke, call, color, from, css, set} = runtime();
    const names = JSON.parse("[" + java.match(/CSS_CURSORS = \{([^}]+)}/)[1].trim().replace(/,$/, "") + "]");
    for (const [i, name] of names.entries()) {
        const h = mouse("CreateSystemCursor", "(I)J", i);
        assert.equal(h, BigInt(i + 1));
        set(h);
        assert.equal(css(), name);
    }
    assert.equal(mouse("CreateSystemCursor", "(I)J", names.length), 0n);
    const named = name => rt.getStatic(type + "s", name, ct);
    const standard = shape => call(type, "createStandardCursor", "(ILjava/lang/String;" + ct + ")" + ct,
        shape, "custom", named("POINTING_HAND"));
    for (const [name, index] of Object.entries({DEFAULT: 0, ARROW: 0, IBEAM: 1, CROSSHAIR: 3, POINTING_HAND: 11,
        RESIZE_NWSE: 5, RESIZE_NESW: 6, RESIZE_EW: 7, RESIZE_NS: 8, RESIZE_ALL: 9, NOT_ALLOWED: 10,
        BUSY: 2, WAIT: 2, PROGRESS: 4})) {
        assert.equal(rt.getField(named(name), type, "handle", "J"), BigInt(index + 1));
        invoke(named(name), "select", "()V");
        assert.equal(css(), names[index]);
    }
    const cursor = standard(3);
    invoke(cursor, "select", "()V");
    assert.equal(css(), "crosshair");
    invoke(standard(-1), "select", "(Lcom/mojang/blaze3d/platform/Window;)V", null);
    assert.equal(css(), "pointer");
    const custom = color(from(1, 1, rgba, new Uint8Array(4).fill(99), 4));
    rt.putField(cursor, type, "handle", "J", custom);
    invoke(cursor, "select", "()V");
    assert.match(css(), /^url\(/);
    set(mouse("GetDefaultCursor", "()J"));
    assert.equal(css(), "default");
    ctx._activeModScreen = ctx.makeObj("net/minecraft/client/gui/screens/Screen");
    invoke(cursor, "select", "()V");
    assert.match(css(), /^url\(/);
    bridge.closeModScreenFromHost();
    assert.equal(css(), "default");
});

test("hover requests expire and screen cleanup preserves later vanilla selections", () => {
    const {rt, bridge, invoke, css, env, canvas} = runtime();
    const hand = rt.getStatic(type + "s", "POINTING_HAND", ct);
    let hover = true;
    rt.registerHook("cursor", "screenRender", e => {
        if (hover) invoke(e.guiGraphics, "requestCursor", "(" + ct + ")V", hand);
    });
    const render = () => bridge.renderModScreenOverlayNative("TitleScreen", 400, 300, 1, 1, 0);
    render();
    assert.equal(css(), "pointer");
    hover = false;
    render();
    assert.equal(css(), "default");
    hover = true;
    render();
    jsBody(env, "updateCursor")(canvas, 4, -1);
    bridge.clearOverlayScreen();
    assert.equal(css(), "crosshair");
});

test("GLFW standard and image cursors share the SDL registry", () => {
    const {call, invoke, mouse, css} = runtime();
    const api = (fn, ...args) => call(glfw + "GLFW", "glfw" + fn, ...args);
    const select = h => api("SetCursor", "(JJ)V", 1n, h);
    const shapes = ["default", "text", "crosshair", "pointer", "ew-resize", "ns-resize",
        "nwse-resize", "nesw-resize", "move", "not-allowed"];
    for (const [i, name] of shapes.entries()) {
        const h = api("CreateStandardCursor", "(I)J", 221185 + i);
        select(h);
        assert.equal(css(), name);
        assert.equal(mouse("GetCursor", "()J"), h);
        api("DestroyCursor", "(J)V", h);
        assert.equal(css(), "default");
    }
    const imageType = "L" + glfw + "GLFWImage;";
    const image = call(glfw + "GLFWImage", "malloc", "()" + imageType);
    invoke(image, "set", "(II" + bb + ")" + imageType, 2, 1, new Uint8Array(8).fill(100));
    const id = api("CreateCursor", "(" + imageType + "II)J", image, 1, 0);
    invoke(image, "free", "()V");
    select(id);
    assert.match(css(), /^url\(.*\) 1 0, auto$/);
    select(0n);
    assert.equal(css(), "default");
    select(id);
    api("DestroyCursor", "(J)V", id);
    assert.equal(css(), "default");
});

test("SDL mouse state translates GLFW button order and reports a logical warp", () => {
    const {call, mouse, invoke, events} = runtime();
    const state = (x = null, y = null) => mouse("GetMouseState", "(" + fb + fb + ")I", x, y);
    const fire = (name, button) => events.dispatchEvent(Object.assign(new Event(name), {button}));
    assert.equal(state(), 0);
    for (const button of [0, 1, 2, 3, 4]) {
        fire("mousedown", button);
        assert.equal(state(), (2 << button) - 1);
    }
    for (const button of [0, 1, 2, 3, 4]) fire("mouseup", button);
    const x = call("org/lwjgl/BufferUtils", "createFloatBuffer", "(I)" + fb, 2);
    const y = call("org/lwjgl/BufferUtils", "createFloatBuffer", "(I)" + fb, 1);
    invoke(x, "position", "(I)" + fb, 1);
    mouse("WarpMouseInWindow", "(JFF)V", 1n, 123.5, 54.25);
    assert.equal(state(x, y), 0);
    assert.equal(invoke(x, "get", "(I)F", 1), 123.5);
    assert.equal(invoke(y, "get", "(I)F", 0), 54.25);
});

const struct = "org/lwjgl/system/Struct", structBuffer = struct + "Buffer", sb = "L" + structBuffer + ";";

function engineRuntime() {
    // No reachable cursor methods in SDLMouse. The real LWJGL bases are in WASM
    // and cannot service a JavaScript-only frame, buffer or GLFWImage.
    const table = {allocs: [], strings: [], classes: []};
    const symbol = value => table.strings.push(value) - 1;
    function row(cls, methods) {
        const entries = Object.entries(methods).flatMap(([name, desc]) => [symbol(name), symbol(desc), 1, 1]);
        table.classes.push([symbol(cls), -1, 1, 0, [], entries, []]);
    }
    row(sdl + "SDLMouse", {});
    row(sdl + "SDL_Surface", {w: "()I", h: "()I", format: "()I", pixels: "()" + bb, pitch: "()I"});
    row(struct, {address: "()J"});
    row(structBuffer, {address: "()J", capacity: "()I", remaining: "()I", hasRemaining: "()Z",
        position: "(I)" + sb, limit: "(I)" + sb, rewind: "()" + sb, clear: "()" + sb, flip: "()" + sb});
    const fixture = runtime({table, keepStandIns: true, classBytes: () => null, ported: {}});
    const {rt} = fixture;
    rt._engine.attach({x_thread: () => ({}), c_0: i => ({i}), x_initializeClass() {}});
    for (const cls of [sdl + "SDLMouse", sdl + "SDL_Surface", struct, structBuffer]) {
        assert.equal(rt.nativeClasses.has(cls), false, cls);
    }
    return fixture;
}

test("JS cursor structs and buffer operations do not dispatch into engine-owned LWJGL bases", () => {
    const {call, invoke} = engineRuntime();
    const buf = call(info, "malloc", "(I)" + frames, 3);
    const image = call(glfw + "GLFWImage", "malloc", "()L" + glfw + "GLFWImage;");
    const frame = invoke(buf, "get", "(I)L" + struct + ";", 1);
    for (const obj of [buf, frame, image]) assert.ok(invoke(obj, "address", "()J") > 0n);
    const state = () => ["capacity", "position", "limit", "remaining"].map(k => invoke(buf, k, "()I"));
    assert.deepEqual(state(), [3, 0, 3, 3]);
    assert.equal(invoke(buf, "position", "(I)" + sb, 1), buf);
    assert.equal(invoke(buf, "address", "()J"), invoke(frame, "address", "()J"));
    assert.equal(invoke(buf, "limit", "(I)" + sb, 2), buf);
    assert.deepEqual(state(), [3, 1, 2, 1]);
    assert.equal(invoke(buf, "hasRemaining", "()Z"), 1);
    assert.equal(invoke(buf, "get", "()L" + struct + ";"), frame);
    assert.equal(invoke(buf, "hasRemaining", "()Z"), 0);
    assert.equal(invoke(buf, "flip", "()" + sb), buf);
    assert.deepEqual(state(), [3, 0, 2, 2]);
    invoke(buf, "position", "(I)" + sb, 2);
    invoke(buf, "limit", "(I)" + sb, 1);
    assert.deepEqual(state(), [3, 1, 1, 0]);
    assert.equal(invoke(buf, "rewind", "()" + sb), buf);
    assert.deepEqual(state(), [3, 0, 1, 1]);
    assert.equal(invoke(buf, "clear", "()" + sb), buf);
    assert.deepEqual(state(), [3, 0, 3, 3]);
});

test("engine-owned SDL classes expose tree-shaken cursor methods while keeping the native surface", () => {
    const {ctx, rt, env, canvas, call, invoke, color, mouse, css} = engineRuntime();
    const s = {__cls: sdl + "SDL_Surface", __e: {}};
    const pixels = ctx.makeByteBufferFromU8(new Uint8Array(4), true, true);
    for (const [name, value] of Object.entries({w: 1, h: 1, format: rgba, pitch: 4, pixels})) {
        rt._engine.answer(s.__cls, name + "()" + (name === "pixels" ? bb : "I"), () => value);
    }
    const src = ctx.makeByteBufferFromU8(new Uint8Array([9, 8, 7, 255]), true, true);
    assert.equal(invoke(s, "pixels", "(" + bb + ")" + surface, src), s);
    assert.deepEqual([...pixels._u8], [9, 8, 7, 255]);
    const h = color(s);
    const buf = call(info, "malloc", "(I)" + frames, 2);
    invoke(buf, "position", "(I)" + sb, 1);
    const frame = invoke(buf, "get", "(I)Lorg/lwjgl/system/Struct;", 1);
    invoke(frame, "surface", "(" + surface + ")L" + info + ";", s);
    const animation = mouse("CreateAnimatedCursor", "(" + frames + "II)J", buf, 0, 0);
    assert.ok(h >= 1000n && animation > h);
    const update = jsBody(env, "updateCursor");
    for (const id of [h, animation]) {
        assert.equal(update(canvas, Number(id), -1), true);
        assert.match(css(), /^url\(/);
        mouse("DestroyCursor", "(J)V", id);
        assert.equal(css(), "default");
        assert.equal(update(canvas, Number(id), -1), false);
    }
});

function crc32(buf) {
    let c = 0xffffffff;
    for (let i = 0; i < buf.length; i++) {
        c ^= buf[i];
        for (let b = 0; b < 8; b++) c = (c >>> 1) ^ (0xedb88320 & -(c & 1));
    }
    return (c ^ 0xffffffff) >>> 0;
}

function makeZip(entries) {
    const locals = [], centrals = [];
    let offset = 0;
    for (const [name, content] of Object.entries(entries)) {
        const nameBuf = Buffer.from(name, "utf8");
        const dataBuf = Buffer.isBuffer(content) ? content : Buffer.from(content, "utf8");
        const crc = crc32(dataBuf);
        const lh = Buffer.alloc(30 + nameBuf.length);
        lh.writeUInt32LE(0x04034b50, 0);
        lh.writeUInt16LE(20, 4);
        lh.writeUInt32LE(crc, 14);
        lh.writeUInt32LE(dataBuf.length, 18);
        lh.writeUInt32LE(dataBuf.length, 22);
        lh.writeUInt16LE(nameBuf.length, 26);
        nameBuf.copy(lh, 30);
        locals.push(lh, dataBuf);
        const ch = Buffer.alloc(46 + nameBuf.length);
        ch.writeUInt32LE(0x02014b50, 0);
        ch.writeUInt16LE(20, 4);
        ch.writeUInt16LE(20, 6);
        ch.writeUInt32LE(crc, 16);
        ch.writeUInt32LE(dataBuf.length, 20);
        ch.writeUInt32LE(dataBuf.length, 24);
        ch.writeUInt16LE(nameBuf.length, 28);
        ch.writeUInt32LE(offset, 42);
        nameBuf.copy(ch, 46);
        centrals.push(ch);
        offset += lh.length + dataBuf.length;
    }
    const cdSize = centrals.reduce((n, b) => n + b.length, 0);
    const eocd = Buffer.alloc(22);
    eocd.writeUInt32LE(0x06054b50, 0);
    eocd.writeUInt16LE(centrals.length, 8);
    eocd.writeUInt16LE(centrals.length, 10);
    eocd.writeUInt32LE(cdSize, 12);
    eocd.writeUInt32LE(offset, 16);
    return new Uint8Array(Buffer.concat([...locals, ...centrals, eocd]));
}

function makeClassWithUtf8(strings) {
    const parts = [Buffer.from([0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 61])];
    const count = Buffer.alloc(2);
    count.writeUInt16BE(strings.length + 1, 0);
    parts.push(count);
    for (const s of strings) {
        const b = Buffer.from(s, "utf8");
        const hdr = Buffer.alloc(3);
        hdr[0] = 1;
        hdr.writeUInt16BE(b.length, 1);
        parts.push(hdr, b);
    }
    parts.push(Buffer.alloc(16));
    return Buffer.concat(parts);
}

test("AWT Graphics2D.drawImage(Image, AffineTransform, ImageObserver) renders scaled, mirrored, rotated and bilinear cursors with exact ARGB channels", () => {
    const {rt, call, invoke, mouse, set, css} = runtime();
    const biCls = "java/awt/image/BufferedImage", atCls = "java/awt/geom/AffineTransform", rhCls = "java/awt/RenderingHints";
    const g2dDesc = "()Ljava/awt/Graphics2D;";
    const drawDesc = "(Ljava/awt/Image;Ljava/awt/geom/AffineTransform;Ljava/awt/image/ImageObserver;)Z";
    const hintDesc = "(Ljava/awt/RenderingHints$Key;Ljava/lang/Object;)V";

    // 2x2 asymmetric colored ARGB sprite: Red TL, Green TR, Blue BL, Transparent BR.
    const RED = 0xffff0000 | 0, GREEN = 0xff00ff00 | 0, BLUE = 0xff0000ff | 0, CLEAR = 0;
    const src = rt.newInstance(biCls, "(III)V", [2, 2, 2]);
    const srcArr = new Int32Array([RED, GREEN, BLUE, CLEAR]);
    srcArr.__cls = "[I";
    invoke(src, "setRGB", "(IIII[III)V", 0, 0, 2, 2, srcArr, 0, 2);

    function renderTransform(size, deg, mirrorX, mirrorY, bilinear) {
        const dst = rt.newInstance(biCls, "(III)V", [size, size, 2]);
        const g = invoke(dst, "createGraphics", g2dDesc);
        const keyInterp = rt.getStatic(rhCls, "KEY_INTERPOLATION", "Ljava/awt/RenderingHints$Key;");
        const valInterp = rt.getStatic(rhCls, bilinear ? "VALUE_INTERPOLATION_BILINEAR" : "VALUE_INTERPOLATION_NEAREST_NEIGHBOR", "Ljava/lang/Object;");
        const keyAA = rt.getStatic(rhCls, "KEY_ANTIALIASING", "Ljava/awt/RenderingHints$Key;");
        const valAA = rt.getStatic(rhCls, "VALUE_ANTIALIAS_ON", "Ljava/lang/Object;");
        invoke(g, "setRenderingHint", hintDesc, keyInterp, valInterp);
        invoke(g, "setRenderingHint", hintDesc, keyAA, valAA);
        const at = rt.newInstance(atCls, "()V", []);
        invoke(at, "translate", "(DD)V", size / 2, size / 2);
        invoke(at, "rotate", "(D)V", deg * Math.PI / 180);
        invoke(at, "scale", "(DD)V", (size / 2) * (mirrorX ? -1 : 1), (size / 2) * (mirrorY ? -1 : 1));
        invoke(at, "translate", "(DD)V", -1, -1);
        assert.equal(invoke(g, "drawImage", drawDesc, src, at, null), 1);
        invoke(g, "dispose", "()V");
        return invoke(dst, "getRGB", "(IIII[III)[I", 0, 0, size, size, null, 0, size);
    }

    // 2x nearest scale preserves exact quadrants and channels.
    const scaled = renderTransform(4, 0, false, false, false);
    assert.equal(scaled[0], RED);
    assert.equal(scaled[1], RED);
    assert.equal(scaled[2], GREEN);
    assert.equal(scaled[3], GREEN);
    assert.equal(scaled[8], BLUE);
    assert.equal(scaled[15], CLEAR);

    // Horizontal mirror swaps left/right columns cleanly with no boundary clipping.
    const mirrored = renderTransform(4, 0, true, false, false);
    assert.equal(mirrored[0], GREEN);
    assert.equal(mirrored[3], RED);
    assert.equal(mirrored[11], BLUE);
    assert.equal(mirrored[12], CLEAR);

    // 90-degree clockwise rotation maps TL(Red)->TR, TR(Green)->BR, BL(Blue)->TL, BR(Clear)->BL.
    const rot90 = renderTransform(4, 90, false, false, false);
    assert.equal(rot90[0], BLUE);
    assert.equal(rot90[3], RED);
    assert.equal(rot90[15], GREEN);
    assert.equal(rot90[12], CLEAR);

    // Bilinear scaling produces smooth blended intermediate pixels (neither blank nor NaN).
    const smooth = renderTransform(4, 0, false, false, true);
    assert.equal(smooth[0], RED);
    const mid = smooth[1];
    assert.ok(((mid >>> 24) & 0xff) === 255 && ((mid >>> 16) & 0xff) > 100 && ((mid >>> 8) & 0xff) > 40,
        "expected red-green bilinear blend at (1,0), got 0x" + (mid >>> 0).toString(16));

    // End-to-end ARGB -> RGBA ByteBuffer -> SDL_CreateSurface -> pixels(buf) -> SDL_CreateColorCursor -> PNG.
    const rgbaBuf = call("org/lwjgl/BufferUtils", "createByteBuffer", "(I)" + bb, scaled.length * 4);
    for (let i = 0; i < scaled.length; i++) {
        const p = scaled[i];
        invoke(rgbaBuf, "put", "(B)" + bb, ((p >> 16) & 0xff) << 24 >> 24);
        invoke(rgbaBuf, "put", "(B)" + bb, ((p >> 8) & 0xff) << 24 >> 24);
        invoke(rgbaBuf, "put", "(B)" + bb, (p & 0xff) << 24 >> 24);
        invoke(rgbaBuf, "put", "(B)" + bb, ((p >> 24) & 0xff) << 24 >> 24);
    }
    invoke(rgbaBuf, "flip", "()Ljava/nio/Buffer;");
    const surf = call(sdl + "SDLSurface", "SDL_CreateSurface", "(III)" + surface, 4, 4, rgba);
    assert.equal(invoke(surf, "pixels", "(" + bb + ")" + surface, rgbaBuf), surf);
    const handle = mouse("CreateColorCursor", "(" + surface + "II)J", surf, 1, 1);
    assert.ok(handle >= 1000n);
    assert.equal(set(handle), 1);
    const match = css().match(/^url\("data:image\/png;base64,([^"]+)"\) 1 1, auto$/);
    assert.ok(match);
    const png = Buffer.from(match[1], "base64");
    const raw = inflateSync(png.subarray(41, 41 + png.readUInt32BE(33)));
    // Row 0: filter byte 0, then 2 RED pixels and 2 GREEN pixels in RGBA order.
    assert.deepEqual([...raw.subarray(0, 17)], [0, 255, 0, 0, 255, 255, 0, 0, 255, 0, 255, 0, 255, 0, 255, 0, 255]);
    mouse("DestroyCursor", "(J)V", handle);
});

test("environment-wildcard client-only mods stay off the server worker while real common mods remain active", () => {
    const {env} = runtime();
    const clientOnlyJar = {
        filename: "client-cursor-wildcard.jar",
        bytes: makeZip({
            "fabric.mod.json": JSON.stringify({
                schemaVersion: 1, id: "client_cursor_test", version: "1.0.0", environment: "*",
                entrypoints: {main: ["example.ClientCursorInit"]},
                mixins: ["client-cursor.mixins.json"]
            }),
            "client-cursor.mixins.json": JSON.stringify({
                package: "example.mixin", mixins: [], client: ["TitleScreenMixin"]
            }),
            "assets/client_cursor_test/cursors/arrow.png": Buffer.from([1, 2, 3, 4]),
            "example/ClientCursorInit.class": makeClassWithUtf8([
                "net/minecraft/client/Minecraft",
                "net/minecraft/world/phys/Vec2",
                "net/minecraft/server/packs/resources/ResourceManager"
            ])
        })
    };
    const commonServerJar = {
        filename: "common-block-mod.jar",
        bytes: makeZip({
            "fabric.mod.json": JSON.stringify({
                schemaVersion: 1, id: "common_block_test", version: "1.0.0", environment: "*",
                entrypoints: {main: ["example.CommonBlockInit"]}
            }),
            "example/CommonBlockInit.class": makeClassWithUtf8([
                "net/minecraft/world/level/block/Block",
                "net/minecraft/core/registries/BuiltInRegistries"
            ])
        })
    };

    const clientPlan = env.EaglerJvmTranslator.planEngineMods([clientOnlyJar], {side: "client"});
    assert.equal(clientPlan[0].status, "active");
    assert.equal(env.EaglerJvmTranslator.engineJarsNeedServer([clientOnlyJar]), false);
    const serverPlanClientOnly = env.EaglerJvmTranslator.planEngineMods([clientOnlyJar], {side: "server"});
    assert.notEqual(serverPlanClientOnly[0].status, "active");

    assert.equal(env.EaglerJvmTranslator.engineJarsNeedServer([commonServerJar]), true);
    const serverPlanCommon = env.EaglerJvmTranslator.planEngineMods([commonServerJar], {side: "server"});
    assert.equal(serverPlanCommon[0].status, "active");
});

test("standalone engine mods without fabric-resource-loader expose their assets to ReloadableResourceManager", async () => {
    const {env} = runtime();
    const assetBytes = Buffer.from([0x89, 0x50, 0x4e, 0x47, 1, 2, 3, 4]);
    const langBytes = Buffer.from('{"customcursor.openbutton":"Edit cursor"}', "utf8");
    const modJar = {
        filename: "standalone-cursor-assets.jar",
        bytes: makeZip({
            "fabric.mod.json": JSON.stringify({
                schemaVersion: 1, id: "standalone_cursor", name: "Standalone Cursor", version: "1.0.0", environment: "client"
            }),
            "assets/standalone_cursor/cursors/arrow.png": assetBytes,
            "assets/standalone_cursor/lang/en_us.json": langBytes
        })
    };
    const rrmCls = "net/minecraft/server/packs/resources/ReloadableResourceManager";
    const crDesc = "(Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;Ljava/util/concurrent/CompletableFuture;Ljava/util/List;)Lnet/minecraft/server/packs/resources/ReloadInstance;";
    const table = {allocs: [], strings: [], classes: []};
    const symbol = v => table.strings.push(v) - 1;
    function row(cls, methods, fields = {}) {
        const ms = Object.entries(methods).flatMap(([name, desc]) => [symbol(name), symbol(desc), 1, 3]);
        const fs = Object.entries(fields).flatMap(([name, desc]) => [symbol(name), symbol(desc), 1, 1]);
        table.classes.push([symbol(cls), -1, 1, 0, [], ms, fs]);
    }
    row(rrmCls, {createReload: crDesc}, {type: "Lnet/minecraft/server/packs/PackType;"});
    const m = env.EaglerJvmTranslator.engineMods({side: "client", table, jars: [modJar]});
    const rt = m.runtime;
    rt.registerNativeClass("net/minecraft/server/packs/PackType", {
        engine: true,
        methods: {"getDirectory()Ljava/lang/String;"() { return this._dir; }}
    });
    rt.registerNativeClass("net/minecraft/resources/Identifier", {
        engine: true,
        staticMethods: {
            "fromNamespaceAndPath(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resources/Identifier;"(ns, path) {
                return {__cls: "net/minecraft/resources/Identifier", _ns: String(ns), _path: String(path)};
            }
        },
        methods: {
            "getNamespace()Ljava/lang/String;"() { return this._ns; },
            "getPath()Ljava/lang/String;"() { return this._path; }
        }
    });
    rt.registerNativeClass("test/FakePack", {
        engine: true,
        interfaces: ["net/minecraft/server/packs/PackResources"],
        methods: {"packId()Ljava/lang/String;"() { return this._id; }}
    });
    let capturedPacks = null, replacedMethod = null;
    m.attach({
        x_thread: () => ({}),
        c_0: i => ({i}),
        x_initializeClass() {},
        x_classFlag() {},
        x_flag() {},
        x_replace(id) { replacedMethod = id; },
        x_peer(v) { return {__jsVal: v}; },
        x_peerClass() { return {}; },
        t_LLLL_L_0(_slot, _self, _bg, _g, _w, packs) {
            capturedPacks = packs && packs.__jsVal ? packs.__jsVal : packs;
            return null;
        }
    });
    m.load();
    assert.equal(replacedMethod, 0);
    assert.equal(rt._standaloneAssetPacks.installed, true);
    assert.equal(rt._standaloneAssetPacks.anyHasData, false);

    // Client PackType ("assets") injects ModAssetPackResources between vanilla and user packs.
    const clientPt = {__cls: "net/minecraft/server/packs/PackType", _dir: "assets"};
    const serverPt = {__cls: "net/minecraft/server/packs/PackType", _dir: "data"};
    const basePacks = rt.newInstance("java/util/ArrayList", "()V", []);
    rt.invokeInterface(basePacks, "java/util/List", "add", "(Ljava/lang/Object;)Z", [{__cls: "test/FakePack", _id: "vanilla"}]);
    rt.invokeInterface(basePacks, "java/util/List", "add", "(Ljava/lang/Object;)Z", [{__cls: "test/FakePack", _id: "user_pack"}]);

    rt.invokeVirtual({__cls: rrmCls, __e: {}, type: clientPt}, "createReload", crDesc, [null, null, null, basePacks]);
    assert.ok(capturedPacks);
    const ids = [];
    const count = rt.invokeInterface(capturedPacks, "java/util/List", "size", "()I", []);
    for (let i = 0; i < count; i++) {
        const p = rt.invokeInterface(capturedPacks, "java/util/List", "get", "(I)Ljava/lang/Object;", [i]);
        ids.push(rt.asJsString(rt.invokeInterface(p, "net/minecraft/server/packs/PackResources", "packId", "()Ljava/lang/String;", [])));
    }
    assert.deepEqual(ids, ["vanilla", "standalone_cursor", "user_pack"]);

    // Verify ModAssetPackResources serves namespaces, exact asset bytes, and listResources entries.
    const modPack = rt.invokeInterface(capturedPacks, "java/util/List", "get", "(I)Ljava/lang/Object;", [1]);
    const nsSet = rt.invokeInterface(modPack, "net/minecraft/server/packs/PackResources", "getNamespaces", "(Lnet/minecraft/server/packs/PackType;)Ljava/util/Set;", [clientPt]);
    assert.equal(rt.invokeInterface(nsSet, "java/util/Set", "contains", "(Ljava/lang/Object;)Z", ["standalone_cursor"]), 1);
    const arrowId = rt.invokeStatic("net/minecraft/resources/Identifier", "fromNamespaceAndPath", "(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resources/Identifier;", ["standalone_cursor", "cursors/arrow.png"]);
    const sup = rt.invokeInterface(modPack, "net/minecraft/server/packs/PackResources", "getResource", "(Lnet/minecraft/server/packs/PackType;Lnet/minecraft/resources/Identifier;)Lnet/minecraft/server/packs/resources/IoSupplier;", [clientPt, arrowId]);
    assert.ok(sup);
    const stream = rt.invokeInterface(sup, "net/minecraft/server/packs/resources/IoSupplier", "get", "()Ljava/lang/Object;", []);
    const readBack = [];
    for (;;) {
        const b = rt.invokeVirtual(stream, "read", "()I", []);
        if (b < 0) break;
        readBack.push(b);
    }
    assert.deepEqual(Buffer.from(readBack), assetBytes);

    const listed = [];
    rt.registerNativeClass("test/ResCollector", {
        engine: true,
        interfaces: ["java/util/function/BiConsumer"],
        methods: {
            "accept(Ljava/lang/Object;Ljava/lang/Object;)V"(id, ioSup) {
                listed.push(id._ns + ":" + id._path + ":" + (ioSup != null));
            }
        }
    });
    rt.invokeInterface(
        modPack,
        "net/minecraft/server/packs/PackResources",
        "listResources",
        "(Lnet/minecraft/server/packs/PackType;Ljava/lang/String;Ljava/lang/String;Lnet/minecraft/server/packs/PackResources$ResourceOutput;)V",
        [clientPt, "standalone_cursor", "cursors", {__cls: "test/ResCollector"}]
    );
    assert.deepEqual(listed, ["standalone_cursor:cursors/arrow.png:true"]);

    // Server PackType ("data") must leave the pack list untouched.
    capturedPacks = null;
    rt.invokeVirtual({__cls: rrmCls, __e: {}, type: serverPt}, "createReload", crDesc, [null, null, null, basePacks]);
    assert.equal(rt.invokeInterface(capturedPacks, "java/util/List", "size", "()I", []), 2);
});

test("custom cursors use native hardware url(..., none) in the interior, trim transparent padding, and hand off cleanly with hysteresis at viewport edges", () => {
    const {ctx, env, canvas, events, timers, call, invoke, mouse, from, color, free, set, css} = runtime();
    const docEvents = new EventTarget();
    const docElEvents = new EventTarget();
    const bodyChildren = [];
    const overlayCanvas = {style: {}, isConnected: true};
    ctx.overlayCanvas = overlayCanvas;
    env.visualViewport = {width: 800, height: 600, offsetLeft: 0, offsetTop: 0, addEventListener() {}};
    env.document = {
        getElementById: id => id === "game_frame" ? canvas : (bodyChildren.find(n => n.id === id) || null),
        documentElement: {
            clientWidth: 800, clientHeight: 600,
            style: {cursor: ""},
            addEventListener: docElEvents.addEventListener.bind(docElEvents)
        },
        body: {
            style: {cursor: ""},
            appendChild(node) { node.isConnected = true; bodyChildren.push(node); return node; }
        },
        createElement(tag) {
            if (tag === "canvas") return {};
            assert.equal(tag, "img");
            const attrs = {};
            return {tagName: "IMG", style: {}, setAttribute(k, v) { attrs[k] = v; }, _attrs: attrs};
        },
        addEventListener: docEvents.addEventListener.bind(docEvents),
        pointerLockElement: null
    };
    const move = (x, y, target = canvas, pointerType = "mouse", type = "pointermove") => {
        const ev = new Event(type);
        Object.defineProperty(ev, "target", {value: target});
        ev.clientX = x;
        ev.clientY = y;
        if (pointerType != null) ev.pointerType = pointerType;
        events.dispatchEvent(ev);
    };
    const bodyCss = () => env.document.body.style.cursor;
    const htmlCss = () => env.document.documentElement.style.cursor;

    const s1 = from(32, 32, rgba, new Uint8Array(32 * 32 * 4).fill(200), 32 * 4);
    const id1 = color(s1, 4, 2);
    free(s1);
    const s2 = from(48, 48, rgba, new Uint8Array(48 * 48 * 4).fill(90), 48 * 4);
    const id2 = color(s2, 10, 0);
    free(s2);
    // Padded 64x64 cursor whose opaque pixels occupy [8..31, 6..29] with hotspot (10, 8):
    // lossless trimming should reduce it to 24x24 with hotspot (2, 2).
    const padded = new Uint8Array(64 * 64 * 4);
    for (let py = 6; py <= 29; py++) {
        for (let px = 8; px <= 31; px++) {
            const off = (py * 64 + px) * 4;
            padded[off] = 255; padded[off + 1] = 180; padded[off + 2] = 60; padded[off + 3] = 255;
        }
    }
    const sPad = from(64, 64, rgba, padded, 64 * 4);
    const idPad = color(sPad, 10, 8);
    free(sPad);

    set(id1);
    // Before pointer enters the game, game canvases use native hardware url(..., none)
    // and body/documentElement stay untouched.
    const hw1 = css();
    assert.match(hw1, /^url\("data:image\/png;base64,[^"]+"\) 4 2, none$/);
    assert.equal(overlayCanvas.style.cursor, hw1);
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    assert.equal(bodyChildren.length, 0);

    // Interior uses zero-latency native hardware cursor (url(..., none)) with no DOM overlay.
    move(400, 300);
    assert.equal(css(), hw1);
    assert.equal(overlayCanvas.style.cursor, hw1);
    assert.equal(bodyCss(), hw1);
    assert.equal(htmlCss(), hw1);
    assert.equal(bodyChildren.length, 0);

    // Still comfortably inside (top=560-2=558, bottom=558+32=590 <= 599.5): stays on hardware cursor!
    move(400, 560);
    assert.equal(css(), hw1);
    assert.equal(bodyCss(), hw1);
    assert.equal(htmlCss(), hw1);
    assert.equal(bodyChildren.length, 0);

    // Entering the bottom edge band (top=572-2=570, bottom=570+32=602 > 599.5) activates the
    // single DOM overlay plane with cursor:none on canvas, overlay, body, and documentElement.
    move(400, 572);
    assert.equal(css(), "none");
    assert.equal(overlayCanvas.style.cursor, "none");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");
    assert.equal(bodyChildren.length, 1);
    const img = bodyChildren[0];
    assert.equal(img.id, "eagler-edge-cursor");
    assert.equal(img.style.pointerEvents, "none");
    assert.equal(img.style.display, "block");
    assert.equal(img.style.width, "32px");
    assert.equal(img.style.height, "32px");
    assert.equal(img.style.transform, "translate3d(396px,570px,0)");
    assert.match(img.src, /^data:image\/png;base64,/);

    // pointerrawupdate updates the overlay transform directly without toggling cursor styles.
    move(410, 585, canvas, "mouse", "pointerrawupdate");
    assert.equal(img.style.display, "block");
    assert.equal(img.style.transform, "translate3d(406px,583px,0)");
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");

    // Hysteresis: moving 4px back inside (top=566-2=564, bottom=596 > 600-8=592) stays on the
    // overlay to prevent boundary oscillation/flicker.
    move(400, 566);
    assert.equal(img.style.display, "block");
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");

    // Moving >= 8px clear of the edge (top=560-2=558, bottom=590 <= 592) cleanly hands back
    // to the zero-latency native hardware cursor.
    move(400, 560);
    assert.equal(img.style.display, "none");
    assert.equal(css(), hw1);
    assert.equal(bodyCss(), hw1);
    assert.equal(htmlCss(), hw1);

    // Sweeping back into the bottom edge and hovering document.body / document.documentElement
    // (fractional DPR sub-pixel strip) keeps body & html at cursor:none so OS arrow never duplicates.
    move(400, 599, env.document.body);
    assert.equal(img.style.display, "block");
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");
    move(400, 599, env.document.documentElement);
    assert.equal(img.style.display, "block");
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");

    // Fractional visualViewport bottom edge (e.g. 1366x623.2 at DPR 1.25) with rounded clientY=600
    // stays active instead of flickering off at the bottom pixel.
    env.visualViewport.height = 599.6;
    move(400, 600, canvas);
    assert.equal(img.style.display, "block");
    assert.equal(bodyCss(), "none");
    env.visualViewport.height = 600;

    // Right, top, and left edges trigger overlay; moving back to center restores hardware cursor.
    for (const [x, y] of [[780, 300], [400, 1], [2, 300]]) {
        move(x, y);
        assert.equal(css(), "none");
        assert.equal(bodyCss(), "none");
        assert.equal(htmlCss(), "none");
        assert.equal(img.style.display, "block");
    }
    move(400, 300);
    assert.equal(img.style.display, "none");
    assert.equal(css(), hw1);
    assert.equal(bodyCss(), hw1);

    // Trimmed padded cursor has 24x24 dimensions and adjusted hotspot (2, 2), so y=574
    // (top=572, bottom=596 <= 599.5) stays hardware-accelerated instead of triggering edge mode.
    set(idPad);
    assert.match(css(), /^url\("data:image\/png;base64,[^"]+"\) 2 2, none$/);
    move(400, 574);
    assert.equal(img.style.display, "none");
    move(400, 580);
    assert.equal(img.style.display, "block");
    assert.equal(img.style.width, "24px");
    assert.equal(img.style.height, "24px");
    assert.equal(img.style.transform, "translate3d(398px,578px,0)");

    // Switching custom cursors while at the bottom edge updates src, size, and hotspot immediately.
    set(id1);
    move(400, 585);
    assert.equal(img.style.display, "block");
    const src1 = img.src;
    set(id2);
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");
    assert.equal(img.style.display, "block");
    assert.notEqual(img.src, src1);
    assert.equal(img.style.width, "48px");
    assert.equal(img.style.height, "48px");
    assert.equal(img.style.transform, "translate3d(390px,585px,0)");

    // Hovering a non-game DOM element (or pointerout onto one) hides the overlay and restores
    // body/documentElement cursor cleanly so native UI controls keep their cursor.
    const uiButton = {tagName: "BUTTON"};
    const outToButton = new Event("pointerout");
    outToButton.relatedTarget = uiButton;
    docEvents.dispatchEvent(outToButton);
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");

    // Re-entering canvas at the edge via pointerover immediately shows the overlay with cursor:none.
    move(400, 585, canvas, "mouse", "pointerover");
    assert.equal(img.style.display, "block");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");
    assert.equal(css(), "none");

    // Moving onto uiButton via pointermove also hides overlay and restores body/html.
    move(400, 585, uiButton);
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    move(400, 585, canvas);
    assert.equal(img.style.display, "block");

    // Dragging outside viewport bounds, leaving viewport, blur, visibilitychange, touch input
    // (including synthetic follow-up mousemove), pointer lock, and HideCursor all hide cleanly
    // and restore body/html cursor.
    move(400, 605, canvas);
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    move(400, 585, canvas);
    assert.equal(img.style.display, "block");

    docElEvents.dispatchEvent(new Event("mouseleave"));
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    move(400, 585, canvas);
    assert.equal(img.style.display, "block");

    events.dispatchEvent(new Event("blur"));
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    move(400, 585, canvas);
    assert.equal(img.style.display, "block");

    docEvents.dispatchEvent(new Event("visibilitychange"));
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    move(400, 585, canvas);
    assert.equal(img.style.display, "block");

    move(400, 585, canvas, "touch");
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    // Synthetic compatibility mousemove right after touch must not resurrect the overlay.
    move(401, 585, canvas, null, "mousemove");
    assert.equal(img.style.display, "none");
    // Real mouse pointermove restores the overlay immediately.
    move(400, 585, canvas, "mouse");
    assert.equal(img.style.display, "block");

    env.document.pointerLockElement = canvas;
    docEvents.dispatchEvent(new Event("pointerlockchange"));
    assert.equal(img.style.display, "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    env.document.pointerLockElement = null;
    docEvents.dispatchEvent(new Event("pointerlockchange"));
    assert.equal(img.style.display, "block");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");

    mouse("HideCursor", "()Z");
    assert.equal(img.style.display, "none");
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    mouse("ShowCursor", "()Z");
    assert.equal(img.style.display, "block");
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");

    // Switching to a native system cursor hides the overlay and restores system CSS + body/html.
    set(12n);
    assert.equal(img.style.display, "none");
    assert.equal(css(), "pointer");
    assert.equal(overlayCanvas.style.cursor, "pointer");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");

    // Animated cursors tick on the hardware plane in the interior and on the overlay plane at edges.
    const buf = call(info, "malloc", "(I)" + frames, 2);
    const animSurfaces = [];
    for (const i of [0, 1]) {
        const f = invoke(buf, "get", "(I)Lorg/lwjgl/system/Struct;", i);
        const s = from(32, 32, rgba, new Uint8Array(32 * 32 * 4).fill(i === 0 ? 40 : 220), 32 * 4);
        animSurfaces.push(s);
        invoke(f, "surface", "(" + surface + ")L" + info + ";", s);
        invoke(f, "duration", "(I)L" + info + ";", 50);
    }
    const animId = mouse("CreateAnimatedCursor", "(" + frames + "II)J", buf, 0, 0);
    animSurfaces.forEach(free);
    invoke(buf, "free", "()V");
    // Interior animated cursor -> native hardware url(..., none)
    move(400, 300);
    set(animId);
    const animHw0 = css();
    assert.match(animHw0, /^url\("data:image\/png;base64,[^"]+"\) 0 0, none$/);
    assert.equal(img.style.display, "none");
    assert.equal(timers.size, 1);
    const [tickTimer0] = timers;
    timers.delete(tickTimer0);
    tickTimer0.fn();
    assert.notEqual(css(), animHw0);
    assert.equal(img.style.display, "none");

    // Edge animated cursor -> overlay plane with cursor:none
    move(400, 585);
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");
    assert.equal(img.style.display, "block");
    const animSrc0 = img.src;
    assert.equal(timers.size, 1);
    const [tickTimer1] = timers;
    timers.delete(tickTimer1);
    tickTimer1.fn();
    assert.notEqual(img.src, animSrc0);
    assert.equal(css(), "none");
    assert.equal(bodyCss(), "none");
    assert.equal(htmlCss(), "none");

    // Destroying the active custom cursor hides the overlay and restores default cursor everywhere.
    mouse("DestroyCursor", "(J)V", animId);
    assert.equal(img.style.display, "none");
    assert.equal(css(), "default");
    assert.equal(overlayCanvas.style.cursor, "default");
    assert.equal(bodyCss(), "");
    assert.equal(htmlCss(), "");
    mouse("DestroyCursor", "(J)V", id1);
    mouse("DestroyCursor", "(J)V", id2);
    mouse("DestroyCursor", "(J)V", idPad);
});
