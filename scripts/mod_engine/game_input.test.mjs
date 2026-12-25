import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const source = readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-shell.js", import.meta.url), "utf8");
function binding(name) {
    const entry = source.indexOf("T." + name + " =");
    const start = source.lastIndexOf("\n\t(function () {", entry);
    const end = source.indexOf("\n\t})();", entry);
    assert.ok(start >= 0 && entry > start && end > entry);
    return new vm.Script(source.slice(start + 2, end + 7));
}
const bindings = binding("setGameInput");
const textInput = binding("setTextInput");

function editor() {
    const window = new EventTarget(), document = new EventTarget(), field = new EventTarget();
    const keys = [], commits = [], edits = [], timers = [];
    document.activeElement = document.body = { appendChild() {} };
    field.setSelectionRange = () => {};
    field.focus = () => { document.activeElement = field; };
    field.blur = () => { document.activeElement = document.body; field.dispatchEvent(new Event("blur")); };
    const T = { el: () => field };
    class KeyboardEvent extends Event {
        constructor(type, opts) { super(type, opts); this.code = opts.code; this.key = opts.key; }
    }
    textInput.runInNewContext({ T, window, document, KeyboardEvent, setTimeout: fn => timers.push(fn) });
    const flush = () => timers.splice(0).forEach(fn => fn());
    const start = () => T.setTextInput((text, editing) => (editing ? edits : commits).push(text));
    const fire = (type, props) => field.dispatchEvent(Object.assign(new Event(type, { cancelable: true }), props));
    // Model capture, then the focused editor and SDL's document listener.
    window.addEventListener("keydown", e => {
        fire("keydown", { code: e.code, key: e.key });
        if (e.code) keys.push(e.code);
    });
    document.addEventListener("keydown", e => keys.push(e.code));
    function key(code, flags = {}) {
        const e = new KeyboardEvent("keydown", { code, key: code, cancelable: true });
        Object.defineProperty(e, "target", { value: document.activeElement });
        window.dispatchEvent(Object.assign(e, flags));
        assert.equal(e.defaultPrevented, false, "capture must leave the IME default action intact");
    }
    return { T, document, field, start, fire, key, keys, commits, edits, flush };
}

test("IME preedit stays provisional and each CJK commit reaches SDL once in either input order", () => {
    const s = editor();
    s.start();
    const texts = ["你好", "こんにちは", "日本語", "안녕하세요", "𠀀。", "語", "語"];
    for (const data of texts) {
        s.fire("compositionstart");
        s.fire("compositionupdate", { data });
        assert.equal(s.edits.at(-1), data);
        s.fire("beforeinput", { data, inputType: "insertCompositionText", isComposing: true });
        s.fire("input", { data, inputType: "insertCompositionText", isComposing: true });
        for (const code of ["Enter", "Backspace", "Space", "ArrowDown", "Digit1"]) s.key(code);
        s.fire("compositionend", { data });
        if (data === "日本語") {
            s.flush();
            s.fire("input", { data, inputType: "insertFromComposition" });
        } else {
            s.fire("input", { data, inputType: "insertText" });
        }
    }
    s.fire("compositionstart");
    s.fire("compositionupdate", { data: "discard" });
    s.fire("compositionend", { data: "" });
    assert.equal(s.edits.at(-1), "");
    assert.deepEqual(s.commits, texts);
    assert.deepEqual(s.keys, []);
});

test("input-only keyboards preserve repeated text, clipboard strings and supplementary characters", () => {
    const s = editor();
    s.start();
    s.fire("compositionstart");
    s.fire("compositionend", { data: "好" });
    s.flush();
    s.fire("input", { data: "好", inputType: "insertText" });
    s.field.value += "𠀀。";
    s.fire("input", { data: null, inputType: "insertFromPaste" });
    assert.deepEqual(s.commits, ["好", "好", "𠀀。"]);
    assert.deepEqual(Array.from(s.commits[2], c => c.codePointAt(0)), [0x20000, 0x3002]);
});

