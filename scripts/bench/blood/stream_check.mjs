import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import {brotliCompressSync, gzipSync, constants} from "node:zlib";

const {cases, modules} = JSON.parse(readFileSync(0, "utf8"));
const sizes = {};

async function run(name, bytes, cases) {
  const {instance: {exports: e}} = await WebAssembly.instantiate(bytes, {});
  e.__wasm_call_ctors?.();
  const memory = e.memory;
  const scratch = name === "blood" ? memory.grow(8) * 65536 : 0;
  if (name !== "blood" && memory.buffer.byteLength < 4 * 1024 * 1024) memory.grow(64);
  const mem = new Uint8Array(memory.buffer);
  const state = name === "blood" ? scratch : 0;
  const header = name === "blood" ? scratch + 0x1000 : e.u4_inbuf();
  const input = name === "blood" ? scratch + 0x2000 : header;
  const output = name === "blood" ? scratch + 0x20000 : 0x30000;
  for (const c of cases) {
    const encoded = Buffer.from(c.input, "base64");
    const raw = Buffer.from(c.output, "base64");
    mem.set(encoded.subarray(0, 5), header);
    const target = name === "blood"
      ? e.blood_u4_init(c.mode, header, 5, state)
      : e.u4_init(c.mode, header);
    assert.equal(target, raw.length, name + " header");
    let pos = 5;
    while (pos < encoded.length) {
      let end = Math.min(encoded.length, pos + 1 + ((pos * 17) % 4093));
      // The C reference has no carry-over UTF-8 bytes, while Blood keeps
      // partial codepoints in its state across arbitrary chunk boundaries.
      if (name !== "blood") {
        while (end > pos && end < encoded.length &&
               (encoded[end] & 0xc0) === 0x80) end--;
        if (end === pos) end++;
      }
      mem.set(encoded.subarray(pos, end), input);
      const got = name === "blood"
        ? e.blood_u4_feed(state, input, end - pos, output, raw.length)
        : e.u4_feed(input, end - pos, output);
      assert(got >= 0, name + " feed " + got);
      pos = end;
    }
    const finish = name === "blood" ? e.blood_u4_finish(state) : e.u4_finish();
    assert.equal(finish, 0, name + " finish");
    assert.deepEqual(Buffer.from(mem.subarray(output, output + raw.length)), raw, name + " bytes");
  }
}

for (const [name, encoded] of Object.entries(modules)) {
  const bytes = Buffer.from(encoded, "base64");
  await run(name, bytes, cases);
  sizes[name] = {
    bytes: bytes.length,
    gzip9: gzipSync(bytes, {level: 9}).length,
    brotli11: brotliCompressSync(bytes, {params: {[constants.BROTLI_PARAM_QUALITY]: 11}}).length,
    base64: encoded.length,
  };
}
{
  const bytes = Buffer.from(modules.blood, "base64");
  const {instance: {exports: e}} = await WebAssembly.instantiate(bytes, {});
  const mem = new Uint8Array(e.memory.buffer);
  const state = 0x10000, header = 0x11000, input = 0x12000, output = 0x30000;
  const c = cases.find(v => v.mode === 0 && Buffer.from(v.output, "base64").length > 0);
  const encoded = Buffer.from(c.input, "base64");
  const raw = Buffer.from(c.output, "base64");
  mem.set(encoded.subarray(0, 5), header);
  assert.equal(e.blood_u4_init(c.mode, header, 5, state), raw.length);
  mem.set(encoded.subarray(5), input);
  assert.equal(e.blood_u4_feed(state, input, encoded.length - 5, output, raw.length), raw.length);
  mem[input + encoded.length - 5] = 0x41;
  assert.equal(e.blood_u4_feed(state, input + encoded.length - 5, 1, output, raw.length), -5);
}
console.log(cases.length + " streaming round trips per module");
console.table(sizes);
