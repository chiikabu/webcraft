import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

const source = name => readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-" + name + ".js", import.meta.url), "utf8");
function jvm() {
    const opened = [];
    const ctx = vm.createContext({console, TextEncoder, TextDecoder, Uint8Array, URL, URLSearchParams,
        performance, setTimeout, clearTimeout, atob, btoa, MinecraftWeb: {openVfsDirectory(path) { opened.push(path); return true; }}});
    ctx.window = ctx.self = ctx;
    for (const name of ["jvm-translator", "jvm-bridge"]) vm.runInContext(source(name), ctx, {filename: name + ".js"});
    return {T: ctx.EaglerJvmTranslator, fs: ctx.EaglerJvmBridge.fs, opened};
}
const {T, fs, opened} = jvm(), rt = T.getSharedRuntime();
const path = name => rt.invokeStatic("java/nio/file/Path", "of", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", [name, []]);
const file = name => rt.newInstance("java/io/File", "(Ljava/lang/String;)V", [name]);
const call = (obj, method, desc, ...args) => rt.invokeVirtual(obj, method, desc, args);
const schematics = "/schematics";

function start(args, list = false) {
    const pb = "java/lang/ProcessBuilder", redirect = pb + "$Redirect";
    const command = list ? rt.invokeStatic("java/util/Arrays", "asList", "([Ljava/lang/Object;)Ljava/util/List;", [args]) : args;
    const proc = rt.newInstance(pb, list ? "(Ljava/util/List;)V" : "([Ljava/lang/String;)V", [command]);
    const discard = rt.getStatic(redirect, "DISCARD", "L" + redirect + ";");
    assert.ok(discard);
    for (const method of ["redirectOutput", "redirectError"]) {
        assert.equal(call(proc, method, "(L" + redirect + ";)L" + pb + ";", discard), proc);
    }
    return call(proc, "start", "()Ljava/lang/Process;");
}

test("ProcessBuilder accepts only directory openers and returns an exited process", () => {
    assert.equal(fs.isDirectory(schematics), true);
    for (const name of ["xdg-open", "open", "explorer", "explorer.exe"]) {
        const process = start([name, schematics]);
        assert.deepEqual(opened.splice(0), [schematics]);
        assert.equal(call(process, "exitValue", "()I"), 0);
        assert.equal(call(process, "waitFor", "()I"), 0);
        assert.equal(call(process, "isAlive", "()Z"), 0);
        for (const method of ["getInputStream", "getErrorStream"]) {
            const stream = call(process, method, "()Ljava/io/InputStream;");
            assert.equal(call(stream, "read", "()I"), -1);
        }
        call(call(process, "getOutputStream", "()Ljava/io/OutputStream;"), "close", "()V");
    }
    fs.mkdirs("/schematics/my builds");
    start(["open", "file:///schematics/my%20builds"], true);
    assert.deepEqual(opened.splice(0), ["/schematics/my builds"]);
    const runtime = rt.invokeStatic("java/lang/Runtime", "getRuntime", "()Ljava/lang/Runtime;", []);
    call(runtime, "exec", "([Ljava/lang/String;)Ljava/lang/Process;", ["xdg-open", schematics]);
    assert.deepEqual(opened.splice(0), [schematics]);
    for (const args of [["sh", schematics], ["open", "/missing"], ["open", "file://remote/schematics"],
        ["open", "https://example.org"], ["open", "../schematics"], ["open", schematics, "other"]]) {
        assert.throws(() => start(args), e => e.__cls === "java/io/IOException");
    }
    assert.deepEqual(opened, []);
});

test("Util.OS and Desktop.open route paths, files and local URIs to the same directory", () => {
    const os = rt.invokeStatic("net/minecraft/util/Util", "getPlatform", "()Lnet/minecraft/util/Util$OS;", []);
    call(os, "openPath", "(Ljava/nio/file/Path;)V", path(schematics));
    call(os, "openFile", "(Ljava/io/File;)V", file(schematics));
    call(os, "openUri", "(Ljava/lang/String;)V", "file:///schematics");
    const uri = rt.invokeStatic("java/net/URI", "create", "(Ljava/lang/String;)Ljava/net/URI;", ["file:/schematics"]);
    call(os, "openUri", "(Ljava/net/URI;)V", uri);
    call(os, "openUri", "(Ljava/lang/String;)V", "https://example.org");
    assert.deepEqual(opened.splice(0), Array(4).fill(schematics));
    const desktop = "java/awt/Desktop", action = "Ljava/awt/Desktop$Action;";
    assert.equal(rt.invokeStatic(desktop, "isDesktopSupported", "()Z", []), 1);
    const instance = rt.invokeStatic(desktop, "getDesktop", "()Ljava/awt/Desktop;", []);
    for (const key of ["OPEN", "BROWSE"]) {
        assert.equal(call(instance, "isSupported", "(" + action + ")Z", rt.getStatic(desktop + "$Action", key, action)), +(key === "OPEN"));
    }
    call(instance, "open", "(Ljava/io/File;)V", file(schematics));
    assert.deepEqual(opened.splice(0), [schematics]);
});

test("linked engine installs Desktop and the missing Util.OS overloads without Minecraft stand-ins", () => {
    const {T, opened} = jvm(), cls = "net/minecraft/util/Util$OS";
    const table = {allocs: [], strings: [cls], classes: [[0, -1, 1, 0, [], [], []]]};
    const engine = T.engineMods({side: "client", table, jars: []}), r = engine.runtime;
    engine.attach({x_thread: () => ({})});
    const os = {__cls: cls};
    const file = r.newInstance("java/io/File", "(Ljava/lang/String;)V", [schematics]);
    const path = r.invokeVirtual(file, "toPath", "()Ljava/nio/file/Path;", []);
    const uri = r.invokeVirtual(file, "toURI", "()Ljava/net/URI;", []);
    r.invokeVirtual(os, "openPath", "(Ljava/nio/file/Path;)V", [path]);
    r.invokeVirtual(os, "openFile", "(Ljava/io/File;)V", [file]);
    r.invokeVirtual(os, "openUri", "(Ljava/net/URI;)V", [uri]);
    r.invokeVirtual(os, "openUri", "(Ljava/lang/String;)V", ["file:///schematics"]);
    const desktop = r.invokeStatic("java/awt/Desktop", "getDesktop", "()Ljava/awt/Desktop;", []);
    r.invokeVirtual(desktop, "open", "(Ljava/io/File;)V", [file]);
    assert.deepEqual(opened, Array(5).fill(schematics));
});

test("MaLiLib FileOpener resolves the jail and launches its directory", {skip: !process.env.MALILIB_JAR}, () => {
    const report = T.loadJar("malilib.jar", readFileSync(process.env.MALILIB_JAR), {runtime: rt, deferEntrypoints: true});
    assert.ok(report.ok, JSON.stringify(report.errors));
    const desc = "(Ljava/nio/file/Path;)V";
    const opener = rt.newInstance("fi/dy/masa/malilib/util/file_ops/FileOpener", desc, [path(schematics)]);
    call(opener, "openPath", desc, path(schematics));
    assert.deepEqual(opened.splice(0), [schematics]);
});

function browser() {
    const downloads = [], blobs = new Map();
    class BrowserURL extends URL {
        static createObjectURL(blob) { blobs.set("blob:test", blob); return "blob:test"; }
        static revokeObjectURL(url) { blobs.delete(url); }
    }
    class Element {
        children = [];
        events = {};
        classList = {toggle() {}};
        constructor(tag) { this.tag = tag; }
        set innerHTML(_) { assert.fail("Unsafe markup assignment"); }
        set textContent(s) { this.text = s; this.children = []; }
        get textContent() { return (this.text || "") + this.children.map(c => c.textContent).join(""); }
        get firstChild() { return this.children[0]; }
        setAttribute(k, v) { this[k] = v; }
        appendChild(child) { this.children.push(child); child.parent = this; return child; }
        remove() { this.parent.children.splice(this.parent.children.indexOf(this), 1); }
        addEventListener(name, fn) { (this.events[name] ??= []).push(fn); }
        emit(name, props) {
            const event = {...props, stopPropagation() { this.stopped = true; }, preventDefault() { this.prevented = true; }};
            for (let node = this; node && !event.stopped; node = node.parent) {
                for (const fn of node.events[name] || []) fn(event);
            }
            return event;
        }
        click() {
            if (this.disabled) return;
            this.clicked = true;
            if (this.tag === "a") downloads.push([this.download, blobs.get(this.href)]);
            this.emit("click");
        }
        focus() { doc.activeElement = this; }
        showModal() { this.open = true; }
        close() { this.open = false; }
        find(key) {
            if (this.tag === key || this.text === key || this.id === key || this.role === key) return this;
            for (const child of this.children) { const found = child.find(key); if (found) return found; }
        }
    }
    const doc = {createElement: tag => new Element(tag), addEventListener() {}, querySelector() {},
        pointerLockElement: {}, exitPointerLock() { this.pointerLockElement = null; }};
    const page = vm.createContext({document: doc, URL: BrowserURL, URLSearchParams, Blob, performance,
        TextEncoder, TextDecoder, atob, btoa, console: {info() {}}, location: new URL("file:///webcraft.html"),
        setTimeout: fn => fn(), addEventListener() {}, confirm: () => true, __minecraftUnloadArmed: true});
    page.window = page;
    vm.runInContext(source("shell"), page);
    doc.body = new Element("body");
    return {page, doc, web: page.MinecraftWeb, downloads, find: key => doc.body.find(key)};
}

test("directory manager confines picker and dropped files, downloads exact bytes and flushes changes", async () => {
    const {page, web, doc, downloads, find} = browser();
    vm.runInContext(source("jvm-bridge"), page);
    const vfs = page.EaglerJvmBridge.fs;
    const folders = new Set(["/"]);
    vfs.attachEngine({
        kind: p => folders.has(p) ? 2 : fs.isFile(p) ? 1 : 0,
        mkdirs(p) { folders.add(p); fs.mkdirs(p); return 1; },
        list: p => fs.list(p), size: p => fs.size(p), read: p => fs.readBytes(p),
        write: (p, data) => +fs.writeBytes(p, data), remove: p => +fs.deleteEntry(p)
    });
    let saves = 0;
    web.bindVfs(null, null, null, null, null, () => saves++);
    assert.ok(folders.has(schematics));
    vfs.mkdirs("/schematics/houses");
    vfs.writeBytes("/schematics/a.schem", [128, 1, 255]);
    for (const p of [null, "", "../schematics", "/missing", "/schematics/a.schem", "https://example.org"]) {
        assert.equal(web.openVfsDirectory(p), false);
    }
    assert.equal(web.openVfsDirectory("/schematics/./"), true);
    assert.equal(doc.pointerLockElement, null);
    assert.equal(find("tc-files-path").textContent, schematics);
    assert.ok(find("3 B"));
    find("Download").click();
    assert.equal(downloads[0][0], "a.schem");
    assert.deepEqual([...new Uint8Array(await downloads[0][1].arrayBuffer())], [128, 1, 255]);
    find("Delete").click();
    assert.equal(vfs.isFile("/schematics/a.schem"), false);
    assert.equal(find("a.schem"), undefined);
    find("houses/").click();
    assert.equal(find("tc-files-path").textContent, "/schematics/houses");
    const upload = (name, ...data) => ({name, async arrayBuffer() { return Uint8Array.from(data).buffer; }});
    const picker = find("input");
    find("Upload Files").click();
    assert.ok(picker.clicked);
    assert.ok(Object.hasOwn(picker, "multiple"));
    picker.files = [upload("../../outside.schem", 0, 254), upload("..\\<test>.litematic", 2)];
    picker.emit("change");
    await new Promise(setImmediate);
    assert.equal(find("status").textContent, "Uploaded 2 files");
    assert.ok(find("<test>.litematic"));
    assert.deepEqual([...vfs.readBytes("/schematics/houses/outside.schem")], [0, 254]);
    assert.equal(vfs.exists("/outside.schem"), false);
    assert.equal(vfs.exists("/schematics/<test>.litematic"), false);
    find("Upload Files").focus();
    const event = find("or drop files here").emit("drop", {dataTransfer: {files: [
        upload("castle.schematic", 7), upload("..", 1), upload("auth-vault", 1)
    ]}});
    assert.ok(event.stopped && event.prevented);
    assert.notEqual(doc.activeElement, find("Upload Files"), "focus must leave Upload before it is disabled");
    await new Promise(setImmediate);
    assert.ok(find("castle.schematic"));
    assert.deepEqual([...vfs.readBytes("/schematics/houses/castle.schematic")], [7]);
    assert.equal(saves, 3);
    find(".. Up").click();
    find(".. Up").click();
    assert.ok(find(".. Up").disabled);
    assert.equal(find("tc-files-path").textContent, "/");
    assert.ok(picker.emit("input").stopped);
    assert.equal(find("dialog").tabindex, "-1");
    assert.ok(doc.activeElement.emit("keydown", {key: "Escape"}).stopped);
    assert.equal(find("dialog"), undefined);
    assert.equal(page.__minecraftUnloadArmed, true);
    delete page.document;
    assert.equal(web.openVfsDirectory(schematics), false);
});

test("bridge input isolation blocks key events while #tc-files is open", () => {
    const src = source("jvm-bridge");
    const m = src.match(/function isDirectoryEvent\(ev\)\{[\s\S]*?\nreturn false;\}/);
    assert.ok(m, "isDirectoryEvent definition must exist");
    const fn = new Function("document", m[0] + ";return isDirectoryEvent;");
    const closedDoc = {getElementById: () => ({open: false})};
    const openDoc = {getElementById: () => ({open: true})};
    const bodyEv = {target: {closest: () => null}};
    assert.equal(fn(closedDoc)(bodyEv), false);
    assert.equal(fn(openDoc)(bodyEv), true);
    assert.equal(fn(closedDoc)({target: {closest: s => s === "#tc-files"}}), true);
});

test("vanilla can open a tracked directory without loading the mod engine", () => {
    const {web, find} = browser();
    web.bindVfs(p => p === "/resourcepacks" ? -2 : 12, () => "pack.zip");
    assert.equal(web.openVfsDirectory("/resourcepacks"), true);
    assert.ok(find("pack.zip"));
    find("Close").click();
    assert.equal(find("dialog"), undefined);
});
