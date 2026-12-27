import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { brotliCompressSync, gzipSync } from "node:zlib";

const { cases, modules } = JSON.parse(readFileSync(0, "utf8"));
const sizes = {};
for (const [file, data] of Object.entries(modules)) {
    const bytes = Buffer.from(data, "base64");
    const { instance: { exports: e } } = await WebAssembly.instantiate(bytes, {});
    e.__wasm_call_ctors?.();
    // Grow beyond the stack, static data and runtime-owned pages.
    const src = e.memory.grow(8) * 65536;
    const dst = src + 262144;
    const mem = new Uint8Array(e.memory.buffer);
    for (const [i, [mode, input, output]] of cases.entries()) {
        const encoded = Buffer.from(input, "base64");
        const raw = Buffer.from(output, "base64");
        assert(encoded.length <= dst - src && raw.length < mem.length - dst);
        mem.set(encoded, src);
        mem.fill(0xa5, dst - 1, dst + raw.length + 1);
        const got = e.decode(mode, src, encoded.length, dst, raw.length);
        assert.equal(got, raw.length, file + " case " + i);
        assert(raw.equals(mem.subarray(dst, dst + got)), file + " case " + i + " mismatch");
        assert.equal(mem[dst - 1], 0xa5);
        assert.equal(mem[dst + got], 0xa5);
        if (raw.length) {
            assert(e.decode(mode, src, encoded.length, dst, raw.length - 1) < 0);
            assert(e.decode(mode, src, encoded.length - 1, dst, raw.length) < 0);
        }
    }
    assert(e.decode(2, src, 5, dst, 1) < 0);
    assert(e.decode(0, src, 4, dst, 1) < 0);
    sizes[file] = {
        bytes: bytes.length,
        gzip9: gzipSync(bytes, { level: 9 }).length,
        brotli11: brotliCompressSync(bytes).length,
        base64: data.length,
    };
}
console.log(cases.length + " round trips per module with output guard bytes and error checks");
console.table(sizes);