test("IME boundary keys stay in the browser and ordinary keys and mobile editing still work", () => {
    const s = editor();
    s.T.openKeyboard(true);
    assert.equal(s.document.activeElement, s.field);
    assert.equal(s.start(), s.field);
    for (const code of ["Enter", "Backspace"]) {
        s.key(code, { isComposing: true });
        s.key(code, { keyCode: 229 });
    }
    s.key("KeyA", { key: "a" });
    s.fire("beforeinput", { data: "a", inputType: "insertText" });
    s.fire("input", { data: "a", inputType: "insertText" });
    for (const code of ["Enter", "Backspace", "Escape", "Tab", "ArrowLeft"]) s.key(code);
    assert.deepEqual(s.commits, ["a"]);
    assert.deepEqual(s.keys, ["KeyA", "Enter", "Backspace", "Escape", "Tab", "ArrowLeft"]);
    assert.equal(s.fire("beforeinput", { inputType: "deleteContentBackward" }), false);
    s.fire("input", { inputType: "insertLineBreak" });
    assert.deepEqual(s.keys.slice(-2), ["Backspace", "Enter"]);
    s.fire("compositionstart");
    s.T.setTextInput(null);
    s.T.openKeyboard(false);
    assert.equal(s.document.activeElement, s.document.body);
    s.fire("compositionend", { data: "漏" });
    assert.deepEqual(s.commits, ["a"]);
});

function surface(opts = {}) {
    const notices = [], locks = [], timers = [], wakeLog = [];
    const T = { toast: (title, text) => notices.push(text) };
    const window = new EventTarget(), document = new EventTarget();
    const wakePendingResolves = [];
    const wakeLock = opts.noWakeLock ? undefined : {
        request: type => {
            wakeLog.push(["request", type]);
            if (opts.deferWakeLock) {
                return new Promise(resolve => {
                    wakePendingResolves.push(() => {
                        const sentinel = {
                            released: false,
                            addEventListener() {},
                            release() { sentinel.released = true; wakeLog.push(["release", type]); return Promise.resolve(); }
                        };
                        resolve(sentinel);
                    });
                });
            }
            const sentinel = {
                released: false,
                addEventListener() {},
                release() { sentinel.released = true; wakeLog.push(["release", type]); return Promise.resolve(); }
            };
            return Promise.resolve(sentinel);
        }
    };
    const navigator = {
        keyboard: {
            lock: codes => { locks.push([...codes]); return Promise.resolve(); },
            unlock: () => locks.push(null)
        },
        ...(wakeLock ? { wakeLock } : {})
    };
    let focused = true, requests = 0, exits = 0;
    document.hasFocus = () => focused;
    document.activeElement = document.body = {};
    document.fullscreenEnabled = true;
    document.documentElement = { requestFullscreen() { requests++; return Promise.resolve(); } };
    document.exitFullscreen = () => { exits++; return Promise.resolve(); };
    const canvas = {
        isConnected: true, hasAttribute: () => false,
        focus() { document.activeElement = canvas; document.dispatchEvent(new Event("focusin")); }
    };
    const fakeSetTimeout = (fn, ms) => { timers.push({ fn, ms, cleared: false }); return timers.length; };
    const fakeClearTimeout = id => { if (timers[id - 1]) timers[id - 1].cleared = true; };
    bindings.runInNewContext({ T, window, document, navigator, setTimeout: fakeSetTimeout, clearTimeout: fakeClearTimeout });
    function flushTimers() {
        while (timers.length) {
            const t = timers.shift();
            if (!t.cleared) t.fn();
        }
    }
    function key(code, flags = {}, type = "keydown") {
        const e = new Event(type, { cancelable: true });
        // Use the original DOM target when the window capture listener runs.
        Object.defineProperty(e, "target", { value: document.activeElement });
        Object.assign(e, { code, ctrlKey: true }, flags);
        window.dispatchEvent(e);
        return e.defaultPrevented;
    }
    function wheel(flags = {}) {
        const e = new Event("wheel", { cancelable: true });
        Object.defineProperty(e, "target", { value: document.activeElement });
        Object.assign(e, { ctrlKey: true, deltaY: -100 }, flags);
        window.dispatchEvent(e);
        return e.defaultPrevented;
    }
    function mouse(button, type = "mousedown") {
        const e = new Event(type, { cancelable: true });
        Object.defineProperty(e, "target", { value: document.activeElement });
        Object.assign(e, { button });
        window.dispatchEvent(e);
        return e.defaultPrevented;
    }
    function contextMenu() {
        const e = new Event("contextmenu", { cancelable: true });
        Object.defineProperty(e, "target", { value: document.activeElement });
        window.dispatchEvent(e);
        return e.defaultPrevented;
    }
    function pointer(element = canvas) {
        document.pointerLockElement = element;
        document.dispatchEvent(new Event("pointerlockchange"));
    }
    function fullscreen(element = document.documentElement) {
        document.fullscreenElement = element;
        document.dispatchEvent(new Event("fullscreenchange"));
    }
    function focus(value) {
        focused = value;
        window.dispatchEvent(new Event(value ? "focus" : "blur"));
    }
    return { window, document, canvas, navigator, notices, locks, wakeLog, key, wheel, mouse, contextMenu, pointer, fullscreen, focus,
        flushTimers, resolveWake: () => { const fn = wakePendingResolves.shift(); return fn && fn(); },
        enter: () => T.setGameInput(canvas, true), leave: () => T.setGameInput(canvas, false),
        requests: () => requests, exits: () => exits };
}

