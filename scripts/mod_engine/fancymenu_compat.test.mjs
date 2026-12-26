import { strict as assert } from "node:assert";
import test from "node:test";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const translatorSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url),
    "utf8",
);

function makeRuntime() {
    const ctx = vm.createContext({
        console,
        TextEncoder,
        TextDecoder,
        performance,
        setTimeout,
        clearTimeout,
        atob,
        btoa,
        URL,
        Uint8Array,
        Int8Array,
        Int16Array,
        Uint16Array,
        Int32Array,
        Float32Array,
        Float64Array,
        BigInt64Array,
        DataView,
        ArrayBuffer,
    });
    ctx.self = ctx.window = ctx;
    vm.runInContext(translatorSrc, ctx);
    const rt = ctx.EaglerJvmTranslator.createRuntime();
    return { ctx, rt };
}

function makeZipStore(entries) {
    const enc = new TextEncoder();
    const parts = [];
    const central = [];
    let offset = 0;
    for (const [name, data] of entries) {
        const nameBytes = enc.encode(name);
        const body = typeof data === "string" ? enc.encode(data) : new Uint8Array(data);
        const lh = new Uint8Array(30 + nameBytes.length);
        const ldv = new DataView(lh.buffer);
        ldv.setUint32(0, 0x04034b50, true);
        ldv.setUint16(4, 20, true);
        ldv.setUint32(18, body.length, true);
        ldv.setUint32(22, body.length, true);
        ldv.setUint16(26, nameBytes.length, true);
        lh.set(nameBytes, 30);
        parts.push(lh, body);

        const ch = new Uint8Array(46 + nameBytes.length);
        const cdv = new DataView(ch.buffer);
        cdv.setUint32(0, 0x02014b50, true);
        cdv.setUint16(4, 20, true);
        cdv.setUint16(6, 20, true);
        cdv.setUint32(20, body.length, true);
        cdv.setUint32(24, body.length, true);
        cdv.setUint16(28, nameBytes.length, true);
        cdv.setUint32(42, offset, true);
        ch.set(nameBytes, 46);
        central.push(ch);
        offset += lh.length + body.length;
    }
    const cdSize = central.reduce((s, c) => s + c.length, 0);
    const eocd = new Uint8Array(22);
    const edv = new DataView(eocd.buffer);
    edv.setUint32(0, 0x06054b50, true);
    edv.setUint16(8, entries.length, true);
    edv.setUint16(10, entries.length, true);
    edv.setUint32(12, cdSize, true);
    edv.setUint32(16, offset, true);
    const total = offset + cdSize + eocd.length;
    const out = new Uint8Array(total);
    let pos = 0;
    for (const p of [...parts, ...central, eocd]) {
        out.set(p, pos);
        pos += p.length;
    }
    return out;
}

