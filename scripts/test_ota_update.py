"""Cross-language checks for the exact verifier embedded in offline bundles."""

import base64
import hashlib
import html
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import make_offline
import ota_sign


VERSION = dict(schemaVersion=1, version="26.3.3-beta.60", minecraftVersion="26.3", releaseDate="2026-12-20")


def b64(data):
    return base64.b64encode(data).decode("ascii")


class OfflineOta(unittest.TestCase):
    def test_rfc8032(self):
        for i, vector in enumerate(ota_sign.VECTORS, 1):
            with self.subTest(vector=i):
                seed, key, msg, sig = map(bytes.fromhex, vector)
                self.assertEqual(ota_sign.public_key(seed), key)
                self.assertEqual(ota_sign.sign(msg, seed), sig)
                self.assertTrue(ota_sign.verify(msg, sig, key))
                self.assertFalse(ota_sign.verify(msg + b".", sig, key))
                self.assertFalse(ota_sign.verify(msg, sig[:32] + ota_sign.L.to_bytes(32, "little"), key))

    def test_key_and_envelope(self):
        seed, key = ota_sign.generate_keypair()
        with patch.dict(os.environ, WEBCRAFT_OTA_KEY=json.dumps({"seed": b64(seed)})):
            self.assertEqual(ota_sign.load_signing_key(None), seed)
        with patch.dict(os.environ, WEBCRAFT_OTA_KEY=""):
            with self.assertRaisesRegex(ValueError, "requires --ota-key"):
                ota_sign.load_signing_key(None)
        with self.assertRaises(ValueError):
            ota_sign.load_signing_key('{"seed":"AA=="}')
        payload = dict(VERSION, variants={})
        signed = ota_sign.sign_manifest(payload, seed)
        self.assertEqual(signed["payload"], json.dumps(payload, sort_keys=True, separators=(",", ":")))
        self.assertTrue(ota_sign.verify_manifest(signed, b64(key)))
        self.assertFalse(ota_sign.verify_manifest(signed))
        for field in ("payload", "version", "minecraftVersion", "releaseDate", "signature"):
            changed = {**signed, field: "a" + signed[field]}
            self.assertFalse(ota_sign.verify_manifest(changed, b64(key)))

    def test_python_manifests_in_bootstrap(self):
        seed, key = ota_sign.generate_keypair()
        payload = dict(VERSION, variants={"sound": {"cacheKey": "é", "chunks": {}}})
        manifest = ota_sign.sign_manifest(payload, seed)
        # Expose the private digest only in this VM. No WebCrypto in the sandbox.
        src = make_offline.P_BOOT_BOOTSTRAP.replace(
            'Object.defineProperty(window, "__webcraftOtaCrypto"',
            'window.sha512 = sha512; Object.defineProperty(window, "__webcraftOtaCrypto"')
        script = r"""
const {src, vectors, manifest, key, other} = JSON.parse(require("fs").readFileSync(0, "utf8"));
const assert = require("node:assert/strict"), {createHash} = require("node:crypto");
const window = {};
require("node:vm").runInNewContext(src, {
    window, TextEncoder, atob, document: { getElementById: () => null }
});
const api = window.__webcraftOtaCrypto;
assert.ok(Object.isFrozen(api));
assert.equal(Object.getOwnPropertyDescriptor(window, "__webcraftOtaCrypto").writable, false);
for (const [, pub, msg, sig] of vectors) {
    const [m, s, k] = [msg, sig, pub].map(v => Buffer.from(v, "hex"));
    assert.equal(api.verifyEd25519(m, s, k), true);
    s[0] ^= 1;
    assert.equal(api.verifyEd25519(m, s, k), false);
}
for (const len of [0, 1, 2, 3, 55, 56, 63, 64, 111, 112, 127, 128, 129, 3000, 4096]) {
    const data = Buffer.alloc(len + 9, "abc").subarray(9);
    assert.equal(api.sha256Hex(data), createHash("sha256").update(data).digest("hex"));
    assert.equal(Buffer.from(window.sha512(data)).toString("hex"), createHash("sha512").update(data).digest("hex"));
}
assert.equal(api.verifyManifest(manifest, key).version, manifest.version);
assert.equal(api.verifyManifest({...manifest, payload:manifest.payload+" "}, key), null);
assert.equal(api.verifyManifest({...manifest, version:"26.3.99"}, key), null);
assert.equal(api.verifyManifest(manifest, other), null);
const bad = Buffer.from(manifest.signature, "base64");
bad[63] ^= 1;
assert.equal(api.verifyManifest({...manifest, signature:bad.toString("base64")}, key), null);
assert.equal(api.compareVersions("26.3.3-beta.60", "26.3.3-beta.9"), 1);
assert.equal(api.compareVersions("26.3.3-rc.1", "26.3.3"), -1);
"""
        args = dict(src=src, vectors=ota_sign.VECTORS, manifest=manifest, key=b64(key),
                    other=ota_sign.DEFAULT_OTA_PUBKEY_B64)
        subprocess.run(["node", "-e", script], input=json.dumps(args).encode(), check=True)

    def test_offline_target_is_independent_of_the_webcraft_release(self):
        script = r"""
const {bootstrap, target} = JSON.parse(require("fs").readFileSync(0, "utf8"));
const assert = require("node:assert/strict"), vm = require("node:vm");
const window = {}, document = {getElementById: () => null, querySelector: selector =>
    selector === 'meta[name="minecraft-version"]' ? {content: '26.4.1'} : null};
vm.runInNewContext(bootstrap, {window, document, TextEncoder, atob});
const select = window.__webcraftOtaStore.variantData;
const hash = '0'.repeat(64), chunks = {};
for (const id of ['p-boot', 'p-wasm', 'p-rest']) {
    chunks[id] = {size:0, sha256:hash, path:`chunks/${hash}.bin`, enc:id==='p-boot'?'raw-deflate':'bin'};
}
const release = {schemaVersion:1, minecraftVersion:'26.4.1', version:'26.4.2', variants:{silent:{cacheKey:'new', chunks}}};
assert.equal(select(release, 'silent', '26.4.1').cacheKey, 'new');
for (const wrong of ['26.3', '26.4', '26.4.2']) {
    assert.throws(() => select({...release, minecraftVersion:wrong}, 'silent', '26.4.1'), /incompatible/);
}
vm.runInNewContext(target, {window, meta:{version:'26.4.1', assetIndex:'36'}});
assert.equal(window.__minecraftWebTargetVersion.version, '26.4.1');
assert.equal(window.__minecraftWebTargetVersion.assetIndex, '36');
"""
        main = make_offline.BOOT_MAIN
        start = main.index("window.__minecraftWebTargetVersion =")
        self.assertLess(start, main.index("var hasSavedJavaMods"))
        fixture = dict(bootstrap=make_offline.P_BOOT_BOOTSTRAP, target=main[start:main.index(";", start) + 1])
        subprocess.run(["node", "-e", script], input=json.dumps(fixture).encode(), check=True)

    def test_cold_and_warm_unpack(self):
        loader = Path(make_offline.__file__).with_name("minecraft_xz_loader.js").read_text(encoding="utf-8")
        fixture = dict(loader=make_offline._strip_site_only_loader(loader), shell=make_offline.BOOT_SHELL)
        script = r"""
const {loader, shell} = JSON.parse(require("fs").readFileSync(0, "utf8"));
const vm = require("node:vm"), assert = require("node:assert/strict");
const wasm = Buffer.from("0061736d01000000", "hex");
async function start(warm) {
    const ready = Promise.withResolvers(), read = [];
    const tags = new Map(["p-engine", "p-wasm", "p-rest"].map(id => [id, {
        textContent:"stale", parentNode:{removeChild:() => tags.delete(id)}
    }]));
    const ctx = vm.createContext({
        Uint8Array, TextEncoder, TextDecoder, console, setTimeout, navigator:{}, addEventListener() {},
        document:{getElementById:id => tags.get(id), querySelector:() => null},
        location:{search:""}, MinecraftWeb:{bootStage() {}, bootFailed:ready.reject},
        finish:ready.resolve
    });
    ctx.window = ctx;
    vm.runInContext(loader, ctx);
    function stored(raw) {
        const head = Buffer.alloc(16);
        head.write("MCSC001");
        head.writeUInt32LE(raw.length, 8);
        head.writeUInt32LE(raw.length, 12);
        return Buffer.concat([head, raw]);
    }
    const misc = ctx.__minecraftArchivePack({js_boot_main:Buffer.from("window.__minecraftBootMain = window.finish")});
    const raw = {
        "p-engine":Buffer.from('{"cacheTag":"updated"}'),
        "p-wasm":stored(ctx.__minecraftArchivePack({wasm})), "p-rest":stored(misc)
    };
    ctx.__webcraftOtaActive = {cacheKey:"release", chunks:raw, async readChunk(id) {
        if (raw[id]) read.push(id);
        return raw[id] || null;
    }};
    const cache = new Map([["release:wasm",wasm],["release:misc",misc],
        ["release:assets",Buffer.of(1)],["release:index",Buffer.of(2)]]);
    ctx.__minecraftInstallOfflineCache = () => ({get:key => warm && cache.get(key)});
    vm.runInContext(shell, ctx);
    const boot = await ready.promise;
    assert.equal(boot.warmHit, warm);
    assert.equal(boot.engineCacheKey, "release:engine2:updated");
    assert.equal(boot.engineMeta.cacheTag, "updated");
    assert.deepEqual([...boot.wasm], [...wasm]);
    assert.deepEqual(read.sort(), warm ? ["p-engine"] : ["p-engine","p-rest","p-wasm"]);
    assert.equal(tags.size, 0);
}
const timer = setTimeout(() => {throw Error("offline shell stalled");}, 5000);
start(false).then(() => start(true)).finally(() => clearTimeout(timer));
"""
        subprocess.run(["node", "-e", script], input=json.dumps(fixture).encode(), check=True)

    def test_render_and_release(self):
        seed, key = ota_sign.generate_keypair()
        engine = {name: name.encode() for name in ("wasm", "classes", "mixins", "table", "fabric", "intermediary")}
        parts = dict(css="", logo="", icon="", scripts=[], mod_engine=('{"cacheTag":"test"}', engine))
        archive = dict(version="26.3", meta={"wasmSha256": "0"*64}, loader="", wasm_packed=b"wasm",
                       rest_packed=b"rest", jvm_packed=b"jvm", ppmd_packed=b"ppmd", limg_packed=b"images", langs_packed=b"langs")
        url = "https://chiikabu.moe/ota/manifest.json?a=1&b=2"
        variants = {}
        for name in ("silent", "sound"):
            if name == "sound":
                archive["sfx_packed"] = b"sounds"
            with patch.object(make_offline, "_minify_inline_js", lambda s: s), \
                    patch.object(make_offline, "_deflate_raw_best", lambda data: make_offline.zlib.compress(data)[2:-4]):
                doc = make_offline.render("html", parts, archive, name, html_encoding="b64", ota_variants=variants,
                                          version_info=VERSION, ota_pubkey=b64(key), ota_manifest_url=url)
            self.assertIn('<meta name="minecraft-version" content="26.3"', doc)
            tags = dict(re.findall(r'<meta name="(webcraft-[^"]+)" content="([^"]+)"', doc))
            self.assertEqual(html.unescape(tags["webcraft-ota-url"]), url)
            self.assertEqual(tags["webcraft-ota-pubkey"], b64(key))
            hashes = json.loads(html.unescape(tags["webcraft-ota-hashes"]))
            raw = variants[name]["chunks"]
            boot_at = doc.index('id="p-boot"')
            self.assertLess(doc.index('id="p-engine"'), boot_at)
            self.assertIn("p-jvm", raw)
            for part in engine:
                self.assertGreater(doc.index(f'id="p-engine-{part}"'), boot_at)
            self.assertEqual(set(raw), set(re.findall(r'id="(p-[a-z-]+)"', doc)))
            self.assertEqual(set(raw), set(hashes))
            for part, data in raw.items():
                body, _ = make_offline._extract_script_payload_with_enc(doc, part)
                self.assertEqual(data, body.encode() if part == "p-engine" else base64.b64decode(body))
                self.assertEqual(hashes[part], hashlib.sha256(data).hexdigest())
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "key.json"
            path.write_text(json.dumps({"seed": b64(seed)}), encoding="utf-8")
            with patch.dict(os.environ, WEBCRAFT_OTA_KEY=str(path)):
                ota_sign.write_ota_release(root / "ota", VERSION, variants, None)
            signed = json.loads((root / "ota/manifest.json").read_bytes())
            self.assertTrue(ota_sign.verify_manifest(signed, b64(key)))
            release = json.loads(signed["payload"])["variants"]
            self.assertEqual(set(release), {"silent", "sound"})
            expected = set()
            for name, data in release.items():
                self.assertEqual(data["cacheKey"], variants[name]["cacheKey"])
                for part, entry in data["chunks"].items():
                    expected.add(entry["path"])
                    chunk = (root / "ota" / entry["path"]).read_bytes()
                    self.assertEqual(chunk, variants[name]["chunks"][part])
                    self.assertEqual(entry["size"], len(chunk))
                    self.assertEqual(entry["sha256"], hashlib.sha256(chunk).hexdigest())
                    self.assertEqual(entry["enc"], "raw-deflate" if part == "p-boot" else "bin")
            # The fixture also shares the wasm bytes within each variant.
            self.assertEqual(len(expected), len(set(variants["sound"]["chunks"].values())))
            self.assertEqual(len(list((root / "ota/chunks").iterdir())), len(expected))

    def test_assets_globals_published_before_wasm_load_and_mod_reload_clears_ota_pending(self):
        main = make_offline.BOOT_MAIN
        load_at = main.index("TeaVM.wasmGC.load(module)")
        self.assertLess(main.index("window.__minecraftAssetsBinRaw = assets;"), load_at)
        self.assertLess(main.index("window.__minecraftAssetsIndex = parsedIndex ? parsedIndex.obj : rawV2Index;"), load_at)
        self.assertLess(main.index("if (assetsV2Promise)"), load_at)
        # Every mod-recovery location.reload() clears webcraft.ota.pendingBoot so mod isolation
        # reloads never trip the 2-strike OTA rollback counter.
        reloads = [m.start() for m in re.finditer(r"location\.reload\(\);", main)]
        self.assertEqual(len(reloads), 3)
        for pos in reloads:
            window_before = main[max(0, pos - 240):pos]
            self.assertTrue(
                "clearOtaPending()" in window_before or 'removeItem("webcraft.ota.pendingBoot")' in window_before,
                f"reload at {pos} did not clear webcraft.ota.pendingBoot"
            )


if __name__ == "__main__":
    unittest.main()