test("sprint and browser-shortcut keys reach the game without triggering browser defaults during play", () => {
    const s = surface();
    assert.equal(s.key("KeyD"), false);
    s.enter();
    s.pointer();
    s.flushTimers();
    assert.equal(s.document.activeElement, s.canvas);
    assert.match(s.notices[0], /Alt\+Enter/);
    assert.equal(s.locks.length, 0);
    let received = 0;
    for (const type of ["keydown", "keyup"]) {
        s.window.addEventListener(type, () => received++);
        for (const code of ["KeyW", "KeyA", "KeyS", "KeyD", "Digit1"])
            assert.ok(s.key(code, {}, type));
        assert.ok(s.key("KeyD", {repeat: true}, type));
    }
    assert.equal(received, 12);
    // Expanded dangerous browser shortcuts (reload, new window, downloads, zoom, address bar, F1-F10)
    for (const code of ["KeyR", "KeyN", "KeyH", "KeyJ", "KeyK", "KeyL", "KeyP", "KeyB", "KeyG", "KeyO", "KeyU", "Digit0", "Minus", "Equal", "Space", "F4", "F5"]) {
        assert.equal(s.key(code), true, `Ctrl+${code} should be blocked during gameplay`);
    }
    // Alt navigation, F1-F10 (including Shift+F3 / Alt+F3), ContextMenu, and bare Alt menu-focus steal
    for (const [code, flags] of [
        ["ArrowLeft", { ctrlKey: false, altKey: true }],
        ["ArrowRight", { ctrlKey: false, altKey: true }],
        ["Home", { ctrlKey: false, altKey: true }],
        ["F3", { ctrlKey: false, shiftKey: true }],
        ["F3", { ctrlKey: false, altKey: true }],
        ["F5", { ctrlKey: false }],
        ["F10", { ctrlKey: false, shiftKey: true }],
        ["ContextMenu", { ctrlKey: false }],
        ["AltLeft", { ctrlKey: false, altKey: true }],
        ["AltRight", { ctrlKey: false }],
    ]) {
        assert.equal(s.key(code, flags), true, `${code} should be blocked during gameplay`);
    }
    assert.equal(s.key("KeyD", { ctrlKey: false }), false);
    assert.equal(s.key("KeyD", { altKey: true }), false);
    assert.equal(s.key("KeyD", { metaKey: true }), false);
    assert.equal(s.key("KeyW", { isComposing: true }), false);
    // Copy/paste/cut, Escape, F11, F12, and DevTools shortcuts MUST stay unblocked
    for (const code of ["KeyC", "KeyV", "KeyX", "Escape", "F11", "F12"]) assert.equal(s.key(code), false);
    assert.equal(s.key("KeyI", { ctrlKey: true, shiftKey: true }), false);
    assert.equal(s.key("KeyJ", { ctrlKey: true, shiftKey: true }), false);
    assert.equal(s.key("KeyC", { ctrlKey: true, shiftKey: true }), false);
    assert.equal(s.key("F11", { ctrlKey: false }), false);
    assert.equal(s.key("F12", { ctrlKey: false }), false);
    s.document.activeElement = { tagName: "INPUT" };
    assert.equal(s.key("KeyD"), false);
    assert.equal(s.key("F5", { ctrlKey: false }), false);
    s.document.activeElement = s.canvas;
    s.leave();
    assert.equal(s.key("KeyW"), false);
});