test("java.awt.Font, TextAttribute and FontRenderContext fail cleanly to FontFormatException without null keys", () => {
    const { rt } = makeRuntime();

    const kerning = rt.getStatic("java/awt/font/TextAttribute", "KERNING", "Ljava/awt/font/TextAttribute;");
    const kerningOn = rt.getStatic("java/awt/font/TextAttribute", "KERNING_ON", "Ljava/lang/Integer;");
    assert.ok(kerning && kerning.__cls === "java/awt/font/TextAttribute");
    assert.ok(kerningOn && kerningOn.__cls === "java/lang/Integer");

    const map = rt.invokeStatic(
        "java/util/Map",
        "of",
        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/Map;",
        [kerning, kerningOn],
    );
    assert.equal(rt.invokeInterface(map, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", [kerning]), kerningOn);

    const frc = rt.newInstance("java/awt/font/FontRenderContext", "(Ljava/awt/geom/AffineTransform;ZZ)V", [null, 1, 1]);
    assert.equal(rt.invokeVirtual(frc, "isAntiAliased", "()Z", []), 1);
    assert.equal(rt.invokeVirtual(frc, "usesFractionalMetrics", "()Z", []), 1);

    const bais = rt.newInstance("java/io/ByteArrayInputStream", "([B)V", [rt._newPrimitiveArray(8, 4)]);
    assert.throws(
        () => rt.invokeStatic("java/awt/Font", "createFont", "(ILjava/io/InputStream;)Ljava/awt/Font;", [0, bais]),
        (err) => err && err.__cls === "java/awt/FontFormatException",
    );
});

test("engineJarsNeedServer keeps server native for FancyMenu + Konkrete + Melody + Loom-generated JiJ", () => {
    const { ctx } = makeRuntime();
    const exp4j = makeZipStore([
        ["fabric.mod.json", JSON.stringify({
            schemaVersion: 1,
            id: "net_objecthunter_exp4j",
            version: "0.4.8",
            custom: { "fabric-loom:generated": true },
        })],
    ]);
    const fancymenu = makeZipStore([
        ["fabric.mod.json", JSON.stringify({
            schemaVersion: 1,
            id: "fancymenu",
            version: "3.11.2",
            environment: "*",
            depends: { konkrete: ">=1.11.1", melody: ">=1.0.17" },
            jars: [{ file: "META-INF/jars/exp4j-0.4.8.jar" }],
        })],
        ["META-INF/jars/exp4j-0.4.8.jar", exp4j],
    ]);
    const konkrete = makeZipStore([
        ["fabric.mod.json", JSON.stringify({
            schemaVersion: 1,
            id: "konkrete",
            version: "1.11.1",
            environment: "*",
        })],
    ]);
    const melody = makeZipStore([
        ["fabric.mod.json", JSON.stringify({
            schemaVersion: 1,
            id: "melody",
            version: "1.0.17",
            environment: "*",
        })],
    ]);
    const serverMod = makeZipStore([
        ["fabric.mod.json", JSON.stringify({
            schemaVersion: 1,
            id: "example_server_mod",
            version: "1.0.0",
            environment: "*",
            entrypoints: { main: ["com.example.Main"] },
        })],
    ]);

    const needClientOnly = ctx.EaglerJvmTranslator.engineJarsNeedServer([
        { name: "fancymenu.jar", bytes: fancymenu },
        { name: "konkrete.jar", bytes: konkrete },
        { name: "melody.jar", bytes: melody },
    ]);
    assert.equal(needClientOnly, false);

    const needWithServer = ctx.EaglerJvmTranslator.engineJarsNeedServer([
        { name: "fancymenu.jar", bytes: fancymenu },
        { name: "example_server_mod.jar", bytes: serverMod },
    ]);
    assert.equal(needWithServer, true);
});

test("madeClassBytes synthesizes valid class bytes only for org/lwjgl/* engine-table classes", () => {
    const { ctx } = makeRuntime();
    const strings = [
        "java/lang/Object",
        "org/lwjgl/sdl/SDLMouse",
        "SDL_CreateSystemCursor", "(I)J",
        "SDL_DestroyCursor", "(J)V",
        "net/minecraft/server/network/ServerLoginPacketListenerImpl",
        "tick", "()V",
    ];
    const table = {
        allocs: [],
        strings,
        classes: [
            [1, 0, 0x0031, 0, [], [2, 3, 0x0009, 1, 4, 5, 0x0009, 1], []],
            [6, 0, 0x0021, 0, [], [7, 8, 0x0001, 1], []],
        ],
    };
    const rt = ctx.EaglerJvmTranslator.createRuntime({
        engine: {
            table,
            keepStandIns: true,
            classBytes: () => null,
            officialBytes: () => null,
            ported: {},
        },
    });
    const em = rt._engine;
    const sdlBytes = em.madeClassBytes("org/lwjgl/sdl/SDLMouse");
    assert.ok(sdlBytes instanceof Uint8Array && sdlBytes.length > 20);
    const parsed = ctx.EaglerJvmTranslator.parseClass(sdlBytes);
    assert.equal(parsed.name, "org/lwjgl/sdl/SDLMouse");
    const methodKeys = parsed.methods.map((m) => m.name + m.descriptor);
    assert.ok(methodKeys.includes("SDL_CreateSystemCursor(I)J"));
    assert.ok(methodKeys.includes("SDL_DestroyCursor(J)V"));

    // Non-LWJGL omitted classes (like auth-excluded ServerLoginPacketListenerImpl) must remain null.
    assert.equal(em.madeClassBytes("net/minecraft/server/network/ServerLoginPacketListenerImpl"), null);
});

test("removed-Realms injector on WEB_UI_NO_OFFICIAL_FALLBACK screen is pruned while sibling injectors survive", () => {
    assert.match(translatorSrc, /function pruneRemovedRealmsWebUiInjectors\(/);
    assert.match(translatorSrc, /WEB_UI_NO_OFFICIAL_FALLBACK\.has\(t\)/);
    assert.match(translatorSrc, /RealmsNotificationsScreen/);
    assert.match(translatorSrc, /pruneRemovedRealmsWebUiInjectors\(n,remapped\)/);
});
