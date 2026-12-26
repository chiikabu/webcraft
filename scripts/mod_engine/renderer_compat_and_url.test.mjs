import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, "..", "..");
const translatorSource = fs.readFileSync(
    path.join(repo, "target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js"),
    "utf8",
);
const bridgeSource = fs.readFileSync(
    path.join(repo, "target_teavm_263/wasm-gc/minecraft-web-jvm-bridge.js"),
    "utf8",
);

function makeEngineRt() {
    const ctx = vm.createContext({
        console: { log() {}, info() {}, warn() {}, error() {}, debug() {} },
        TextEncoder, TextDecoder, performance, setTimeout, clearTimeout,
        atob: s => Buffer.from(s, "base64").toString("binary"),
        btoa: s => Buffer.from(s, "binary").toString("base64"),
        URL,
    });
    ctx.window = ctx.self = ctx.globalThis = ctx;
    new vm.Script(translatorSource).runInContext(ctx);
    new vm.Script(bridgeSource).runInContext(ctx);
    return ctx.EaglerJvmTranslator.engineMods({
        side: "client",
        table: { allocs: [], strings: [], classes: [] },
        jars: [],
    }).runtime;
}

const ER = "net/minecraft/client/renderer/entity/EntityRenderer";
const ERS = "net/minecraft/client/renderer/entity/state/EntityRenderState";
const LER = "net/minecraft/client/renderer/entity/LivingEntityRenderer";
const LRS = "net/minecraft/client/renderer/entity/state/LivingEntityRenderState";
const MR = "net/minecraft/client/renderer/entity/MobRenderer";
const BER = "net/minecraft/client/renderer/blockentity/BlockEntityRenderer";
const BERS = "net/minecraft/client/renderer/blockentity/state/BlockEntityRenderState";
const EM = "net/minecraft/client/model/EntityModel";

test("26.3 EntityRenderer subclass inheriting custom RenderState is not shadowed by 1.20 compat shim", () => {
    const rt = makeEngineRt();
    rt.registerNativeClass(ER, { engine: true, methods: {
        ["extractRenderState(Lnet/minecraft/world/entity/Entity;L" + ERS + ";F)V"]() {},
    } });
    rt.registerNativeClass(ERS, { engine: true, methods: { "<init>()V"() {} } });

    const customState = "com/example/IafMobRenderer$State";
    rt.defineClass({
        name: customState,
        superName: ERS,
        interfaces: [],
        accessFlags: 1,
        fields: [],
        cp: [],
        methods: [{ name: "<init>", descriptor: "()V", accessFlags: 1 }],
    });

    const baseRen = "com/example/IafMobRenderer";
    const baseCls = rt.defineClass({
        name: baseRen,
        superName: ER,
        interfaces: [],
        accessFlags: 0x0401, // public abstract
        fields: [],
        cp: [],
        methods: [
            { name: "createRenderState", descriptor: "()L" + customState + ";", accessFlags: 1 },
            { name: "createRenderState", descriptor: "()L" + ERS + ";", accessFlags: 0x1041 },
            { name: "extractRenderState", descriptor: "(Lnet/minecraft/world/entity/Entity;L" + ERS + ";F)V", accessFlags: 1 },
            { name: "getTextureLocation", descriptor: "(Lnet/minecraft/world/entity/LivingEntity;)Lnet/minecraft/resources/Identifier;", accessFlags: 0x0401 },
            { name: "submit", descriptor: "(L" + customState + ";Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V", accessFlags: 1 },
        ],
    });
    const mkCustom = () => ({ __cls: customState });
    baseCls.methods["createRenderState()L" + customState + ";"] = mkCustom;
    baseCls.methods["createRenderState()L" + ERS + ";"] = mkCustom;

    const dragonRen = "com/example/RenderDragonBase";
    const dragonCls = rt.defineClass({
        name: dragonRen,
        superName: baseRen,
        interfaces: [],
        accessFlags: 1,
        fields: [],
        cp: [],
        methods: [
            { name: "getTextureLocation", descriptor: "(Lcom/example/EntityDragonBase;)Lnet/minecraft/resources/Identifier;", accessFlags: 1 },
        ],
    });

    assert.equal(
        dragonCls.methodDefs["createRenderState()L" + ERS + ";"],
        undefined,
        "26.3 subclass must not get synthetic createRenderState()LEntityRenderState; shadowing its superclass",
    );
    const state = rt.invokeVirtual({ __cls: dragonRen }, "createRenderState", "()L" + ERS + ";", []);
    assert.equal(state.__cls, customState);
});

