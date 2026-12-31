"""Exercise ModJarInspector datapack and resource-pack extraction against JDK 17+."""

from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
MOD_JAR_INSPECTOR = (
    ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/mods/ModJarInspector.java"
)
WEB_MODS = ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/mods/WebMods.java"


def _find_jdk_tools() -> tuple[str | None, str | None]:
    exe = ".exe" if os.name == "nt" else ""
    candidates: list[Path] = []
    for env_key in ("JDK25_HOME", "JAVA_HOME"):
        val = os.getenv(env_key)
        if val:
            candidates.append(Path(val) / "bin")
    candidates.append(Path.home() / "Tools" / "jdk-25" / "bin")
    candidates.append(Path.home() / "Tools" / "jdk-17" / "bin")
    for bin_dir in candidates:
        javac = bin_dir / f"javac{exe}"
        java = bin_dir / f"java{exe}"
        if javac.is_file() and java.is_file():
            return str(javac), str(java)
    javac_sys = shutil.which("javac")
    java_sys = shutil.which("java")
    if javac_sys and java_sys:
        return javac_sys, java_sys
    return None, None


WEB_MOD_DYNAMIC_REGISTRY_STUB = """\
package net.minecraft.client.web.mods;

import java.util.Map;
import java.util.Set;

public final class WebModDynamicRegistry {
    public static boolean isRegisteredIdForTagRegistry(String registry, String id) { return false; }
    public static boolean isRegisteredBlockId(String id) { return false; }
    public static boolean isRegisteredItemId(String id) { return false; }
    public static boolean isRegisteredSoundId(String id) { return false; }
    public static boolean isRegisteredFluidId(String id) { return false; }
    public static boolean isRegisteredEntityId(String id) { return false; }
    public static boolean isRegisteredAttributeId(String id) { return false; }
    public static boolean isValidBlockStatePropertyValue(String blockId, String key, String val) { return true; }
    public static boolean isKnownDataComponentType(String id) {
        return id != null && (!id.contains(":") || id.startsWith("minecraft:"));
    }
    public static boolean isKnownPotion(String id) {
        return id != null && (!id.contains(":") || id.startsWith("minecraft:"));
    }
    public static boolean isKnownMobEffect(String id) {
        return id != null && (!id.contains(":") || id.startsWith("minecraft:"));
    }
    public static boolean isKnownContextIntProviderType(String id) {
        return id != null && (!id.contains(":") || id.startsWith("minecraft:"));
    }
    public static boolean isKnownContextFloatProviderType(String id) {
        return id != null && (!id.contains(":") || id.startsWith("minecraft:"));
    }
    public static boolean isKnownLootConditionType(String id) {
        return id != null && (!id.contains(":") || id.startsWith("minecraft:"));
    }
    public static void buildInferredProperties(Map<String, Map<String, Set<String>>> props) {}
}
"""


