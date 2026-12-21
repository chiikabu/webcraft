import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import vm from "node:vm";
import zlib from "node:zlib";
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

function makeCtx(withBridge = false) {
    const ctx = vm.createContext({
        console: { log() {}, info() {}, warn() {}, error() {}, debug() {} },
        TextEncoder, TextDecoder, performance, setTimeout, clearTimeout,
        atob: s => Buffer.from(s, "base64").toString("binary"),
        btoa: s => Buffer.from(s, "binary").toString("base64"),
        URL,
    });
    ctx.window = ctx.self = ctx.globalThis = ctx;
    new vm.Script(translatorSource).runInContext(ctx);
    if (withBridge) {
        new vm.Script(bridgeSource).runInContext(ctx);
    }
    return ctx;
}

function makeZip(entries) {
    const locals = [];
    const centrals = [];
    let offset = 0;
    for (const [name, content] of Object.entries(entries)) {
        const nb = Buffer.from(name, "utf8");
        const data = Buffer.isBuffer(content) ? content : Buffer.from(String(content), "utf8");
        const crc = zlib.crc32(data) >>> 0;
        const lh = Buffer.alloc(30 + nb.length);
        lh.writeUInt32LE(0x04034b50, 0);
        lh.writeUInt16LE(20, 4);
        lh.writeUInt16LE(0, 6);
        lh.writeUInt16LE(0, 8);
        lh.writeUInt32LE(crc, 14);
        lh.writeUInt32LE(data.length, 18);
        lh.writeUInt32LE(data.length, 22);
        lh.writeUInt16LE(nb.length, 26);
        nb.copy(lh, 30);
        locals.push(lh, data);

        const ch = Buffer.alloc(46 + nb.length);
        ch.writeUInt32LE(0x02014b50, 0);
        ch.writeUInt16LE(20, 4);
        ch.writeUInt16LE(20, 6);
        ch.writeUInt16LE(0, 8);
        ch.writeUInt16LE(0, 10);
        ch.writeUInt32LE(crc, 16);
        ch.writeUInt32LE(data.length, 20);
        ch.writeUInt32LE(data.length, 24);
        ch.writeUInt16LE(nb.length, 28);
        ch.writeUInt32LE(offset, 42);
        nb.copy(ch, 46);
        centrals.push(ch);
        offset += lh.length + data.length;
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

function makeSimpleClassBytes(internalName, superName, utf8Extras = []) {
    const utf8 = [internalName, superName, ...utf8Extras];
    const cpParts = [];
    for (const s of utf8) {
        const b = Buffer.from(s, "utf8");
        const hdr = Buffer.alloc(3);
        hdr[0] = 1;
        hdr.writeUInt16BE(b.length, 1);
        cpParts.push(hdr, b);
    }
    // Class info for self (#utf8.length+1) and super (#utf8.length+2)
    const selfClsIdx = utf8.length + 1;
    const superClsIdx = utf8.length + 2;
    const c1 = Buffer.from([7, 0, 1]);
    const c2 = Buffer.from([7, 0, 2]);
    cpParts.push(c1, c2);
    const cpCount = utf8.length + 3;
    const hdr = Buffer.alloc(10);
    hdr.writeUInt32BE(0xcafebabe, 0);
    hdr.writeUInt16BE(0, 4);
    hdr.writeUInt16BE(61, 6);
    hdr.writeUInt16BE(cpCount, 8);
    const tail = Buffer.alloc(14);
    tail.writeUInt16BE(0x0021, 0);
    tail.writeUInt16BE(selfClsIdx, 2);
    tail.writeUInt16BE(superClsIdx, 4);
    return new Uint8Array(Buffer.concat([hdr, ...cpParts, tail]));
}

test("legacy egg parents resolve to a complete vanilla egg model without replacing explicit definitions", () => {
    const T = makeCtx(true).EaglerJvmTranslator;
    const model = parent => JSON.stringify({ parent });
    const explicit = '{"model":{"type":"minecraft:model","model":"example:item/custom"}}';
    const bytes = makeZip({
        "fabric.mod.json": JSON.stringify({ schemaVersion: 1, id: "example", version: "1.0.0" }),
        "assets/example/models/item/foo_spawn_egg.json": model("minecraft:item/template_spawn_egg"),
        "assets/example/models/item/sub/egg.json": model("item/template_spawn_egg"),
        "assets/example/models/item/custom_spawn_egg.json": model("example:item/template_spawn_egg"),
        "assets/example/models/item/explicit.json": model("item/template_spawn_egg"),
        "assets/example/items/explicit.json": explicit,
    });
    const engine = T.engineMods({
        side: "client", table: { allocs: [], classes: [], strings: [] },
        jars: [{ filename: "example.jar", bytes }],
    });
    engine.attach({ x_thread: () => ({}) });
    engine.load();
    const files = engine.runtime._modFiles;
    const read = name => JSON.parse(new TextDecoder().decode(files.read("example", "assets/example/items/" + name + ".json")));
    const egg = read("foo_spawn_egg");
    assert.deepEqual(egg, { model: { type: "minecraft:model", model: "minecraft:item/silverfish_spawn_egg" } });
    assert.deepEqual(read("sub/egg"), egg);
    assert.equal(read("custom_spawn_egg").model.model, "example:item/custom_spawn_egg");
    assert.deepEqual(read("explicit"), JSON.parse(explicit));

    // Bootstrapped checkouts can also verify the entire model chain against the real client.
    const client = process.env.CLIENT_JAR || path.join(process.env.APPDATA || process.env.HOME || "",
        ".minecraft", "versions", "26.3", "26.3.jar");
    if (fs.existsSync(client)) {
        const assets = T.unzipJar(fs.readFileSync(client));
        const vanilla = (dir, id) => "assets/minecraft/" + dir + "/" + id.replace(/^minecraft:/, "");
        const resolve = id => JSON.parse(new TextDecoder().decode(assets.get(vanilla("models", id) + ".json")));
        const base = resolve(egg.model.model);
        assert.equal(base.parent, "minecraft:item/generated");
        assert.equal(resolve(base.parent).parent, "builtin/generated");
        assert.ok(assets.has(vanilla("textures", base.textures.layer0) + ".png"));
    }
});

test("Forge JarJar libraries supply real classes and resources without registering a mod", () => {
    const T = makeCtx(true).EaglerJvmTranslator;
    const library = makeZip({
        "example/MathBase.class": Buffer.from(makeSimpleClassBytes("example/MathBase", "java/lang/Object")),
        "example/MathBuilder.class": Buffer.from(makeSimpleClassBytes("example/MathBuilder", "example/MathBase")),
        "example/constants.txt": "pi",
    });
    const path = "META-INF/jarjar/math.jar";
    const bytes = makeZip({
        "META-INF/mods.toml": 'modLoader="javafml"\nloaderVersion="[47,)"\n[[mods]]\nmodId="animator"\nversion="1.0"',
        "META-INF/jarjar/metadata.json": JSON.stringify({ jars: [{ path }] }),
        [path]: Buffer.from(library),
    });
    const engine = T.engineMods({
        side: "client", table: { allocs: [], classes: [], strings: [] },
        jars: [{ filename: "animator.jar", bytes }],
    });
    engine.attach({ x_thread: () => ({}) });
    engine.load();
    const rt = engine.runtime;
    assert.equal(rt._resolveClassNoInit("example/MathBuilder").superName, "example/MathBase");
    assert.equal(new TextDecoder().decode(rt.getResourceBytes("example/constants.txt")), "pi");
    assert.equal(rt.mods.get("animator").nestedModIds.length, 0);
});

function legacyEngineMethods(rows) {
    const table = { strings: [], classes: [], allocs: [] };
    const intern = str => table.strings.push(str) - 1;
    for (const [name, methods] of rows) {
        const entries = methods.flatMap(([method, desc]) => [intern(method), intern(desc), 1, 1]);
        table.classes.push([intern(name), -1, 1, 0, [], entries, []]);
    }
    const rt = makeCtx().EaglerJvmTranslator.createRuntime({ engine: { table } });
    return (name, key) => {
        const c = rt._resolveClassNoInit(name);
        return rt._engine.compile(c, c.methodDefs[key]).__direct;
    };
}

test("legacy entity motion and renderer frame time delegate to 26.3 block state and delta tracker", () => {
    const state = "net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase";
    const client = "net/minecraft/client/Minecraft";
    const tracker = "net/minecraft/client/DeltaTracker";
    const legacy = legacyEngineMethods([[state, [["isSolid", "()Z"]]], [client, [["getDeltaTracker", "()L" + tracker + ";"]]]]);
    const blocksMotion = legacy(state, "blocksMotion()Z");
    const frameTime = legacy(client, "getFrameTime()F");
    const calls = {
        invokeVirtual: (self, name) => self[name](),
        getStatic: (_, name) => name,
        invokeInterface: (self, owner, name, desc, args) => {
            assert.equal(owner, tracker);
            assert.equal(desc, "(Z)F");
            return self[name](...args);
        },
    };
    for (const [block, solid, expected] of [["AIR", false, 0], ["STONE", true, 1], ["COBWEB", true, 0], ["BAMBOO_SAPLING", true, 0]]) {
        assert.equal(blocksMotion(calls, { isSolid: () => solid, getBlock: () => block }), expected);
    }
    const timer = { getGameTimeDeltaPartialTick: frozen => frozen ? 1 : 0.375 };
    assert.equal(frameTime(calls, { getDeltaTracker: () => timer }), 0.375);
});

test("legacy shader slots track backing GPU textures through reloads", () => {
    const texture = "net/minecraft/client/renderer/texture/AbstractTexture";
    const rs = "com/mojang/blaze3d/systems/RenderSystem";
    const legacy = legacyEngineMethods([[texture, [["getTexture", "()Lcom/mojang/renderpearl/api/textures/GpuTexture;"]]], [rs, []]]);
    const getId = legacy(texture, "getId()I");
    const set = legacy(rs, "setShaderTexture(II)V");
    const get = legacy(rs, "getShaderTexture(I)I");
    const calls = { invokeVirtual: (self, method) => self[method]() };
    let gpu = {};
    const image = { getTexture: () => ({ __e: gpu }) };
    const id = getId(calls, image);
    assert.ok(id > 0);
    assert.equal(getId(calls, image), id);
    set(calls, 0, id);
    assert.equal(get(calls, 0), id);
    assert.equal(get(calls, 1), 0);
    gpu = {};
    assert.notEqual(getId(calls, image), id);
});

test("both legacy names record float-color vertices in the entity geometry buffer", () => {
    const rt = makeCtx(true).EaglerJvmTranslator.engineMods({
        side: "client", table: { allocs: [], classes: [], strings: [] }, jars: [],
    }).runtime;
    const vc = { __cls: "webcraft/compat/BirrRecVc", _verts: [] };
    const args = [1, 2, 3, 1, 0.5, 0, 1, 0.25, 0.75, 10, 20, 0, 0, 1];
    for (const name of ["vertex", "addVertex"]) {
        rt.invokeInterface(vc, "com/mojang/blaze3d/vertex/VertexConsumer", name, "(FFFFFFFFFIIFFF)V", args);
    }
    const vertex = [1, 2, 3, 0xffff8000 | 0, 0.25, 0.75, 10, 20, 0, 0, 1];
    assert.deepEqual(vc._verts, [...vertex, ...vertex]);
});

test("an intermediary-mapped legacy submit forwards the entity and submits its base exactly once", () => {
    const renderer = "net/minecraft/client/renderer/entity/EntityRenderer";
    const desc = "(Lnet/minecraft/world/entity/Entity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V";
    const legacy = legacyEngineMethods([[renderer, []]]);
    const base = legacy(renderer, "submit" + desc);
    const rt = makeCtx(true).EaglerJvmTranslator.engineMods({
        side: "client", table: { allocs: [], classes: [], strings: [] }, jars: [],
    }).runtime;
    const cls = rt.defineClass({
        name: "example/LegacyRenderer", superName: renderer, fields: [], interfaces: [], accessFlags: 1,
        methods: [{ name: "submit", descriptor: desc, accessFlags: 1, code: null }],
        cp: [], bootstrapMethods: [], annotations: [],
    }, false);
    const entity = {}, state = { _legacyEntity: entity, _legacyPt: 0.25 }, collector = {};
    const draws = [], parents = [];
    const calls = {
        getField: () => 123, newInstance: () => ({}),
        invokeSpecial: (...args) => parents.push(args),
        invokeVirtual(self, name, signature, args) {
            if (name === "getYRot") return 40;
            draws.push([name, signature, ...args]);
            base(calls, self, ...args);
        },
    };
    const submit = Object.keys(cls.methods).find(k => k.startsWith("submit(Lnet/minecraft/client/renderer/entity/state/"));
    cls.methods[submit].__direct(calls, {}, state, {}, collector, {});
    assert.equal(draws.length, 1);
    assert.deepEqual(draws[0].slice(0, 5), ["submit", desc, entity, 40, 0.25]);
    assert.equal(parents.length, 1);
    assert.equal(parents[0][4][2], collector);
});

test("loadIntermediaryPack parses C/M/F/S/G sections and remaps 1.20 Intermediary + Forge SRG bytecode", () => {
    const ctx = makeCtx(false);
    const T = ctx.EaglerJvmTranslator;
    const packText = [
        "C",
        "class_1308\t~world/entity/Mob",
        "class_2960\t~resources/Identifier",
        "M",
        "5959\tregisterGoals",
        "F",
        "6134\tgoalSelector",
        "S",
        "8099\tregisterGoals",
        "G",
        "21345\tgoalSelector",
    ].join("\n") + "\n";
    const gz = new Uint8Array(zlib.gzipSync(Buffer.from(packText, "utf8")));
    assert.equal(T.loadIntermediaryPack(gz), true);

    assert.equal(
        T.remapCompatUtf8("Lnet/minecraft/class_1308;method_5959()V", true, false),
        "Lnet/minecraft/world/entity/Mob;registerGoals()V",
    );
    assert.equal(
        T.remapCompatUtf8("field_6134", true, false),
        "goalSelector",
    );
    assert.equal(
        T.remapCompatUtf8("m_8099_", false, true),
        "registerGoals",
    );
    assert.equal(
        T.remapCompatUtf8("f_21345_", false, true),
        "goalSelector",
    );
    assert.equal(
        T.remapCompatUtf8("net/minecraft/resources/ResourceLocation", false, true),
        "net/minecraft/resources/Identifier",
    );
    assert.equal(
        T.remapCompatUtf8("net/fabricmc/fabric/api/client/rendering/v1/EntityModelLayerRegistry$TexturedModelDataProvider", true, false),
        "net/fabricmc/fabric/api/client/rendering/v1/ModelLayerRegistry$TexturedLayerDefinitionProvider",
    );
    assert.equal(T.remapCompatUtf8("createModelData", true, false), "createLayerDefinition");
    const pathfinder = "net/minecraft/world/level/pathfinder/";
    const mob = makeSimpleClassBytes("example/Mob", "java/lang/Object",
        [pathfinder + "BlockPathTypes", "(L" + pathfinder + "BlockPathTypes;F)V"]);
    const updated = Buffer.from(T.remap262ClassBytes(mob, true, true));
    assert.ok(updated.includes("(L" + pathfinder + "PathType;F)V"));
    assert.ok(!updated.includes("BlockPathTypes"));
    assert.equal(T.remapCompatUtf8("example/BlockPathTypes", true, true), "example/BlockPathTypes");
    assert.equal(
        T.remapCompatUtf8("net/fabricmc/fabric/api/loot/v2/LootTableEvents", true, false),
        "net/fabricmc/fabric/api/loot/v3/LootTableEvents",
    );

    const forgeCls = makeSimpleClassBytes("com/example/SpiderEntity", "net/minecraft/world/entity/monster/Monster", [
        "m_8099_",
        "f_21345_",
        "Lnet/minecraft/resources/ResourceLocation;",
    ]);
    const remapped = T.remap262ClassBytes(forgeCls, false, true);
    const parsed = T.parseClass(remapped);
    assert.equal(parsed.name, "com/example/SpiderEntity");
    const utf8Strings = [];
    const cpCount = (remapped[8] << 8) | remapped[9];
    for (let i = 1, pos = 10; i < cpCount; i++) {
        const tag = remapped[pos];
        if (tag === 1) {
            const len = (remapped[pos + 1] << 8) | remapped[pos + 2];
            utf8Strings.push(Buffer.from(remapped.subarray(pos + 3, pos + 3 + len)).toString("utf8"));
            pos += 3 + len;
        } else if (tag === 7 || tag === 8 || tag === 16 || tag === 19 || tag === 20) pos += 3;
        else if (tag === 15) pos += 4;
        else if (tag === 5 || tag === 6) { pos += 9; i++; }
        else pos += 5;
    }
    assert.ok(utf8Strings.includes("registerGoals"), "SRG method m_8099_ must remap to registerGoals");
    assert.ok(utf8Strings.includes("goalSelector"), "SRG field f_21345_ must remap to goalSelector");
    assert.ok(utf8Strings.includes("Lnet/minecraft/resources/Identifier;"), "ResourceLocation must remap to Identifier");
});

test("engineVersionFits supports Forge Maven ranges and planEngineMods accepts 1.20.1 Fabric + Forge mods", () => {
    const ctx = makeCtx(false);
    const T = ctx.EaglerJvmTranslator;
    assert.equal(T.engineVersionFits("1.20.1", "[1.20.1,1.21)"), true);
    assert.equal(T.engineVersionFits("1.20.1", "[1.20.1]"), true);
    assert.equal(T.engineVersionFits("1.20.1", "(1.20.1,1.21)"), false);
    assert.equal(T.engineVersionFits("1.20.1", "[1.19,1.20)"), false);
    assert.equal(T.engineVersionFits("1.20.1", ">=1.20.1 <1.21"), true);

    const fabric120Jar = makeZip({
        "fabric.mod.json": JSON.stringify({
            schemaVersion: 1,
            id: "cool_fabric_120",
            version: "1.0.0",
            name: "Cool Fabric 1.20",
            depends: { minecraft: "~1.20.1", "fabric-api": "*" },
        }),
    });
    const forge120Jar = makeZip({
        "META-INF/mods.toml": [
            'modLoader="javafml"',
            'loaderVersion="[47,)"',
            'license="MIT"',
            "[[mods]]",
            'modId="arachnid_test"',
            'version="1.2.0"',
            'displayName="Arachnid Test"',
            "[[dependencies.arachnid_test]]",
            'modId="forge"',
            "mandatory=true",
            'versionRange="[47,)"',
            "[[dependencies.arachnid_test]]",
            'modId="minecraft"',
            "mandatory=true",
            'versionRange="[1.20.1,1.21)"',
        ].join("\n"),
    });
    const old116Jar = makeZip({
        "fabric.mod.json": JSON.stringify({
            schemaVersion: 1,
            id: "ancient_mod",
            version: "1.0.0",
            depends: { minecraft: "1.16.5" },
        }),
    });
    const fakeFapi = makeZip({
        "fabric.mod.json": JSON.stringify({
            schemaVersion: 1,
            id: "fabric-api",
            version: "0.169.0+26.3",
            depends: { minecraft: "26.3" },
        }),
    });

    assert.ok(T.engineLacksFabric([{ filename: "arachnid.jar", bytes: forge120Jar }], { side: "client" }).length > 0);
    const plan = T.planEngineMods([
        { filename: "cool_fabric_120.jar", bytes: fabric120Jar },
        { filename: "arachnid.jar", bytes: forge120Jar },
        { filename: "ancient.jar", bytes: old116Jar },
        { filename: "fabric-api.jar", bytes: fakeFapi, bundled: true },
    ], { side: "client" });

    assert.equal(plan[0].status, "active");
    assert.equal(plan[1].status, "active");
    assert.equal(plan[1].id, "arachnid_test");
    assert.equal(plan[2].status, "inactive");
    assert.equal(plan[2].blocked, true);
});

test("adopted 1.20 CompoundTag, Identifier, Entity, and GuiGraphicsExtractor shims delegate cleanly to 26.3", () => {
    const ctx = makeCtx(false);
    const T = ctx.EaglerJvmTranslator;
    const CT = "net/minecraft/nbt/CompoundTag";
    const ID = "net/minecraft/resources/Identifier";
    const ENT = "net/minecraft/world/entity/Entity";
    const GG = "net/minecraft/client/gui/GuiGraphicsExtractor";
    const RP = "net/minecraft/client/renderer/RenderPipelines";
    const RP_DESC = "Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;";
    const BLIT_NEW = "(" + RP_DESC + "Lnet/minecraft/resources/Identifier;IIFFIIII)V";

    const table = {
        allocs: [],
        strings: [
            CT, "getIntOr", "(Ljava/lang/String;I)I", "getStringOr", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            "getBooleanOr", "(Ljava/lang/String;Z)Z", "contains", "(Ljava/lang/String;)Z",
            ID, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V", "tryParse", "(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;",
            ENT, "hurtOrSimulate", "(Lnet/minecraft/world/damagesource/DamageSource;F)Z", "level", "()Lnet/minecraft/world/level/Level;",
            GG, "blit", BLIT_NEW,
            RP, "GUI_TEXTURED", RP_DESC,
        ],
        classes: [
            [0, -1, 1, 0, [], [1, 2, 1, 1, 3, 4, 1, 1, 5, 6, 1, 1, 7, 8, 1, 1], []],
            [9, -1, 17, 0, [], [10, 11, 2, 1, 12, 13, 9, 1], []],
            [14, -1, 1, 0, [], [15, 16, 1, 1, 17, 18, 1, 1], []],
            [19, -1, 1, 0, [], [20, 21, 1, 1], []],
            [22, -1, 1, 0, [], [], [23, 24, 25, 1]],
        ],
    };
    const r = T.createRuntime({ engine: { table, keepStandIns: true, classBytes: () => null, ported: {} } });
    const calls = [];
    const pipeObj = { __cls: "com/mojang/renderpearl/api/pipeline/RenderPipeline", __e: { pipe: "gui_tex" } };
    const lvlObj = { __cls: "net/minecraft/world/level/Level", __e: { lvl: true } };
    r._engine.attach({
        x_thread: () => ({}),
        c_0: i => ({ cls: i }),
        x_initializeClass() {},
        x_js: e => e && e._js || e,
        x_text: s => String(s),
        t_SI_I_0(slot, _self, k, def) {
            calls.push([slot === 0 ? "getIntOr" : "getBooleanOr", k, def]);
            return slot === 0 ? 42 : 1;
        },
        t_SS_S_0(_slot, _self, k, def) { calls.push(["getStringOr", k, def]); return "spider"; },
        t_S_I_0(_slot, _self, k) { return k === "ok" ? 1 : 0; },
        t_SS_V_0(_slot, _self, ns, p) { calls.push(["id_init", ns, p]); },
        t_S_L_0(_slot, _self, s) { return s === "bad!" ? null : { __cls: ID, __e: { s } }; },
        t_LF_I_0(_slot, _self, _src, dmg) { calls.push(["hurtOrSimulate", dmg]); return 1; },
        t__L_0(slot) { return slot === 0 ? lvlObj : pipeObj; },
        t_LLIIFFIIII_V_0(_slot, _self, pipe, id, x, y, u, v, w, h, tw, th) {
            calls.push(["blit", pipe, x, y, u, v, w, h, tw, th]);
        },
    });

    const tag = { __cls: CT, __e: {} };
    assert.equal(r.invokeVirtual(tag, "getInt", "(Ljava/lang/String;)I", ["hp"]), 42);
    assert.equal(r.invokeVirtual(tag, "getString", "(Ljava/lang/String;)Ljava/lang/String;", ["name"]), "spider");
    assert.equal(r.invokeVirtual(tag, "getBoolean", "(Ljava/lang/String;)Z", ["hostile"]), 1);

    const idInst = { __cls: ID, __e: {} };
    r.invokeSpecial(idInst, ID, "<init>", "(Ljava/lang/String;)V", ["arachnid:wolf_spider"]);
    assert.equal(r.invokeStatic(ID, "isValidResourceLocation", "(Ljava/lang/String;)Z", ["arachnid:wolf_spider"]), 1);
    assert.equal(r.invokeStatic(ID, "isValidResourceLocation", "(Ljava/lang/String;)Z", ["bad!"]), 0);

    const ent = { __cls: ENT, __e: {} };
    assert.equal(r.invokeVirtual(ent, "hurt", "(Lnet/minecraft/world/damagesource/DamageSource;F)Z", [null, 5.5]), 1);
    assert.equal(r.invokeVirtual(ent, "getCommandSenderWorld", "()Lnet/minecraft/world/level/Level;", []), lvlObj);

    const gg = { __cls: GG, __e: {} };
    const texId = { __cls: ID, __e: { tex: true } };
    r.invokeVirtual(gg, "blit", "(Lnet/minecraft/resources/Identifier;IIIIII)V", [texId, 10, 20, 0, 0, 16, 16]);

    assert.deepEqual(calls.find(c => c[0] === "id_init"), ["id_init", "arachnid", "wolf_spider"]);
    assert.deepEqual(calls.find(c => c[0] === "hurtOrSimulate"), ["hurtOrSimulate", 5.5]);
    const blitCall = calls.find(c => c[0] === "blit");
    assert.ok(blitCall, "1.20 7-arg GuiGraphics.blit must forward to 26.3 RenderPipelines.GUI_TEXTURED blit");
    assert.deepEqual(blitCall.slice(2), [10, 20, 0, 0, 16, 16, 256, 256]);
});

test("Forge 1.20 builder calls preserve velocity tracking and pass the unscaled food modifier to 26.3", () => {
    const T = makeCtx().EaglerJvmTranslator;
    const entity = "net/minecraft/world/entity/EntityType$Builder";
    const food = "net/minecraft/world/food/FoodProperties$Builder";
    const table = {
        allocs: [],
        strings: [entity, "trackDeltas", "Z", food, "saturationModifier", "(F)L" + food + ";"],
        classes: [
            [0, -1, 1, 0, [], [], [1, 2, 2, 3]],
            [3, -1, 1, 0, [], [4, 5, 1, 1], []],
        ],
    };
    const rt = T.createRuntime({ engine: { table, classBytes: () => null, ported: {} } });
    rt._engine.attach({
        x_thread: () => ({}), c_0: () => ({}), x_initializeClass() {},
        t__I_0(_slot, self) { return self.trackDeltas; },
        t_I_V_0(_slot, self, value) { self.trackDeltas = value; },
        t_F_L_0(_slot, self, value) { self.modifier = value; return self.builder; },
    });
    const builder = rt._engine.imports.wrap(0, { trackDeltas: 1 });
    for (const enabled of [0, 1]) {
        assert.equal(rt.invokeVirtual(builder, "setShouldReceiveVelocityUpdates", "(Z)L" + entity + ";", [enabled]), builder);
        assert.equal(builder.__e.trackDeltas, enabled);
    }
    for (const name of ["saturationModifier", "saturationMod"]) {
        const live = {};
        live.builder = rt._engine.imports.wrap(1, live);
        assert.equal(rt.invokeVirtual(live.builder, name, "(F)L" + food + ";", [0.375]), live.builder);
        assert.equal(live.modifier, 0.375);
    }
});

test("stand-in builders apply the legacy velocity flag and calculate food saturation once at build time", () => {
    const ctx = makeCtx(true);
    const rt = ctx.EaglerJvmTranslator.getSharedRuntime();
    const entity = "net/minecraft/world/entity/EntityType";
    const builder = rt.invokeStatic(entity + "$Builder", "createNothing",
        "(Lnet/minecraft/world/entity/MobCategory;)L" + entity + "$Builder;", [null]);
    for (const enabled of [0, 1]) {
        assert.equal(rt.invokeVirtual(builder, "setShouldReceiveVelocityUpdates", "(Z)L" + entity + "$Builder;", [enabled]), builder);
        const type = rt.invokeVirtual(builder, "build", "(Lnet/minecraft/resources/ResourceKey;)L" + entity + ";", [null]);
        assert.equal(rt.invokeVirtual(type, "trackDeltas", "()Z", []), enabled);
    }

    const food = "net/minecraft/world/food/FoodProperties";
    function saturation(name) {
        const b = rt.newInstance(food + "$Builder", "()V", []);
        assert.equal(rt.invokeVirtual(b, name, "(F)L" + food + "$Builder;", [0.375]), b);
        rt.invokeVirtual(b, "nutrition", "(I)L" + food + "$Builder;", [6]);
        const built = rt.invokeVirtual(b, "build", "()L" + food + ";", []);
        return rt.invokeVirtual(built, "saturation", "()F", []);
    }
    assert.equal(saturation("saturationModifier"), 4.5);
    assert.equal(saturation("saturationMod"), saturation("saturationModifier"));
});

test("Fabric 1.20 play receivers register through the 26.3 payload API and receive raw channel bytes", () => {
    const T = makeCtx(true).EaglerJvmTranslator;
    const rt = T.engineMods({ side: "client", table: { allocs: [], strings: [], classes: [] }, jars: [] }).runtime;
    const api = "net/fabricmc/fabric/api/";
    const net = api + "networking/v1/";
    const payload = "net/minecraft/network/protocol/common/custom/CustomPacketPayload";
    const codec = "net/minecraft/network/codec/StreamCodec";
    const buf = "net/minecraft/network/FriendlyByteBuf";
    const id = { __cls: "net/minecraft/resources/Identifier" };
    const ptr = net + "PayloadTypeRegistry";
    const clientbound = { __cls: ptr };
    const serverbound = { __cls: ptr };
    rt.registerNativeClass(payload + "$Type", { engine: true, methods: {
        "<init>(Lnet/minecraft/resources/Identifier;)V"(channel) { this.channel = channel; },
    } });
    rt.registerNativeClass(ptr, { engine: true, staticMethods: {
        clientboundPlay: () => clientbound, serverboundPlay: () => serverbound,
    }, methods: {
        get(channel) { return this.entry?.type.channel === channel ? this.entry : null; },
        ["register(L" + payload + "$Type;L" + codec + ";)L" + payload + "$TypeAndCodec;"](type, stream) {
            assert.equal(type.channel, id);
            assert.equal(this.entry, undefined, "duplicate codec registration");
            return this.entry = { __cls: payload + "$TypeAndCodec", type, stream };
        },
    } });
    rt.registerNativeClass(payload + "$TypeAndCodec", { engine: true, methods: {
        codec() { return this.stream; }, type() { return this.type; },
    } });
    rt.registerNativeClass(buf, { engine: true, methods: {
        "<init>(Lio/netty/buffer/ByteBuf;)V"(copy) { this.bytes = copy.bytes; },
        readableBytes() { return this.bytes.length; },
        "readBytes(I)Lio/netty/buffer/ByteBuf;"(n) { return { __cls: "io/netty/buffer/ByteBuf", bytes: this.bytes.splice(0, n) }; },
        readerIndex() { return 0; },
        ["writeBytes(Lio/netty/buffer/ByteBuf;II)L" + buf + ";"](src, i, n) { this.bytes.push(...src.bytes.slice(i, i + n)); return this; },
        readByte() { return this.bytes.shift(); },
    } });
    const mc = { __cls: "net/minecraft/client/Minecraft" };
    const clientListener = { __cls: "net/minecraft/client/multiplayer/ClientPacketListener" };
    rt.registerNativeClass(mc.__cls, { engine: true, methods: { getConnection: () => clientListener } });
    const server = { __cls: "net/minecraft/server/MinecraftServer" };
    const player = { __cls: "net/minecraft/server/level/ServerPlayer", connection: { __cls: "net/minecraft/server/network/ServerGamePacketListenerImpl" } };
    const sender = { __cls: net + "PacketSender" };
    for (const client of [true, false]) {
        const owner = client ? api + "client/networking/v1/ClientPlayNetworking" : net + "ServerPlayNetworking";
        const registry = client ? clientbound : serverbound;
        const modern = "(L" + payload + "$Type;L" + owner + "$PlayPayloadHandler;)Z";
        const legacy = T.remapCompatUtf8("(Lnet/minecraft/resources/ResourceLocation;L" + owner + "$PlayChannelHandler;)Z", true, false);
        const cls = rt.defineClass({ name: owner, superName: "java/lang/Object", interfaces: [], accessFlags: 1,
            fields: [], cp: [], methods: [{ name: "registerGlobalReceiver", descriptor: modern, accessFlags: 9 }] });
        let receiver;
        cls.methods["registerGlobalReceiver" + modern] = (type, handler) => {
            assert.equal(type.channel, id);
            assert.ok(registry.entry, "Fabric checks the payload type before accepting a handler");
            if (receiver) return 0;
            receiver = handler;
            return 1;
        };
        const args = client ? [mc, clientListener] : [server, player, player.connection];
        const receive = "receive(" + args.map(a => "L" + a.__cls + ";").join("") + "L" + buf + ";L" + sender.__cls + ";)V";
        let received;
        const handler = { __cls: owner + "$PlayChannelHandler", __samName: "receive",
            __samMethodMap: { [receive]: true }, __jsCallable(...values) { received = values; } };
        assert.equal(rt.invokeStatic(owner, "registerGlobalReceiver", legacy, [id, handler]), 1);
        assert.equal(rt.invokeStatic(owner, "registerGlobalReceiver", legacy, [id, handler]), 0);
        assert.equal(rt._resolveClassNoInit(handler.__cls).isInterface, true);

        const wire = { __cls: buf, bytes: [42, 17] };
        const packet = rt.invokeInterface(registry.entry.stream, codec, "decode", "(Ljava/lang/Object;)Ljava/lang/Object;", [wire]);
        assert.equal(rt.invokeInterface(packet, payload, "type", "()L" + payload + "$Type;", []), registry.entry.type);
        assert.equal(wire.bytes.length, 0);
        rt.invokeInterface(registry.entry.stream, codec, "encode", "(Ljava/lang/Object;Ljava/lang/Object;)V", [wire, packet]);
        assert.deepEqual(wire.bytes, [42, 17], "legacy channels have no extra length prefix");
        const context = owner + "$Context";
        rt.registerNativeClass(context, { engine: true, methods: {
            client: () => mc, server: () => server, player: () => player, responseSender: () => sender,
        } });
        rt.invokeInterface(receiver, owner + "$PlayPayloadHandler", "receive", "(L" + payload + ";L" + context + ";)V", [packet, { __cls: context }]);
        assert.deepEqual(received.slice(0, -2), args);
        assert.equal(received.at(-1), sender);
        assert.equal(rt.invokeVirtual(received.at(-2), "readByte", "()B", []), 42);
        assert.equal(rt.invokeVirtual(received.at(-2), "readByte", "()B", []), 17);

        // A channel already owned by a typed codec must not acquire a raw receiver.
        receiver = null;
        registry.entry.stream = { __cls: "test/TypedCodec" };
        assert.equal(rt.invokeStatic(owner, "registerGlobalReceiver", legacy, [id, handler]), 0);
        assert.equal(receiver, null);
    }
});

test("stand-in Fabric play receivers dispatch the 1.20 arguments without changing modern callbacks", () => {
    const rt = makeCtx(true).EaglerJvmTranslator.getSharedRuntime();
    const api = "net/fabricmc/fabric/api/";
    const client = api + "client/networking/v1/ClientPlayNetworking";
    const server = api + "networking/v1/ServerPlayNetworking";
    const ctx = rt.__bridgeCtx;
    const id = ctx.parseIdentifier("compat:channel");
    // A codec registered for configuration must not decode a raw play packet with the same ID.
    const registry = api + "networking/v1/PayloadTypeRegistry";
    const config = rt.invokeStatic(registry, "clientboundConfiguration", "()L" + registry + ";", []);
    config.register({ _id: id }, { decode: () => ({ __cls: "test/ConfigPayload" }) });
    for (const owner of [client, server]) {
        const desc = "(Lnet/minecraft/resources/Identifier;L" + owner + "$PlayChannelHandler;)Z";
        let args;
        const handler = { __cls: owner + "$PlayChannelHandler", receive(...values) { args = values; } };
        assert.equal(rt.invokeStatic(owner, "registerGlobalReceiver", desc, [id, handler]), 1);
        assert.equal(rt.invokeStatic(owner, "registerGlobalReceiver", desc, [id, handler]), 0);
        if (owner === client) {
            assert.equal(ctx._dispatchClientPacket("compat:channel", [37]), true);
            assert.equal(args.length, 4);
            assert.equal(args[0].__cls, "net/minecraft/client/Minecraft");
            assert.equal(args[1].__cls, "net/minecraft/client/multiplayer/ClientPacketListener");
        } else {
            const player = ctx.makeObj("net/minecraft/server/level/ServerPlayer", {});
            assert.equal(ctx._dispatchServerPacket("compat:channel", [37], { player }), true);
            assert.equal(args.length, 5);
            assert.equal(args[1], player);
            assert.equal(args[2], player.connection);
        }
        assert.equal(rt.invokeVirtual(args.at(-2), "readByte", "()B", []), 37);
        assert.equal(args.at(-1).__cls, api + "networking/v1/PacketSender");
    }
    const modern = "(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$Type;L" + client + "$PlayPayloadHandler;)Z";
    let received;
    const type = { _id: ctx.parseIdentifier("compat:modern") };
    assert.equal(rt.invokeStatic(client, "registerGlobalReceiver", modern, [type, { receive(...args) { received = args; } }]), 1);
    const packet = { __cls: "test/ModernPayload" };
    assert.equal(ctx._dispatchClientPacket("compat:modern", packet), true);
    assert.equal(received.length, 2);
    assert.equal(received[0], packet);
    assert.equal(received[1].__cls, client + "$Context");
});

test("1.20 EntityRenderer & EntityModel subclasses auto-bridge to 26.3 EntityRenderState", () => {
    const ctx = makeCtx(true);
    const T = ctx.EaglerJvmTranslator;
    const mod = T.engineMods({ side: "client", table: { allocs: [], strings: [], classes: [] }, jars: [] });
    const rt = mod.runtime;

    const LRS = "net/minecraft/client/renderer/entity/state/LivingEntityRenderState";
    const ERS = "net/minecraft/client/renderer/entity/state/EntityRenderState";
    const ID = "net/minecraft/resources/Identifier";

    rt.registerNativeClass(LRS, {
        engine: true,
        fields: { walkAnimationPos: 0, walkAnimationSpeed: 0, ageInTicks: 0, yRot: 0, xRot: 0 },
        methods: { "<init>()V": function () {} },
    });
    rt.registerNativeClass("net/minecraft/client/renderer/entity/LivingEntityRenderer", {
        engine: true,
        methods: {
            "extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V": function () {},
        },
    });
    rt.registerNativeClass("net/minecraft/client/renderer/entity/MobRenderer", {
        engine: true,
        superName: "net/minecraft/client/renderer/entity/LivingEntityRenderer",
    });

    const texObj = { __cls: ID, _ns: "arachnid", _path: "textures/entity/spider.png" };
    let gotEntityForTex = null;
    const rendererCls = rt.defineClass({
        name: "com/example/LegacySpiderRenderer",
        superName: "net/minecraft/client/renderer/entity/MobRenderer",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [{
            name: "getTextureLocation",
            descriptor: "(Lcom/example/SpiderEntity;)Lnet/minecraft/resources/Identifier;",
            accessFlags: 1,
            code: null,
        }],
        cp: [],
        bootstrapMethods: [],
        annotations: [],
    }, false);
    rendererCls.methods["getTextureLocation(Lcom/example/SpiderEntity;)Lnet/minecraft/resources/Identifier;"] = function (ent) {
        gotEntityForTex = ent;
        return texObj;
    };

    const renderer = { __cls: "com/example/LegacySpiderRenderer" };
    const state = rt.invokeVirtual(renderer, "createRenderState", "()L" + LRS + ";", []);
    assert.equal(state.__cls, LRS);
    const spiderEnt = { __cls: "com/example/SpiderEntity", id: 7 };
    rt.invokeVirtual(renderer, "extractRenderState", "(Lnet/minecraft/world/entity/LivingEntity;L" + LRS + ";F)V", [spiderEnt, state, 0.5]);
    const outTex = rt.invokeVirtual(renderer, "getTextureLocation", "(L" + LRS + ";)L" + ID + ";", [state]);
    assert.equal(outTex, texObj);
    assert.equal(gotEntityForTex, spiderEnt);

    let animArgs = null;
    const modelCls = rt.defineClass({
        name: "com/example/LegacySpiderModel",
        superName: "net/minecraft/client/model/HierarchicalModel",
        interfaces: [],
        accessFlags: 1,
        fields: [],
        methods: [{
            name: "setupAnim",
            descriptor: "(Lcom/example/SpiderEntity;FFFFF)V",
            accessFlags: 1,
            code: null,
        }],
        cp: [],
        bootstrapMethods: [],
        annotations: [],
    }, false);
    modelCls.methods["setupAnim(Lcom/example/SpiderEntity;FFFFF)V"] = function (ent, pos, spd, age, yaw, pitch) {
        animArgs = [ent, pos, spd, age, yaw, pitch];
    };

    state.walkAnimationPos = 3.5;
    state.walkAnimationSpeed = 0.8;
    state.ageInTicks = 120.25;
    state.yRot = 15.0;
    state.xRot = -7.5;
    const model = { __cls: "com/example/LegacySpiderModel" };
    rt.invokeVirtual(model, "setupAnim", "(L" + ERS + ";)V", [state]);
    assert.deepEqual(animArgs, [spiderEnt, 3.5, 0.8, 120.25, 15.0, -7.5]);
});

test("Forge post returns a cancellation flag for pre-render events while NeoForge returns the event", () => {
    const rt = makeCtx(true).EaglerJvmTranslator.getSharedRuntime();
    rt.__bridgeCtx._ensureForgeLoaderShims();
    const api = "net/minecraftforge/eventbus/api/";
    const neo = "net/neoforged/bus/api/";
    const bus = rt.getStatic("net/minecraftforge/common/MinecraftForge", "EVENT_BUS", "L" + api + "IEventBus;");
    const event = { __cls: api + "Event" };
    const post = () => rt.invokeInterface(bus, api + "IEventBus", "post", "(L" + api + "Event;)Z", [event]);
    assert.equal(post(), 0);
    bus.addListener(e => rt.invokeVirtual(e, "setCanceled", "(Z)V", [1]));
    assert.equal(post(), 1);
    assert.equal(rt.invokeInterface(bus, neo + "IEventBus", "post", "(L" + neo + "Event;)L" + neo + "Event;", [event]), event);
});

test("Forge DistExecutor resolves reload listener suppliers only in the requested JVM", () => {
    const T = makeCtx(true).EaglerJvmTranslator;
    const executor = "net/minecraftforge/fml/DistExecutor";
    const dist = "net/minecraftforge/api/distmarker/Dist";
    const signature = "(L" + dist + ";Ljava/util/function/Supplier;)V";
    for (const [rt, side] of [[T.getSharedRuntime(), "CLIENT"], [T.getServerRuntime(), "DEDICATED_SERVER"]]) {
        rt.__bridgeCtx._ensureForgeLoaderShims();
        const events = [];
        for (const name of ["CLIENT", "DEDICATED_SERVER"]) {
            const value = rt.getStatic(dist, name, "L" + dist + ";");
            rt.invokeStatic(executor, "safeRunWhenOn", signature, [value, () => {
                events.push("resolve " + name);
                return () => events.push("run " + name);
            }]);
        }
        assert.deepEqual(events, ["resolve " + side, "run " + side]);
        const selected = rt.invokeStatic(executor, "unsafeRunForDist",
            "(Ljava/util/function/Supplier;Ljava/util/function/Supplier;)Ljava/lang/Object;",
            [() => () => "CLIENT", () => () => "DEDICATED_SERVER"]);
        assert.equal(selected, side);
    }
});

test("Forge bridge wires DeferredRegister, attributes, renderers, and layer definitions into WASM-GC engine", () => {
    const ctx = makeCtx(true);
    const T = ctx.EaglerJvmTranslator;
    const B = ctx.EaglerJvmBridge;
    const mod = T.engineMods({ side: "client", table: { allocs: [], strings: [], classes: [] }, jars: [] });
    const rt = mod.runtime;

    const regCalls = [];
    const attrCalls = [];
    const renCalls = [];
    const layerCalls = [];

    const ID = "net/minecraft/resources/Identifier";
    const RK = "net/minecraft/resources/ResourceKey";
    const REG = "net/minecraft/core/Registry";
    const BIR = "net/minecraft/core/registries/BuiltInRegistries";
    const REGS = "net/minecraft/core/registries/Registries";
    const realEntityReg = { __cls: REG, __e: { reg: "entity_type" } };
    const realEntityKey = { __cls: RK, __e: { regKey: "entity_type" } };

    rt.registerNativeClass(ID, {
        engine: true,
        staticMethods: {
            "fromNamespaceAndPath(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resources/Identifier;": (ns, p) => ({
                __cls: ID, __e: { ns, p }, _ns: ns, _path: p, toString: () => ns + ":" + p,
            }),
        },
    });
    rt.registerNativeClass(RK, {
        engine: true,
        staticMethods: {
            "create(Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/Identifier;)Lnet/minecraft/resources/ResourceKey;": (rk, id) => ({
                __cls: RK, __e: { rk, id }, _registry: rk, _id: id,
            }),
        },
    });
    rt.registerNativeClass(REGS, { engine: true, staticFields: { ENTITY_TYPE: realEntityKey } });
    rt.registerNativeClass(BIR, { engine: true, staticFields: { ENTITY_TYPE: realEntityReg } });
    rt.registerNativeClass(REG, {
        engine: true,
        staticMethods: {
            "register(Lnet/minecraft/core/Registry;Lnet/minecraft/resources/Identifier;Ljava/lang/Object;)Ljava/lang/Object;": (reg, id, val) => {
                regCalls.push({ reg, id: id._ns + ":" + id._path, val });
                return val;
            },
        },
    });
    rt.registerNativeClass("net/fabricmc/fabric/api/object/builder/v1/entity/FabricDefaultAttributeRegistry", {
        engine: true,
        staticMethods: {
            "register(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/entity/ai/attributes/AttributeSupplier;)V": (et, sup) => {
                attrCalls.push({ et, sup });
            },
        },
    });
    rt.registerNativeClass("net/fabricmc/fabric/api/client/rendering/v1/EntityRendererRegistry", {
        engine: true,
        staticMethods: {
            "register(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/client/renderer/entity/EntityRendererProvider;)V": (et, prov) => {
                renCalls.push({ et, prov });
            },
        },
    });
    rt.registerNativeClass("net/fabricmc/fabric/api/client/rendering/v1/ModelLayerRegistry", {
        engine: true,
        staticMethods: {
            "registerModelLayer(Lnet/minecraft/client/model/geom/ModelLayerLocation;Lnet/fabricmc/fabric/api/client/rendering/v1/ModelLayerRegistry$TexturedLayerDefinitionProvider;)V": (loc, prov) => {
                layerCalls.push({ loc, def: prov.__jsCallable() });
            },
        },
    });

    // Verify 1.20 compat shims survive engine.owns() filtering and populate staticFields
    assert.ok(rt.nativeClasses.has("net/minecraft/world/item/SwordItem"), "SwordItem compat shim must be registered in engine mode");
    assert.ok(rt.nativeClasses.has("net/minecraft/client/model/HierarchicalModel"), "HierarchicalModel compat shim must be registered in engine mode");
    assert.ok(rt.nativeClasses.has("net/fabricmc/fabric/api/object/builder/v1/block/FabricBlockSettings"), "FabricBlockSettings compat shim must be registered in engine mode");
    assert.ok(rt.getStatic("net/fabricmc/fabric/api/client/rendering/v1/HudRenderCallback", "EVENT"), "HudRenderCallback.EVENT must be populated in engine mode");
    assert.ok(rt.getStatic("net/minecraft/world/item/Tiers", "DIAMOND"), "Tiers.DIAMOND must be populated in engine mode");
    assert.ok(rt.getStatic("net/minecraft/world/level/material/Material", "STONE"), "Material.STONE must be populated in engine mode");
    assert.ok(rt.getStatic("net/fabricmc/fabric/api/blockrenderlayer/v1/BlockRenderLayerMap", "INSTANCE"), "BlockRenderLayerMap.INSTANCE must be populated in engine mode");

    rt.__bridgeCtx._ensureForgeLoaderShims();
    const bus = B.createModEventBus("arachnid");
    const fgRegs = rt.getStatic("net/minecraftforge/registries/ForgeRegistries", "ENTITY_TYPES");
    const dr = rt.invokeStatic("net/minecraftforge/registries/DeferredRegister", "create", "(Lnet/minecraftforge/registries/IForgeRegistry;Ljava/lang/String;)Lnet/minecraftforge/registries/DeferredRegister;", [fgRegs, "arachnid"]);
    let seenPendingRk = null;
    const spiderType = { __cls: "net/minecraft/world/entity/EntityType", name: "wolf_spider" };
    const holder = dr.register("wolf_spider", {
        __cls: "java/util/function/Supplier",
        __samName: "get",
        __jsCallable: () => { seenPendingRk = rt._pendingRegKey; return spiderType; },
    });
    dr.register(bus);

    assert.equal(regCalls.length, 1);
    assert.equal(regCalls[0].id, "arachnid:wolf_spider");
    assert.equal(regCalls[0].val, spiderType);
    assert.ok(seenPendingRk && seenPendingRk._id && seenPendingRk._id._ns === "arachnid" && seenPendingRk._id._path === "wolf_spider");
    assert.equal(holder.get(), spiderType);

    const attrEv = rt.__bridgeCtx.makeObj("net/minecraftforge/event/entity/EntityAttributeCreationEvent", {});
    const fakeAttrs = { __cls: "net/minecraft/world/entity/ai/attributes/AttributeSupplier" };
    attrEv.put(spiderType, fakeAttrs);
    assert.equal(attrCalls.length, 1);
    assert.equal(attrCalls[0].et, spiderType);

    const renEv = rt.__bridgeCtx.makeObj("net/minecraftforge/client/event/EntityRenderersEvent$RegisterRenderers", {});
    const fakeProv = { __cls: "net/minecraft/client/renderer/entity/EntityRendererProvider" };
    renEv.registerEntityRenderer(spiderType, fakeProv);
    assert.equal(renCalls.length, 1);
    assert.equal(renCalls[0].prov, fakeProv);

    const layerEv = rt.__bridgeCtx.makeObj("net/minecraftforge/client/event/EntityRenderersEvent$RegisterLayerDefinitions", {});
    const fakeLoc = { __cls: "net/minecraft/client/model/geom/ModelLayerLocation" };
    const fakeLayerDef = { __cls: "net/minecraft/client/model/geom/builders/LayerDefinition" };
    layerEv.registerLayerDefinition(fakeLoc, { __cls: "java/util/function/Supplier", __samName: "get", __jsCallable: () => fakeLayerDef });
    assert.equal(layerCalls.length, 1);
    assert.equal(layerCalls[0].def, fakeLayerDef);
});

test("1.21->26.3 class/package remaps cover pack resources, cuboid transforms, ARGB, RenderType, and ForgeConfigAPIPort v4->v5", () => {
    const ctx = makeCtx(false);
    const T = ctx.EaglerJvmTranslator;
    const cases = [
        ["net/minecraft/resources/ResourceLocation", "net/minecraft/resources/Identifier"],
        ["net/minecraft/resources/ResourceLocation$Serializer", "net/minecraft/resources/Identifier$Serializer"],
        ["net/minecraft/server/packs/AbstractPackResources", "net/minecraft/server/packs/AbstractPackMetadataResources"],
        ["net/minecraft/server/packs/CompositePackResources", "net/minecraft/server/packs/OverlayedPackResources"],
        ["net/minecraft/server/packs/metadata/MetadataSectionSerializer", "net/minecraft/server/packs/metadata/MetadataSectionType"],
        ["net/minecraft/client/renderer/block/model/ItemTransform$Deserializer", "net/minecraft/client/resources/model/cuboid/ItemTransform$Deserializer"],
        ["net/minecraft/client/renderer/block/model/ItemTransforms$Deserializer", "net/minecraft/client/resources/model/cuboid/ItemTransforms$Deserializer"],
        ["net/minecraft/util/FastColor$ARGB32", "net/minecraft/util/ARGB"],
        ["net/minecraft/world/level/BlockAndTintGetter", "net/minecraft/client/renderer/block/BlockAndTintGetter"],
        ["net/minecraft/advancements/criterion/EntityPredicate$Builder", "net/minecraft/advancements/predicates/entity/EntityPredicate$Builder"],
        ["net/minecraft/advancements/criterion/SimpleCriterionTrigger$SimpleInstance", "net/minecraft/advancements/triggers/SimpleCriterionTrigger$SimpleInstance"],
        ["net/minecraft/resources/HolderSetCodec", "net/minecraft/core/registries/codec/HolderSetCodec"],
        ["net/minecraft/core/cauldron/CauldronInteraction$InteractionMap", "net/minecraft/core/cauldron/CauldronInteraction$Dispatcher"],
        ["Lnet/minecraft/client/renderer/RenderType;", "Lnet/minecraft/client/renderer/rendertype/RenderType;"],
        // Inner CompositeState must NOT be rewritten to rendertype/RenderType$CompositeState
        ["Lnet/minecraft/client/renderer/RenderType$CompositeState;", "Lnet/minecraft/client/renderer/RenderType$CompositeState;"],
        ["fuzs/forgeconfigapiport/fabric/api/neoforge/v4/NeoForgeModConfigEvents$Loading", "fuzs/forgeconfigapiport/fabric/api/v5/ModConfigEvents$Loading"],
        ["fuzs/forgeconfigapiport/fabric/api/forge/v4/ForgeModConfigEvents$Reloading", "fuzs/forgeconfigapiport/fabric/api/v5/ModConfigEvents$Reloading"],
    ];
    for (const [src, want] of cases) {
        assert.equal(T.remapCompatUtf8(src, true, false), want, `Expected ${src} -> ${want}`);
    }
});

test("engine mode bridges NeoForgeConfigRegistry v4->v5, Identifier$Serializer, directory URLs, Pack$ResourcesSupplier, PreparableReloadListener, and BIRR", () => {
    const ctx = makeCtx(true);
    const T = ctx.EaglerJvmTranslator;
    const modJar = makeZip({
        "fabric.mod.json": JSON.stringify({ schemaVersion: 1, id: "gunpacktest", version: "1.0.0", name: "GunPack Test" }),
        "assets/gunpacktest/custom/default_pack/gunpack.meta.json": "{\"namespace\":\"gunpacktest\"}",
        "assets/gunpacktest/custom/default_pack/data/gun.json": "{\"ok\":true}",
    });
    const em = T.engineMods({
        side: "client",
        table: { allocs: [], classes: [], strings: [] },
        jars: [{ filename: "gunpacktest.jar", bytes: modJar }],
    });
    const rt = em.runtime;
    em.attach(new Proxy({}, {
        get(_t, prop) {
            if (prop === "x_fsMount" || prop === "x_initializeClass") return undefined;
            if (prop === "x_thread" || prop === "x_peerClass" || prop === "x_classOf") return () => ({});
            if (prop === "x_peer") return (v) => ({ _v: v });
            return () => 0;
        },
    }));
    em.load();

    // 1. Directory resource URLs resolve to jar:file:///mods/... with _jarOwner for JarURLConnection.
    const dirUrl = rt._resourceURL("assets/gunpacktest/custom/default_pack");
    assert.ok(dirUrl && dirUrl._protocol === "jar" && dirUrl._jarOwner && dirUrl._jarOwner.file === "gunpacktest.jar");
    const conn = rt.invokeVirtual(dirUrl, "openConnection", "()Ljava/net/URLConnection;", []);
    const jf = rt.invokeVirtual(conn, "getJarFile", "()Ljava/util/jar/JarFile;", []);
    const en = rt.invokeVirtual(jf, "entries", "()Ljava/util/Enumeration;", []);
    const found = [];
    while (rt.invokeInterface(en, "java/util/Enumeration", "hasMoreElements", "()Z", [])) {
        const je = rt.invokeInterface(en, "java/util/Enumeration", "nextElement", "()Ljava/lang/Object;", []);
        const nm = String(rt.invokeVirtual(je, "getName", "()Ljava/lang/String;", []));
        if (nm.startsWith("assets/gunpacktest/custom/default_pack/")) found.push(nm);
    }
    assert.equal(found.length, 2);

    // 2. ForgeConfigAPIPort v4 -> v5 bridge delegates to ConfigTracker.INSTANCE.registerConfig and returns ModConfig.
    const regCalls = [];
    const fakeModCfg = { __cls: "net/neoforged/fml/config/ModConfig" };
    rt.registerNativeClass("net/neoforged/fml/config/IConfigSpec", { engine: true, isInterface: true, methods: { "isEmpty()Z": () => 0 } });
    rt.registerNativeClass("net/neoforged/fml/config/ConfigTracker", {
        engine: true,
        staticFields: { INSTANCE: { __cls: "net/neoforged/fml/config/ConfigTracker" } },
        methods: {
            "registerConfig(Lnet/neoforged/fml/config/ModConfig$Type;Lnet/neoforged/fml/config/IConfigSpec;Ljava/lang/String;Ljava/lang/String;)Lnet/neoforged/fml/config/ModConfig;": (t, s, m, f) => {
                regCalls.push({ t, s, m, f });
                return fakeModCfg;
            },
        },
    });
    const fakeSpec = { __cls: "net/neoforged/fml/config/IConfigSpec", __interfaces: ["net/neoforged/fml/config/IConfigSpec"] };
    const fakeType = { __cls: "net/neoforged/fml/config/ModConfig$Type", _enumName: "CLIENT" };
    const v4Inst = rt.getStatic("fuzs/forgeconfigapiport/fabric/api/neoforge/v4/NeoForgeConfigRegistry", "INSTANCE");
    const gotCfg = rt.invokeInterface(v4Inst, "fuzs/forgeconfigapiport/fabric/api/neoforge/v4/NeoForgeConfigRegistry", "register",
        "(Ljava/lang/String;Lnet/neoforged/fml/config/ModConfig$Type;Lnet/neoforged/fml/config/IConfigSpec;Ljava/lang/String;)Lnet/neoforged/fml/config/ModConfig;",
        ["gunpacktest", fakeType, fakeSpec, "gunpacktest-client.toml"]);
    assert.equal(gotCfg, fakeModCfg);
    assert.equal(regCalls.length, 1);
    assert.equal(regCalls[0].m, "gunpacktest");
    assert.equal(regCalls[0].f, "gunpacktest-client.toml");

    // 3. Identifier$Serializer is registered with JsonDeserializer/JsonSerializer interfaces.
    const idSerCls = rt.nativeClasses.get("net/minecraft/resources/Identifier$Serializer");
    assert.ok(idSerCls && idSerCls.interfaces.includes("com/google/gson/JsonDeserializer") && idSerCls.interfaces.includes("com/google/gson/JsonSerializer"));

    // 4. _onDefineClass synthesizes Pack$ResourcesSupplier openMetadata/openResources, PackResources on AbstractPackMetadataResources, and 26.3 SharedState reload.
    const fakeSupCls = {
        name: "test/MyPackSupplier", superName: "java/lang/Object",
        interfaces: ["net/minecraft/server/packs/repository/Pack$ResourcesSupplier"],
        isNative: false, isInterface: false,
        methodDefs: {
            "openPrimary(Lnet/minecraft/server/packs/PackLocationInfo;)Lnet/minecraft/server/packs/PackResources;": { name: "openPrimary", descriptor: "(Lnet/minecraft/server/packs/PackLocationInfo;)Lnet/minecraft/server/packs/PackResources;" },
            "openFull(Lnet/minecraft/server/packs/PackLocationInfo;Lnet/minecraft/server/packs/repository/Pack$Metadata;)Lnet/minecraft/server/packs/PackResources;": { name: "openFull", descriptor: "(Lnet/minecraft/server/packs/PackLocationInfo;Lnet/minecraft/server/packs/repository/Pack$Metadata;)Lnet/minecraft/server/packs/PackResources;" },
        },
        methods: {},
    };
    rt._onDefineClass(fakeSupCls);
    assert.ok(fakeSupCls.methodDefs["openMetadata(Lnet/minecraft/server/packs/PackLocationInfo;)Lnet/minecraft/server/packs/PackMetadataResources;"]);
    assert.ok(fakeSupCls.methodDefs["openResources(Lnet/minecraft/server/packs/PackLocationInfo;Lnet/minecraft/server/packs/repository/Pack$Metadata;)Ljava/util/stream/Stream;"]);

    const fakePackCls = {
        name: "test/MyDelegatingPack", superName: "net/minecraft/server/packs/AbstractPackMetadataResources",
        interfaces: [], isNative: false, isInterface: false,
        methodDefs: {
            "getNamespaces(Lnet/minecraft/server/packs/PackType;)Ljava/util/Set;": { name: "getNamespaces", descriptor: "(Lnet/minecraft/server/packs/PackType;)Ljava/util/Set;" },
        },
        methods: {},
    };
    rt._onDefineClass(fakePackCls);
    assert.ok(fakePackCls.interfaces.includes("net/minecraft/server/packs/PackResources"));

    const fakeReloadCls = {
        name: "test/MyLegacyReloader", superName: "java/lang/Object",
        interfaces: ["net/fabricmc/fabric/api/resource/IdentifiableResourceReloadListener"],
        isNative: false, isInterface: false,
        methodDefs: {
            "reload(Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;Lnet/minecraft/server/packs/resources/ResourceManager;Lnet/minecraft/util/profiling/ProfilerFiller;Lnet/minecraft/util/profiling/ProfilerFiller;Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;": {
                name: "reload",
                descriptor: "(Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;Lnet/minecraft/server/packs/resources/ResourceManager;Lnet/minecraft/util/profiling/ProfilerFiller;Lnet/minecraft/util/profiling/ProfilerFiller;Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",
            },
        },
        methods: {},
    };
    rt._onDefineClass(fakeReloadCls);
    assert.ok(fakeReloadCls.methodDefs["reload(Lnet/minecraft/server/packs/resources/PreparableReloadListener$SharedState;Ljava/util/concurrent/Executor;Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"]);

    // 5. BuiltinItemRendererRegistry registers and retrieves custom item renderers in engine mode.
    const birrInst = rt.getStatic("net/fabricmc/fabric/api/client/rendering/v1/BuiltinItemRendererRegistry", "INSTANCE");
    const fakeItem = { __cls: "net/minecraft/world/item/Item" };
    const fakeRen = { __cls: "net/fabricmc/fabric/api/client/rendering/v1/BuiltinItemRendererRegistry$DynamicItemRenderer" };
    rt.invokeInterface(birrInst, "net/fabricmc/fabric/api/client/rendering/v1/BuiltinItemRendererRegistry", "register",
        "(Lnet/minecraft/world/level/ItemLike;Lnet/fabricmc/fabric/api/client/rendering/v1/BuiltinItemRendererRegistry$DynamicItemRenderer;)V",
        [fakeItem, fakeRen]);
    const gotRen = rt.invokeInterface(birrInst, "net/fabricmc/fabric/api/client/rendering/v1/BuiltinItemRendererRegistry", "get",
        "(Lnet/minecraft/world/level/ItemLike;)Lnet/fabricmc/fabric/api/client/rendering/v1/BuiltinItemRendererRegistry$DynamicItemRenderer;",
        [fakeItem]);
    assert.equal(gotRen, fakeRen);
});

test("1.21 -> 26.3 runtime compat: comp_N pack section, SLF4J Marker, VertexConsumer/Tooltip/Screens bridges, and legacy datapack normalizer", () => {
    const ctx = makeCtx(true);
    const T = ctx.EaglerJvmTranslator;
    // 1. Section K (record component comp_<N>) remaps in bytecode constant pool.
    const packText = [
        "C",
        "class_2960\t~resources/Identifier",
        "M",
        "1\tfoo",
        "F",
        "2\tbar",
        "S",
        "3\tbaz",
        "G",
        "4\tqux",
        "K",
        "1042\ttexturePath",
    ].join("\n") + "\n";
    assert.equal(T.loadIntermediaryPack(new Uint8Array(zlib.gzipSync(Buffer.from(packText, "utf8")))), true);
    assert.equal(T.remapCompatUtf8("comp_1042", true, false), "texturePath");
    const clsBytes = makeSimpleClassBytes("test/RecordUser", "java/lang/Object", ["comp_1042", "()Lnet/minecraft/class_2960;"]);
    const remapped = T.remap262ClassBytes(clsBytes, true, true);
    const utf8s = [];
    const cpCount = (remapped[8] << 8) | remapped[9];
    for (let i = 1, pos = 10; i < cpCount; i++) {
        const tag = remapped[pos];
        if (tag === 1) {
            const len = (remapped[pos + 1] << 8) | remapped[pos + 2];
            utf8s.push(Buffer.from(remapped.subarray(pos + 3, pos + 3 + len)).toString("utf8"));
            pos += 3 + len;
        } else if (tag === 7 || tag === 8 || tag === 16 || tag === 19 || tag === 20) pos += 3;
        else if (tag === 15) pos += 4;
        else if (tag === 5 || tag === 6) { pos += 9; i++; }
        else pos += 5;
    }
    assert.ok(utf8s.includes("texturePath"), "comp_1042 should remap to texturePath via section K");
    assert.ok(utf8s.includes("()Lnet/minecraft/resources/Identifier;"));

    // 2. Engine runtime + bridge checks: SLF4J Marker stripping, _onDefineClass bridges (Screens, VertexConsumer, ClientTooltipComponent).
    const em = T.engineMods({
        side: "client",
        table: { allocs: [], classes: [], strings: [] },
        jars: [],
    });
    const rt = em.runtime;
    em.attach(new Proxy({}, {
        get(_t, prop) {
            if (prop === "x_fsMount" || prop === "x_initializeClass") return undefined;
            if (prop === "x_thread" || prop === "x_peerClass" || prop === "x_classOf") return () => ({});
            if (prop === "x_peer") return (v) => ({ _v: v });
            return () => 0;
        },
    }));
    em.load();

    // SLF4J Marker overloads strip Marker arg and format message without leaking Marker object.
    const logger = rt.invokeStatic("org/slf4j/LoggerFactory", "getLogger", "(Ljava/lang/String;)Lorg/slf4j/Logger;", ["test.marker"]);
    const marker = rt.invokeStatic("org/slf4j/MarkerFactory", "getMarker", "(Ljava/lang/String;)Lorg/slf4j/Marker;", ["COMPAT"]);
    assert.doesNotThrow(() => {
        rt.invokeInterface(logger, "org/slf4j/Logger", "info", "(Lorg/slf4j/Marker;Ljava/lang/String;Ljava/lang/Object;)V", [marker, "loaded {}", 42]);
    });

    // Fabric API Screens 1.21 -> 26.3 static aliases (getClient/getButtons/getTextRenderer -> getMinecraft/getWidgets/getFont).
    const fakeMc = { __cls: "net/minecraft/client/Minecraft" };
    const fakeFont = { __cls: "net/minecraft/client/gui/Font" };
    const fakeWidgets = { __cls: "java/util/ArrayList" };
    const screensCls = {
        name: "net/fabricmc/fabric/api/client/screen/v1/Screens",
        superName: "java/lang/Object",
        interfaces: [],
        isNative: false,
        isInterface: false,
        methodDefs: {
            "getMinecraft(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/Minecraft;": { name: "getMinecraft", descriptor: "(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/Minecraft;", accessFlags: 9 },
            "getWidgets(Lnet/minecraft/client/gui/screens/Screen;)Ljava/util/List;": { name: "getWidgets", descriptor: "(Lnet/minecraft/client/gui/screens/Screen;)Ljava/util/List;", accessFlags: 9 },
            "getFont(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/gui/Font;": { name: "getFont", descriptor: "(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/gui/Font;", accessFlags: 9 },
        },
        methods: {
            "getMinecraft(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/Minecraft;": () => fakeMc,
            "getWidgets(Lnet/minecraft/client/gui/screens/Screen;)Ljava/util/List;": () => fakeWidgets,
            "getFont(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/gui/Font;": () => fakeFont,
        },
    };
    rt.definedClasses.set(screensCls.name, screensCls);
    rt._onDefineClass(screensCls);
    assert.equal(rt.invokeStatic(screensCls.name, "getClient", "(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/Minecraft;", [null]), fakeMc);
    assert.equal(rt.invokeStatic(screensCls.name, "getButtons", "(Lnet/minecraft/client/gui/screens/Screen;)Ljava/util/List;", [null]), fakeWidgets);
    assert.equal(rt.invokeStatic(screensCls.name, "getTextRenderer", "(Lnet/minecraft/client/gui/screens/Screen;)Lnet/minecraft/client/gui/Font;", [null]), fakeFont);

    // 1.21 VertexConsumer subclass gets 26.3 setColor(I), setUv3(FF), setLineWidth(F) bridges.
    const colorCalls = [];
    const vcCls = {
        name: "test/LegacyVertexConsumer",
        superName: "java/lang/Object",
        interfaces: ["com/mojang/blaze3d/vertex/VertexConsumer"],
        isNative: false,
        isInterface: false,
        methodDefs: {
            "setColor(IIII)Lcom/mojang/blaze3d/vertex/VertexConsumer;": { name: "setColor", descriptor: "(IIII)Lcom/mojang/blaze3d/vertex/VertexConsumer;", accessFlags: 1 },
        },
        methods: {
            "setColor(IIII)Lcom/mojang/blaze3d/vertex/VertexConsumer;": function(r, g, b, a) { colorCalls.push([r, g, b, a]); return this; },
        },
    };
    rt.definedClasses.set(vcCls.name, vcCls);
    rt._onDefineClass(vcCls);
    const vcObj = { __cls: vcCls.name };
    assert.equal(rt.invokeVirtual(vcObj, "setColor", "(I)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [0x80112233 | 0]), vcObj);
    assert.deepEqual(colorCalls, [[0x11, 0x22, 0x33, 0x80]]);
    assert.equal(rt.invokeVirtual(vcObj, "setUv3", "(FF)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [0.5, 0.5]), vcObj);
    assert.equal(rt.invokeVirtual(vcObj, "setLineWidth", "(F)Lcom/mojang/blaze3d/vertex/VertexConsumer;", [2.0]), vcObj);

    // 1.21 ClientTooltipComponent subclass gets 26.3 getHeight(Font)I, extractImage, extractText bridges.
    const tipCls = {
        name: "test/LegacyTooltip",
        superName: "java/lang/Object",
        interfaces: ["net/minecraft/client/gui/screens/inventory/tooltip/ClientTooltipComponent"],
        isNative: false,
        isInterface: false,
        methodDefs: {
            "getHeight()I": { name: "getHeight", descriptor: "()I", accessFlags: 1 },
            "renderImage(Lnet/minecraft/client/gui/Font;IILnet/minecraft/client/gui/GuiGraphicsExtractor;)V": { name: "renderImage", descriptor: "(Lnet/minecraft/client/gui/Font;IILnet/minecraft/client/gui/GuiGraphicsExtractor;)V", accessFlags: 1 },
            "renderText(Lnet/minecraft/client/gui/Font;IILorg/joml/Matrix4f;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;)V": { name: "renderText", descriptor: "(Lnet/minecraft/client/gui/Font;IILorg/joml/Matrix4f;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;)V", accessFlags: 1 },
        },
        methods: {
            "getHeight()I": () => 36,
            "renderImage(Lnet/minecraft/client/gui/Font;IILnet/minecraft/client/gui/GuiGraphicsExtractor;)V": () => {},
            "renderText(Lnet/minecraft/client/gui/Font;IILorg/joml/Matrix4f;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;)V": () => {},
        },
    };
    rt.definedClasses.set(tipCls.name, tipCls);
    rt._onDefineClass(tipCls);
    const tipObj = { __cls: tipCls.name };
    assert.equal(rt.invokeVirtual(tipObj, "getHeight", "(Lnet/minecraft/client/gui/Font;)I", [fakeFont]), 36);
    assert.ok(tipCls.methodDefs["extractImage(Lnet/minecraft/client/gui/Font;IIIILnet/minecraft/client/gui/GuiGraphicsExtractor;)V"]);
    assert.ok(tipCls.methodDefs["extractText(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/gui/Font;II)V"]);

    // Key 1.21 -> 26.3 shims present in translator source (first-person BIRR, AvatarRenderer, ModelPart.getAllParts, AbstractWidget, runTick bridge, legacy recipe map).
    assert.ok(translatorSource.includes("_LEGACY_RECIPE_REF_MAP"));
    assert.ok(translatorSource.includes('rt._lookupMethodHierarchy(rCls,"renderFirstPerson",fpDesc,true)'));
    assert.ok(translatorSource.includes('c.name==="net/minecraft/client/renderer/entity/player/AvatarRenderer"'));
    assert.ok(translatorSource.includes('c.name==="net/minecraft/client/model/geom/ModelPart"'));
    assert.ok(translatorSource.includes('renderScrollingString'));
    assert.ok(translatorSource.includes('collectDroppedInputMixins(MC_C,"(ZL"+CI+";)V",["runTick","method_1523"],true)'));
});

test("Forge 1.20.1 networking, overlays, tick accessors, DimensionDataStorage, and placed_feature compat", () => {
    const ctx = makeCtx(true);
    const T = ctx.EaglerJvmTranslator;
    assert.ok(bridgeSource.includes('fb("net/minecraftforge/network/NetworkRegistry"'));
    assert.ok(bridgeSource.includes('fb("net/minecraftforge/network/simple/SimpleChannel"'));
    assert.ok(bridgeSource.includes('ctx.regEnum("net/minecraftforge/client/gui/overlay/VanillaGuiOverlay"'));
    assert.ok(bridgeSource.includes('fb("net/minecraftforge/fml/DistExecutor"'));
    assert.ok(bridgeSource.includes('fb("net/minecraftforge/fml/util/ObfuscationReflectionHelper"'));
    assert.ok(bridgeSource.includes('fb("net/minecraftforge/common/ForgeHooks"'));
    assert.ok(bridgeSource.includes('fb("net/minecraftforge/event/ForgeEventFactory"'));
    assert.ok(bridgeSource.includes('net/minecraftforge/entity/PartEntity'));
    assert.ok(bridgeSource.includes('tkMethods.getServer=function()'));
    assert.ok(bridgeSource.includes('rt.newInstance(_CM+"brigadier/CommandDispatcher",[])'));
    assert.ok(translatorSource.includes('net/minecraft/world/entity/ai/attributes/AttributeModifier'));
    assert.ok(translatorSource.includes('net/minecraft/world/entity/ai/attributes/AttributeSupplier$Builder'));
    assert.ok(translatorSource.includes('net/minecraft/world/level/storage/DimensionDataStorage'));
    assert.ok(translatorSource.includes('net/minecraft/world/level/levelgen/feature/configurations/NoneFeatureConfiguration'));
    assert.ok(translatorSource.includes('MapCodec","unitCodec'));
    assert.ok(translatorSource.includes('const realEgg=rt.newInstance("net/minecraft/world/item/SpawnEggItem"'));
    assert.ok(translatorSource.includes('if(regS==="minecraft:worldgen/placed_feature")return"placed_feature";'));
    assert.ok(translatorSource.includes('const vf14="(FFFFFFFFFIIFFF)V";'));
    assert.ok(translatorSource.includes('getPixelRGBA(II)I'));
    assert.ok(translatorSource.includes('meiOld="<init>(Lnet/minecraft/world/effect/MobEffect;II)V"'));
    assert.ok(translatorSource.includes('isrOld="(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z"'));
    assert.ok(translatorSource.includes('c.methodDefs["defineSynchedData()V"]'));
    assert.ok(translatorSource.includes('nativeClasses.has("net/fabricmc/fabric/api/event/Event$CompatShim")'));
    // Exercise runtime DimensionDataStorage and placed_feature normalizer directly
    const rt = T._runtime;
    if (rt && rt._compatNormDataObj) {
        const enc = new TextEncoder();
        rt._registerResource("data/testmod/worldgen/configured_feature/my_feat.json", enc.encode('{"type":"testmod:my_feat","config":{}}'), "testmod");
        const r1 = rt._compatNormDataObj("placed_feature", { feature: "testmod:my_feat", placement: [] });
        assert.equal(r1.ch, true);
        assert.deepEqual(r1.val.feature, { type: "minecraft:no_op" });
        // Native 26.3 feature at worldgen/feature/ stays untouched
        rt._registerResource("data/testmod/worldgen/feature/native_feat.json", enc.encode('{"type":"minecraft:no_op"}'), "testmod");
        const r2 = rt._compatNormDataObj("placed_feature", { feature: "testmod:native_feat", placement: [] });
        assert.equal(r2.ch, false);
        assert.equal(r2.val.feature, "testmod:native_feat");
    }
});

test("Forge 1.20.1 entity ticking, EntityRenderer.submit, RenderTypes, LevelRenderer light, and SimpleChannel bridges", () => {
    // LivingEntity Attribute / MobEffect -> Holder bridges
    assert.ok(translatorSource.includes('["getAttributeValue","(Lnet/minecraft/world/entity/ai/attributes/Attribute;)D","(Lnet/minecraft/core/Holder;)D",0]'));
    assert.ok(translatorSource.includes('["hasEffect","(Lnet/minecraft/world/effect/MobEffect;)Z","(Lnet/minecraft/core/Holder;)Z",1]'));
    // Entity.ENTITY_COUNTER, SynchedEntityData.define, defineSynchedData()V -> (Builder)V, getMinBuildHeight, playSound, knockback, getPersistentData
    assert.ok(translatorSource.includes('ENTITY_COUNTER'));
    assert.ok(translatorSource.includes('self._compatBuilder!=null'));
    assert.ok(translatorSource.includes('const dsdNew="defineSynchedData"+B_D,dsdOld="defineSynchedData()V"'));
    assert.ok(translatorSource.includes('getMinBuildHeight()I'));
    assert.ok(translatorSource.includes('getPersistentData'));
    // RenderType.entityCutoutNoCull -> RenderTypes.entityCutout (26.3 default no-cull)
    assert.ok(translatorSource.includes('["entityCutoutNoCull","entityCutout",idD]'));
    assert.ok(translatorSource.includes('["entityCutoutNoCull","entityCutout",idBD]'));
    assert.ok(!translatorSource.includes('"entityCutoutNoCull","entityCutoutNoCull"'));
    // LevelRenderer.getLightColor via BlockAndLightGetter.getBrightness + getLightEmission
    assert.ok(translatorSource.includes('if(c.name==="net/minecraft/client/renderer/LevelRenderer")'));
    assert.ok(translatorSource.includes('const BALG="net/minecraft/world/level/BlockAndLightGetter"'));
    // Legacy EntityRenderer.render(...) -> submit(...) bridge + BirrRecVc 14-arg vertex
    assert.ok(translatorSource.includes('if(legacyEntRenDesc){'));
    assert.ok(translatorSource.includes('clsObj.methods["submit"+subD]='));
    assert.ok(translatorSource.includes('c.name==="net/minecraft/client/renderer/entity/EntityRenderers"'));
    // RegisterCommandsEvent -> Fabric API CommandRegistrationCallback.EVENT
    assert.ok(bridgeSource.includes('CommandRegistrationCallback'));
    // Forge SimpleChannel -> Fabric API 26.3 clientboundPlay/serverboundPlay + PlayNetworking + PlayerLookup
    assert.ok(bridgeSource.includes('webcraft/compat/ForgeSimplePayload'));
    assert.ok(bridgeSource.includes('webcraft/compat/ForgeSimpleCodec'));
    assert.ok(bridgeSource.includes('webcraft/compat/ForgeSimpleS2CHandler'));
    assert.ok(bridgeSource.includes('webcraft/compat/ForgeSimpleC2SHandler'));
    assert.ok(bridgeSource.includes('rt.invokeStatic(PTR,"clientboundPlay"'));
    assert.ok(bridgeSource.includes('rt.invokeStatic(PTR,"serverboundPlay"'));
    assert.ok(bridgeSource.includes('net/fabricmc/fabric/api/networking/v1/PlayerLookup'));
});