test("Ctrl+Wheel zoom, mouse side/middle navigation buttons, and context menu are blocked only during play", () => {
    const s = surface();
    assert.equal(s.wheel({ ctrlKey: true }), false);
    assert.equal(s.mouse(3, "mousedown"), false);
    assert.equal(s.contextMenu(), false);
    s.enter();
    assert.equal(s.wheel({ ctrlKey: true }), true);
    assert.equal(s.wheel({ ctrlKey: false }), false);
    for (const type of ["mousedown", "mouseup", "auxclick"]) {
        assert.equal(s.mouse(1, type), true);
        assert.equal(s.mouse(3, type), true);
        assert.equal(s.mouse(4, type), true);
        assert.equal(s.mouse(0, type), false);
    }
    assert.equal(s.contextMenu(), true);
    s.document.activeElement = { tagName: "INPUT" };
    assert.equal(s.wheel({ ctrlKey: true }), false);
    assert.equal(s.mouse(3, "mouseup"), false);
    assert.equal(s.contextMenu(), false);
    s.document.activeElement = s.canvas;
    s.leave();
    assert.equal(s.wheel({ ctrlKey: true }), false);
    assert.equal(s.mouse(4, "auxclick"), false);
});

test("Screen Wake Lock acquires during gameplay and releases on blur, hide, leave, or mid-request cancel", async () => {
    const s = surface();
    s.enter();
    await Promise.resolve();
    assert.deepEqual(s.wakeLog, [["request", "screen"]]);
    s.focus(false);
    assert.deepEqual(s.wakeLog, [["request", "screen"], ["release", "screen"]]);
    s.focus(true);
    await Promise.resolve();
    assert.equal(s.wakeLog.filter(e => e[0] === "request").length, 2);
    s.document.hidden = true;
    s.document.dispatchEvent(new Event("visibilitychange"));
    assert.equal(s.wakeLog.filter(e => e[0] === "release").length, 2);
    s.document.hidden = false;
    s.document.dispatchEvent(new Event("visibilitychange"));
    await Promise.resolve();
    s.leave();
    assert.equal(s.wakeLog.filter(e => e[0] === "release").length, 3);

    // Leaving before wakeLock.request resolves must immediately release the stale sentinel.
    const d = surface({ deferWakeLock: true });
    d.enter();
    d.leave();
    d.resolveWake();
    await Promise.resolve();
    assert.deepEqual(d.wakeLog, [["request", "screen"], ["release", "screen"]]);

    // Rapid leave + re-enter while an older wakeLock.request is still pending:
    // stale resolution must release itself without clearing wakePending for the newer request.
    const r = surface({ deferWakeLock: true });
    r.enter(); // request #1
    r.leave();
    r.enter(); // request #2
    assert.equal(r.wakeLog.filter(e => e[0] === "request").length, 2);
    r.resolveWake(); // resolves stale #1 -> releases #1, keeps #2 pending
    await Promise.resolve();
    assert.deepEqual(r.wakeLog, [["request", "screen"], ["request", "screen"], ["release", "screen"]]);
    // Re-focusing while #2 is still pending must NOT issue a duplicate request #3.
    r.focus(true);
    assert.equal(r.wakeLog.filter(e => e[0] === "request").length, 2);
    r.resolveWake(); // resolves live #2 -> stays active until leave
    await Promise.resolve();
    assert.equal(r.wakeLog.filter(e => e[0] === "release").length, 1);
    r.leave();
    assert.equal(r.wakeLog.filter(e => e[0] === "release").length, 2);
});

test("Alt+Enter uses the original key gesture, requires play and ignores repeats", () => {
    const s = surface(), alt = { altKey: true, ctrlKey: false };
    assert.equal(s.key("Enter", alt), false);
    s.enter();
    s.pointer();
    assert.ok(s.key("Enter", alt));
    assert.equal(s.requests(), 1);
    s.key("Enter", alt, "keyup");
    s.key("Enter", { ...alt, repeat: true });
    assert.equal(s.requests(), 1);
    s.fullscreen();
    assert.ok(s.key("Enter", alt));
    assert.equal(s.exits(), 1);
    s.document.fullscreenEnabled = false;
    assert.equal(s.key("Enter", alt), false);
    assert.equal(s.requests(), 1);
});

