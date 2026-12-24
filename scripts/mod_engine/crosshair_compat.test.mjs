import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";

const translatorSrc = readFileSync(
    new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url),
    "utf8"
);

function makeRuntime() {
    const ctx = vm.createContext({
        console, TextEncoder, TextDecoder, performance, URL, setTimeout, clearTimeout, atob, btoa,
        Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array,
        BigInt64Array, ArrayBuffer, DataView
    });
    ctx.self = ctx.window = ctx.globalThis = ctx;
    vm.runInContext(translatorSrc, ctx);
    return {ctx, T: ctx.EaglerJvmTranslator, rt: ctx.EaglerJvmTranslator.createRuntime()};
}

function buildClassFile({thisName, superName = "java/lang/Object", classAnns = [], methods = []}) {
    const cp = [];
    const utf8Map = new Map();
    const clsMap = new Map();
    const u2 = (n) => [(n >> 8) & 255, n & 255];
    const u4 = (n) => [(n >>> 24) & 255, (n >>> 16) & 255, (n >>> 8) & 255, n & 255];
    const addUtf8 = (s) => {
        if (utf8Map.has(s)) return utf8Map.get(s);
        const enc = new TextEncoder().encode(s);
        cp.push(new Uint8Array([1, ...u2(enc.length), ...enc]));
        const idx = cp.length;
        utf8Map.set(s, idx);
        return idx;
    };
    const addClass = (name) => {
        if (clsMap.has(name)) return clsMap.get(name);
        const ni = addUtf8(name);
        cp.push(new Uint8Array([7, ...u2(ni)]));
        const idx = cp.length;
        clsMap.set(name, idx);
        return idx;
    };
    const encodeElemVal = (v) => {
        if (v.kind === "s") return [115, ...u2(addUtf8(v.value))];
        if (v.kind === "c") return [99, ...u2(addUtf8(v.value))];
        if (v.kind === "[") {
            const items = [];
            for (const el of v.values) items.push(...encodeElemVal(el));
            return [91, ...u2(v.values.length), ...items];
        }
        throw new Error("Unsupported elem kind: " + v.kind);
    };
    const encodeAnnsAttr = (attrName, anns) => {
        if (!anns || anns.length === 0) return [];
        const body = [...u2(anns.length)];
        for (const a of anns) {
            body.push(...u2(addUtf8(a.type)), ...u2(a.pairs.length));
            for (const [k, v] of a.pairs) {
                body.push(...u2(addUtf8(k)), ...encodeElemVal(v));
            }
        }
        return [...u2(addUtf8(attrName)), ...u4(body.length), ...body];
    };

    const thisIdx = addClass(thisName);
    const superIdx = addClass(superName);
    const methodBytes = [];
    for (const m of methods) {
        const nameIdx = addUtf8(m.name);
        const descIdx = addUtf8(m.desc || "()V");
        const vis = encodeAnnsAttr("RuntimeVisibleAnnotations", m.visAnns || []);
        const inv = encodeAnnsAttr("RuntimeInvisibleAnnotations", m.invAnns || []);
        const attrCount = (vis.length ? 1 : 0) + (inv.length ? 1 : 0);
        methodBytes.push(...u2(m.access || 0x0001), ...u2(nameIdx), ...u2(descIdx), ...u2(attrCount), ...vis, ...inv);
    }
    const clsVis = encodeAnnsAttr("RuntimeVisibleAnnotations", classAnns.filter((a) => a.visible));
    const clsInv = encodeAnnsAttr("RuntimeInvisibleAnnotations", classAnns.filter((a) => !a.visible));
    const clsAttrCount = (clsVis.length ? 1 : 0) + (clsInv.length ? 1 : 0);

    const out = [
        0xCA, 0xFE, 0xBA, 0xBE,
        0, 0, 0, 61,
        ...u2(cp.length + 1),
    ];
    for (const entry of cp) out.push(...entry);
    out.push(
        ...u2(0x0021),
        ...u2(thisIdx),
        ...u2(superIdx),
        ...u2(0), // interfaces
        ...u2(0), // fields
        ...u2(methods.length),
        ...methodBytes,
        ...u2(clsAttrCount),
        ...clsVis,
        ...clsInv,
    );
    return new Uint8Array(out);
}

