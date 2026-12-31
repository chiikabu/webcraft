#!/usr/bin/env node
// Target-version abstraction regression checks for the translator, bridge, and Modrinth client.
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";

const require = createRequire(import.meta.url);
const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const translatorPath = path.join(repo, "target_teavm_263", "wasm-gc", "minecraft-web-jvm-translator.js");
const bridgePath = path.join(repo, "target_teavm_263", "wasm-gc", "minecraft-web-jvm-bridge.js");
const modrinthPath = path.join(repo, "target_teavm_263", "wasm-gc", "minecraft-web-modrinth.js");

function reload(modulePath, target) {
	if (target === undefined) {
		delete globalThis.__minecraftWebTargetVersion;
	} else {
		globalThis.__minecraftWebTargetVersion = target;
	}
	delete require.cache[require.resolve(modulePath)];
	require(modulePath);
}

reload(translatorPath);
assert.equal(globalThis.EaglerJvmTranslator.targetMinecraftVersion, "26.3");
assert.equal(globalThis.EaglerJvmTranslator.targetMinecraftFamily, "26.3");
reload(bridgePath);
assert.equal(globalThis.EaglerJvmBridge.targetMinecraftVersion, "26.3");
assert.equal(globalThis.EaglerJvmBridge.targetMinecraftFamily, "26.3");
reload(modrinthPath);
assert.equal(globalThis.MinecraftWebModrinth.getTargetMinecraftVersion(), "26.3");
assert.equal(globalThis.MinecraftWebModrinth.getTargetMinecraftFamily(), "26.3");

const target = { version: "26.4.1", assetIndex: "36" };
reload(translatorPath, target);
assert.equal(globalThis.EaglerJvmTranslator.targetMinecraftVersion, "26.4.1");
assert.equal(globalThis.EaglerJvmTranslator.targetMinecraftFamily, "26.4");
reload(bridgePath, target);
assert.equal(globalThis.EaglerJvmBridge.targetMinecraftVersion, "26.4.1");
assert.equal(globalThis.EaglerJvmBridge.targetMinecraftFamily, "26.4");
reload(modrinthPath, target);
assert.equal(globalThis.MinecraftWebModrinth.getTargetMinecraftVersion(), "26.4.1");
assert.equal(globalThis.MinecraftWebModrinth.getTargetMinecraftFamily(), "26.4");
const picked = globalThis.MinecraftWebModrinth.pickMatchingDepVersion([
	{ fileUrl: "https://cdn.modrinth.com/26.3.jar", loaders: ["fabric"], gameVersions: ["26.3"], versionNumber: "old", versionType: "release" },
	{ fileUrl: "https://cdn.modrinth.com/26.4.jar", loaders: ["fabric"], gameVersions: ["26.4"], versionNumber: "target", versionType: "release" }
], ["26.4"], "fabric", { strictMc: true });
assert.equal(picked.versionNumber, "target");
const apiVersions = ["26.3", "26.4", "26.4.1"].map(version => ({
	fileUrl: `https://cdn.modrinth.com/${version}.jar`, loaders: ["fabric"], gameVersions: [version],
	versionNumber: `api+${version}`, versionType: "release",
}));
const pickApi = versions => globalThis.MinecraftWebModrinth.pickMatchingDepVersion(
	versions, ["26.4.1"], "fabric", {strictMc: true, force263: true});
assert.equal(pickApi(apiVersions), apiVersions[2]);
assert.equal(pickApi(apiVersions.slice(0, 2)), apiVersions[1]);
assert.equal(pickApi(apiVersions.slice(0, 1)), null);

for (const [version, protocol, dataVersion, resource, minor, data] of [
	["26.3", 777, 5023, 97, 1, 121],
	["26.4", 778, 5136, 104, 0, 129],
	["26.4.1", 779, 5141, 104, 0, 129],
]) {
	reload(translatorPath, {version});
	reload(bridgePath, {version});
	const rt = globalThis.EaglerJvmTranslator.createRuntime();
	globalThis.EaglerJvmBridge.install(rt);
	const shared = "net/minecraft/SharedConstants";
	const world = rt.invokeStatic(shared, "getCurrentVersion", "()Lnet/minecraft/WorldVersion;", []);
	assert.equal(rt.invokeStatic(shared, "getProtocolVersion", "()I", []), protocol);
	assert.equal(rt.invokeVirtual(world, "protocolVersion", "()I", []), protocol);
	const saved = rt.invokeVirtual(world, "dataVersion", "()Lnet/minecraft/world/level/storage/DataVersion;", []);
	assert.equal(rt.invokeVirtual(saved, "version", "()I", []), dataVersion);
	for (const [type, major, patch] of [["CLIENT_RESOURCES", resource, minor], ["SERVER_DATA", data, 0]]) {
		const args = [{_enumName: type}];
		const pack = rt.invokeVirtual(world, "packVersion", "(Lnet/minecraft/server/packs/PackType;)Lnet/minecraft/server/packs/metadata/pack/PackFormat;", args);
		assert.equal(rt.invokeVirtual(pack, "major", "()I", []), major);
		assert.equal(rt.invokeVirtual(pack, "minor", "()I", []), patch);
		assert.equal(rt.invokeVirtual(world, "getPackVersion", "(Lnet/minecraft/server/packs/PackType;)I", args), major);
	}
}

reload(modrinthPath, "not-a-version");
assert.equal(globalThis.MinecraftWebModrinth.getTargetMinecraftVersion(), "26.3");
console.log("TARGET_VERSION_PASS");