test("fullscreen locks Escape across menus and pause so single-tap Escape stays fullscreen", () => {
    const s = surface();
    // Title screen / Video Settings fullscreen before gameplay starts still locks Escape.
    s.fullscreen();
    assert.deepEqual(s.locks, [["Escape"]]);
    s.enter();
    s.pointer();
    s.pointer();
    assert.equal(s.locks.length, 2);
    const keys = s.locks[1];
    for (const code of ["KeyW", "KeyD", "KeyR", "Digit1", "Escape"]) assert.ok(keys.includes(code));
    for (const code of ["Tab", "F11", "F12", "ControlLeft", "KeyC", "KeyV", "KeyI", "KeyJ"]) assert.ok(!keys.includes(code));
    s.focus(false);
    assert.equal(s.key("KeyW"), false);
    s.focus(true);
    s.document.hidden = true;
    s.document.dispatchEvent(new Event("visibilitychange"));
    assert.equal(s.key("KeyD"), false);
    s.document.hidden = false;
    s.document.dispatchEvent(new Event("visibilitychange"));
    s.pointer(null);
    s.pointer();
    s.fullscreen(null);
    s.fullscreen(s.canvas);
    // Opening pause/menus calls setGameInput(canvas, false) BEFORE Escape keyup:
    // must downgrade seamlessly to ["Escape"] without calling unlock().
    s.leave();
    // Focusing a text field (e.g. chat/search) while fullscreen keeps ["Escape"] locked.
    s.document.activeElement = { tagName: "TEXTAREA" };
    s.document.dispatchEvent(new Event("focusin"));
    s.document.activeElement = s.document.body;
    // Alt+Enter still exits fullscreen while paused.
    assert.ok(s.key("Enter", { altKey: true, ctrlKey: false }));
    assert.equal(s.exits(), 1);
    s.fullscreen(null);
    assert.deepEqual(s.locks, [["Escape"], keys, null, keys, null, keys, ["Escape"], keys, null, keys, ["Escape"], null]);
});

test("missing and rejected Keyboard Lock give a useful fallback, stale requests stay silent", async () => {
    const s = surface();
    delete s.navigator.keyboard;
    s.enter();
    s.pointer();
    s.pointer();
    s.flushTimers();
    assert.equal(s.notices.length, 1);
    assert.match(s.notices[0], /rebind Sprint/);
    const r = surface();
    r.navigator.keyboard.lock = () => Promise.reject(new Error("denied"));
    r.enter();
    r.fullscreen();
    r.pointer();
    r.leave();
    await Promise.resolve();
    assert.deepEqual(r.notices, []);
    r.enter();
    await Promise.resolve();
    assert.match(r.notices[0], /Ctrl\+W can close/);
    assert.equal(r.key("KeyD"), true);
});

const sdlBrowserJava = readFileSync(new URL("../../target_teavm_263/vendor/lwjgl/org/lwjgl/sdl/SDLBrowser.java", import.meta.url), "utf8");
const browserTouchJava = readFileSync(new URL("../../target_teavm_263/vendor/lwjgl/org/lwjgl/glfw/BrowserTouch.java", import.meta.url), "utf8");

function sdlJsBody(env, name) {
    const end = sdlBrowserJava.search(new RegExp("native (?:boolean|int|void) " + name + "\\("));
    assert.ok(end > 0, "Missing @JSBody native method " + name + " in SDLBrowser.java");
    const src = sdlBrowserJava.slice(sdlBrowserJava.lastIndexOf("@JSBody(", end), end);
    const args = src.match(/params = \{([^}]+)}/)?.[1].replaceAll('"', "") ?? "";
    const code = src.slice(src.indexOf("script = ")).match(/"[^"]*"/g).map(JSON.parse).join("");
    return vm.runInContext("(function(" + args + "){" + code + "})", env);
}