HARNESS_JAVA = r'''
package net.minecraft.client.web.mods;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class ModJarInspectorTest {
    private static byte[] makeZip(final Map<String, byte[]> files) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static Map<String, byte[]> readZip(final byte[] zipBytes) throws Exception {
        if (zipBytes == null) {
            throw new AssertionError("Expected non-null zip bytes");
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry ze;
            while ((ze = zis.getNextEntry()) != null) {
                if (!ze.isDirectory()) {
                    out.put(ze.getName(), zis.readAllBytes());
                }
            }
        }
        return out;
    }

    private static byte[] utf8(final String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(final Map<String, byte[]> zip, final String path) {
        byte[] b = zip.get(path);
        if (b == null) {
            throw new AssertionError("Missing entry: " + path + " (have " + zip.keySet() + ")");
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    private static byte[] minimalPng(final int width, final int height) {
        byte[] png = new byte[24];
        png[0] = (byte) 0x89; png[1] = 0x50; png[2] = 0x4E; png[3] = 0x47;
        png[4] = 0x0D; png[5] = 0x0A; png[6] = 0x1A; png[7] = 0x0A;
        png[12] = 'I'; png[13] = 'H'; png[14] = 'D'; png[15] = 'R';
        png[16] = (byte) (width >>> 24); png[17] = (byte) (width >>> 16);
        png[18] = (byte) (width >>> 8);  png[19] = (byte) width;
        png[20] = (byte) (height >>> 24); png[21] = (byte) (height >>> 16);
        png[22] = (byte) (height >>> 8);  png[23] = (byte) height;
        return png;
    }

    private static void check(final boolean cond, final String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void testCurrentPackFormatsAndCacheRevisions() throws Exception {
        String lang = "assets/example/lang/en_us.json";
        String function = "data/example/function/test.mcfunction";
        byte[] archive = makeZip(Map.of(
            "pack.mcmeta", utf8("""
                {"pack":{"description":"Old formats","min_format":97,"max_format":97},
                 "mcweb_ap_rev":19,"mcweb_dp_rev":19,
                 "overlays":{"entries":[
                   {"directory":"rp","min_format":[104,0],"max_format":[104,0]},
                   {"directory":"dp","min_format":[129,0],"max_format":[129,0]},
                   {"directory":"later_rp","min_format":[104,1],"max_format":[104,2]},
                   {"directory":"later_dp","min_format":[129,1],"max_format":[129,2]}]}}
                """),
            lang, utf8("{}"), function, utf8("# base"),
            "rp/" + lang, utf8("{\"test\":\"target\"}"), "dp/" + function, utf8("# target"),
            "later_rp/" + lang, utf8("{}"), "later_dp/" + function, utf8("# future")));
        check(!ModJarInspector.hasCurrentResourcePackRevision(archive), "Accepted revision 19 assets");
        check(!ModJarInspector.hasCurrentDataPackRevision(archive), "Accepted revision 19 data");
        var info = ModJarInspector.inspect("example.jar", archive);
        byte[] resources = ModJarInspector.buildResourcePackZip(archive, info, 104, 0, false);
        byte[] data = ModJarInspector.buildDataPackZip(archive, info, 129, 0, false);
        check(ModJarInspector.hasCurrentResourcePackRevision(resources), "Missing current asset revision");
        check(ModJarInspector.hasCurrentDataPackRevision(data), "Missing current data revision");
        var rp = readZip(resources);
        var dp = readZip(data);
        check(str(rp, lang).contains("target"), "Expected [104,0] resource overlay");
        check(str(dp, function).equals("# target"), "Expected [129,0] data overlay");
        check(str(rp, "pack.mcmeta").contains("\"min_format\":[104,0]"), "Wrong resource format");
        check(str(dp, "pack.mcmeta").contains("\"min_format\":[129,0]"), "Wrong data format");
        byte[] oldOnly = makeZip(Map.of("old/" + lang, utf8("{}"), "pack.mcmeta", utf8("""
            {"pack":{"description":"Old assets","pack_format":97},
             "overlays":{"entries":[{"directory":"old","min_format":[97,1],"max_format":[97,1]}]}}
            """)));
        var oldInfo = ModJarInspector.inspect("old.jar", oldOnly);
        check(oldInfo.hasAssets(), "Missing overlay-only assets");
        check(ModJarInspector.buildResourcePackZip(oldOnly, oldInfo, 97, 1, false) != null, "Expected 26.3 assets");
        check(ModJarInspector.buildResourcePackZip(oldOnly, oldInfo, 104, 0, false) == null, "Old assets leaked");
        String tags = str(readZip(WebModConventionalTags.buildZip(0)), "pack.mcmeta");
        check(tags.contains("\"min_format\":129") && !tags.contains("26.3"), tags);
        check(str(readZip(WebModConventionalTags.buildZip(121)), "pack.mcmeta").contains("\"min_format\":121"),
            "Explicit older data formats must still work");
    }

    private static void testIntegerPreservationAndLoaderOverlayStripping() throws Exception {
        Map<String, byte[]> jar = new LinkedHashMap<>();
        jar.put("fabric.mod.json", utf8("{\"schemaVersion\":1,\"id\":\"terralith\",\"version\":\"2.6.5\",\"name\":\"Terralith\"}"));
        jar.put("net/example/Dummy.class", new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
        jar.put("pack.mcmeta", utf8(
            "{\"pack\":{\"min_format\":121,\"max_format\":121,\"description\":\"Terralith\"},"
            + "\"overlays\":{\"entries\":[]},"
            + "\"fabric:overlays\":{\"entries\":[{\"directory\":\"disable.custom_structures\",\"condition\":{\"condition\":\"terralith:config\",\"key\":\"custom_structures\",\"invert\":true}}]},"
            + "\"neoforge:overlays\":{\"entries\":[{\"directory\":\"disable.custom_structures\",\"min_format\":1,\"max_format\":999}]}}"
        ));
        jar.put("data/terralith/worldgen/structure/fortified_village.json", utf8(
            "{\"type\":\"minecraft:jigsaw\",\"biomes\":\"#terralith:has_structure/fortified_village\","
            + "\"start_pool\":\"terralith:village/start\",\"size\":6,\"max_distance_from_center\":80,"
            + "\"start_height\":{\"absolute\":0},\"spawn_overrides\":{}}"
        ));
        jar.put("data/terralith/worldgen/template_pool/village/start.json", utf8(
            "{\"fallback\":\"minecraft:empty\",\"elements\":[{\"weight\":1,\"element\":{\"element_type\":\"minecraft:single_pool_element\",\"location\":\"terralith:village/house\",\"processors\":\"minecraft:empty\",\"projection\":\"rigid\"}}]}"
        ));
        jar.put("data/terralith/worldgen/structure_set/rare_village.json", utf8(
            "{\"structures\":[{\"structure\":\"terralith:fortified_village\",\"weight\":1}],"
            + "\"placement\":{\"type\":\"minecraft:random_spread\",\"salt\":1798451114,\"spacing\":46,\"separation\":18}}"
        ));
        jar.put("data/terralith/structure/village/house.nbt", new byte[]{0x1F, (byte) 0x8B, 0x08, 0x00});
        jar.put("data/terralith/loot_table/igloo.json", utf8(
            "{\"pools\":[{\"rolls\":1,\"entries\":[{\"type\":\"minecraft:item\",\"name\":\"minecraft:cherry_sapling\","
            + "\"modifier\":[{\"type\":\"minecraft:set_components\",\"components\":{\"minecraft:enchantment_glint_override\":true}}]}]}]}"
        ));
        jar.put("disable.custom_structures/data/terralith/worldgen/structure_set/rare_village.json", utf8(
            "{\"structures\":[],\"placement\":{\"type\":\"minecraft:random_spread\",\"salt\":1798451114,\"spacing\":46,\"separation\":18}}"
        ));

        byte[] archive = makeZip(jar);
        ModJarInspector.ModInfo info = ModJarInspector.inspect("terralith.jar", archive);
        byte[] dp = ModJarInspector.buildDataPackZip(archive, info, 121, 0, true);
        Map<String, byte[]> out = readZip(dp);

        String mcmeta = str(out, "pack.mcmeta");
        check(mcmeta.contains("\"min_format\":121") && !mcmeta.contains("121.0"), "Integer min_format corrupted: " + mcmeta);
        check(!mcmeta.contains("\"overlays\""), "Vanilla overlays not stripped: " + mcmeta);
        check(!mcmeta.contains("fabric:overlays"), "fabric:overlays leaked: " + mcmeta);
        check(!mcmeta.contains("neoforge:overlays"), "neoforge:overlays leaked: " + mcmeta);
        check(mcmeta.contains("\"mcweb_dp_rev\":" + ModJarInspector.DATA_PACK_REVISION), "Missing DATA_PACK_REVISION stamp");

        String ss = str(out, "data/terralith/worldgen/structure_set/rare_village.json");
        check(ss.contains("terralith:fortified_village"), "disable.custom_structures overlay must never be merged: " + ss);
        check(ss.contains("1798451114"), "Large integer salt corrupted: " + ss);
        check(out.containsKey("data/terralith/structure/village/house.nbt"), "Structure NBT dropped");
        check(out.containsKey("data/terralith/loot_table/igloo.json"), "Custom item loot table dropped");
    }

    private static void testLegacyLootTableUpgrade() throws Exception {
        Map<String, byte[]> jar = new LinkedHashMap<>();
        jar.put("pack.mcmeta", utf8("{\"pack\":{\"description\":\"Trek 26.3\",\"min_format\":121,\"max_format\":121}}"));
        jar.put("data/trek/loot_table/overworld/chest.json", utf8(
            "{\"type\":\"minecraft:chest\",\"pools\":[{\"rolls\":{\"min\":1,\"max\":3},\"conditions\":[{\"condition\":\"minecraft:random_chance\",\"chance\":0.5}],"
            + "\"entries\":[{\"type\":\"minecraft:item\",\"name\":\"minecraft:gunpowder\",\"weight\":1,\"conditions\":[],"
            + "\"functions\":[{\"function\":\"minecraft:set_count\",\"count\":{\"min\":2,\"max\":4}},"
            + "{\"function\":\"minecraft:limit_count\",\"limit\":{\"min\":1,\"max\":3}}]}]}]}"
        ));

        byte[] archive = makeZip(jar);
        ModJarInspector.ModInfo info = ModJarInspector.inspect("trek.jar", archive);
        byte[] dp = ModJarInspector.buildDataPackZip(archive, info, 121, 0, false);
        Map<String, byte[]> out = readZip(dp);

        String lt = str(out, "data/trek/loot_table/overworld/chest.json");
        check(!lt.contains("\"functions\""), "Legacy functions key remained: " + lt);
        check(!lt.contains("\"function\""), "Legacy function key remained: " + lt);
        check(!lt.contains("\"conditions\""), "Legacy conditions key remained: " + lt);
        check(lt.contains("\"modifier\""), "Missing 26.3 modifier key: " + lt);
        check(lt.contains("\"type\":\"minecraft:set_count\""), "Function not upgraded to type: " + lt);
        check(lt.contains("\"type\":\"minecraft:random_chance\""), "Condition not upgraded to type: " + lt);
        check(lt.contains("\"count\":{\"min\":2,\"max\":4,\"type\":\"minecraft:uniform\"}"), "Count uniform provider missing type: " + lt);
        check(lt.contains("\"rolls\":{\"min\":1,\"max\":3,\"type\":\"minecraft:uniform\"}"), "Rolls uniform provider missing type: " + lt);
        check(lt.contains("\"limit\":{\"min\":1,\"max\":3}"), "IntRange limit_count must not get uniform type: " + lt);
    }

    private static void testLootProvidersAndPredicateBounds() throws Exception {
        Map<String, byte[]> jar = new LinkedHashMap<>();
        jar.put("fabric.mod.json", utf8("{\"schemaVersion\":1,\"id\":\"example\",\"version\":\"1\"}"));
        String pair = "{\"min\":1,\"max\":1}";
        String uniform = "{\"min\":1,\"max\":1,\"type\":\"minecraft:uniform\"}";
        String table = "data/example/loot_table/advancements/reward.json";
        jar.put(table, utf8("""
            {"pools":[{"rolls":1,"bonus_rolls":{"min":1,"max":1},"entries":[
              {"type":"item","name":"minecraft:stone","functions":[
                {"function":"set_count","count":{"min":1,"max":1}}]}]}]}
            """));
        String modifiers = "data/example/item_modifier/quantity.json";
        jar.put(modifiers, utf8("""
            [{"type":"minecraft:set_count","add":true,"count":{"type":"minecraft:binomial",
              "n":{"min":1,"max":1},"p":{"min":1,"max":1}}},
             {"type":"set_damage","damage":{"min":{"min":1,"max":1},"max":2}},
             {"type":"enchant_with_levels","levels":{"min":1,"max":1}},
             {"type":"limit_count","limit":{"min":{"min":1,"max":1},"max":4}},
             {"type":"filtered","item_filter":{"count":{"min":1,"max":1},"damage":{"min":1,"max":1}},
              "modifier":{"type":"set_count","count":{"type":"example:custom","min":1,"max":1}}},
             {"type":"set_count","condition":{"type":"int_value_check","value":1,"test":{"min":1,"max":1}},
              "count":{"min":1,"max":1,"other":true}}]
            """));
        String predicate = "data/example/predicate/filter.json";
        jar.put(predicate, utf8("""
            {"type":"match_tool","predicate":{"count":{"min":1,"max":1},"enchantments":[{"levels":{"min":1,"max":1}}]}}
            """));
        byte[] archive = makeZip(jar);
        ModJarInspector.ModInfo info = ModJarInspector.inspect("example.jar", archive);
        Map<String, byte[]> pack = readZip(ModJarInspector.buildDataPackZip(archive, info, 121, 0, false));
        String reward = str(pack, table);
        check(reward.contains("\"type\":\"set_count\"") && reward.contains("\"count\":" + uniform)
            && reward.contains("\"bonus_rolls\":" + uniform), "Legacy reward failed: " + reward);
        String out = str(pack, modifiers);
        for (String key : new String[]{"n", "p", "levels"}) {
            check(out.contains("\"" + key + "\":" + uniform), "Missing " + key + " provider: " + out);
        }
        check(out.contains("\"damage\":{\"min\":" + uniform + ",\"max\":2,\"type\":\"minecraft:uniform\"}"), out);
        check(out.contains("\"limit\":{\"min\":" + uniform + ",\"max\":4}"), out);
        check(out.contains("\"add\":true") && out.contains("\"test\":" + pair), out);
        check(out.contains("\"count\":" + pair + ",\"damage\":" + pair), out);
        check(out.contains("\"count\":{\"type\":\"example:custom\",\"min\":1,\"max\":1}"), out);
        check(out.contains("\"count\":{\"min\":1,\"max\":1,\"other\":true}"), out);
        check(!str(pack, predicate).contains("uniform"), "Item predicate bounds are not providers");
    }

    private static void checkStored(byte[] zip, String path, byte[] expected) throws Exception {
        try (ZipInputStream stream = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry; (entry = stream.getNextEntry()) != null;) {
                if (!entry.getName().equals(path)) continue;
                check(entry.getMethod() == ZipEntry.STORED, "Recompressed " + path);
                check(entry.getSize() == expected.length && entry.getCompressedSize() == expected.length, path);
                var crc = new java.util.zip.CRC32();
                crc.update(expected);
                check(entry.getCrc() == crc.getValue(), "Wrong CRC " + path);
                check(java.util.Arrays.equals(stream.readAllBytes(), expected), "Wrong contents " + path);
                return;
            }
        }
        throw new AssertionError("Missing " + path);
    }

    private static byte[] assets(Map<String, byte[]> jar) throws Exception {
        byte[] bytes = makeZip(jar);
        var info = ModJarInspector.inspect("example.jar", bytes);
        byte[] pack = ModJarInspector.buildResourcePackZip(bytes, info, 85, 2, true);
        check(info.hasAssets() == (pack != null), "Inspector and asset selection disagree");
        return pack;
    }

    private static void testStoredMediaAndBuiltinAssets() throws Exception {
        Map<String, byte[]> jar = new LinkedHashMap<>();
        jar.put("fabric.mod.json", utf8("{\"schemaVersion\":1,\"id\":\"demo_pack\",\"version\":\"1\"}"));
        String path = "assets/example/sounds/test.ogg";
        byte[] bytes = new byte[]{0, 1, 2, -1, -128};
        jar.put("resourcepacks/alt/" + path, bytes);
        jar.put("resourcepacks/data_only/data/example/foo.txt", bytes);
        checkStored(assets(jar), path, bytes);
        jar.put("resourcepacks/alt2/assets/example/models/item/optional.json", utf8("{\"parent\":\"item/generated\"}"));
        check(assets(jar) == null, "Unrelated presets were merged");
        String root = "resourcepacks/demo-pack/";
        jar.put(root + "assets/example/primary.png", bytes);
        jar.put(root + "pack.mcmeta", utf8("""
            {"overlays":{"entries":[{"directory":"now","min_format":[85,2],"max_format":[85,2]},
             {"directory":"later","min_format":[85,3],"max_format":86}]},
             "fabric:overlays":{"entries":[{"directory":"opt"}]}}
            """));
        jar.put(root + "now/assets/example/primary.png", utf8("new"));
        jar.put(root + "later/assets/example/primary.png", utf8("later"));
        jar.put(root + "opt/" + path, bytes);
        byte[] selected = assets(jar);
        checkStored(selected, "assets/example/primary.png", utf8("new"));
        check(!readZip(selected).containsKey(path), "Optional preset or conditional overlay leaked");
        Map<String, byte[]> outer = new LinkedHashMap<>();
        outer.put("META-INF/jars/child.jar", makeZip(jar));
        checkStored(assets(outer), "assets/example/primary.png", utf8("new"));
        String[] extensions = {"ogg", "png", "jpg", "jpeg", "webp", "MP3", "zip", "jar", "gz"};
        for (String ext : extensions) jar.put("assets/example/media." + ext, bytes);
        jar.put("pack.png", bytes);
        jar.put("data/example/media.gz", bytes);
        byte[] top = assets(jar);
        for (String ext : extensions) checkStored(top, "assets/example/media." + ext, bytes);
        checkStored(top, "pack.png", bytes);
        for (String entry : readZip(top).keySet()) {
            check(!entry.contains("primary") && !entry.contains("optional") && !entry.equals(path), entry);
        }
        byte[] archive = makeZip(jar);
        var info = ModJarInspector.inspect("example.jar", archive);
        byte[] data = ModJarInspector.buildDataPackZip(archive, info, 121, 0, false);
        checkStored(data, "data/example/media.gz", bytes);
        checkStored(data, "pack.png", bytes);
    }

    private static void testTectonicBuiltinPackLoweringAndMaterialRulePruning() throws Exception {
        Map<String, byte[]> jar = new LinkedHashMap<>();
        jar.put("fabric.mod.json", utf8("{\"schemaVersion\":1,\"id\":\"tectonic\",\"version\":\"3.1.0\",\"name\":\"Tectonic\"}"));
        jar.put("dev/worldgen/tectonic/Tectonic.class", new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
        jar.put("pack.mcmeta", utf8("{\"pack\":{\"min_format\":15,\"max_format\":999,\"description\":\"\"}}"));
        jar.put("resourcepacks/tectonic/pack.mcmeta", utf8(
            "{\"pack\":{\"min_format\":1,\"max_format\":999,\"description\":\"Tectonic\"},"
            + "\"overlays\":{\"entries\":[{\"directory\":\"overlay.exp\",\"min_format\":121,\"max_format\":121}]}}"
        ));
        jar.put("resourcepacks/tectonic/data/tectonic/worldgen/density_function/__constants/ocean_depth.json", utf8(
            "{\"type\":\"tectonic:config_constant\",\"key\":\"ocean_depth\"}"
        ));
        jar.put("resourcepacks/tectonic/data/tectonic/worldgen/density_function/__constants/noise/continents.json", utf8(
            "{\"type\":\"tectonic:config_noise\",\"noise\":\"minecraft:continentalness\",\"key\":\"continents\",\"shift_x\":\"minecraft:shift_x\",\"shift_z\":\"minecraft:shift_z\"}"
        ));
        jar.put("resourcepacks/tectonic/data/tectonic/worldgen/density_function/offset.json", utf8(
            "{\"type\":\"tectonic:config_clamp\",\"input\":\"tectonic:__constants/ocean_depth\",\"min\":\"tectonic:__constants/min_offset\",\"max\":\"tectonic:__constants/max_offset\"}"
        ));
        jar.put("resourcepacks/tectonic/overlay.exp/data/tectonic/worldgen/density_function/pillar.json", utf8(
            "{\"type\":\"lithostitched:cellular\",\"condition\":{\"fallback_value\":256}}"
        ));
        jar.put("resourcepacks/tectonic/overlay.exp/data/tectonic/worldgen/density_function/shifted.json", utf8(
            "{\"type\":\"lithostitched:shift\",\"input\":\"tectonic:pillar\",\"shift_x\":0,\"shift_z\":0}"
        ));
        jar.put("resourcepacks/tectonic/data/minecraft/worldgen/density_function/overworld/final_density.json", utf8(
            "{\"type\":\"minecraft:add\",\"left\":\"tectonic:offset\",\"right\":\"tectonic:shifted\"}"
        ));
        jar.put("resourcepacks/tectonic/data/tectonic/worldgen/material_rule/bad_volcano.json", utf8(
            "{\"type\":\"lithostitched:slope\",\"block\":\"minecraft:basalt\"}"
        ));
        jar.put("resourcepacks/tectonic/data/tectonic/worldgen/material_rule/surface.json", utf8(
            "{\"type\":\"minecraft:sequence\",\"sequence\":[{\"type\":\"minecraft:condition\",\"if_true\":{\"type\":\"minecraft:biome\",\"biome_is\":\"minecraft:plains\"},\"then_run\":\"tectonic:bad_volcano\"}]}"
        ));

        byte[] archive = makeZip(jar);
        ModJarInspector.ModInfo info = ModJarInspector.inspect("tectonic.jar", archive);
        check(info.hasData(), "Tectonic builtin datapack not detected");
        byte[] dp = ModJarInspector.buildDataPackZip(archive, info, 121, 0, true);
        Map<String, byte[]> out = readZip(dp);

        String oceanDepth = str(out, "data/tectonic/worldgen/density_function/__constants/ocean_depth.json");
        check(oceanDepth.contains("\"type\":\"minecraft:constant\"") && oceanDepth.contains("-0.22"), "config_constant not lowered: " + oceanDepth);
        String cont = str(out, "data/tectonic/worldgen/density_function/__constants/noise/continents.json");
        check(cont.contains("\"type\":\"minecraft:noise\"") && cont.contains("0.13"), "config_noise not lowered: " + cont);
        String offset = str(out, "data/tectonic/worldgen/density_function/offset.json");
        check(offset.contains("\"type\":\"minecraft:clamp\"") && offset.contains("-0.6942"), "config_clamp not lowered: " + offset);
        String pillar = str(out, "data/tectonic/worldgen/density_function/pillar.json");
        check(pillar.contains("\"type\":\"minecraft:constant\"") && pillar.contains("256"), "lithostitched:cellular not lowered: " + pillar);
        check(out.containsKey("data/minecraft/worldgen/density_function/overworld/final_density.json"), "Core overworld final_density must survive");
        check(!out.containsKey("data/tectonic/worldgen/material_rule/bad_volcano.json"), "Unregistered lithostitched:slope material_rule should be dropped");
        check(!out.containsKey("data/tectonic/worldgen/material_rule/surface.json"), "Material rule referencing dropped then_run should be pruned");
    }

    private static void testAssetOverlaysNestedJarsAtlasesAndCustomModels() throws Exception {
        // Nested JiJ JAR: animated texture with bad width in .png.mcmeta + model referencing parent texture
        Map<String, byte[]> nested = new LinkedHashMap<>();
        nested.put("assets/createair/textures/block/fan_blade.png", minimalPng(16, 32));
        nested.put("assets/createair/textures/block/fan_blade.png.mcmeta", utf8("{\"animation\":{\"width\":24,\"frametime\":2}}"));
        nested.put("assets/createair/models/item/fan_item.json", utf8("{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"createair:block/air_casing\"}}"));
        byte[] nestedJar = makeZip(nested);

        Map<String, byte[]> outer = new LinkedHashMap<>();
        outer.put("fabric.mod.json", utf8("{\"schemaVersion\":1,\"id\":\"createair\",\"version\":\"1.0\",\"name\":\"Create Air\"}"));
        outer.put("com/example/Mod.class", new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
        outer.put("pack.mcmeta", utf8(
            "{\"pack\":{\"description\":\"Create Air\",\"min_format\":[97,0],\"max_format\":[97,99]},"
            + "\"overlays\":{\"entries\":["
            + "{\"directory\":\"ov_old\",\"min_format\":[97,0],\"max_format\":[97,0]},"
            + "{\"directory\":\"ov_263\",\"min_format\":[97,1],\"max_format\":[97,99]}"
            + "]}}"
        ));
        outer.put("assets/createair/textures/block/air_casing.png", minimalPng(16, 16));
        outer.put("assets/createair/textures/rail/air_rail.png", minimalPng(16, 16));
        outer.put("assets/createair/models/block/air_rail.json", utf8(
            "{\"parent\":\"minecraft:block/rail_flat\",\"textures\":{\"rail\":\"createair:rail/air_rail\"}}"
        ));
        outer.put("assets/createair/models/block/air_casing.json", utf8(
            "{\"loader\":\"create:casing\",\"textures\":{\"particle\":\"createair:block/air_casing\"}}"
        ));
        outer.put("assets/createair/models/block/override_me.json", utf8(
            "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"createair:block/old\"}}"
        ));
        outer.put("ov_old/assets/createair/models/block/override_me.json", utf8(
            "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"createair:block/wrong_minor\"}}"
        ));
        outer.put("ov_263/assets/createair/models/block/override_me.json", utf8(
            "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"createair:block/air_casing\"}}"
        ));
        outer.put("assets/minecraft/atlases/blocks.json", utf8(
            "{\"sources\":["
            + "{\"type\":\"create:custom_dir\",\"source\":\"casing\",\"prefix\":\"casing/\"},"
            + "{\"type\":\"create:custom_single\",\"resource\":\"createair:block/air_casing\"},"
            + "{\"type\":\"create:unknown_broken\"}"
            + "]}"
        ));
        outer.put("META-INF/jars/sub.jar", nestedJar);

        byte[] archive = makeZip(outer);
        ModJarInspector.ModInfo info = ModJarInspector.inspect("createair.jar", archive);
        byte[] rp = ModJarInspector.buildResourcePackZip(archive, info, 97, 1, true);
        Map<String, byte[]> out = readZip(rp);

        // 1. Vanilla resource overlay with minor=1 applied and stripped from pack.mcmeta
        String mcmeta = str(out, "pack.mcmeta");
        check(!mcmeta.contains("\"overlays\""), "Resource pack overlays not stripped: " + mcmeta);
        check(mcmeta.contains("\"mcweb_ap_rev\":" + ModJarInspector.ASSET_PACK_REVISION), "Missing ASSET_PACK_REVISION");
        String overridden = str(out, "assets/createair/models/block/override_me.json");
        check(overridden.contains("createair:block/air_casing"), "MC [97,1] overlay did not win: " + overridden);

        // 2. Nested JAR companion .png validated bad width in .png.mcmeta & shared knownPaths synthesized items/fan_item.json
        String animMeta = str(out, "assets/createair/textures/block/fan_blade.png.mcmeta");
        check(!animMeta.contains("\"width\""), "Nested JAR invalid animation width not stripped: " + animMeta);
        check(out.containsKey("assets/createair/items/fan_item.json"), "Nested item referencing parent texture missing synthesized items/*.json");

        // 3. Custom-loader block model received cube_all fallback geometry
        String casingModel = str(out, "assets/createair/models/block/air_casing.json");
        check(casingModel.contains("\"parent\":\"minecraft:block/cube_all\""), "Custom-loader block model missing cube_all fallback: " + casingModel);
        check(casingModel.contains("\"all\":\"createair:block/air_casing\""), "Custom-loader block model missing all texture: " + casingModel);

        // 4. Atlas lowered custom dir + custom single, dropped broken unknown, AND auto-stitched non-block/item rail texture
        String blocksAtlas = str(out, "assets/minecraft/atlases/blocks.json");
        check(blocksAtlas.contains("\"type\":\"minecraft:directory\"") && blocksAtlas.contains("\"source\":\"casing\""),
            "Custom directory sprite source not lowered: " + blocksAtlas);
        check(blocksAtlas.contains("\"type\":\"minecraft:single\"") && blocksAtlas.contains("\"resource\":\"createair:block/air_casing\""),
            "Custom single sprite source not lowered: " + blocksAtlas);
        check(!blocksAtlas.contains("unknown_broken"), "Broken custom sprite source not removed: " + blocksAtlas);
        check(blocksAtlas.contains("\"resource\":\"createair:rail/air_rail\""),
            "Non-block/item model texture createair:rail/air_rail not auto-stitched into blocks.json: " + blocksAtlas);
    }

    private static void testLegacySpawnEggModels() throws Exception {
        Map<String, byte[]> jar = new LinkedHashMap<>();
        jar.put("assets/example/models/item/foo_spawn_egg.json", utf8("{\"parent\":\"minecraft:item/template_spawn_egg\"}"));
        jar.put("assets/example/models/item/sub/egg.json", utf8("{\"parent\":\"item/template_spawn_egg\"}"));
        jar.put("assets/example/models/item/custom.json", utf8("{\"parent\":\"other:item/template_spawn_egg\"}"));
        jar.put("assets/example/models/item/bare.json", utf8("{\"parent\":\"minecraft:item/generated\"}"));
        jar.put("assets/example/models/item/explicit.json", utf8("{\"parent\":\"item/template_spawn_egg\"}"));
        String explicit = "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"minecraft:item/apple\"}}";
        jar.put("assets/example/items/explicit.json", utf8(explicit));
        byte[] archive = makeZip(jar);
        ModJarInspector.ModInfo info = ModJarInspector.inspect("example.jar", archive);
        Map<String, byte[]> out = readZip(ModJarInspector.buildResourcePackZip(archive, info, 97, 1, true));
        String expected = "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"minecraft:item/silverfish_spawn_egg\"}}";
        check(expected.equals(str(out, "assets/example/items/foo_spawn_egg.json")), "Missing vanilla egg fallback");
        check(expected.equals(str(out, "assets/example/items/sub/egg.json")), "Unqualified egg parent was missed");
        check(explicit.equals(str(out, "assets/example/items/explicit.json")), "Explicit item definition was replaced");
        check(!out.containsKey("assets/example/items/custom.json"), "Foreign template treated as a vanilla egg");
        check(!out.containsKey("assets/example/items/bare.json"), "Textureless template became a standalone item");
    }

    private static void testLegacy120PluralFoldersAndRecipeUpgrades() throws Exception {
        Map<String, byte[]> jar = new LinkedHashMap<>();
        jar.put("pack.mcmeta", utf8("{\"pack\":{\"description\":\"Legacy 1.20\",\"pack_format\":15}}"));
        // 1.20 plural directories
        jar.put("data/legacy/recipes/shaped_tool.json", utf8(
            "{\"type\":\"minecraft:crafting_shaped\",\"pattern\":[\"#\"],\"key\":{\"#\":{\"item\":\"minecraft:iron_ingot\"}},"
            + "\"result\":{\"item\":\"minecraft:iron_nugget\",\"count\":9}}"
        ));
        jar.put("data/legacy/recipes/smelt_ingot.json", utf8(
            "{\"type\":\"minecraft:smelting\",\"ingredient\":{\"item\":\"minecraft:raw_iron\"},"
            + "\"result\":\"minecraft:iron_ingot\",\"experience\":0.7,\"cookingtime\":200}"
        ));
        jar.put("data/legacy/recipes/cut_slabs.json", utf8(
            "{\"type\":\"minecraft:stonecutting\",\"ingredient\":{\"item\":\"minecraft:stone\"},"
            + "\"result\":\"minecraft:stone_slab\",\"count\":2}"
        ));
        jar.put("data/legacy/recipe/modern_already.json", utf8(
            "{\"type\":\"minecraft:crafting_shapeless\",\"ingredients\":[\"minecraft:stick\"],"
            + "\"result\":{\"id\":\"minecraft:torch\",\"count\":4}}"
        ));
        // Dual-version conflict: both recipes/dual.json and recipe/dual.json exist -> newer singular preserved
        jar.put("data/legacy/recipes/dual.json", utf8(
            "{\"type\":\"minecraft:crafting_shapeless\",\"ingredients\":[{\"item\":\"minecraft:dirt\"}],"
            + "\"result\":{\"item\":\"minecraft:cobblestone\",\"count\":1}}"
        ));
        jar.put("data/legacy/recipe/dual.json", utf8(
            "{\"type\":\"minecraft:crafting_shapeless\",\"ingredients\":[\"minecraft:stone\"],"
            + "\"result\":{\"id\":\"minecraft:diamond\",\"count\":2}}"
        ));
        jar.put("data/legacy/loot_tables/chests/old.json", utf8(
            "{\"type\":\"minecraft:chest\",\"pools\":[{\"rolls\":1,\"entries\":[{\"type\":\"minecraft:item\",\"name\":\"minecraft:apple\","
            + "\"functions\":[{\"function\":\"minecraft:set_count\",\"count\":{\"min\":1,\"max\":2}}]}]}]}"
        ));
        jar.put("data/legacy/advancements/root.json", utf8(
            "{\"criteria\":{\"tick\":{\"trigger\":\"minecraft:tick\",\"conditions\":{\"player\":[{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{}}]}}}}"
        ));
        jar.put("data/legacy/structures/cabin.nbt", new byte[]{0x1F, (byte) 0x8B, 0x08, 0x00});
        jar.put("data/legacy/functions/tick.mcfunction", utf8("say hi\n"));
        jar.put("data/legacy/predicates/is_day.json", utf8("{\"condition\":\"minecraft:time_check\",\"value\":0}"));
        jar.put("data/legacy/item_modifiers/double.json", utf8("{\"function\":\"minecraft:set_count\",\"count\":2}"));
        jar.put("data/legacy/tags/blocks/mineable.json", utf8("{\"values\":[\"minecraft:stone\"]}"));
        jar.put("data/legacy/tags/items/ingots.json", utf8("{\"values\":[\"minecraft:iron_ingot\"]}"));
        jar.put("data/legacy/tags/entity_types/mobs.json", utf8("{\"values\":[\"minecraft:zombie\"]}"));
        jar.put("data/legacy/tags/fluids/liquids.json", utf8("{\"values\":[\"minecraft:water\"]}"));
        jar.put("data/legacy/tags/game_events/vibes.json", utf8("{\"values\":[\"minecraft:step\"]}"));

        byte[] archive = makeZip(jar);
        ModJarInspector.ModInfo info = ModJarInspector.inspect("legacy120.zip", archive);
        byte[] dp = ModJarInspector.buildDataPackZip(archive, info, 121, 0, false);
        Map<String, byte[]> out = readZip(dp);

        // Singularized paths present and plural paths gone
        check(out.containsKey("data/legacy/recipe/shaped_tool.json") && !out.containsKey("data/legacy/recipes/shaped_tool.json"),
            "recipes/ not singularized");
        check(out.containsKey("data/legacy/loot_table/chests/old.json") && !out.containsKey("data/legacy/loot_tables/chests/old.json"),
            "loot_tables/ not singularized");
        check(out.containsKey("data/legacy/advancement/root.json") && !out.containsKey("data/legacy/advancements/root.json"),
            "advancements/ not singularized");
        check(out.containsKey("data/legacy/structure/cabin.nbt") && !out.containsKey("data/legacy/structures/cabin.nbt"),
            "structures/ not singularized");
        check(out.containsKey("data/legacy/function/tick.mcfunction") && !out.containsKey("data/legacy/functions/tick.mcfunction"),
            "functions/ not singularized");
        check(out.containsKey("data/legacy/predicate/is_day.json") && !out.containsKey("data/legacy/predicates/is_day.json"),
            "predicates/ not singularized");
        check(out.containsKey("data/legacy/item_modifier/double.json") && !out.containsKey("data/legacy/item_modifiers/double.json"),
            "item_modifiers/ not singularized");
        check(out.containsKey("data/legacy/tags/block/mineable.json") && !out.containsKey("data/legacy/tags/blocks/mineable.json"),
            "tags/blocks/ not singularized");
        check(out.containsKey("data/legacy/tags/item/ingots.json") && !out.containsKey("data/legacy/tags/items/ingots.json"),
            "tags/items/ not singularized");
        check(out.containsKey("data/legacy/tags/entity_type/mobs.json") && !out.containsKey("data/legacy/tags/entity_types/mobs.json"),
            "tags/entity_types/ not singularized");
        check(out.containsKey("data/legacy/tags/fluid/liquids.json") && !out.containsKey("data/legacy/tags/fluids/liquids.json"),
            "tags/fluids/ not singularized");
        check(out.containsKey("data/legacy/tags/game_event/vibes.json") && !out.containsKey("data/legacy/tags/game_events/vibes.json"),
            "tags/game_events/ not singularized");

        // Dual-version conflict preserved newer singular file and dropped plural duplicate
        check(!out.containsKey("data/legacy/recipes/dual.json"), "Dual plural duplicate not dropped");
        String dual = str(out, "data/legacy/recipe/dual.json");
        check(dual.contains("minecraft:diamond") && !dual.contains("cobblestone"),
            "Dual-version singular recipe was overwritten by legacy plural recipe: " + dual);

        // Recipe result schema upgrades
        String shaped = str(out, "data/legacy/recipe/shaped_tool.json");
        check(shaped.contains("\"id\":\"minecraft:iron_nugget\"") && shaped.contains("\"count\":9") && !shaped.contains("\"result\":{\"item\""),
            "Crafting result.item not upgraded to result.id: " + shaped);

        String smelt = str(out, "data/legacy/recipe/smelt_ingot.json");
        check(smelt.contains("\"result\":{\"id\":\"minecraft:iron_ingot\"}"),
            "Smelting string result not upgraded to object: " + smelt);

        String cut = str(out, "data/legacy/recipe/cut_slabs.json");
        check(cut.contains("\"result\":{\"id\":\"minecraft:stone_slab\",\"count\":2}")
            && !cut.contains("},\"count\":2"),
            "Stonecutting string result + count not upgraded: " + cut);

        String modern = str(out, "data/legacy/recipe/modern_already.json");
        check(modern.contains("\"result\":{\"id\":\"minecraft:torch\",\"count\":4}"),
            "Valid 1.21+/26.3 recipe should stay untouched: " + modern);

        // Verify JSON schema upgrades still ran on singularized loot_table / advancement
        String lt = str(out, "data/legacy/loot_table/chests/old.json");
        check(lt.contains("\"modifier\"") && lt.contains("\"type\":\"minecraft:set_count\""),
            "Singularized loot_table did not receive legacy JSON schema upgrade: " + lt);
        String adv = str(out, "data/legacy/advancement/root.json");
        check(adv.contains("\"type\":\"minecraft:entity_properties\""),
            "Singularized advancement did not receive legacy JSON schema upgrade: " + adv);
    }

    public static void main(final String[] args) throws Exception {
        testCurrentPackFormatsAndCacheRevisions();
        testIntegerPreservationAndLoaderOverlayStripping();
        testLegacyLootTableUpgrade();
        testLootProvidersAndPredicateBounds();
        testStoredMediaAndBuiltinAssets();
        testTectonicBuiltinPackLoweringAndMaterialRulePruning();
        testAssetOverlaysNestedJarsAtlasesAndCustomModels();
        testLegacySpawnEggModels();
        testLegacy120PluralFoldersAndRecipeUpgrades();
        System.out.println("ALL_MOD_JAR_INSPECTOR_TESTS_PASSED");
    }
}
'''


