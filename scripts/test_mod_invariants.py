"""Keep the offline JVM and Modrinth policies in sync without loading the bundles."""

import json
import re
import unittest
from pathlib import Path


WASM = Path(__file__).resolve().parents[1] / "target_teavm_263" / "wasm-gc"
AUTH = {"AUTH_PROTECTED_CLASSES", "AUTH_PROTECTED_PREFIXES", "AUTH_SENSITIVE_MEMBERS"}


def tables(bundle, names):
    """Stream to the requested declarations and retain only their bounded literals."""
    found = {}
    declaration = re.compile(r"^\s*(?:var|const)\s+(\w+)\s*=\s*(.*)")
    with (WASM / f"minecraft-web-{bundle}.js").open(encoding="utf-8") as lines:
        for line in lines:
            match = declaration.match(line)
            if not match or match[1] not in names:
                continue
            name, value = match.groups()
            for _ in range(256):
                if value.rstrip().endswith(";"):
                    break
                value += "\n" + next(lines)
            else:
                raise AssertionError(f"Unterminated {name} in {bundle}")
            found[name] = value
            if found.keys() == names:
                break
    if names - found.keys():
        raise AssertionError(f"Missing from {bundle}: {names - found.keys()}")
    return found


def array(value):
    return json.loads(value[value.index("["):value.rindex("]") + 1])


def obj(value):
    return json.loads(value[value.index("{"):value.rindex("}") + 1])


def normalized(entries):
    result = {}
    for key, reason in entries:
        key = key.lower().replace("_", "-")
        if not reason.strip() or result.setdefault(key, reason) != reason:
            raise AssertionError(f"Missing or inconsistent reason for {key}")
    return result