test("touch mode suppresses pointer lock while desktop mouse and touchscreen-laptop mouse still lock", () => {
    assert.match(sdlBrowserJava, /scancode != SDLKeymap\.SC_ESCAPE && isTrustedEvent\(event\)/,
        "SDLBrowser.onKeyDown must not request pointer lock on synthetic touch KeyboardEvents");
    assert.match(sdlBrowserJava, /public static void requestPointerLock\(HTMLCanvasElement canvas\)\s*\{\s*if \(isTouchInputActive\(\)\)\s*\{\s*return;\s*\}\s*requestPointerLock0\(canvas\);/s,
        "SDLBrowser.requestPointerLock must skip browser pointer lock while touch input is active");
    assert.match(sdlBrowserJava, /!isTouchInputActive\(\) && now\(\) - realEscapeAt > ESC_GRACE_MS/,
        "SDLBrowser.onPointerLockChange must not synthesize Escape when touch mode exits pointer lock");

    function lockEnv({ maxTouchPoints = 0, coarse = false, anyFine = true, touchClass = false, touchActive = false } = {}) {
        let lockCalls = 0;
        const classes = new Set(touchClass ? ["tc-touch-on"] : []);
        const env = vm.createContext({
            navigator: { maxTouchPoints },
            document: {
                documentElement: { classList: { contains: c => classes.has(c) } }
            },
            matchMedia: q => ({
                matches: q === "(pointer: coarse)" ? coarse : (q === "(any-pointer: fine)" ? anyFine : false)
            })
        });
        env.window = env;
        env.__minecraftTouchActive = touchActive;
        const canvas = { isConnected: true, requestPointerLock: () => { lockCalls++; return Promise.resolve(); } };
        const isTouch = sdlJsBody(env, "isTouchInputActive");
        const isTrusted = sdlJsBody(env, "isTrustedEvent");
        const lock0 = sdlJsBody(env, "requestPointerLock0");
        const requestLock = () => { if (!isTouch()) lock0(canvas); };
        return { env, classes, isTouch, isTrusted, requestLock, lockCalls: () => lockCalls };
    }

    // Android phone / tablet (coarse primary pointer, no fine pointer): never locks.
    const phone = lockEnv({ maxTouchPoints: 5, coarse: true, anyFine: false });
    assert.equal(phone.isTouch(), true);
    phone.requestLock();
    assert.equal(phone.lockCalls(), 0);

    // Synthetic KeyboardEvent from touch HUD is untrusted; real physical keydown is trusted.
    assert.equal(phone.isTrusted({ isTrusted: false }), false);
    assert.equal(phone.isTrusted({ isTrusted: true }), true);

    // 2-in-1 touchscreen laptop: mouse play locks, touch HUD suppresses lock, returning to mouse locks again.
    const laptop = lockEnv({ maxTouchPoints: 10, coarse: false, anyFine: true });
    assert.equal(laptop.isTouch(), false);
    laptop.requestLock();
    assert.equal(laptop.lockCalls(), 1);
    laptop.classes.add("tc-touch-on");
    assert.equal(laptop.isTouch(), true);
    laptop.requestLock();
    assert.equal(laptop.lockCalls(), 1);
    laptop.classes.delete("tc-touch-on");
    laptop.env.__minecraftTouchActive = true;
    assert.equal(laptop.isTouch(), true);
    laptop.requestLock();
    assert.equal(laptop.lockCalls(), 1);
    laptop.env.__minecraftTouchActive = false;
    assert.equal(laptop.isTouch(), false);
    laptop.requestLock();
    assert.equal(laptop.lockCalls(), 2);

    // Plain desktop browser: locks normally.
    const desktop = lockEnv({ maxTouchPoints: 0, coarse: false, anyFine: true });
    assert.equal(desktop.isTouch(), false);
    desktop.requestLock();
    assert.equal(desktop.lockCalls(), 1);
});

test("BrowserTouch tracks touch-vs-mouse input and releases active pointer lock on touch", () => {
    const start = browserTouchJava.indexOf('script = """');
    assert.ok(start > 0);
    const bodyStart = start + 'script = """'.length;
    const bodyEnd = browserTouchJava.indexOf('"""', bodyStart);
    const installCode = browserTouchJava.slice(bodyStart, bodyEnd);

    const doc = new EventTarget();
    let exits = 0;
    const makeNode = () => {
        const n = new EventTarget();
        n.style = {};
        n.children = [];
        n.setAttribute = () => {};
        n.appendChild = c => { n.children.push(c); return c; };
        n.remove = () => {};
        n.hasPointerCapture = () => false;
        n.setPointerCapture = () => {};
        n.releasePointerCapture = () => {};
        n.getBoundingClientRect = () => ({ left: 0, top: 0 });
        return n;
    };
    const canvas = makeNode();
    doc.body = makeNode();
    doc.createElement = () => makeNode();
    doc.pointerLockElement = canvas;
    doc.exitPointerLock = () => { exits++; doc.pointerLockElement = null; };
    const win = new EventTarget();
    const env = vm.createContext({
        window: win, document: doc, navigator: { maxTouchPoints: 5 }, Map, Array, String
    });
    const install = vm.runInContext("(function(canvas, send){" + installCode + "})", env);
    const controls = install(canvas, () => {});
    assert.ok(controls);
    doc.dispatchEvent(Object.assign(new Event("pointerdown"), { pointerType: "touch", pointerId: 1 }));
    assert.equal(win.__minecraftTouchActive, true);
    assert.equal(exits, 1);
    assert.equal(doc.pointerLockElement, null);
    doc.dispatchEvent(Object.assign(new Event("pointerdown"), { pointerType: "mouse", pointerId: 2 }));
    assert.equal(win.__minecraftTouchActive, false);
    controls.destroy();
});

test("SDLBrowser fullscreen targets document.documentElement so touch controls remain visible", () => {
    let rootCalls = 0, canvasCalls = 0, exitCalls = 0;
    const refusals = [];
    const env = vm.createContext({
        document: {
            documentElement: { requestFullscreen() { rootCalls++; return Promise.resolve(); } },
            fullscreenElement: null,
            exitFullscreen() { exitCalls++; this.fullscreenElement = null; return Promise.resolve(); }
        }
    });
    env.window = env;
    const canvas = { requestFullscreen() { canvasCalls++; return Promise.resolve(); } };
    const requestFs = sdlJsBody(env, "requestFullscreen");
    const exitFs = sdlJsBody(env, "exitFullscreen");
    const isFs = sdlJsBody(env, "isDocumentFullscreen");

    assert.equal(requestFs(canvas, r => refusals.push(r)), true);
    assert.equal(rootCalls, 1, "fullscreen must request on documentElement so sibling overlays stay visible");
    assert.equal(canvasCalls, 0, "fullscreen must not isolate the bare canvas element");
    env.document.fullscreenElement = env.document.documentElement;
    assert.equal(isFs(), true);
    exitFs();
    assert.equal(exitCalls, 1);
    assert.equal(isFs(), false);

    // WebKit prefixed fallback still targets documentElement.
    let wkRootCalls = 0, wkExitCalls = 0;
    const wkEnv = vm.createContext({
        document: {
            documentElement: { webkitRequestFullscreen() { wkRootCalls++; } },
            webkitFullscreenElement: null,
            webkitExitFullscreen() { wkExitCalls++; this.webkitFullscreenElement = null; }
        }
    });
    wkEnv.window = wkEnv;
    assert.equal(sdlJsBody(wkEnv, "requestFullscreen")({}, () => {}), true);
    assert.equal(wkRootCalls, 1);
    wkEnv.document.webkitFullscreenElement = wkEnv.document.documentElement;
    assert.equal(sdlJsBody(wkEnv, "isDocumentFullscreen")(), true);
    sdlJsBody(wkEnv, "exitFullscreen")();
    assert.equal(wkExitCalls, 1);
    assert.equal(sdlJsBody(wkEnv, "isDocumentFullscreen")(), false);

    // Fallback to canvas only when documentElement lacks requestFullscreen.
    let fallbackCanvasCalls = 0;
    const fbEnv = vm.createContext({ document: { documentElement: {} } });
    fbEnv.window = fbEnv;
    assert.equal(sdlJsBody(fbEnv, "requestFullscreen")({ requestFullscreen() { fallbackCanvasCalls++; } }, () => {}), true);
    assert.equal(fallbackCanvasCalls, 1);
});