test("genuine 1.20 MobRenderer and multi-level EntityRenderer subclasses still receive compat shims", () => {
    const rt = makeEngineRt();
    rt.registerNativeClass(ER, { engine: true, methods: {
        ["extractRenderState(Lnet/minecraft/world/entity/Entity;L" + ERS + ";F)V"]() {},
    } });
    rt.registerNativeClass(LER, { engine: true, superName: ER, methods: {
        ["extractRenderState(Lnet/minecraft/world/entity/LivingEntity;L" + LRS + ";F)V"]() {},
    } });
    rt.registerNativeClass(MR, { engine: true, superName: LER, methods: {} });
    rt.registerNativeClass(ERS, { engine: true, methods: { "<init>()V"() {} } });
    rt.registerNativeClass(LRS, { engine: true, superName: ERS, methods: { "<init>()V"() {} } });

    const legacyMobRen = "com/legacy/OldMobRenderer";
    const legacyMobCls = rt.defineClass({
        name: legacyMobRen,
        superName: MR,
        interfaces: [],
        accessFlags: 1,
        fields: [],
        cp: [],
        methods: [
            { name: "getTextureLocation", descriptor: "(Lcom/legacy/OldMob;)Lnet/minecraft/resources/Identifier;", accessFlags: 1 },
        ],
    });
    assert.ok(legacyMobCls.methodDefs["createRenderState()L" + LRS + ";"]);
    const lrs = rt.invokeVirtual({ __cls: legacyMobRen }, "createRenderState", "()L" + ERS + ";", []);
    assert.equal(lrs.__cls, LRS);

    const legacyBase = "com/legacy/BaseOldEntityRenderer";
    rt.defineClass({
        name: legacyBase,
        superName: ER,
        interfaces: [],
        accessFlags: 0x0401,
        fields: [],
        cp: [],
        methods: [
            { name: "getTextureLocation", descriptor: "(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/resources/Identifier;", accessFlags: 1 },
        ],
    });
    const legacyChild = "com/legacy/ChildOldEntityRenderer";
    const childCls = rt.defineClass({
        name: legacyChild,
        superName: legacyBase,
        interfaces: [],
        accessFlags: 1,
        fields: [],
        cp: [],
        methods: [
            { name: "render", descriptor: "(Lnet/minecraft/world/entity/Entity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V", accessFlags: 1 },
        ],
    });
    const subKey = "submit(L" + ERS + ";Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V";
    assert.ok(childCls.methodDefs[subKey], "legacy child adding 1.20 render() must still receive submit() bridge");
});

test("26.3 BlockEntityRenderer subclass inheriting custom RenderState is not shadowed by 1.20 compat shim", () => {
    const rt = makeEngineRt();
    rt.registerNativeClass(BER, { engine: true, isInterface: true, methods: {} });
    rt.registerNativeClass(BERS, { engine: true, methods: { "<init>()V"() {} } });

    const customBeState = "com/example/BaseBeRenderer$State";
    const baseBe = "com/example/BaseBeRenderer";
    const baseCls = rt.defineClass({
        name: baseBe,
        superName: "java/lang/Object",
        interfaces: [BER],
        accessFlags: 0x0401,
        fields: [],
        cp: [],
        methods: [
            { name: "createRenderState", descriptor: "()L" + customBeState + ";", accessFlags: 1 },
            { name: "createRenderState", descriptor: "()L" + BERS + ";", accessFlags: 0x1041 },
        ],
    });
    baseCls.methods["createRenderState()L" + BERS + ";"] = () => ({ __cls: customBeState });

    const childBe = "com/example/ChildBeRenderer";
    const childCls = rt.defineClass({
        name: childBe,
        superName: baseBe,
        interfaces: [],
        accessFlags: 1,
        fields: [],
        cp: [],
        methods: [
            { name: "render", descriptor: "(Lcom/example/MyBe;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V", accessFlags: 1 },
        ],
    });
    assert.equal(childCls.methodDefs["createRenderState()L" + BERS + ";"], undefined);
    const st = rt.invokeVirtual({ __cls: childBe }, "createRenderState", "()L" + BERS + ";", []);
    assert.equal(st.__cls, customBeState);
});

