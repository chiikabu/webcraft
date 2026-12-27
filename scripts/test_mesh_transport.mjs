// Exercise both production kernels and their actual transfer lists with the benchmark fixtures.
import assert from "node:assert/strict";
import {execFileSync} from "node:child_process";
import {readFileSync} from "node:fs";
import {test} from "node:test";
import {fileURLToPath} from "node:url";
import vm from "node:vm";

const fixtures = JSON.parse(execFileSync(process.env.PYTHON || (process.platform === "win32" ? "python" : "python3"), [
	"-B", "-c", "import json, neon_bench; print(json.dumps(neon_bench.build_mesh_bench_fixtures()))"
], {cwd: fileURLToPath(new URL("./bench/", import.meta.url))}));
const script = name => readFileSync(new URL("../target_teavm_263/wasm-gc/minecraft-web-" + name + ".js", import.meta.url), "utf8");
const pageSource = script("mesh");
const kernelSource = script("mesh-worker");

function exercise(wasm, cores) {
	let port, ready, allocations = 0, slabBytes;
	const common = {ArrayBuffer, Uint8Array, Int32Array, performance, atob, console: {log() {}, warn: console.warn}};
	const kernel = {
		...common, importScripts() {}, __minecraftWebDisableWasmMesh: !wasm,
		postMessage(message, transfer) {
			if (message.ready) { ready = message; return; }
			if (message.ret && !message.poolUsed) allocations++;
			port.onmessage({data: structuredClone(message, {transfer})});
		}
	};
	kernel.self = kernel;
	vm.runInNewContext(kernelSource, kernel);
	assert.equal(ready.wasm, wasm);
	class Worker {
		constructor() { port = this; }
		postMessage(message, transfer) {
			if (message.buf) slabBytes = message.buf.byteLength;
			kernel.onmessage({data: structuredClone(message, {transfer})});
		}
	}
	const page = {...common, Worker, URL, location: new URL("https://example.org/?meshworkers=1"), navigator: {hardwareConcurrency: cores}};
	vm.runInNewContext(pageSource, page);
	const mesh = page.__twitMesh;
	mesh.ensureWorkers();
	port.onmessage({data: ready});
	const memory = new ArrayBuffer(512 * 1024);
	function send(input) {
		const src = Buffer.from(input, "base64");
		new Uint8Array(memory).set(src);
		mesh.post(memory, 0, src.length);
	}
	send(fixtures.reset_b64);
	send(fixtures.defs_b64);
	send(fixtures.tags_b64);
	function run(input) {
		send(input);
		const len = mesh.peek();
		assert.ok(len >= 64);
		mesh.take(memory, 0);
		assert.equal(mesh.peek(), -1);
		const header = new Int32Array(memory, 0, 16);
		assert.equal(header[3], 0);
		header[11] = 0; // kernel time
		return Buffer.from(memory.slice(0, len));
	}
	const first = run(fixtures.jobs.surface_terrain_ao);
	assert.ok(first.length > 128 * 1024 && first.length <= 192 * 1024);
	const inputSize = slabBytes;
	assert.ok(first.length > inputSize);
	for (let i = 1; i < 4; i++) assert.ok(run(fixtures.jobs.surface_terrain_ao).equals(first));
	assert.equal(allocations, 1, "only the first surface job should need a separate output slab");
	assert.equal(run(fixtures.jobs.empty_air).length, 64);
	assert.equal(run(fixtures.jobs.empty_air).length, 64);
	assert.equal(slabBytes, inputSize, "small results should return to the small slab");
	assert.equal(mesh.report(true).completed, 6);
	mesh.dispose();
	return first;
}

for (const cores of [4, 16]) {
	test("surface mesh buffer reuse and byte parity on " + cores + " cores", () => {
		assert.ok(exercise(true, cores).equals(exercise(false, cores)));
	});
}