test("MemoryCacheImageOutputStream and ImageIO.write(..., ImageOutputStream) round-trip PNGs", () => {
    const {rt} = makeRuntime();
    const img = rt.newInstance("java/awt/image/BufferedImage", "(III)V", [4, 4, 2]);
    // Set distinct ARGB pixels: opaque magenta, semi-transparent green, opaque cyan, transparent
    rt.invokeVirtual(img, "setRGB", "(III)V", [0, 0, 0xFFFF00FF | 0]);
    rt.invokeVirtual(img, "setRGB", "(III)V", [1, 0, 0x8000FF00 | 0]);
    rt.invokeVirtual(img, "setRGB", "(III)V", [2, 1, 0xFF00FFFF | 0]);
    rt.invokeVirtual(img, "setRGB", "(III)V", [3, 3, 0x00000000 | 0]);

    const baos = rt.newInstance("java/io/ByteArrayOutputStream", "()V", []);
    const ios = rt.newInstance(
        "javax/imageio/stream/MemoryCacheImageOutputStream",
        "(Ljava/io/OutputStream;)V",
        [baos]
    );
    assert.equal(rt.isInstanceOf(ios, "javax/imageio/stream/ImageOutputStream"), true);
    assert.equal(rt.isInstanceOf(ios, "java/io/Closeable"), true);
    assert.equal(rt.isInstanceOf(ios, "java/lang/AutoCloseable"), true);

    const ok = rt.invokeStatic(
        "javax/imageio/ImageIO",
        "write",
        "(Ljava/awt/image/RenderedImage;Ljava/lang/String;Ljavax/imageio/stream/ImageOutputStream;)Z",
        [img, "png", ios]
    );
    assert.equal(ok, 1);

    // Close flushes buffered bytes to ByteArrayOutputStream and is idempotent.
    rt.invokeInterface(ios, "java/io/Closeable", "close", "()V", []);
    rt.invokeInterface(ios, "java/io/Closeable", "close", "()V", []);

    // Writing after close throws IOException.
    assert.throws(() => {
        rt.invokeInterface(ios, "javax/imageio/stream/ImageOutputStream", "write", "(I)V", [0]);
    });

    const pngBytes = rt.invokeVirtual(baos, "toByteArray", "()[B", []);
    assert.ok(pngBytes && pngBytes.length > 16);
    assert.equal(pngBytes[0] & 0xFF, 0x89);
    assert.equal(pngBytes[1] & 0xFF, 0x50);
    assert.equal(pngBytes[2] & 0xFF, 0x4E);
    assert.equal(pngBytes[3] & 0xFF, 0x47);

    // Decode back via MemoryCacheImageInputStream + ImageIO.read(ImageInputStream)
    const bais = rt.newInstance("java/io/ByteArrayInputStream", "([B)V", [pngBytes]);
    const iis = rt.newInstance("javax/imageio/stream/MemoryCacheImageInputStream", "(Ljava/io/InputStream;)V", [bais]);
    const decoded = rt.invokeStatic(
        "javax/imageio/ImageIO",
        "read",
        "(Ljavax/imageio/stream/ImageInputStream;)Ljava/awt/image/BufferedImage;",
        [iis]
    );
    assert.ok(decoded);
    assert.equal(rt.invokeVirtual(decoded, "getWidth", "()I", []), 4);
    assert.equal(rt.invokeVirtual(decoded, "getHeight", "()I", []), 4);
    assert.equal(rt.invokeVirtual(decoded, "getRGB", "(II)I", [0, 0]) | 0, 0xFFFF00FF | 0);
    assert.equal(rt.invokeVirtual(decoded, "getRGB", "(II)I", [1, 0]) | 0, 0x8000FF00 | 0);
    assert.equal(rt.invokeVirtual(decoded, "getRGB", "(II)I", [2, 1]) | 0, 0xFF00FFFF | 0);
    assert.equal(rt.invokeVirtual(decoded, "getRGB", "(II)I", [3, 3]) | 0, 0);

    // ImageIO.createImageOutputStream(OutputStream) produces identical output.
    const baos2 = rt.newInstance("java/io/ByteArrayOutputStream", "()V", []);
    const ios2 = rt.invokeStatic(
        "javax/imageio/ImageIO",
        "createImageOutputStream",
        "(Ljava/lang/Object;)Ljavax/imageio/stream/ImageOutputStream;",
        [baos2]
    );
    assert.ok(ios2);
    assert.equal(rt.invokeStatic(
        "javax/imageio/ImageIO",
        "write",
        "(Ljava/awt/image/RenderedImage;Ljava/lang/String;Ljavax/imageio/stream/ImageOutputStream;)Z",
        [img, "png", ios2]
    ), 1);
    rt.invokeInterface(ios2, "javax/imageio/stream/ImageOutputStream", "close", "()V", []);
    const pngBytes2 = rt.invokeVirtual(baos2, "toByteArray", "()[B", []);
    assert.deepEqual(Array.from(pngBytes2), Array.from(pngBytes));

    // Null arguments throw IllegalArgumentException per ImageIO spec.
    assert.throws(() => {
        rt.invokeStatic(
            "javax/imageio/ImageIO",
            "write",
            "(Ljava/awt/image/RenderedImage;Ljava/lang/String;Ljavax/imageio/stream/ImageOutputStream;)Z",
            [null, "png", ios]
        );
    });
});

