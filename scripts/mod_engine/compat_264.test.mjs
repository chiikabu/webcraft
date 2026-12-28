import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

function loadTranslator(version) {
    const context = {
        console, TextEncoder, TextDecoder, URL, performance, setTimeout, clearTimeout,
        atob, btoa, Uint8Array, Int8Array, Int16Array, Uint16Array, Int32Array,
        Float32Array, Float64Array, BigInt64Array, DataView, ArrayBuffer,
    };
    context.self = context.window = context;
    context.__minecraftWebTargetVersion = { version };
    vm.createContext(context);
    vm.runInContext(readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url), "utf8"), context);
    return context.EaglerJvmTranslator;
}

test("26.4.1 target accepts its family ranges and keeps 26.3 backcompat", () => {
    const api = loadTranslator("26.4.1");
    assert.equal(api.targetMinecraftVersion, "26.4.1");
    assert.equal(api.targetMinecraftFamily, "26.4");
    assert.equal(api.engineVersionFits("26.4.1", "~26.4-"), true);
    assert.equal(api.engineVersionFits("26.4.1", "26.4.x"), true);
    assert.equal(api.engineVersionFits("26.4.1", ">=26.4 <26.5"), true);
    assert.equal(api.engineVersionFits("26.4.1", "~26.3-"), false);
    assert.equal(api.engineVersionFits("26.4.1", "26.3.x"), false);
});

test("invalid target configuration falls back to 26.3", () => {
    const api = loadTranslator("unknown");
    assert.equal(api.targetMinecraftVersion, "26.3");
    assert.equal(api.targetMinecraftFamily, "26.3");
    assert.equal(api.engineVersionFits("26.3", "26.3.x"), true);
});

function makeUtf8Class(strings) {
    const parts = [];
    const hdr = Buffer.alloc(10);
    hdr.writeUInt32BE(0xcafebabe, 0);
    hdr.writeUInt16BE(0, 4);
    hdr.writeUInt16BE(65, 6);
    hdr.writeUInt16BE(strings.length + 1, 8);
    parts.push(hdr);
    for (const s of strings) {
        const b = Buffer.from(s, "utf8");
        const entry = Buffer.alloc(3 + b.length);
        entry[0] = 1; // CONSTANT_Utf8
        entry.writeUInt16BE(b.length, 1);
        b.copy(entry, 3);
        parts.push(entry);
    }
    // access_flags, this_class, super_class, interfaces_count, fields_count, methods_count, attributes_count
    parts.push(Buffer.alloc(14));
    return new Uint8Array(Buffer.concat(parts));
}

function readUtf8Strings(bytes) {
    const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const cpCount = dv.getUint16(8, false);
    const out = [];
    let p = 10;
    const dec = new TextDecoder();
    for (let i = 1; i < cpCount; i++) {
        const tag = bytes[p++];
        assert.equal(tag, 1);
        const len = dv.getUint16(p, false);
        p += 2;
        out.push(dec.decode(bytes.subarray(p, p + len)));
        p += len;
    }
    return out;
}

test("26.4.1 keeps RenderPipeline/ShaderSource/VertexFormat in blaze3d while remapping renderpearl API types", () => {
    const inputs = [
        "com/mojang/blaze3d/pipeline/RenderPipeline",
        "com/mojang/blaze3d/pipeline/RenderPipeline$Builder",
        "com/mojang/blaze3d/pipeline/ShaderSource",
        "com/mojang/blaze3d/vertex/VertexFormat",
        "com/mojang/blaze3d/vertex/VertexFormatElement",
        "com/mojang/blaze3d/pipeline/CompiledRenderPipeline",
        "com/mojang/blaze3d/buffers/GpuBuffer",
        "com/mojang/blaze3d/systems/GpuDevice",
        "com/mojang/blaze3d/systems/RenderPass",
    ];
    const raw = makeUtf8Class(inputs);

    const api264 = loadTranslator("26.4.1");
    const out264 = readUtf8Strings(api264.remap262ClassBytes(raw, false, false));
    assert.deepEqual(out264, [
        "com/mojang/blaze3d/pipeline/RenderPipeline",
        "com/mojang/blaze3d/pipeline/RenderPipeline$Builder",
        "com/mojang/blaze3d/pipeline/ShaderSource",
        "com/mojang/blaze3d/vertex/VertexFormat",
        "com/mojang/blaze3d/vertex/VertexFormatElement",
        "com/mojang/renderpearl/api/pipeline/CompiledRenderPipeline",
        "com/mojang/renderpearl/api/buffers/GpuBuffer",
        "com/mojang/renderpearl/api/device/GpuDevice",
        "com/mojang/renderpearl/api/commands/RenderPass",
    ]);

    const api263 = loadTranslator("26.3");
    const out263 = readUtf8Strings(api263.remap262ClassBytes(raw, false, false));
    assert.equal(out263[0], "com/mojang/renderpearl/api/pipeline/RenderPipeline");
    assert.equal(out263[1], "com/mojang/renderpearl/api/pipeline/RenderPipeline$Builder");
    assert.equal(out263[2], "com/mojang/renderpearl/api/pipeline/ShaderSource");
    assert.equal(out263[3], "com/mojang/renderpearl/api/vertex/VertexFormat");
    assert.equal(out263[4], "com/mojang/renderpearl/api/vertex/VertexFormatElement");
});

test("26.4.1 Fabric API compat guards and Indigo dormant rules are present", () => {
    const src = readFileSync(new URL("../../target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js", import.meta.url), "utf8");
    assert.match(src, /fabric-command-api-v2\$validateRequirement/);
    assert.match(src, /fabric-command-api-v2\$validateSuggestion/);
    assert.match(src, /net\/minecraft\/commands\/CommandBox/);
    assert.match(src, /fabric-renderer-indigo\.mixins\.json.*RenderPipelinesMixin/);
    assert.match(src, /com\/mojang\/blaze3d\/vertex\/SectionBufferBuilder/);
});
