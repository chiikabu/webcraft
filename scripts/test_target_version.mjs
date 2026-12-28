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

reload(modrinthPath, "not-a-version");
assert.equal(globalThis.MinecraftWebModrinth.getTargetMinecraftVersion(), "26.3");
console.log("TARGET_VERSION_PASS");