class ModJarInspectorTests(unittest.TestCase):
    def test_modrinth_target_selection(self):
        _, java = _find_jdk_tools()
        if not java:
            self.skipTest("JDK 17+ required")
        src = WEB_MODS.with_name("ModrinthClient.java").read_text(encoding="utf-8")
        screen = WEB_MODS.with_name("ModrinthProjectScreen.java").read_text(encoding="utf-8")
        target = json.loads((ROOT / "port_version.json").read_text(encoding="utf-8"))["version"]
        # Run the production classifiers and both selectors without Minecraft, TeaVM or network access.
        versions = src[src.index("public static final String TARGET_MC_VERSION"):src.index("public static boolean isAvailable()")]
        modpack = src[src.index("private static ProjectVersion pickBestModpackVersion("):src.index("/** Inspect a Modrinth")]
        project = screen[screen.index("private static ModrinthClient.@Nullable ProjectVersion pickPreferredVersion("):
                         screen.index("private void updateDepPreview()")].replace("@Nullable ", "")
        flag = src[src.index("boolean supportsTarget = o.has("):src.index("hits.add(new ProjectHit(")]
        harness = """
import java.util.*;
class ModrinthClient {
    record SharedConstants(String name) {
        static SharedConstants getCurrentVersion() { return new SharedConstants(System.getProperty("target")); }
    }
    record Hit(Boolean flag) {
        boolean has(String key) { return key.equals("supports263") && flag != null; }
    }
    static boolean boolOf(Hit hit, String key) { return hit.has(key) && hit.flag(); }
    static boolean hit(Boolean wire, String latestGv, String... versions) {
        Hit o = new Hit(wire);
        List<String> vers = List.of(versions);
""" + flag + """
        return supportsTarget;
    }
    static ProjectVersion version(String channel, String... versions) {
        return new ProjectVersion("", "", "", channel, "", 0, List.of(versions), List.of(), "url", "", 0, "", "", 0, List.of());
    }
    public static void main(String[] args) {
        var old = version("release", "1.21.1", "26.3");
        var family = version("release", "26.4");
        var exact = version("beta", "26.4", "26.4.1");
        assert TARGET_MC_LABEL.equals("MC 26.4");
        assert hit(true, "26.5", "26.5") : "The wire flag covers omitted versions";
        assert hit(null, "26.5", "26.4-rc-1", "26.5") && !hit(null, "26.3", "26.3");
        assert hit(null, "26.4.1") : "Only latestGameVersion provided";
        assert old.isOutdatedMcVersion() && !version("release").isOutdatedMcVersion();
        assert !version("release", "26.40").supportsTarget();
        for (String mc : List.of("26.4", "26.4.1", "26.4.2", "26.4-rc-1")) {
            assert version("release", mc).supportsTarget() : mc;
        }
        var history = new ArrayList<>(Collections.nCopies(1100, old));
        assert pickBestModpackVersion(history) == old && pickPreferredVersion(history) == old;
        history.add(family);
        assert pickBestModpackVersion(history) == family && pickPreferredVersion(history) == family;
        history.add(exact);
        assert pickBestModpackVersion(history) == exact && pickPreferredVersion(history) == exact;
        var release = version("release", "26.4.1");
        history.add(release);
        assert pickBestModpackVersion(history) == release;
        var manyBetas = new ArrayList<>(Collections.nCopies(110, exact));
        manyBetas.add(release);
        assert pickBestModpackVersion(manyBetas) == exact : "Retain recency within the same MC tier";
    }
""" + versions + modpack + project + "}"
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "ModrinthClient.java"
            path.write_text(harness, encoding="utf-8")
            subprocess.run([java, "-ea", f"-Dtarget={target}", str(path)], check=True)

    def test_webmods_next_boot_uses_saved_selection(self):
        _, java = _find_jdk_tools()
        if not java:
            self.skipTest("JDK 17+ required")
        # Exercise the production decision without linking Minecraft or TeaVM.
        with WEB_MODS.open(encoding="utf-8") as source:
            method = next(line for line in source if "void syncHasJavaModsFlag()" in line)
            for line in source:
                method += line
                if line.rstrip() == "\t}":
                    break
        harness = """
import java.util.*;
class BootHint {
    record InstalledMod(String file, boolean enabled, boolean canRunViaTranslator) {}
    static Map<String, InstalledMod> mods = new HashMap<>();
    static Set<String> disabledFiles = new HashSet<>();
    static boolean isNativeLodMod(InstalledMod mod) { return mod.file.equals("lod.jar"); }
    static boolean hint;
    static void jsSetHasJavaModsFlag(boolean value) { hint = value; }
    public static void main(String[] args) {
        mods.put("lod.jar", new InstalledMod("lod.jar", true, true));
        mods.put("test.jar", new InstalledMod("test.jar", false, true));
        syncHasJavaModsFlag();
        assert hint : "a one-page disable must not skip mods on the next boot";
        disabledFiles.add("test.jar");
        mods.put("test.jar", new InstalledMod("test.jar", true, true));
        syncHasJavaModsFlag();
        assert !hint : "a one-page enable must not persist";
        disabledFiles.clear();
        syncHasJavaModsFlag();
        assert hint : "a saved enable must persist";
    }
""" + method + "}"
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "BootHint.java"
            path.write_text(harness, encoding="utf-8")
            subprocess.run([java, "-ea", str(path)], check=True)

    def test_webmods_startup_extracted_resource_pack_activation(self):
        _, java = _find_jdk_tools()
        if not java:
            self.skipTest("JDK 17+ required")
        src = WEB_MODS.read_text(encoding="utf-8")

        def extract_method(signature_prefix: str) -> str:
            idx = src.index(signature_prefix)
            # Back up to start of line
            start = src.rfind("\n", 0, idx) + 1
            depth = 0
            started = False
            end = start
            for pos in range(idx, len(src)):
                ch = src[pos]
                if ch == "{":
                    depth += 1
                    started = True
                elif ch == "}":
                    depth -= 1
                    if started and depth == 0:
                        end = pos + 1
                        break
            return src[start:end]

        sync_method = extract_method("private static boolean syncExtractedResourcePacksInRepo(")
        sync_opts = extract_method("private static void syncOptionsResourcePacksWithoutReload(")
        # Strip net.minecraft.client. qualifiers inside stub harness if any
        harness = f"""
import java.io.File;
import java.util.*;
class StartupPackSyncTest {{
    static final String RESOURCEPACKS_DIR = ".";
    static int batchDepth;
    static final Set<String> batchAddedPacks = new HashSet<>(), batchRemovedPacks = new HashSet<>();
    static final class PackCompatibility {{
        final boolean compat;
        PackCompatibility(boolean c) {{ this.compat = c; }}
        boolean isCompatible() {{ return compat; }}
    }}
    static final class Pack {{
        final String id;
        final boolean fixed;
        final boolean compat;
        Pack(String id, boolean fixed, boolean compat) {{ this.id = id; this.fixed = fixed; this.compat = compat; }}
        String getId() {{ return id; }}
        boolean isFixedPosition() {{ return fixed; }}
        PackCompatibility getCompatibility() {{ return new PackCompatibility(compat); }}
    }}
    static final class PackRepository {{
        List<String> available = new ArrayList<>();
        List<String> selected = new ArrayList<>();
        int reloadCalls;
        void reload() {{ reloadCalls++; }}
        Collection<String> getAvailableIds() {{ return available; }}
        Collection<String> getSelectedIds() {{ return selected; }}
        void setSelected(Collection<String> s) {{ selected = new ArrayList<>(s); }}
        Collection<Pack> getSelectedPacks() {{
            List<Pack> out = new ArrayList<>();
            for (String id : selected) out.add(new Pack(id, false, true));
            return out;
        }}
    }}
    static final class ModelManager {{
        boolean waiting;
        boolean web263Waiting() {{ return waiting; }}
    }}
    static final class Gui {{
        Object ov;
        Object overlay() {{ return ov; }}
    }}
    static final class Options {{
        List<String> resourcePacks = new ArrayList<>();
        List<String> incompatibleResourcePacks = new ArrayList<>();
        int saveCalls;
        int updateCalls;
        void save() {{ saveCalls++; }}
        void updateResourcePacks(PackRepository repo) {{
            updateCalls++;
            resourcePacks.clear();
            incompatibleResourcePacks.clear();
            for (Pack p : repo.getSelectedPacks()) {{
                if (!p.isFixedPosition()) resourcePacks.add(p.getId());
            }}
        }}
    }}
    static final class Minecraft {{
        static Minecraft INST = new Minecraft();
        static Minecraft getInstance() {{ return INST; }}
        PackRepository repo = new PackRepository();
        Options options = new Options();
        ModelManager mm = new ModelManager();
        Gui gui = new Gui();
        boolean loadFinished;
        PackRepository getResourcePackRepository() {{ return repo; }}
        ModelManager getModelManager() {{ return mm; }}
        boolean isGameLoadFinished() {{ return loadFinished; }}
    }}
    static final class ModsScreen {{
        static int invalidateCalls;
        static void invalidateNativeSpriteCache() {{ invalidateCalls++; }}
    }}
    static final class InstalledMod {{
        final boolean enabled;
        String extractedResourcePack;
        final boolean enginePack;
        InstalledMod(boolean enabled, String rp, boolean enginePack) {{
            this.enabled = enabled;
            this.extractedResourcePack = rp;
            this.enginePack = enginePack;
        }}
    }}
    static Map<String, InstalledMod> mods = new LinkedHashMap<>();
    static int scheduleCalls;
    static boolean engineLoadsPacksOf(InstalledMod m) {{ return m != null && m.enginePack; }}
    static void scheduleCoalescedDynamicModelReload() {{ scheduleCalls++; }}
{sync_method}
{sync_opts}
{extract_method('private static void discardStaleResourcePack(')}
{extract_method('private static void removeResourcePackFromRepo(final String packId,')}
    public static void main(String[] args) throws Exception {{
        Minecraft mc = Minecraft.INST;
        // 1. Vanilla boot: 0 mods -> no PackRepository reload, no scheduled reload.
        assert !syncExtractedResourcePacksInRepo(false, false);
        assert mc.repo.reloadCalls == 0;
        assert scheduleCalls == 0;

        // 2. Startup boot (LoadingOverlay active, allowImmediateReload=false) with extracted mod pack:
        //    must select pack, persist options without calling updateResourcePacks, and schedule deferred reload.
        mc.loadFinished = false;
        mc.mm.waiting = true;
        mc.gui.ov = new Object();
        mc.repo.available = new ArrayList<>(List.of("vanilla", "file/__mcweb_mod_voicechat_assets.zip"));
        mc.repo.selected = new ArrayList<>(List.of("vanilla"));
        mc.options.resourcePacks = new ArrayList<>(List.of("vanilla"));
        mods.put("vc.jar", new InstalledMod(true, "__mcweb_mod_voicechat_assets.zip", false));
        boolean scheduled = syncExtractedResourcePacksInRepo(true, false);
        assert scheduled : "startup extracted pack must schedule deferred reload";
        assert mc.repo.selected.contains("file/__mcweb_mod_voicechat_assets.zip") : "pack must be selected in repo";
        assert mc.options.resourcePacks.contains("file/__mcweb_mod_voicechat_assets.zip") : "pack must persist to options";
        assert mc.options.saveCalls == 1 : "options.save() must be called on startup pack selection";
        assert mc.options.updateCalls == 0 : "must not call updateResourcePacks mid-boot";
        assert scheduleCalls == 1 : "must schedule single coalesced reload";

        // 3. Warm boot (pack already selected in repo, forceReload=false): zero reload, zero extra save.
        boolean warmScheduled = syncExtractedResourcePacksInRepo(false, false);
        assert !warmScheduled : "warm boot with pack already selected must not schedule extra reload";
        assert scheduleCalls == 1;
        assert mc.options.saveCalls == 1;

        // 4. Engine-owned pack (engineLoadsPacksOf=true) with forceReload=false: skipped completely.
        mods.clear();
        mods.put("vc.jar", new InstalledMod(true, "__mcweb_mod_voicechat_assets.zip", true));
        mc.repo.selected = new ArrayList<>(List.of("vanilla"));
        int prevReloads = mc.repo.reloadCalls;
        assert !syncExtractedResourcePacksInRepo(false, false);
        assert mc.repo.reloadCalls == prevReloads : "engine-owned pack without forceReload should fast-path";

        // 5. Post-boot immediate reload (allowImmediateReload=true): calls updateResourcePacks once, no double reload.
        mods.clear();
        mods.put("vc.jar", new InstalledMod(true, "__mcweb_mod_voicechat_assets.zip", false));
        mc.loadFinished = true;
        mc.mm.waiting = false;
        mc.gui.ov = null;
        mc.repo.selected = new ArrayList<>(List.of("vanilla"));
        mc.options.resourcePacks = new ArrayList<>(List.of("vanilla"));
        boolean postBoot = syncExtractedResourcePacksInRepo(true, true);
        assert postBoot : "post-boot sync should report reload triggered";
        assert mc.options.updateCalls == 1 : "post-boot should call updateResourcePacks once";
        assert scheduleCalls == 1 : "post-boot must not double-reload when updateResourcePacks already reloaded";

        // An old overlay-only pack must not be reselected, or trigger a second reload during boot.
        InstalledMod stale = mods.get("vc.jar");
        var cached = java.nio.file.Files.createFile(java.nio.file.Path.of(stale.extractedResourcePack));
        discardStaleResourcePack(stale, false);
        assert !java.nio.file.Files.exists(cached) && stale.extractedResourcePack == null;
        assert mc.repo.selected.equals(List.of("vanilla")) && mc.options.resourcePacks.equals(mc.repo.selected);
        assert mc.options.updateCalls == 1 : "retiring a stale pack during startup forced an immediate reload";
        assert syncExtractedResourcePacksInRepo(true, false) && scheduleCalls == 2;
        assert mc.repo.selected.equals(List.of("vanilla")) : "retired overlay reselected";
    }}
}}
"""
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "StartupPackSyncTest.java"
            path.write_text(harness, encoding="utf-8")
            subprocess.run([java, "-ea", str(path)], cwd=tmp, check=True)
        # Also verify WebMods wires startup activation + deferred tick hook cleanly.
        self.assertIn("syncExtractedResourcePacksInRepo(\n\t\t\t\tresourcePacksChanged, reloadResourcesIfChanged)", src)
        self.assertIn("|| deferredResourcePackReloadNeeded) ? WebMods::onClientTick : null;", src)

    def test_revision_and_webmods_minor_wiring(self):
        mji = MOD_JAR_INSPECTOR.read_text(encoding="utf-8")
        wm = WEB_MODS.read_text(encoding="utf-8")
        self.assertIn("DATA_PACK_REVISION = 20;", mji)
        self.assertIn("ASSET_PACK_REVISION = 20;", mji)
        self.assertIn("FALLBACK_RESOURCE_FORMAT = 104;", wm)
        self.assertIn("FALLBACK_DATA_FORMAT = 129;", wm)
        self.assertIn("int dataMinor = currentPackMinor(PackType.SERVER_DATA, 0);", wm)
        self.assertIn("buildDataPackZip(bytes, mod.info, dataMajor, dataMinor, sanitizeUnbaked)", wm)
        self.assertIn("int resourceMinor = currentPackMinor(PackType.CLIENT_RESOURCES, 0);", wm)
        self.assertIn("buildResourcePackZip(bytes, mod.info, resourceMajor, resourceMinor, sanitizeAssets)", wm)
        self.assertIn("discardStaleResourcePack(mod, activateNow);", wm)

    def test_mod_jar_inspector_live_jvm(self):
        javac, java = _find_jdk_tools()
        if not javac or not java:
            self.skipTest("JDK 17+ required")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pkg = root / "src" / "net" / "minecraft" / "client" / "web" / "mods"
            out = root / "out"
            pkg.mkdir(parents=True)
            out.mkdir(parents=True)
            shutil.copy2(MOD_JAR_INSPECTOR, pkg / "ModJarInspector.java")
            shutil.copy2(WEB_MODS.with_name("WebModConventionalTags.java"), pkg)
            fallback = next(line for line in WEB_MODS.read_text(encoding="utf-8").splitlines()
                            if "static final int FALLBACK_DATA_FORMAT" in line)
            (pkg / "WebMods.java").write_text(
                "package net.minecraft.client.web.mods; class WebMods {" + fallback + "}", encoding="utf-8"
            )
            (pkg / "WebModDynamicRegistry.java").write_text(
                WEB_MOD_DYNAMIC_REGISTRY_STUB, encoding="utf-8"
            )
            (pkg / "ModJarInspectorTest.java").write_text(HARNESS_JAVA, encoding="utf-8")

            subprocess.run(
                [
                    javac,
                    "-d",
                    str(out),
                    str(pkg / "WebModDynamicRegistry.java"),
                    str(pkg / "WebMods.java"),
                    str(pkg / "WebModConventionalTags.java"),
                    str(pkg / "ModJarInspector.java"),
                    str(pkg / "ModJarInspectorTest.java"),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            proc = subprocess.run(
                [java, "-ea", "-cp", str(out), "net.minecraft.client.web.mods.ModJarInspectorTest"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("ALL_MOD_JAR_INSPECTOR_TESTS_PASSED", proc.stdout)


if __name__ == "__main__":
    unittest.main()