class ModInvariants(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.engine = tables("jvm-translator", AUTH | {
            "ENGINE_IMPOSSIBLE_MODS", "ENGINE_SOFT_SKIPPED_RENDERER_DEPS",
        })
        cls.bridge = tables("jvm-bridge", AUTH)
        cls.catalog = tables("modrinth", {
            "IMPOSSIBLE_MODS_BY_SLUG", "IMPOSSIBLE_MODS_BY_ID",
            "SOFT_SKIPPED_RENDERER_SLUGS", "SOFT_SKIPPED_RENDERER_IDS",
        })
        cls.slugs = obj(cls.catalog["IMPOSSIBLE_MODS_BY_SLUG"])
        # Convert references to their canonical slug, retaining the case-sensitive ID.
        cls.ids = obj(re.sub(r'IMPOSSIBLE_MODS_BY_SLUG\[("[a-z0-9_-]+")\]', r"\1",
                             cls.catalog["IMPOSSIBLE_MODS_BY_ID"]))

    def test_client_resource_manager_precedes_mod_initializers(self):
        root = WASM.parents[1]
        client = root / "port263/java/net/minecraft/client/Minecraft.java"
        if not client.is_file():
            self.skipTest("Requires reconstructed game sources")
        rules = (root / "scripts/mod_engine/engine.txt").read_text(encoding="utf-8")
        self.assertIn("start net/minecraft/client/Minecraft <java/lang/Thread.currentThread 0", rules)
        source = client.read_text(encoding="utf-8")
        ctor = source.index("public Minecraft(")
        self.assertLess(source.index("this.resourceManager = new ReloadableResourceManager(", ctor),
                        source.index("Thread.currentThread()", ctor))

    def test_impossible_mods_and_reasons(self):
        mods = normalized(array(self.engine["ENGINE_IMPOSSIBLE_MODS"]))
        self.assertEqual(mods, normalized(self.slugs.items()))
        supported = {"distanthorizons", "bobby", "vivecraft", "continuity", "particlerain",
                     "entitymodelfeatures", "entitytexturefeatures", "replaymod", "flashback",
                     "createfly", "lithium", "ferritecore", "entityculling", "immediatelyfast", "c2me"}
        self.assertFalse(supported & {slug.replace("-", "") for slug in mods})

    def test_modrinth_project_ids(self):
        # Only the mod ID is known for OptiFabric, which has no Modrinth mod project.
        aliases = {
            "sspb": "sodium-shadowy-path-blocks", "sodiumoptionsapi": "sodium-options-api",
            "sodiumoptionsmodcompat": "sodium-options-mod-compat", "sodiumdynamiclights": "sodium-dynamic-lights",
            "sodium-leaf-culling": "sodiumleafculling", "seleafculling": "se-leafculling",
            "physics-mod": "physicsmod", "nochatreports": "no-chat-reports",
            "sodium_extras": "sodium-extras", "betterblockentities": "better-block-entities",
            "irisflw": "iris-flw-compat", "watermedia_binaries": "watermedia-binaries",
            "iris_shader_folder": "iris-shader-folder", "sodiumcoreshadersupport": "sodium-core-shader-support",
            "fastershadowmapper": "fism", "sodiumextrainformation": "sodium-extra-information",
            "reflex": "reflex-antilag", "bsvsb": "better-sodium-video-settings-button",
            "iris_search": "irissearch", "c2me-opts-accel-opencl": "c2me-ocl",
            "resolutionscaler": "ggtu", "glfw_x11_fix": "glfw-x11-fix",
            "voicechat": "simple-voice-chat", "plasmovoice": "plasmo-voice",
            "essential-mod": "essential", "essential-container": "essential", "essential-loader": "essential",
            "sable-rapier": "sable", "valkyrienskies": "valkyrien-skies",
            "e4mc-minecraft": "e4mc", "craft-presence": "craftpresence", "simplerpc": "simple-discord-rpc",
            "macos-input-fixes-helper": "macos-input-fixes", "windowspriorityboost": "windows-priority-boost",
            "cwb": "cubes-without-borders", "hotwire": "irenehotwire",
        }
        for alias, slug in aliases.items():
            self.assertEqual(self.slugs[alias], self.slugs[slug], alias)
        canonical = self.slugs.keys() - aliases.keys() - {"optifabric"}
        self.assertCountEqual(self.ids.values(), canonical)
        for pid in self.ids:
            self.assertRegex(pid, r"^[A-Za-z0-9]{8}$")

    def test_soft_renderer_dependencies(self):
        expected = {"sodium", "indium", "embeddium", "rubidium", "polydium"}
        self.assertCountEqual(array(self.engine["ENGINE_SOFT_SKIPPED_RENDERER_DEPS"]), expected)
        self.assertEqual(obj(self.catalog["SOFT_SKIPPED_RENDERER_SLUGS"]), dict.fromkeys(expected, True))
        ids = {pid: True for pid, slug in self.ids.items() if slug in expected}
        self.assertEqual(obj(self.catalog["SOFT_SKIPPED_RENDERER_IDS"]), ids)

    def test_auth_guards(self):
        for name in AUTH:
            with self.subTest(table=name):
                self.assertCountEqual(array(self.engine[name]), array(self.bridge[name]))
        self.assertIn("com/mojang/authlib/yggdrasil/", array(self.engine["AUTH_PROTECTED_PREFIXES"]))
        classes = set(array(self.engine["AUTH_PROTECTED_CLASSES"]))
        self.assertIn("net/minecraft/client/web/SessionService", classes)
        self.assertIn("net/minecraft/network/protocol/login/ClientboundKeyPacket", classes)
        for name in ("SessionKeyExchange", "SessionKeys", "SigningCryptoUtils", "StreamCryptoUtils"):
            self.assertIn("net/minecraft/util/crypto/" + name, classes)
        members = set(array(self.engine["AUTH_SENSITIVE_MEMBERS"]))
        self.assertTrue({"sessionId", "getAccessToken", "field_1983", "method_1674", "joinServer",
                         "hasJoinedServer", "oauthToken", "vaultKey"} <= members)


if __name__ == "__main__":
    unittest.main()