test("remapMixinRenderExtractTargets rewrites stale 26.3 render* targets to extract* safely", () => {
    const ctx = vm.createContext({
        console, TextEncoder, TextDecoder, performance, URL, setTimeout, clearTimeout, atob, btoa,
        Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array, Uint32Array, Float32Array, Float64Array,
        BigInt64Array, ArrayBuffer, DataView
    });
    ctx.self = ctx.window = ctx.globalThis = ctx;

    // Hook into createEngineMixins to expose remapMixinRenderExtractTargets against synthetic target bytecode.
    const instrumented = translatorSrc.replace(
        "function createEngineMixins(rt,o){",
        "globalThis.__makeRemapper=function(targetMap){const EM={classBytes(n){return targetMap.get(n)||null;},officialBytes(){return null;}};const portOf=function(){return null;};const WEB_UI_NO_OFFICIAL_FALLBACK=new Set();const targetInspectCache=new Map();" +
        "const COMPAT_INJECTOR_ANNS=new Set(['Lorg/spongepowered/asm/mixin/injection/Inject;','Lorg/spongepowered/asm/mixin/injection/Redirect;','Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;']);" +
        translatorSrc.slice(
            translatorSrc.indexOf("function inspectTargetClass(targetInternal){"),
            translatorSrc.indexOf("function stripMethodAnnotationsBinary(")
        ) +
        translatorSrc.slice(
            translatorSrc.indexOf("function remapMixinRenderExtractTargets(mxName,buf){"),
            translatorSrc.indexOf("/** A class file as it is before mixins.")
        ) +
        "return remapMixinRenderExtractTargets;}; function createEngineMixins(rt,o){"
    );
    vm.runInContext(instrumented, ctx);
    const T = ctx.EaglerJvmTranslator;

    const hudTarget = buildClassFile({
        thisName: "net/minecraft/client/gui/Hud",
        methods: [
            {name: "extractVignette", desc: "(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/world/entity/Entity;)V"},
            {name: "extractCrosshair", desc: "(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V"},
            {name: "renderExisting", desc: "()V"},
            {name: "extractExisting", desc: "()V"},
        ],
    });
    const nonMcTarget = buildClassFile({
        thisName: "com/example/CustomWidget",
        methods: [{name: "extractVignette", desc: "()V"}],
    });
    const remapper = ctx.__makeRemapper(new Map([
        ["net/minecraft/client/gui/Hud", hudTarget],
        ["com/example/CustomWidget", nonMcTarget],
    ]));

    // 1. Mixin targeting Hud: renderVignette -> extractVignette, array [renderCrosshair, renderExisting] -> [extractCrosshair, renderExisting],
    //    and owner+descriptor form Lnet/minecraft/client/gui/Hud;renderVignette(...) -> extractVignette(...).
    const guiMixin = buildClassFile({
        thisName: "com/example/customcrosshair/mixin/GuiMixin",
        classAnns: [{
            visible: false,
            type: "Lorg/spongepowered/asm/mixin/Mixin;",
            pairs: [["value", {kind: "[", values: [{kind: "c", value: "Lnet/minecraft/client/gui/Hud;"}]}]],
        }],
        methods: [
            {
                name: "hideVignetteForGallery",
                desc: "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                visAnns: [{
                    type: "Lorg/spongepowered/asm/mixin/injection/Inject;",
                    pairs: [["method", {kind: "[", values: [{kind: "s", value: "renderVignette"}]}]],
                }],
            },
            {
                name: "mixedTargets",
                desc: "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                visAnns: [{
                    type: "Lorg/spongepowered/asm/mixin/injection/Inject;",
                    pairs: [["method", {
                        kind: "[",
                        values: [
                            {kind: "s", value: "renderCrosshair"},
                            {kind: "s", value: "renderExisting"},
                            {kind: "s", value: "Lnet/minecraft/client/gui/Hud;renderVignette(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/world/entity/Entity;)V"},
                        ],
                    }]],
                }],
            },
        ],
    });

    const out = remapper("com/example/customcrosshair/mixin/GuiMixin", guiMixin);
    assert.notEqual(out, guiMixin);
    const parsed = T.parseClass(out);
    const m0 = parsed.methods.find((m) => m.name === "hideVignetteForGallery");
    assert.deepEqual(Array.from(m0.annotations[0].values.method), ["extractVignette"]);
    const m1 = parsed.methods.find((m) => m.name === "mixedTargets");
    assert.deepEqual(Array.from(m1.annotations[0].values.method), [
        "extractCrosshair",
        "renderExisting",
        "Lnet/minecraft/client/gui/Hud;extractVignette(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/world/entity/Entity;)V",
    ]);

    // 2. Non-net/minecraft/client/ target is never rewritten.
    const nonMcMixin = buildClassFile({
        thisName: "com/example/OtherMixin",
        classAnns: [{
            visible: false,
            type: "Lorg/spongepowered/asm/mixin/Mixin;",
            pairs: [["value", {kind: "[", values: [{kind: "c", value: "Lcom/example/CustomWidget;"}]}]],
        }],
        methods: [{
            name: "hook",
            desc: "()V",
            visAnns: [{
                type: "Lorg/spongepowered/asm/mixin/injection/Inject;",
                pairs: [["method", {kind: "[", values: [{kind: "s", value: "renderVignette"}]}]],
            }],
        }],
    });
    const outNonMc = remapper("com/example/OtherMixin", nonMcMixin);
    assert.equal(outNonMc, nonMcMixin);
});