test("26.3 EntityModel subclass inheriting setupAnim(EntityRenderState) is not shadowed by 1.20 setupAnim shim", () => {
    const rt = makeEngineRt();
    rt.registerNativeClass(EM, { engine: true, methods: {} });

    const baseModel = "com/example/BasicEntityModel";
    const baseCls = rt.defineClass({
        name: baseModel,
        superName: EM,
        interfaces: [],
        accessFlags: 0x0401,
        fields: [],
        cp: [],
        methods: [
            { name: "setupAnim", descriptor: "(L" + ERS + ";)V", accessFlags: 1 },
            { name: "setupAnim", descriptor: "(Ljava/lang/Object;)V", accessFlags: 0x1041 },
            { name: "setupAnim", descriptor: "(Lnet/minecraft/world/entity/Entity;FFFFF)V", accessFlags: 0x0401 },
        ],
    });
    let calledBase = 0;
    baseCls.methods["setupAnim(L" + ERS + ";)V"] = () => { calledBase++; };

    const dragonModel = "com/example/ModelFireDragon";
    const dragonCls = rt.defineClass({
        name: dragonModel,
        superName: baseModel,
        interfaces: [],
        accessFlags: 1,
        fields: [],
        cp: [],
        methods: [
            { name: "setupAnim", descriptor: "(Lcom/example/EntityDragonBase;FFFFF)V", accessFlags: 1 },
        ],
    });
    assert.equal(dragonCls.methodDefs["setupAnim(L" + ERS + ";)V"], undefined);
    rt.invokeVirtual({ __cls: dragonModel }, "setupAnim", "(L" + ERS + ";)V", [{ __cls: ERS }]);
    assert.equal(calledBase, 1);

    const legacyModel = "com/legacy/OldEntityModel";
    const legacyCls = rt.defineClass({
        name: legacyModel,
        superName: EM,
        interfaces: [],
        accessFlags: 1,
        fields: [],
        cp: [],
        methods: [
            { name: "setupAnim", descriptor: "(Lnet/minecraft/world/entity/Entity;FFFFF)V", accessFlags: 1 },
        ],
    });
    assert.ok(legacyCls.methodDefs["setupAnim(L" + ERS + ";)V"], "legacy 1.20 EntityModel must still get setupAnim(EntityRenderState) bridge");
});

test("engine-mode HttpURLConnection keeps URLConnection superName and throws IOException from getInputStream", () => {
    const rt = makeEngineRt();
    const httpCls = rt.nativeClasses.get("java/net/HttpURLConnection");
    assert.ok(httpCls, "HttpURLConnection must be registered");
    assert.equal(httpCls.superName, "java/net/URLConnection");

    const uri = rt.invokeStatic(
        "java/net/URI",
        "create",
        "(Ljava/lang/String;)Ljava/net/URI;",
        ["https://raw.githubusercontent.com/example/repo/main/splashes.txt"],
    );
    const url = rt.invokeVirtual(uri, "toURL", "()Ljava/net/URL;", []);
    const conn = rt.invokeVirtual(url, "openConnection", "()Ljava/net/URLConnection;", []);
    assert.equal(conn.__cls, "java/net/HttpURLConnection");
    assert.equal(rt.isInstanceOf(conn, "java/net/URLConnection"), true);

    assert.throws(
        () => rt.invokeVirtual(conn, "getInputStream", "()Ljava/io/InputStream;", []),
        err => err && err.__cls === "java/io/IOException",
        "HttpURLConnection.getInputStream() must throw java/io/IOException rather than returning null",
    );
});
