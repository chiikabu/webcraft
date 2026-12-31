#!/usr/bin/env python3
"""Standalone JDK 25 Self-Check Suite for Distant Horizons / WebLOD.

Verifies both static source/patch invariants and live compiled bytecode behavior:
  1. Real-chunk-first default (proceduralGenEnabled=false), legacy key migration,
     and strict rejection of procedural chunks while disabled.
  2. Real-chunk priority (procedural never overwrites real) and immediate purge of
     all procedural chunks when disabling distant approximation.
  3. Immediate block-edit dirty recapture (interior, positive border, negative border).
  4. Storage v7 roundtrip (procedural excluded) + eviction-safe merge-on-save so
     evicted chunks survive saves without bloating RAM or overwriting fresher edits.
  5. Per-world & per-dimension key isolation (SP, worker, MP IP, transient P2P).
  6. Procedural 3D biome trees across all 5 bilinear paths + far L4 (seam-safe, non-forest/cliff/water-free).
  7. Multi-span MipSpans downsampling: Mip 2..4 wafer suppression, no quorum=1 speckles,
     real thick arches & Mip 1 roofs preserved.
  8. Tall jungle/spruce/dark-oak trunk depth in WebLodMesher.emitAtlasFaceWithTrunkSplit.
  9. WebWorkerLodSampler.lowerMedian4 spire/pit rejection (all 24 permutations).
 10. WebWorkerLodSampler.clampInteriorCornerSpikes spike clamping with 100% seam safety.
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

if __package__:
    from .buildlib import paths
else:
    from buildlib import paths

REPO = Path(__file__).resolve().parent.parent
LOD_DIR = REPO / "target_teavm_263" / "src" / "main" / "java" / "net" / "minecraft" / "client" / "web" / "lod"
WEB_DIR = REPO / "target_teavm_263" / "src" / "main" / "java" / "net" / "minecraft" / "client" / "web"
PORT_DIR = REPO / "port263" / "java"
CLASSES_MAIN = REPO / "target_teavm_263" / "build" / "classes" / "java" / "main"


def _jdk25_tool_candidates(name: str) -> list[Path]:
    exe = f"{name}.exe" if os.name == "nt" else name
    cands: list[Path] = []
    for env_var in ("JDK25_HOME", "JAVA25_HOME"):
        val = os.environ.get(env_var)
        if val:
            cands.append(Path(val) / "bin" / exe)
    cands.append(Path.home() / "Tools" / "jdk-25" / "bin" / exe)
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        cands.append(Path(java_home) / "bin" / exe)
    return cands


JAVAC_CANDIDATES = _jdk25_tool_candidates("javac")
JAVA_CANDIDATES = _jdk25_tool_candidates("java")


def find_tool(candidates: list[Path], name: str) -> str:
    for c in candidates:
        if c.is_file():
            return str(c)
    found = shutil.which(name)
    if found:
        return found
    raise FileNotFoundError(f"Could not locate {name}")


def discover_classpath() -> list[str]:
    if not CLASSES_MAIN.is_dir():
        raise FileNotFoundError(
            f"Compiled classes directory missing: {CLASSES_MAIN}. Run :target_teavm_263:compileJava first."
        )
    cp: list[str] = [str(CLASSES_MAIN)]

    # Prefer patched client jar (non-flipped JDK 25 bytecode matches host JDK 25 cleanly)
    for jar in (
        REPO / paths.CLIENT,
        REPO / "game263" / "build" / "libs" / "game263-reconstructed-flipped.jar",
    ):
        if jar.is_file():
            cp.append(str(jar))
            break

    # Pull runtime libs (fastutil, joml, jspecify, slf4j, guava, gson, etc.) from build/javac.args
    javac_args = REPO / "build" / "javac.args"
    if javac_args.is_file():
        lines = javac_args.read_text(encoding="utf-8", errors="replace").splitlines()
        for i, line in enumerate(lines):
            if line.strip() == "-cp" and i + 1 < len(lines):
                raw_cp = lines[i + 1].strip().strip('"')
                for entry in raw_cp.split(os.pathsep):
                    entry = entry.strip()
                    if entry and Path(entry).exists() and entry not in cp:
                        # Keep the patched client ahead of the raw launcher JAR.
                        cp.append(entry)
                break

    # Fallback to build/mclib-full/*.jar when build/javac.args is absent (e.g. cached/worktree builds)
    mclib_dir = REPO / "build" / "mclib-full"
    if mclib_dir.is_dir():
        for jar in sorted(mclib_dir.glob("*.jar")):
            s = str(jar)
            if s not in cp:
                cp.append(s)

    # TeaVM jso-apis jar (for @JSBody / JSObject class resolution if loaded)
    for search_root in (
        REPO / paths.MAVEN / "org" / "teavm",
        Path.home() / ".gradle" / "caches" / "modules-2" / "files-2.1" / "org.teavm",
    ):
        if search_root.is_dir():
            for jar in sorted(search_root.rglob("teavm-jso-apis-*.jar")):
                s = str(jar)
                if s not in cp:
                    cp.append(s)
                    break

    return cp


def run_static_checks() -> None:
    print("=== Part A: Static LOD Source & Mojang Patch Checks ===")

    chunk_src = (LOD_DIR / "WebLodChunkData.java").read_text(encoding="utf-8")
    for req_sym in ("stampProceduralTree4x4Mip0", "stampProceduralTree4x4Mip1", "shouldStampTreeCell", "mip2ForestBump", "l4ForestHeightBoost"):
        assert req_sym in chunk_src, f"Missing procedural tree symbol in WebLodChunkData.java: {req_sym}"
    print("  [PASS] WebLodChunkData.java: deterministic Mip 0/1/2/L4 procedural tree stamping present")

    sampler_src = (WEB_DIR / "WebWorkerLodSampler.java").read_text(encoding="utf-8")
    leaf_assigns = set(re.findall(r"lastSampledMat\s*=\s*WebLodMaterials\.(MAT_[A-Z_]*LEAVES)", sampler_src))
    expected_leaves = {
        "MAT_OAK_LEAVES", "MAT_SPRUCE_LEAVES", "MAT_BIRCH_LEAVES", "MAT_JUNGLE_LEAVES",
        "MAT_ACACIA_LEAVES", "MAT_DARK_OAK_LEAVES", "MAT_CHERRY_LEAVES", "MAT_PALE_OAK_LEAVES",
        "MAT_MANGROVE_LEAVES", "MAT_SNOWY_LEAVES",
    }
    missing_leaves = expected_leaves - leaf_assigns
    assert not missing_leaves, f"WebWorkerLodSampler missing biome leaf materials: {sorted(missing_leaves)}"
    for req in ("lowerMedian4(", "clampInteriorCornerSpikes(sCornerY25, 5, 24)", "clampInteriorCornerSpikes(sCornerY9, 3, 28)"):
        assert req in sampler_src, f"Missing spire-suppression call in WebWorkerLodSampler.java: {req}"
    print(f"  [PASS] WebWorkerLodSampler.java: all {len(expected_leaves)} biome leaf materials + 5x5/3x3/L4 spire guards present")

    engine_src = (LOD_DIR / "WebLodEngine.java").read_text(encoding="utf-8")
    for req in (
        "private static volatile boolean proceduralGenEnabled = false;",
        'STORAGE_KEY_GEN = "webcraft.lod.approx"',
        'STORAGE_KEY_GEN_LEGACY = "webcraft.lod.gen"',
        "WebMods.syncBlockChangeHook();",
        "public static boolean wantsBlockChangeHook()",
        "blockChangeHookInstalled",
        "Options.web263LodApproxChangedHook = WebLodEngine::onOptionsLodApproxChanged;",
        "purgeProceduralChunks()",
    ):
        assert req in engine_src, f"Missing real-chunk-first contract in WebLodEngine.java: {req}"
    assert "ClientLevel.webBlockChangeHook =" not in engine_src, (
        "WebLodEngine.java must delegate ClientLevel.webBlockChangeHook to WebMods.syncBlockChangeHook() "
        "so mod block-change hooks are not clobbered"
    )
    print("  [PASS] WebLodEngine.java: real-chunk-first default, legacy migration, multiplexed block/option hooks, purge wired")

    web_mods_src = (WEB_DIR / "mods" / "WebMods.java").read_text(encoding="utf-8")
    for req in (
        "public static void syncBlockChangeHook()",
        "WebLodEngine.wantsBlockChangeHook()",
        "ClientLevel.webBlockChangeHook = WebMods::onMultiplexedBlockChanged;",
        "ClientLevel.webBlockChangeHook = null;",
        "WebLodEngine.onBlockChanged(x, y, z);",
    ):
        assert req in web_mods_src, f"Missing multiplexed block-change hook contract in WebMods.java: {req}"
    print("  [PASS] WebMods.java: ClientLevel.webBlockChangeHook multiplexed to WebLodEngine.onBlockChanged + mod hooks")

    client_level_src = (PORT_DIR / "net" / "minecraft" / "client" / "multiplayer" / "ClientLevel.java").read_text(encoding="utf-8")
    for req in ("public interface WebBlockChangeHook", "public static @Nullable WebBlockChangeHook webBlockChangeHook", "hook.onBlockChanged(pos.getX(), pos.getY(), pos.getZ())"):
        assert req in client_level_src, f"Missing hook in ClientLevel.java: {req}"
    print("  [PASS] ClientLevel.java: WebBlockChangeHook wired into sendBlockUpdated & setBlocksDirty")

    options_src = (PORT_DIR / "net" / "minecraft" / "client" / "Options.java").read_text(encoding="utf-8")
    for req in (
        "web263LodApproxChangedHook",
        "private final OptionInstance<Boolean> lodDistantApprox",
        '"LOD Source"',
        '"Visited Chunks"',
        '"Visited + Distant"',
        "public OptionInstance<Boolean> lodDistantApprox()",
        'access.process("lodDistantApprox", this.lodDistantApprox);',
    ):
        assert req in options_src, f"Missing LOD Source option in Options.java: {req}"
    anon_slots = len(re.findall(r"new\s+Object\s*\(\s*\)\s*\{\s*\}", options_src))
    assert anon_slots == 1, f"Expected exactly 1 anonymous slot in Options.java, found {anon_slots}"
    print("  [PASS] Options.java: lodDistantApprox option + hook + persistence, anonymous slot count preserved (1)")

    video_src = (PORT_DIR / "net" / "minecraft" / "client" / "gui" / "screens" / "options" / "VideoSettingsScreen.java").read_text(encoding="utf-8")
    for req in ("Options.web263LodRenderDistanceEnabled", "options.lodDistantApprox()"):
        assert req in video_src, f"Missing LOD Source control in VideoSettingsScreen.java: {req}"
    print("  [PASS] VideoSettingsScreen.java: LOD Source toggle exposed in Quality options when LOD active")

    config_src = (LOD_DIR / "WebLodConfigScreen.java").read_text(encoding="utf-8")
    for req in (
        "extends OptionsSubScreen",
        "WebMods.setNativeLodEnabled(",
        "WebMods.setNativeLodDistance(",
        "WebLodEngine.setProceduralGenEnabled(",
        "WebLodEngine.clearCurrentWorldCache()",
        "WebLodEngine.resetConfigToDefaults()",
        "WebGpuBackend.live()",
    ):
        assert req in config_src, f"Missing native LOD config control in WebLodConfigScreen.java: {req}"
    mods_screen_src = (WEB_DIR / "mods" / "ModsScreen.java").read_text(encoding="utf-8")
    assert "&& !isLodBacked(mod)" not in mods_screen_src, "ModsScreen.java must not disable Configure... for native LOD mods"
    assert "new net.minecraft.client.web.lod.WebLodConfigScreen(" in mods_screen_src, "ModsScreen.java must open WebLodConfigScreen for native LOD mods"
    web_main_src = (WEB_DIR / "WebMain.java").read_text(encoding="utf-8")
    idx_fast = web_main_src.index("applyFastDefaults(minecraft.options);")
    idx_packs = web_main_src.index("WebPacks.install();")
    assert idx_fast < idx_packs, "WebMain.java must apply fast defaults BEFORE WebPacks.install() so LOD first-enable render distance is not overwritten"
    print("  [PASS] Native LOD config screen, ModsScreen Configure... hook, and WebMain boot order verified")


LOD_TEST_JAVA = r"""
package net.minecraft.client.web.lod;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.level.ChunkPos;

public final class LodSelfCheckRunner {
	private static int passed = 0;

	private static void check(final boolean cond, final String msg) {
		if (!cond) {
			throw new AssertionError("FAIL: " + msg);
		}
	}

	private static void pass(final String name, final String detail) {
		passed++;
		System.out.println("  [PASS] " + name + " (" + detail + ")");
	}

	private static WebLodChunkData makeRealFlatChunk(
		final int cx,
		final int cz,
		final short solidY,
		final byte mat,
		final int rgb,
		final short waterY
	) {
		WebLodChunkData d = new WebLodChunkData(cx, cz);
		d.isProcedural = false;
		d.proceduralGridN = 0;
		d.hasAnyData = true;
		d.capturedAtFrame = 10;
		d.lastAccessFrame = 10;
		d.dirtyForStorage = true;
		d.dirtyModified = false;
		int cl = WebLodChunkData.packColorLight(rgb, 0, 15);
		Arrays.fill(d.solidY, solidY);
		Arrays.fill(d.solidColorLight, cl);
		Arrays.fill(d.solidMat, mat);
		if (waterY != WebLodChunkData.EMPTY_Y) {
			d.ensureWaterArrays();
			d.hasWater = true;
			Arrays.fill(d.waterY, waterY);
			Arrays.fill(d.waterColorLight, WebLodChunkData.packColorLight(0x2F5F9F, 0, 15));
		}
		d.recomputeBounds();
		return d;
	}

	private static void test1DefaultVisitedOnlyAndLegacyMigration() {
		Map<String, String> store = new HashMap<>();
		// Simulate an existing user upgrading from an older build where legacy key was "1"
		store.put("webcraft.lod.gen", "1");
		store.put("webcraft.lod.dist", "256");
		WebLodEngine.testStorageBackend = new WebLodEngine.SettingsStorageBackend() {
			@Override public String get(final String key) { return store.getOrDefault(key, ""); }
			@Override public void set(final String key, final String val) { store.put(key, val); }
			@Override public void remove(final String key) { store.remove(key); }
		};
		WebLodEngine.setLowEndOverrideForTest(0);
		WebLodEngine.resetDistanceUserSetForTest();
		WebLodEngine.setEnabled(true);
		WebLodEngine.setActiveDimKeyForTest("minecraft:overworld");

		check(!WebLodEngine.isProceduralGenEnabled(), "Default proceduralGenEnabled must be false (Visited Chunks)");
		check(!store.containsKey("webcraft.lod.gen"), "Legacy webcraft.lod.gen key must be purged on load");
		check(!store.containsKey("webcraft.lod.dist"), "Legacy webcraft.lod.dist key must be purged on load");

		// Incoming procedural chunks MUST be rejected while proceduralGenEnabled == false
		short[] c25 = new short[25];
		Arrays.fill(c25, (short) 64);
		int[] rgb16 = new int[16];
		Arrays.fill(rgb16, 0x55AA44);
		byte[] mat16 = new byte[16];
		Arrays.fill(mat16, WebLodMaterials.MAT_GRASS);
		short[] c9 = new short[9];
		Arrays.fill(c9, (short) 64);
		int[] rgb4 = new int[4];
		Arrays.fill(rgb4, 0x55AA44);
		byte[] mat4 = new byte[4];
		Arrays.fill(mat4, WebLodMaterials.MAT_GRASS);

		WebLodEngine.acceptProceduralChunk("minecraft:overworld", 10, 10, 1, new short[]{64}, new int[]{0x55AA44}, new byte[]{WebLodMaterials.MAT_GRASS}, null, null);
		WebLodEngine.acceptProceduralBilinear3x3("minecraft:overworld", 11, 11, c9, rgb4, mat4, null, null);
		WebLodEngine.acceptProceduralBilinear5x5("minecraft:overworld", 12, 12, c25, rgb16, mat16, null, null);

		Long2ObjectOpenHashMap<WebLodChunkData> cache = WebLodEngine.getChunkCacheForTest();
		check(cache != null && cache.isEmpty(), "Procedural chunks must be rejected when proceduralGenEnabled=false");

		// Explicit opt-in persists across reload, then resetConfigToDefaults returns to false
		WebLodEngine.setProceduralGenEnabled(true);
		check(WebLodEngine.isProceduralGenEnabled(), "Opt-in must enable distant approximation");
		check("1".equals(store.get(WebLodEngine.STORAGE_KEY_GEN)), "Opt-in must persist under webcraft.lod.approx");
		WebLodEngine.simulateReloadSettingsForTest();
		check(WebLodEngine.isProceduralGenEnabled(), "Reload must honor explicit user opt-in");

		WebLodEngine.resetConfigToDefaults();
		check(!WebLodEngine.isProceduralGenEnabled(), "resetConfigToDefaults must restore Visited Chunks (false)");

		pass("test1_default_visited_only_and_legacy_migration", "default=false, legacy purged, procedural rejected");
	}

	private static void test2RealPriorityAndPurgeOnDisable() {
		WebLodEngine.setEnabled(true);
		WebLodEngine.setActiveDimKeyForTest("minecraft:overworld");
		Long2ObjectOpenHashMap<WebLodChunkData> cache = WebLodEngine.getChunkCacheForTest();
		check(cache != null, "chunkCache must be initialized");
		cache.clear();

		// Place a real player-built chunk at (0, 0)
		WebLodChunkData real = makeRealFlatChunk(0, 0, (short) 80, WebLodMaterials.MAT_BRICKS, 0x994433, WebLodChunkData.EMPTY_Y);
		cache.put(ChunkPos.pack(0, 0), real);

		// Opt in to distant approximation
		WebLodEngine.setProceduralGenEnabled(true);

		short[] c25 = new short[25];
		Arrays.fill(c25, (short) 64);
		int[] rgb16 = new int[16];
		Arrays.fill(rgb16, 0x55AA44);
		byte[] mat16 = new byte[16];
		Arrays.fill(mat16, WebLodMaterials.MAT_GRASS);
		short[] c9 = new short[9];
		Arrays.fill(c9, (short) 64);
		int[] rgb4 = new int[4];
		Arrays.fill(rgb4, 0x55AA44);
		byte[] mat4 = new byte[4];
		Arrays.fill(mat4, WebLodMaterials.MAT_GRASS);

		// Attempt to overwrite real (0, 0) via all 3 procedural ingestion methods
		WebLodEngine.acceptProceduralChunk("minecraft:overworld", 0, 0, 1, new short[]{64}, new int[]{0x55AA44}, new byte[]{WebLodMaterials.MAT_GRASS}, null, null);
		WebLodEngine.acceptProceduralBilinear3x3("minecraft:overworld", 0, 0, c9, rgb4, mat4, null, null);
		WebLodEngine.acceptProceduralBilinear5x5("minecraft:overworld", 0, 0, c25, rgb16, mat16, null, null);

		WebLodChunkData kept = cache.get(ChunkPos.pack(0, 0));
		check(kept == real && !kept.isProcedural && kept.solidY[0] == 80 && kept.solidMat[0] == WebLodMaterials.MAT_BRICKS,
			"Procedural chunks must NEVER overwrite a real chunk");

		// Accept procedural chunks into empty unvisited slots
		WebLodEngine.acceptProceduralChunk("minecraft:overworld", 5, 5, 1, new short[]{64}, new int[]{0x55AA44}, new byte[]{WebLodMaterials.MAT_GRASS}, null, null);
		WebLodEngine.acceptProceduralBilinear3x3("minecraft:overworld", 6, 6, c9, rgb4, mat4, null, null);
		WebLodEngine.acceptProceduralBilinear5x5("minecraft:overworld", 7, 7, c25, rgb16, mat16, null, null);
		check(cache.size() == 4, "Expected 1 real + 3 procedural chunks, got " + cache.size());

		// Toggle distant approximation OFF -> all 3 procedural chunks immediately purged, real (0,0) preserved!
		WebLodEngine.setProceduralGenEnabled(false);
		check(cache.size() == 1, "All procedural chunks must be purged on disable, remaining=" + cache.size());
		check(cache.containsKey(ChunkPos.pack(0, 0)) && !cache.get(ChunkPos.pack(0, 0)).isProcedural,
			"Real chunk (0,0) must survive procedural purge");
		check(!cache.containsKey(ChunkPos.pack(5, 5)) && !cache.containsKey(ChunkPos.pack(6, 6)) && !cache.containsKey(ChunkPos.pack(7, 7)),
			"Every procedural chunk must be removed on disable");

		pass("test2_real_priority_and_purge_on_disable", "real protected across all 3 paths; 3/3 procedural purged on disable");
	}

	private static void test3BlockEditDirtyRecaptureAndBorders() {
		WebLodEngine.setEnabled(true);
		Long2ObjectOpenHashMap<WebLodChunkData> cache = WebLodEngine.getChunkCacheForTest();
		check(cache != null, "chunkCache must be initialized");
		cache.clear();

		WebLodChunkData cCenter = makeRealFlatChunk(2, 3, (short) 70, WebLodMaterials.MAT_GRASS, 0x66AA44, WebLodChunkData.EMPTY_Y);
		WebLodChunkData cEast = makeRealFlatChunk(3, 3, (short) 70, WebLodMaterials.MAT_GRASS, 0x66AA44, WebLodChunkData.EMPTY_Y);
		WebLodChunkData cNorth = makeRealFlatChunk(2, 2, (short) 70, WebLodMaterials.MAT_GRASS, 0x66AA44, WebLodChunkData.EMPTY_Y);
		WebLodChunkData cWest = makeRealFlatChunk(1, 3, (short) 70, WebLodMaterials.MAT_GRASS, 0x66AA44, WebLodChunkData.EMPTY_Y);
		cache.put(ChunkPos.pack(2, 3), cCenter);
		cache.put(ChunkPos.pack(3, 3), cEast);
		cache.put(ChunkPos.pack(2, 2), cNorth);
		cache.put(ChunkPos.pack(1, 3), cWest);

		// Clear capture queue cleanly via disable+enable cycle (keeps our test isolated)
		WebLodEngine.setEnabled(false);
		WebLodEngine.setEnabled(true);
		cache = WebLodEngine.getChunkCacheForTest();
		cache.put(ChunkPos.pack(2, 3), cCenter);
		cache.put(ChunkPos.pack(3, 3), cEast);
		cache.put(ChunkPos.pack(2, 2), cNorth);
		cache.put(ChunkPos.pack(1, 3), cWest);

		// 1. Interior edit in (2, 3): lx=8, lz=8
		WebLodEngine.onBlockChanged(2 * 16 + 8, 70, 3 * 16 + 8);
		check(cCenter.dirtyModified, "Interior edit must set dirtyModified=true on owning chunk");
		check(WebLodEngine.isChunkQueuedForCaptureForTest(2, 3), "Owning chunk must be queued");
		check(!cEast.dirtyModified && !cNorth.dirtyModified && !cWest.dirtyModified,
			"Interior edit must NOT dirty neighbor chunks");

		// 2. Border corner edit in (2, 3): lx=15 (+X border), lz=0 (-Z border)
		WebLodEngine.onBlockChanged(2 * 16 + 15, 71, 3 * 16 + 0);
		check(cEast.dirtyModified && WebLodEngine.isChunkQueuedForCaptureForTest(3, 3),
			"lx==15 edit must dirty & queue +X neighbor (3, 3)");
		check(cNorth.dirtyModified && WebLodEngine.isChunkQueuedForCaptureForTest(2, 2),
			"lz==0 edit must dirty & queue -Z neighbor (2, 2)");
		check(!cWest.dirtyModified && !WebLodEngine.isChunkQueuedForCaptureForTest(1, 3),
			"lx==15 edit must NOT dirty -X neighbor (1, 3)");

		// 3. Negative coordinate border edit: x=-1 (cx=-1, lx=15), z=-16 (cz=-1, lz=0)
		WebLodEngine.onBlockChanged(-1, 64, -16);
		check(WebLodEngine.isChunkQueuedForCaptureForTest(-1, -1), "Negative chunk (-1,-1) must be queued");
		check(WebLodEngine.isChunkQueuedForCaptureForTest(0, -1), "Negative +X border (0,-1) must be queued");
		check(WebLodEngine.isChunkQueuedForCaptureForTest(-1, -2), "Negative -Z border (-1,-2) must be queued");

		pass("test3_block_edit_dirty_recapture_and_borders", "interior + positive/negative border recapture exact");
	}

	private static void test4StorageV7RoundtripAndEvictionSafeMerge() {
		WebLodStorage storage = new WebLodStorage();
		long rKey = WebLodStorage.storageRegionKey(1, 1); // region (0, 0)
		Long2ObjectOpenHashMap<WebLodChunkData> cache = new Long2ObjectOpenHashMap<>();

		WebLodChunkData chunkA = makeRealFlatChunk(1, 1, (short) 72, WebLodMaterials.MAT_SAND, 0xD8CE9B, (short) 62);
		WebLodChunkData chunkB = makeRealFlatChunk(2, 2, (short) 90, WebLodMaterials.MAT_OAK_PLANKS, 0xA88854, WebLodChunkData.EMPTY_Y);
		// Add a real overhang span on chunkB so v7 overhang RLE roundtrip is also verified!
		WebLodChunkData.MipSpans sp = chunkB.ensureMip0Spans();
		sp.reset(true);
		sp.solidBottomY[0] = 86;
		sp.ensureExtraCap(1);
		sp.extraTopY[0] = 64;
		sp.extraBotY[0] = WebLodChunkData.EMPTY_Y;
		sp.extraCL[0] = WebLodChunkData.packColorLight(0x707070, 0, 12);
		sp.extraMat[0] = WebLodMaterials.MAT_STONE;
		sp.extraSpanCount = 1;
		sp.setExtraSpanRange(0, 0, 1);
		chunkB.hasOverhangs = true;

		WebLodChunkData chunkProc = makeRealFlatChunk(3, 3, (short) 64, WebLodMaterials.MAT_GRASS, 0x55AA44, WebLodChunkData.EMPTY_Y);
		chunkProc.isProcedural = true;

		cache.put(ChunkPos.pack(1, 1), chunkA);
		cache.put(ChunkPos.pack(2, 2), chunkB);
		cache.put(ChunkPos.pack(3, 3), chunkProc);

		byte[] initialDisk = storage.serializeRegionBytesForTest(rKey, cache);
		check(initialDisk != null && initialDisk.length > 20, "Initial v7 region bytes must be non-empty");

		// Verify procedural chunk is excluded from serialized disk bytes
		Long2ObjectOpenHashMap<WebLodChunkData> verifyInit = new Long2ObjectOpenHashMap<>();
		int initRestored = storage.deserializeRegionBytesForTest(rKey, initialDisk, verifyInit, 50);
		check(initRestored == 2, "Only 2 real chunks should serialize (procedural excluded), got " + initRestored);
		check(!verifyInit.containsKey(ChunkPos.pack(3, 3)), "Procedural chunk must never persist to disk");

		// Simulate RAM eviction of chunk A while keeping B, modifying B, and adding new real chunk C=(4,4)
		cache.remove(ChunkPos.pack(1, 1));
		cache.remove(ChunkPos.pack(3, 3));
		storage.markRegionEvicted(1, 1);
		check(storage.isRegionEvictedForTest(0, 0), "Region (0,0) must be marked evicted");
		check(!storage.isRegionLoadedForTest(0, 0), "Eviction must clear loadedDiskRegions so returning reloads");

		// Modify B in RAM (player built a stone tower to y=105)
		Arrays.fill(chunkB.solidY, (short) 105);
		Arrays.fill(chunkB.solidMat, WebLodMaterials.MAT_STONE_BRICKS);
		chunkB.dirtyModified = true;
		chunkB.recomputeBounds();
		WebLodChunkData chunkC = makeRealFlatChunk(4, 4, (short) 65, WebLodMaterials.MAT_GRASS, 0x60A840, WebLodChunkData.EMPTY_Y);
		cache.put(ChunkPos.pack(4, 4), chunkC);

		// Eviction-safe merge-on-save!
		byte[] mergedDisk = storage.mergeAndSerializeRegionBytesForTest(rKey, initialDisk, cache);
		check(mergedDisk != null && mergedDisk.length > 20, "Merged v7 region bytes must be non-empty");
		check(!cache.containsKey(ChunkPos.pack(1, 1)), "Merge-on-save must NOT re-bloat live chunkCache with evicted chunk A");

		// Simulate fresh world reload into empty cache
		Long2ObjectOpenHashMap<WebLodChunkData> reloaded = new Long2ObjectOpenHashMap<>();
		int reloadedCount = storage.deserializeRegionBytesForTest(rKey, mergedDisk, reloaded, 200);
		check(reloadedCount == 3, "Reloaded region must contain ALL 3 real chunks (evicted A + updated B + new C), got " + reloadedCount);

		WebLodChunkData rA = reloaded.get(ChunkPos.pack(1, 1));
		WebLodChunkData rB = reloaded.get(ChunkPos.pack(2, 2));
		WebLodChunkData rC = reloaded.get(ChunkPos.pack(4, 4));
		check(rA != null && !rA.isProcedural && rA.solidY[0] == 72 && rA.solidMat[0] == WebLodMaterials.MAT_SAND && rA.hasWater && rA.waterY[0] == 62,
			"Evicted chunk A must survive merge-on-save intact with water");
		check(rB != null && !rB.isProcedural && rB.solidY[0] == 105 && rB.solidMat[0] == WebLodMaterials.MAT_STONE_BRICKS && !rB.dirtyModified,
			"Modified chunk B must keep fresher RAM edits (y=105, STONE_BRICKS) over stale disk (y=90)");
		check(rB.hasOverhangs && rB.mip0Spans != null && rB.mip0Spans.solidBottomY[0] == 86 && rB.mip0Spans.extraSpanCount == 1 && rB.mip0Spans.extraTopY[0] == 64,
			"Chunk B multi-span overhangs must roundtrip cleanly");
		check(rC != null && !rC.isProcedural && rC.solidY[0] == 65 && rC.solidMat[0] == WebLodMaterials.MAT_GRASS,
			"New chunk C must persist cleanly");

		pass("test4_storage_v7_roundtrip_and_eviction_safe_merge",
			"v7 bytes=" + mergedDisk.length + "B, evicted A preserved, updated B won, overhangs intact, RAM unbloated");
	}

	private static void test5WorldAndDimensionKeyIsolation() throws Exception {
		String w1 = WebLodEngine.resolveWorldKeyParts("Survival 1", null, null, null, null);
		String w2 = WebLodEngine.resolveWorldKeyParts("Creative 2", null, null, null, null);
		String wDup1 = WebLodEngine.resolveWorldKeyParts("New World", "New World", null, null, null);
		String wDup2 = WebLodEngine.resolveWorldKeyParts("New World", "New World (1)", null, null, null);
		String wWorker = WebLodEngine.resolveWorldKeyParts(null, "world_uuid_42", "Fallback", null, null);
		String wMp = WebLodEngine.resolveWorldKeyParts(null, null, null, "play.example.org:25565", "Example");
		String wP2p1 = WebLodEngine.resolveWorldKeyParts(null, null, null, "p2p://ABCD-1111", "Friends SMP");
		String wP2p2 = WebLodEngine.resolveWorldKeyParts(null, null, null, "p2p://WXYZ-9999", "Friends SMP");

		check(!w1.equals(w2), "Different SP worlds must have distinct keys");
		check("sp_New World".equals(wDup1) && "sp_New World (1)".equals(wDup2) && !wDup1.equals(wDup2),
			"Unique folder ID must beat duplicate SP display name: " + wDup1 + " vs " + wDup2);
		check("sp_world_uuid_42".equals(wWorker), "Worker world ID must resolve stably: " + wWorker);
		check("mp_play.example.org:25565".equals(wMp), "MP IP must resolve stably: " + wMp);
		check(wP2p1.equals(wP2p2) && wP2p1.contains("Friends SMP"),
			"Transient P2P codes for same named world must map to stable key: " + wP2p1 + " vs " + wP2p2);

		Method san = WebLodStorage.class.getDeclaredMethod("sanitizeKey", String.class, String.class);
		san.setAccessible(true);
		String dOver = (String) san.invoke(null, "minecraft:overworld", "d");
		String dNether = (String) san.invoke(null, "minecraft:the_nether", "d");
		String dEnd = (String) san.invoke(null, "minecraft:the_end", "d");
		check(!dOver.equals(dNether) && !dOver.equals(dEnd) && !dNether.equals(dEnd),
			"Dimensions must sanitize to distinct directory segments");

		pass("test5_world_and_dimension_key_isolation", "SP/Worker/MP/P2P + 3 dimensions cleanly isolated");
	}

	private static void test6ProceduralTreesInAllBilinearAndL4Paths() {
		byte[] leafMats = new byte[]{
			WebLodMaterials.MAT_OAK_LEAVES,
			WebLodMaterials.MAT_JUNGLE_LEAVES,
			WebLodMaterials.MAT_SPRUCE_LEAVES,
			WebLodMaterials.MAT_BIRCH_LEAVES,
			WebLodMaterials.MAT_DARK_OAK_LEAVES,
			WebLodMaterials.MAT_CHERRY_LEAVES,
			WebLodMaterials.MAT_SNOWY_LEAVES,
			WebLodMaterials.MAT_PALE_OAK_LEAVES,
			WebLodMaterials.MAT_MANGROVE_LEAVES,
			WebLodMaterials.MAT_ACACIA_LEAVES,
		};
		short[] c25 = new short[25];
		Arrays.fill(c25, (short) 64);
		int[] rgb16 = new int[16];
		Arrays.fill(rgb16, 0x3A8A2A);
		short[] c9 = new short[9];
		Arrays.fill(c9, (short) 64);
		int[] rgb4 = new int[4];
		Arrays.fill(rgb4, 0x3A8A2A);

		int checkedChunks = 0;
		for (int mIdx = 0; mIdx < leafMats.length; mIdx++) {
			byte leafMat = leafMats[mIdx];
			byte[] mat16 = new byte[16];
			Arrays.fill(mat16, leafMat);
			byte[] mat4 = new byte[4];
			Arrays.fill(mat4, leafMat);

			int m0Trees = 0, m0From3Trees = 0, m1From5Trees = 0, m1From3Trees = 0, m2Trees = 0;
			int l4Lifted = 0;
			for (int k = 0; k < 10; k++) {
				int cx = mIdx * 7 + k;
				int cz = -mIdx * 3 + k * 2;

				// 1. fillFromBilinear5x5 -> Mip 0 3D trees with MipSpans overhang + grounded wood trunk
				WebLodChunkData d1 = new WebLodChunkData(cx, cz);
				check(d1.fillFromBilinear5x5(c25, rgb16, mat16, null, null, 15), "5x5 fill failed");
				if (d1.maxY > 64) {
					m0Trees++;
					check(d1.hasOverhangs && d1.mip0Spans != null, "Mip 0 forest tree must populate MipSpans overhang");
					int leafCols = 0;
					for (int i = 0; i < 256; i++) {
						if (WebLodMaterials.isLeafMaterial(d1.solidMat[i])) {
							check(d1.solidY[i] > 64, "Leaf column must rise above ground");
							leafCols++;
						}
					}
					check(leafCols > 0, "Elevated forest chunk must emit leaf materials");
				}

				// 2. fillFromBilinear3x3 -> Mip 0 trees must match 5x5 cell placement deterministically
				WebLodChunkData d2 = new WebLodChunkData(cx, cz);
				check(d2.fillFromBilinear3x3(c9, rgb4, mat4, null, null, 15), "3x3 fill failed");
				if (d2.maxY > 64) m0From3Trees++;
				check(d1.maxY == d2.maxY, "5x5 and 3x3 Mip 0 trees must match height on flat forest terrain");

				// 3. fillFromBilinear5x5CompactMip1 -> Mip 1 trees with ZERO overhang allocations
				WebLodChunkData d3 = new WebLodChunkData(cx, cz, true);
				check(d3.fillFromBilinear5x5CompactMip1(c25, rgb16, mat16, null, null, 15, true), "5x5 compact mip1 failed");
				check(!d3.hasOverhangs && d3.mip1Spans == null, "Mip 1 trees must allocate zero overhang arrays");
				if (d3.maxY > 64) m1From5Trees++;
				check((d1.maxY > 64) == (d3.maxY > 64), "Mip 0 and Mip 1 must agree on tree presence per chunk");

				// 4. fillFromBilinear3x3CompactMip1 -> exact match with 5x5 compact mip1
				WebLodChunkData d4 = new WebLodChunkData(cx, cz, true);
				check(d4.fillFromBilinear3x3CompactMip1(c9, rgb4, mat4, null, null, 15, true), "3x3 compact mip1 failed");
				check(!d4.hasOverhangs && d4.mip1Spans == null, "3x3 compact mip1 must allocate zero overhang arrays");
				if (d4.maxY > 64) m1From3Trees++;
				check(d3.maxY == d4.maxY, "5x5 and 3x3 compact mip1 trees must match");

				// 5. fillFromBilinear3x3CompactMip2 -> raised 4x4 canopy bumps matching Mip 0/1 tree cells
				WebLodChunkData d5 = new WebLodChunkData(cx, cz, true);
				check(d5.fillFromBilinear3x3CompactMip2(c9, rgb4, mat4, null, null, 15), "3x3 compact mip2 failed");
				check(!d5.hasOverhangs, "Mip 2 trees must not allocate overhang arrays");
				if (d5.maxY > 64) m2Trees++;
				check((d1.maxY > 64) == (d5.maxY > 64), "Mip 2 must agree with Mip 0/1 on tree presence per chunk");

				// 6. Far L4 (gridN=1) dry forest lifts canopy height smoothly (inline scalars, zero arrays)
				WebLodChunkData d6 = new WebLodChunkData(cx, cz, true);
				check(d6.fillFromCoarseGrid(1, new short[]{64}, new int[]{0x3A8A2A}, new byte[]{leafMat}, null, null, 15), "L4 fill failed");
				check(d6.solidY == null && d6.isCompactL4(), "L4 forest chunk must stay compact inline scalars");
				if (d6.l4SolidY > 64) l4Lifted++;

				checkedChunks += 6;
			}
			check(m0Trees > 0 && m0From3Trees == m0Trees && m1From5Trees == m0Trees && m1From3Trees == m0Trees && m2Trees == m0Trees,
				"Forest leafMat=" + leafMat + " must produce consistent trees across all 5 bilinear paths");
			if (leafMat != WebLodMaterials.MAT_ACACIA_LEAVES) {
				check(l4Lifted == 10, "Dense forest leafMat=" + leafMat + " must lift L4 canopy height");
			}
		}

		// Guard checks: non-forest (plains/desert/stone), underwater forest, and steep cliffs NEVER stamp trees!
		byte[] grassMat16 = new byte[16];
		Arrays.fill(grassMat16, WebLodMaterials.MAT_GRASS);
		WebLodChunkData plains = new WebLodChunkData(3, 5);
		check(plains.fillFromBilinear5x5(c25, rgb16, grassMat16, null, null, 15), "plains fill failed");
		check(plains.minY == 64 && plains.maxY == 64 && !plains.hasOverhangs, "Plains grass must never spawn trees");

		byte[] oakMat16 = new byte[16];
		Arrays.fill(oakMat16, WebLodMaterials.MAT_OAK_LEAVES);
		short[] waterY16 = new short[16];
		Arrays.fill(waterY16, (short) 62);
		int[] waterRgb16 = new int[16];
		Arrays.fill(waterRgb16, 0x3055AA);
		short[] sub25 = new short[25];
		Arrays.fill(sub25, (short) 56);
		WebLodChunkData submerged = new WebLodChunkData(3, 5);
		check(submerged.fillFromBilinear5x5(sub25, rgb16, oakMat16, waterY16, waterRgb16, 15), "submerged fill failed");
		check(submerged.maxY <= 62 && !submerged.hasOverhangs, "Underwater forest cells must never spawn trees");

		short[] steep25 = new short[25];
		for (int gz = 0; gz < 5; gz++) {
			for (int gx = 0; gx < 5; gx++) {
				steep25[gz * 5 + gx] = (short) (64 + gx * 8);
			}
		}
		WebLodChunkData cliff = new WebLodChunkData(3, 5);
		check(cliff.fillFromBilinear5x5(steep25, rgb16, oakMat16, null, null, 15), "cliff fill failed");
		check(!cliff.hasOverhangs && cliff.maxY <= 96, "Steep cliffs must never spawn trees");

		// Verify WebLodMesher.cliffColor keeps foliage sides green while grassy cliffs still turn stone
		check(WebLodMesher.cliffColor(0x417F23, 4, 70) == 0x417F23, "Oak leaf side (drop 4) must stay green foliage");
		check(WebLodMesher.cliffColor(0x238908, 5, 75) == 0x238908, "Jungle leaf side (drop 5) must stay green foliage");
		check(WebLodMesher.cliffColor(0x80781F, 4, 70) == 0x80781F, "Acacia leaf side (drop 4) must stay olive foliage");
		check(WebLodMesher.cliffColor(0x7CA24C, 4, 70) == 0x7F8286, "Plains grass cliff (drop 4) must still turn stone");

		pass("test6_procedural_trees_all_bilinear_and_l4_paths",
			checkedChunks + " forest fills across 10 leaf types + plains/water/cliff guards + foliage cliffColor verified");
	}

	private static void test7MultiSpanWaferSuppressionAndRealArchPreservation() {
		int groundCL = WebLodChunkData.packColorLight(0x55AA44, 0, 12);
		int stoneCL = WebLodChunkData.packColorLight(0x888888, 0, 15);

		// Case A: 1-block thick floating wafer at y=90..90 over ground y=64 across all 256 columns
		WebLodChunkData wafer = makeRealFlatChunk(0, 0, (short) 90, WebLodMaterials.MAT_STONE, 0x888888, WebLodChunkData.EMPTY_Y);
		WebLodChunkData.MipSpans wSp = wafer.ensureMip0Spans();
		wSp.reset(true);
		wSp.ensureExtraCap(256);
		for (int c = 0; c < 256; c++) {
			wSp.solidBottomY[c] = 90; // 1-block thick detached wafer!
			wSp.extraTopY[c] = 64;
			wSp.extraBotY[c] = WebLodChunkData.EMPTY_Y;
			wSp.extraCL[c] = groundCL;
			wSp.extraMat[c] = WebLodMaterials.MAT_GRASS;
			wSp.setExtraSpanRange(c, c, 1);
		}
		wSp.extraSpanCount = 256;
		wafer.hasOverhangs = true;
		wafer.builtMipMask = 0;
		wafer.ensureMipLevel(1);
		wafer.ensureMipLevel(2);
		wafer.ensureMipLevel(3);
		wafer.ensureMipLevel(4);

		check(wafer.mip1SolidY[0] == 90 && wafer.mip1Spans != null && wafer.mip1Spans.solidBottomY[0] == 90,
			"Mip 1 should preserve full-coverage real 1-block roof/canopy");
		check(wafer.mip2SolidY[0] == 64 && wafer.mip2Spans == null,
			"Mip 2 must suppress 1-block floating wafers (got top=" + wafer.mip2SolidY[0] + ", spans=" + wafer.mip2Spans + ")");
		check(wafer.mip3SolidY[0] == 64 && wafer.mip3Spans == null,
			"Mip 3 must suppress 1-block floating wafers");
		check(wafer.l4SolidY == 64 && wafer.l4SolidBottomY == WebLodChunkData.EMPTY_Y,
			"L4 must suppress 1-block floating wafers (got l4Y=" + wafer.l4SolidY + ", l4Bot=" + wafer.l4SolidBottomY + ")");

		// Case B: Isolated 1-of-4-column floating fragment (3 blocks thick y=95..93, only at even lx & even lz)
		WebLodChunkData speckle = makeRealFlatChunk(1, 0, (short) 64, WebLodMaterials.MAT_GRASS, 0x55AA44, WebLodChunkData.EMPTY_Y);
		WebLodChunkData.MipSpans sSp = speckle.ensureMip0Spans();
		sSp.reset(true);
		sSp.ensureExtraCap(64);
		int extraIdx = 0;
		for (int lz = 0; lz < 16; lz += 2) {
			for (int lx = 0; lx < 16; lx += 2) {
				int c = (lz << 4) | lx;
				speckle.solidY[c] = 95;
				speckle.solidColorLight[c] = stoneCL;
				speckle.solidMat[c] = WebLodMaterials.MAT_STONE;
				sSp.solidBottomY[c] = 93; // 3-block fragment in ONLY 1/4 columns!
				sSp.extraTopY[extraIdx] = 64;
				sSp.extraBotY[extraIdx] = WebLodChunkData.EMPTY_Y;
				sSp.extraCL[extraIdx] = groundCL;
				sSp.extraMat[extraIdx] = WebLodMaterials.MAT_GRASS;
				sSp.setExtraSpanRange(c, extraIdx, 1);
				extraIdx++;
			}
		}
		sSp.extraSpanCount = extraIdx;
		speckle.hasOverhangs = true;
		speckle.builtMipMask = 0;
		speckle.ensureMipLevel(1);
		speckle.ensureMipLevel(2);
		speckle.ensureMipLevel(3);
		speckle.ensureMipLevel(4);

		check(speckle.mip1SolidY[0] == 64 && speckle.mip1Spans == null,
			"Mip 1 must drop 1-of-4 isolated floating speckles (got y=" + speckle.mip1SolidY[0] + ")");
		check(speckle.l4SolidY == 64 && speckle.l4SolidBottomY == WebLodChunkData.EMPTY_Y,
			"L4 must drop isolated floating speckles");

		// Case C: Real thick 10-block mountain arch (y=110..101 over ground y=64 across all 256 columns)
		WebLodChunkData arch = makeRealFlatChunk(2, 0, (short) 110, WebLodMaterials.MAT_STONE, 0x888888, WebLodChunkData.EMPTY_Y);
		WebLodChunkData.MipSpans aSp = arch.ensureMip0Spans();
		aSp.reset(true);
		aSp.ensureExtraCap(256);
		for (int c = 0; c < 256; c++) {
			aSp.solidBottomY[c] = 101; // 10-block thick real mountain arch
			aSp.extraTopY[c] = 64;
			aSp.extraBotY[c] = WebLodChunkData.EMPTY_Y;
			aSp.extraCL[c] = groundCL;
			aSp.extraMat[c] = WebLodMaterials.MAT_GRASS;
			aSp.setExtraSpanRange(c, c, 1);
		}
		aSp.extraSpanCount = 256;
		arch.hasOverhangs = true;
		arch.builtMipMask = 0;
		arch.ensureMipLevel(1);
		arch.ensureMipLevel(2);
		arch.ensureMipLevel(3);
		arch.ensureMipLevel(4);

		check(arch.mip1SolidY[0] == 110 && arch.mip1Spans != null && arch.mip1Spans.solidBottomY[0] == 101,
			"Mip 1 must preserve real thick mountain arch");
		check(arch.mip2SolidY[0] == 110 && arch.mip2Spans != null && arch.mip2Spans.solidBottomY[0] == 101,
			"Mip 2 must preserve real thick mountain arch");
		check(arch.mip3SolidY[0] == 110 && arch.mip3Spans != null && arch.mip3Spans.solidBottomY[0] == 101,
			"Mip 3 must preserve real thick mountain arch");
		check(arch.l4SolidY == 110 && arch.l4SolidBottomY == 101 && arch.l4SubSolidY == 64,
			"L4 must preserve real thick mountain arch (got y=" + arch.l4SolidY + " bot=" + arch.l4SolidBottomY + " sub=" + arch.l4SubSolidY + ")");

		// Case D: Real visited tall forest canopy (3-block canopy y=72..74 over ground y=64, gap=7) must survive Mip 1..L4!
		WebLodChunkData tallForest = makeRealFlatChunk(3, 0, (short) 74, WebLodMaterials.MAT_JUNGLE_LEAVES, 0x238908, WebLodChunkData.EMPTY_Y);
		WebLodChunkData.MipSpans tSp = tallForest.ensureMip0Spans();
		tSp.reset(true);
		tSp.ensureExtraCap(256);
		for (int c = 0; c < 256; c++) {
			tSp.solidBottomY[c] = 72; // 3-block real canopy over 7-block trunk air gap
			tSp.extraTopY[c] = 64;
			tSp.extraBotY[c] = WebLodChunkData.EMPTY_Y;
			tSp.extraCL[c] = groundCL;
			tSp.extraMat[c] = WebLodMaterials.MAT_GRASS;
			tSp.setExtraSpanRange(c, c, 1);
		}
		tSp.extraSpanCount = 256;
		tallForest.hasOverhangs = true;
		tallForest.builtMipMask = 0;
		tallForest.ensureMipLevel(1);
		tallForest.ensureMipLevel(2);
		tallForest.ensureMipLevel(3);
		tallForest.ensureMipLevel(4);

		check(tallForest.mip1SolidY[0] == 74 && tallForest.mip2SolidY[0] == 74 && tallForest.mip3SolidY[0] == 74 && tallForest.l4SolidY == 74,
			"Real tall forest canopy must stay at y=74 across Mip 1..L4 (got m1=" + tallForest.mip1SolidY[0]
				+ " m2=" + tallForest.mip2SolidY[0] + " m3=" + tallForest.mip3SolidY[0] + " l4=" + tallForest.l4SolidY + ")");

		pass("test7_multispan_wafer_suppression_and_arch_preservation",
			"wafer dropped at Mip2..4, 1/4 speckles dropped at Mip1..4, 10-block arch & tall forest canopy kept at Mip1..4");
	}

	private static void test8TallTreeTrunkDepthInMesher() throws Exception {
		WebLodMesher mesher = new WebLodMesher();
		WebLodMaterials.AtlasUvCache atlas = new WebLodMaterials.AtlasUvCache();
		for (int i = 0; i < WebLodMaterials.MATERIAL_COUNT; i++) {
			float u = (i + 1) * 0.01F;
			atlas.topU0[i] = u; atlas.topU1[i] = u + 0.005F;
			atlas.topV0[i] = 0.0F; atlas.topV1[i] = 0.5F;
			atlas.cliffTopU0[i] = u; atlas.cliffTopU1[i] = u + 0.005F;
			atlas.cliffTopV0[i] = 0.0F; atlas.cliffTopV1[i] = 0.5F;
			atlas.cliffDeepU0[i] = u; atlas.cliffDeepU1[i] = u + 0.005F;
			atlas.cliffDeepV0[i] = 0.0F; atlas.cliffDeepV1[i] = 0.5F;
		}
		atlas.bakeUvBits();

		Method m = WebLodMesher.class.getDeclaredMethod(
			"emitAtlasFaceWithTrunkSplit",
			int.class, int.class, int.class, int.class, int.class,
			int.class, int.class, int.class, boolean.class, int.class,
			int.class, float.class, byte.class, int.class, int.class,
			int.class, boolean.class, WebLodMaterials.AtlasUvCache.class
		);
		m.setAccessible(true);

		int bx0 = Float.floatToRawIntBits(0.0F);
		int bx1 = Float.floatToRawIntBits(1.0F);
		int bz0 = Float.floatToRawIntBits(0.0F);
		int bz1 = Float.floatToRawIntBits(1.0F);

		// 1. 20-block tall real Jungle tree (spanTopSurf=100, segBot=80): must emit JUNGLE_LEAVES (97..100) + JUNGLE_LOG (80..97), ZERO stone!
		mesher.opaqueIntCount = 0;
		m.invoke(mesher, 0, bx0, bx1, bz0, bz1, 80, 100, 100, true, 0, 1, 0.0F,
			WebLodMaterials.MAT_JUNGLE_LEAVES, 0x30BB0B, 0x00F000F0, 0, false, atlas);
		check(mesher.opaqueIntCount > 0, "Expected quads emitted for 20-block jungle tree");
		int jungleLeafQuads = 0;
		int jungleLogQuads = 0;
		int stoneQuads = 0;
		int uLeaf = Float.floatToRawIntBits((WebLodMaterials.clampIndex(WebLodMaterials.MAT_JUNGLE_LEAVES) + 1) * 0.01F);
		byte jungleTrunkMat = WebLodMaterials.trunkMatForLeaf(WebLodMaterials.MAT_JUNGLE_LEAVES);
		check(jungleTrunkMat != WebLodMaterials.MAT_JUNGLE_LEAVES, "Jungle leaves must resolve to a trunk material");
		int uLog = Float.floatToRawIntBits((WebLodMaterials.clampIndex(jungleTrunkMat) + 1) * 0.01F);
		int uStone = Float.floatToRawIntBits((WebLodMaterials.clampIndex(WebLodMaterials.MAT_STONE) + 1) * 0.01F);
		for (int p = 0; p < mesher.opaqueIntCount; p += 28) {
			int uBits = mesher.opaqueInts[p + 4];
			if (uBits == uLeaf) jungleLeafQuads++;
			else if (uBits == uLog) jungleLogQuads++;
			else if (uBits == uStone) stoneQuads++;
		}
		check(jungleLeafQuads > 0 && jungleLogQuads > 0 && stoneQuads == 0,
			"20-block jungle tree must emit leaves+log with 0 stone (leaf=" + jungleLeafQuads + " log=" + jungleLogQuads + " stone=" + stoneQuads + ")");

		// 2. 30-block drop below jungle canopy (segBot=70): log down to 76 (100-24), stone below 76!
		mesher.opaqueIntCount = 0;
		m.invoke(mesher, 0, bx0, bx1, bz0, bz1, 70, 100, 100, true, 0, 1, 0.0F,
			WebLodMaterials.MAT_JUNGLE_LEAVES, 0x30BB0B, 0x00F000F0, 0, false, atlas);
		float lowestLogY = 999.0F;
		float highestStoneY = -999.0F;
		for (int p = 0; p < mesher.opaqueIntCount; p += 28) {
			int uBits = mesher.opaqueInts[p + 4];
			float yTop = Float.intBitsToFloat(mesher.opaqueInts[p + 1]);
			float yBot = Float.intBitsToFloat(mesher.opaqueInts[p + 8]);
			if (uBits == uLog) lowestLogY = Math.min(lowestLogY, yBot);
			if (uBits == uStone) highestStoneY = Math.max(highestStoneY, yTop);
		}
		check(Math.abs(lowestLogY - 76.0F) < 0.01F && Math.abs(highestStoneY - 76.0F) < 0.01F,
			"Jungle trunk/stone split must occur at spanTopSurf-24=76 (logBot=" + lowestLogY + " stoneTop=" + highestStoneY + ")");

		// 3. Regular Oak tree (15-block drop segBot=85): split at 100-10=90
		mesher.opaqueIntCount = 0;
		m.invoke(mesher, 0, bx0, bx1, bz0, bz1, 85, 100, 100, true, 0, 1, 0.0F,
			WebLodMaterials.MAT_OAK_LEAVES, 0x48B518, 0x00F000F0, 0, false, atlas);
		byte oakTrunkMat = WebLodMaterials.trunkMatForLeaf(WebLodMaterials.MAT_OAK_LEAVES);
		int uOakLog = Float.floatToRawIntBits((WebLodMaterials.clampIndex(oakTrunkMat) + 1) * 0.01F);
		float lowestOakLogY = 999.0F;
		float highestOakStoneY = -999.0F;
		for (int p = 0; p < mesher.opaqueIntCount; p += 28) {
			int uBits = mesher.opaqueInts[p + 4];
			float yTop = Float.intBitsToFloat(mesher.opaqueInts[p + 1]);
			float yBot = Float.intBitsToFloat(mesher.opaqueInts[p + 8]);
			if (uBits == uOakLog) lowestOakLogY = Math.min(lowestOakLogY, yBot);
			if (uBits == uStone) highestOakStoneY = Math.max(highestOakStoneY, yTop);
		}
		check(Math.abs(lowestOakLogY - 90.0F) < 0.01F && Math.abs(highestOakStoneY - 90.0F) < 0.01F,
			"Oak trunk/stone split must occur at spanTopSurf-10=90 (logBot=" + lowestOakLogY + " stoneTop=" + highestOakStoneY + ")");

		pass("test8_tall_tree_trunk_depth", "jungle split=24 blocks (0 stone on 20-block tree), oak split=10 blocks");
	}

	private static final class InMemoryStorageBackend implements WebLodStorage.StorageBackend {
		final Map<String, byte[]> files = new HashMap<>();
		final Map<String, Long> mtimes = new HashMap<>();
		long clock = 1000L;
		int flushCount = 0;

		private static String norm(final String path) {
			if (path == null) return "";
			String s = path;
			while (s.length() > 1 && s.endsWith("/")) {
				s = s.substring(0, s.length() - 1);
			}
			return s;
		}

		@Override
		public boolean isDirectory(final String path) {
			String p = norm(path) + "/";
			for (String k : files.keySet()) {
				if (k.startsWith(p)) return true;
			}
			return false;
		}

		@Override
		public boolean isFile(final String path) {
			return files.containsKey(norm(path));
		}

		@Override
		public String[] listFiles(final String dir) {
			String prefix = norm(dir) + "/";
			Set<String> children = new HashSet<>();
			for (String k : files.keySet()) {
				if (k.startsWith(prefix)) {
					String rest = k.substring(prefix.length());
					int slash = rest.indexOf('/');
					children.add(slash >= 0 ? rest.substring(0, slash) : rest);
				}
			}
			return children.isEmpty() ? new String[0] : children.toArray(new String[0]);
		}

		@Override
		public byte[] readFile(final String path) {
			return files.get(norm(path));
		}

		@Override
		public void writeFile(final String path, final byte[] bytes) throws IOException {
			String p = norm(path);
			files.put(p, Arrays.copyOf(bytes, bytes.length));
			mtimes.put(p, ++clock);
		}

		@Override
		public long lastModified(final String path) {
			Long t = mtimes.get(norm(path));
			return t != null ? t.longValue() : 0L;
		}

		@Override
		public boolean deleteFile(final String path) {
			String p = norm(path);
			mtimes.remove(p);
			return files.remove(p) != null;
		}

		@Override
		public void trimFiles(final String dir, final int maxFiles) {
			String prefix = norm(dir) + "/";
			List<String> direct = new ArrayList<>();
			for (String k : files.keySet()) {
				if (k.startsWith(prefix) && k.indexOf('/', prefix.length()) < 0) {
					direct.add(k);
				}
			}
			direct.sort((a, b) -> Long.compare(lastModified(b), lastModified(a)));
			for (int i = Math.max(0, maxFiles); i < direct.size(); i++) {
				deleteFile(direct.get(i));
			}
		}

		@Override
		public void flush() {
			flushCount++;
		}
	}

	private static void test11PastWorldIsolationAndSeedFingerprints() throws Exception {
		InMemoryStorageBackend fs = new InMemoryStorageBackend();
		WebLodStorage.testBackend = fs;
		try {
			WebLodStorage storage = new WebLodStorage();
			long seedA = 0x1111222233334444L;
			long seedB = 0xAAAABBBBCCCCDDDDL;

			// 1. SP World A ("New World", seed A): save a real chunk at (1,1) y=88
			Long2ObjectOpenHashMap<WebLodChunkData> cacheA = new Long2ObjectOpenHashMap<>();
			storage.openWorld("sp_New World", "minecraft:overworld", true, seedA);
			cacheA.put(ChunkPos.pack(1, 1), makeRealFlatChunk(1, 1, (short) 88, WebLodMaterials.MAT_BRICKS, 0x993322, WebLodChunkData.EMPTY_Y));
			storage.markChunkDirty(1, 1);
			storage.closeWorld(cacheA);
			check(fs.isFile("/config/weblod/sp_New_World/minecraft_overworld/r.0.0.wlod"),
				"SP World A region file must persist");
			check(fs.isFile("/config/weblod/sp_New_World/meta.minecraft_overworld.wlm"),
				"SP World A metadata fingerprint must persist outside activeDir");

			// 2. Reload SAME SP World A (same name, same seed A) -> cached chunk MUST survive!
			Long2ObjectOpenHashMap<WebLodChunkData> reloadA = new Long2ObjectOpenHashMap<>();
			storage.openWorld("sp_New World", "minecraft:overworld", true, seedA);
			check(storage.getKnownDiskRegionCount() == 1, "Reloading same world+seed must find 1 region");
			int restoredA = storage.tickFrame(1, 1, 64, reloadA, 10, false, true, false, null);
			check(restoredA == 1 && reloadA.get(ChunkPos.pack(1, 1)).solidY[0] == 88,
				"Same world+seed reload must restore cached chunk y=88");
			storage.closeWorld(reloadA);

			// 3. New SP World B with SAME name ("New World") but DIFFERENT seed B -> stale .wlod MUST be purged!
			int flushesBefore = fs.flushCount;
			storage.openWorld("sp_New World", "minecraft:overworld", true, seedB);
			check(storage.getKnownDiskRegionCount() == 0,
				"Same-name SP world with different seed must discard stale regions");
			check(!fs.isFile("/config/weblod/sp_New_World/minecraft_overworld/r.0.0.wlod"),
				"Stale .wlod file from past world must be deleted on seed mismatch");
			check(fs.flushCount > flushesBefore, "Purge on seed mismatch must trigger flush");
			Long2ObjectOpenHashMap<WebLodChunkData> cacheB = new Long2ObjectOpenHashMap<>();
			// Even with a procedural seedgen chunk at (1,1), tickFrame must NEVER overwrite it with World A!
			WebLodChunkData procB = makeRealFlatChunk(1, 1, (short) 64, WebLodMaterials.MAT_GRASS, 0x55AA44, WebLodChunkData.EMPTY_Y);
			procB.isProcedural = true;
			cacheB.put(ChunkPos.pack(1, 1), procB);
			int restoredB = storage.tickFrame(1, 1, 64, cacheB, 20, false, true, false, null);
			check(restoredB == 0 && cacheB.get(ChunkPos.pack(1, 1)).isProcedural && cacheB.get(ChunkPos.pack(1, 1)).solidY[0] == 64,
				"Past world disk data must never overwrite new world procedural seedgen");
			storage.closeWorld(cacheB);

			// 4. Legacy pre-fix SP cache (has .wlod file but NO meta file) -> purged once when opening with seed!
			fs.writeFile("/config/weblod/sp_Legacy_World/minecraft_overworld/r.0.0.wlod", new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
			storage.openWorld("sp_Legacy World", "minecraft:overworld", true, seedA);
			check(storage.getKnownDiskRegionCount() == 0 && !fs.isFile("/config/weblod/sp_Legacy_World/minecraft_overworld/r.0.0.wlod"),
				"Unverified legacy SP .wlod cache without meta must be purged");
			storage.closeWorld(new Long2ObjectOpenHashMap<>());

			// 5. Explicit SP world deletion purges ALL dimensions even if recreated with the EXACT SAME name & seed!
			storage.openWorld("sp_SameSeed", "minecraft:overworld", true, seedA);
			Long2ObjectOpenHashMap<WebLodChunkData> ssOver = new Long2ObjectOpenHashMap<>();
			ssOver.put(ChunkPos.pack(0, 0), makeRealFlatChunk(0, 0, (short) 77, WebLodMaterials.MAT_STONE, 0x777777, WebLodChunkData.EMPTY_Y));
			storage.markChunkDirty(0, 0);
			storage.closeWorld(ssOver);
			storage.openWorld("sp_SameSeed", "minecraft:the_nether", true, seedA);
			Long2ObjectOpenHashMap<WebLodChunkData> ssNether = new Long2ObjectOpenHashMap<>();
			ssNether.put(ChunkPos.pack(0, 0), makeRealFlatChunk(0, 0, (short) 50, WebLodMaterials.MAT_NETHERRACK, 0x662222, WebLodChunkData.EMPTY_Y));
			storage.markChunkDirty(0, 0);
			storage.closeWorld(ssNether);

			check(WebLodEngine.onSingleplayerWorldDeleted("SameSeed"), "Deleting SP world must remove stored LOD files");
			storage.openWorld("sp_SameSeed", "minecraft:overworld", true, seedA);
			check(storage.getKnownDiskRegionCount() == 0, "Recreated same-name+same-seed Overworld must start clean");
			storage.openWorld("sp_SameSeed", "minecraft:the_nether", true, seedA);
			check(storage.getKnownDiskRegionCount() == 0, "Recreated same-name+same-seed Nether must start clean");
			storage.closeWorld(new Long2ObjectOpenHashMap<>());

			// 6. MP / Proxy multi-world isolation (Hub <-> Survival share mpIp & overworld, distinct seeds) + bucket cap
			fs.writeFile("/config/weblod/mp_proxy.example.net/minecraft_overworld/r.0.0.wlod", new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
			long hubSeed = 0x0000000000000101L;
			long survSeed = 0x0000000000000202L;
			storage.openWorld("mp_proxy.example.net", "minecraft:overworld", true, hubSeed);
			check(!fs.isFile("/config/weblod/mp_proxy.example.net/minecraft_overworld/r.0.0.wlod"),
				"Legacy un-fingerprinted MP dir must be purged");
			Long2ObjectOpenHashMap<WebLodChunkData> hubCache = new Long2ObjectOpenHashMap<>();
			hubCache.put(ChunkPos.pack(0, 0), makeRealFlatChunk(0, 0, (short) 100, WebLodMaterials.MAT_STONE_BRICKS, 0xEEEEEE, WebLodChunkData.EMPTY_Y));
			storage.markChunkDirty(0, 0);
			storage.closeWorld(hubCache);

			storage.openWorld("mp_proxy.example.net", "minecraft:overworld", true, survSeed);
			check(storage.getKnownDiskRegionCount() == 0, "Proxy subserver with different seed must see 0 Hub regions");
			Long2ObjectOpenHashMap<WebLodChunkData> survCache = new Long2ObjectOpenHashMap<>();
			survCache.put(ChunkPos.pack(0, 0), makeRealFlatChunk(0, 0, (short) 64, WebLodMaterials.MAT_GRASS, 0x55AA44, WebLodChunkData.EMPTY_Y));
			storage.markChunkDirty(0, 0);
			storage.closeWorld(survCache);

			// Return to Hub -> Hub LODs still cached intact!
			storage.openWorld("mp_proxy.example.net", "minecraft:overworld", true, hubSeed);
			check(storage.getKnownDiskRegionCount() == 1, "Returning to Hub seed must preserve Hub LODs");
			Long2ObjectOpenHashMap<WebLodChunkData> hubReload = new Long2ObjectOpenHashMap<>();
			int hubRestored = storage.tickFrame(0, 0, 64, hubReload, 30, false, true, false, null);
			check(hubRestored == 1 && hubReload.get(ChunkPos.pack(0, 0)).solidY[0] == 100,
				"Hub reload must restore Hub chunk y=100 (not Survival y=64)");
			storage.closeWorld(hubReload);

			// Open 4 more random minigame seeds -> bucket count capped at MAX_MP_SEED_BUCKETS (4)
			for (long s = 3L; s <= 6L; s++) {
				storage.openWorld("mp_proxy.example.net", "minecraft:overworld", true, s);
				Long2ObjectOpenHashMap<WebLodChunkData> tmp = new Long2ObjectOpenHashMap<>();
				tmp.put(ChunkPos.pack(0, 0), makeRealFlatChunk(0, 0, (short) (60 + s), WebLodMaterials.MAT_STONE, 0x808080, WebLodChunkData.EMPTY_Y));
				storage.markChunkDirty(0, 0);
				storage.closeWorld(tmp);
			}
			String[] buckets = fs.listFiles("/config/weblod/mp_proxy.example.net");
			check(buckets.length <= WebLodStorage.MAX_MP_SEED_BUCKETS,
				"MP seed buckets must stay bounded <= " + WebLodStorage.MAX_MP_SEED_BUCKETS + ", got " + buckets.length);

			// 7. World leave RAM reset (zero RAM leak across worlds)
			WebLodEngine.setEnabled(true);
			Long2ObjectOpenHashMap<WebLodChunkData> liveCache = WebLodEngine.getChunkCacheForTest();
			liveCache.put(ChunkPos.pack(9, 9), makeRealFlatChunk(9, 9, (short) 70, WebLodMaterials.MAT_GRASS, 0x55AA44, WebLodChunkData.EMPTY_Y));
			check(liveCache.size() >= 1, "Pre-leave cache must contain test chunk");
			WebLodEngine.onWorldLeave();
			check(WebLodEngine.getChunkCacheForTest().isEmpty(), "onWorldLeave must clear chunkCache completely (0 RAM leak)");
		} finally {
			WebLodStorage.testBackend = null;
		}
		pass("test11_past_world_isolation_and_seed_fingerprints",
			"SP seed mismatch purge, same-seed reload, legacy purge, delete purge, MP proxy buckets<=4, 0 RAM leak");
	}

	private static void test13ClearCurrentWorldCache() {
		InMemoryStorageBackend fs = new InMemoryStorageBackend();
		WebLodStorage.testBackend = fs;
		try {
			WebLodEngine.setEnabled(true);
			WebLodStorage storage = WebLodEngine.getStorageForTest();
			Long2ObjectOpenHashMap<WebLodChunkData> cache = WebLodEngine.getChunkCacheForTest();
			check(storage != null && cache != null, "Engine storage and cache must be initialized");
			cache.clear();

			long seed = 0x55AA1234L;
			storage.openWorld("sp_ClearMe", "minecraft:overworld", true, seed);
			WebLodChunkData c0 = makeRealFlatChunk(0, 0, (short) 72, WebLodMaterials.MAT_GRASS, 0x55AA44, WebLodChunkData.EMPTY_Y);
			cache.put(ChunkPos.pack(0, 0), c0);
			storage.markChunkDirty(0, 0);
			storage.flushDirtyRegions(cache, 4, true);
			check(!fs.files.isEmpty(), "Flushed region must exist on disk before clearCurrentWorldCache");

			int cleared = WebLodEngine.clearCurrentWorldCache();
			check(cleared >= 1, "clearCurrentWorldCache must report cleared entries, got " + cleared);
			check(cache.isEmpty(), "clearCurrentWorldCache must clear in-memory chunkCache");
			check(storage.getKnownDiskRegionCount() == 0, "clearCurrentWorldCache must clear knownDiskRegions");
			check(fs.files.isEmpty(), "clearCurrentWorldCache must delete active world .wlod & meta files");

			// Subsequent captures still persist cleanly to the same active world directory
			WebLodChunkData c1 = makeRealFlatChunk(1, 1, (short) 80, WebLodMaterials.MAT_STONE, 0x808080, WebLodChunkData.EMPTY_Y);
			cache.put(ChunkPos.pack(1, 1), c1);
			storage.markChunkDirty(1, 1);
			storage.flushDirtyRegions(cache, 4, true);
			check(!fs.files.isEmpty(), "World storage must remain writable after clearCurrentWorldCache");
		} finally {
			WebLodStorage.testBackend = null;
		}
		pass("test13_clear_current_world_cache", "in-memory cache & active world disk storage cleared cleanly and remain writable");
	}

	public static void main(final String[] args) throws Exception {
		System.out.println("=== Part B1: Live JDK 25 WebLodEngine / Storage / ChunkData / Mesher Tests ===");
		test1DefaultVisitedOnlyAndLegacyMigration();
		test2RealPriorityAndPurgeOnDisable();
		test3BlockEditDirtyRecaptureAndBorders();
		test4StorageV7RoundtripAndEvictionSafeMerge();
		test5WorldAndDimensionKeyIsolation();
		test6ProceduralTreesInAllBilinearAndL4Paths();
		test7MultiSpanWaferSuppressionAndRealArchPreservation();
		test8TallTreeTrunkDepthInMesher();
		test11PastWorldIsolationAndSeedFingerprints();
		test13ClearCurrentWorldCache();
		System.out.println("LOD_ENGINE_SELFCHECK_PASS (" + passed + "/10)");
	}
}
"""

SAMPLER_TEST_JAVA = r"""
package net.minecraft.client.web;

import java.util.Arrays;

public final class LodSamplerSelfCheckRunner {
	private static int passed = 0;

	private static void check(final boolean cond, final String msg) {
		if (!cond) {
			throw new AssertionError("FAIL: " + msg);
		}
	}

	private static void pass(final String name, final String detail) {
		passed++;
		System.out.println("  [PASS] " + name + " (" + detail + ")");
	}

	private static void test9LowerMedian4SpireAndPitRejection() {
		// 1-corner sky spire rejected
		check(WebWorkerLodSampler.lowerMedian4(64, 65, 66, 180) == 65, "1-corner spire must be rejected");
		// 2-corner sky spire rejected
		check(WebWorkerLodSampler.lowerMedian4(64, 65, 170, 180) == 65, "2-corner spire must be rejected");
		// 1-corner deep cave pit rejected
		check(WebWorkerLodSampler.lowerMedian4(10, 64, 65, 66) == 64, "1-corner pit must be rejected");
		// 3-of-4 real plateau preserved
		check(WebWorkerLodSampler.lowerMedian4(120, 122, 124, 64) == 120, "3-of-4 real plateau must be preserved");
		// All 24 permutations of [64, 65, 66, 180] must return exact same 65
		int[] vals = new int[]{64, 65, 66, 180};
		int perms = 0;
		for (int i = 0; i < 4; i++) {
			for (int j = 0; j < 4; j++) {
				if (j == i) continue;
				for (int k = 0; k < 4; k++) {
					if (k == i || k == j) continue;
					int l = 6 - i - j - k;
					int r = WebWorkerLodSampler.lowerMedian4(vals[i], vals[j], vals[k], vals[l]);
					check(r == 65, "Permutation failed: got " + r);
					perms++;
				}
			}
		}
		check(perms == 24, "Expected 24 permutations");
		pass("test9_sampler_lower_median4", "rejects 1/2-point spires & 1-point pits across all 24 permutations");
	}

	private static void test10InteriorCornerClampSeamInvariance() {
		// 5x5 grid with a sharp 80-block interior needle at (2,2) + tall cliff on border edges
		short[] g5 = new short[25];
		Arrays.fill(g5, (short) 70);
		g5[2 * 5 + 2] = 150; // interior needle: 80 blocks above all 4 neighbors
		g5[0 * 5 + 2] = 140; // north border cliff (MUST NOT BE MODIFIED!)
		g5[4 * 5 + 2] = 135; // south border cliff (MUST NOT BE MODIFIED!)
		g5[2 * 5 + 0] = 145; // west border cliff (MUST NOT BE MODIFIED!)
		g5[2 * 5 + 4] = 142; // east border cliff (MUST NOT BE MODIFIED!)
		short[] before5 = Arrays.copyOf(g5, 25);

		WebWorkerLodSampler.clampInteriorCornerSpikes(g5, 5, 24);
		check(g5[2 * 5 + 2] == 94, "Interior 5x5 spike must clamp to maxNeighbor(70)+24=94, got " + g5[2 * 5 + 2]);
		// Assert ALL 16 boundary corners are 100% unchanged for zero chunk-border seams
		for (int gz = 0; gz < 5; gz++) {
			for (int gx = 0; gx < 5; gx++) {
				if (gx == 0 || gx == 4 || gz == 0 || gz == 4) {
					check(g5[gz * 5 + gx] == before5[gz * 5 + gx],
						"Boundary corner (" + gx + "," + gz + ") was mutated!");
				}
			}
		}

		// Real smooth mountain peak: neighbors [100, 110, 112, 120], peak 130 (excess=10 <= 24) -> untouched!
		short[] peak = new short[25];
		Arrays.fill(peak, (short) 100);
		peak[1 * 5 + 2] = 110;
		peak[3 * 5 + 2] = 112;
		peak[2 * 5 + 1] = 100;
		peak[2 * 5 + 3] = 120;
		peak[2 * 5 + 2] = 130;
		WebWorkerLodSampler.clampInteriorCornerSpikes(peak, 5, 24);
		check(peak[2 * 5 + 2] == 130, "Real mountain peak must not be clamped, got " + peak[2 * 5 + 2]);

		// 3x3 grid with interior needle at (1,1)
		short[] g3 = new short[]{
			70, 70, 70,
			70, 160, 70,
			70, 70, 155
		};
		short[] before3 = Arrays.copyOf(g3, 9);
		WebWorkerLodSampler.clampInteriorCornerSpikes(g3, 3, 28);
		check(g3[4] == 98, "Interior 3x3 spike must clamp to 70+28=98, got " + g3[4]);
		for (int i = 0; i < 9; i++) {
			if (i != 4) {
				check(g3[i] == before3[i], "3x3 boundary corner " + i + " was mutated!");
			}
		}

		pass("test10_sampler_interior_corner_clamp_seam_invariance",
			"5x5 & 3x3 needles clamped, real peaks preserved, 100% boundary corners invariant");
	}

	private static void test12BridgeDropsStaleWorldBatches() {
		net.minecraft.client.web.lod.WebLodEngine.setEnabled(true);
		net.minecraft.client.web.lod.WebLodEngine.setProceduralGenEnabled(true);
		WebWorkerLodBridge.attachClient(msg -> {});
		try {
			WebWorkerLodBridge.sendRequest(true, 10, "minecraft:overworld", 0, 0, 8, 64, false);
			byte[] batch10 = new byte[12];
			batch10[0] = WebWorkerLodBridge.OP_BATCH;
			WebWorkerLodBridge.writeInt(batch10, 1, 10);
			WebWorkerLodBridge.receiveOnClient(batch10);
			check(WebWorkerLodBridge.pendingBatchCount() == 1, "Matching active epoch batch must enqueue");

			// World leave disables bridge -> queued batches cleared & late in-flight packets dropped
			WebWorkerLodBridge.sendRequest(false, 11, "", 0, 0, 0, 64, false);
			check(WebWorkerLodBridge.pendingBatchCount() == 0, "Disable must clear pending batches");
			WebWorkerLodBridge.receiveOnClient(batch10);
			check(WebWorkerLodBridge.pendingBatchCount() == 0,
				"Late in-flight OP_BATCH arriving while bridge disabled must be dropped");

			// New world starts at epoch 12 -> stale epoch 10 batch must be dropped
			WebWorkerLodBridge.sendRequest(true, 12, "minecraft:overworld", 0, 0, 8, 64, false);
			WebWorkerLodBridge.receiveOnClient(batch10);
			check(WebWorkerLodBridge.pendingBatchCount() == 0,
				"Stale previous-world epoch batch must be dropped in new world");
		} finally {
			WebWorkerLodBridge.sendRequest(false, 13, "", 0, 0, 0, 64, false);
			WebWorkerLodBridge.attachClient(null);
			net.minecraft.client.web.lod.WebLodEngine.setProceduralGenEnabled(false);
		}
		pass("test12_bridge_drops_stale_world_batches", "inactive & wrong-epoch worker batches dropped cleanly");
	}

	private static void test14SamplerEmitsBiomeLeafMaterials() {
		String[][] wooded = new String[][]{
			{"forest", "MAT_OAK_LEAVES"},
			{"birch_forest", "MAT_BIRCH_LEAVES"},
			{"dark_forest", "MAT_DARK_OAK_LEAVES"},
			{"taiga", "MAT_SPRUCE_LEAVES"},
			{"snowy_taiga", "MAT_SNOWY_LEAVES"},
			{"grove", "MAT_SNOWY_LEAVES"},
			{"jungle", "MAT_JUNGLE_LEAVES"},
			{"cherry_grove", "MAT_CHERRY_LEAVES"},
			{"pale_garden", "MAT_PALE_OAK_LEAVES"},
			{"mangrove_swamp", "MAT_MANGROVE_LEAVES"},
			{"savanna", "MAT_ACACIA_LEAVES"},
			{"wooded_badlands", "MAT_OAK_LEAVES"},
		};
		for (String[] pair : wooded) {
			int wy = "wooded_badlands".equals(pair[0]) ? 92 : 70;
			WebWorkerLodSampler.resolveOverworldSurfaceRgb(null, pair[0], 16, wy, 16, 63);
			byte mat = WebWorkerLodSampler.lastSampledMatForTest();
			check(net.minecraft.client.web.lod.WebLodMaterials.isLeafMaterial(mat),
				"Wooded biome " + pair[0] + " must emit leaf material, got mat=" + mat);
		}
		String[] treeless = new String[]{"plains", "desert", "beach", "stony_peaks", "snowy_plains", "ice_spikes", "badlands"};
		for (String b : treeless) {
			WebWorkerLodSampler.resolveOverworldSurfaceRgb(null, b, 16, 70, 16, 63);
			byte mat = WebWorkerLodSampler.lastSampledMatForTest();
			check(!net.minecraft.client.web.lod.WebLodMaterials.isLeafMaterial(mat),
				"Non-wooded biome " + b + " must NOT emit leaf material, got mat=" + mat);
		}
		pass("test14_sampler_biome_leaf_materials", "12 wooded biomes emit leaves; 7 treeless biomes stay clear");
	}

	public static void main(final String[] args) {
		System.out.println("=== Part B2: Live JDK 25 WebWorkerLodSampler & Bridge Tests ===");
		test9LowerMedian4SpireAndPitRejection();
		test10InteriorCornerClampSeamInvariance();
		test12BridgeDropsStaleWorldBatches();
		test14SamplerEmitsBiomeLeafMaterials();
		System.out.println("LOD_SAMPLER_SELFCHECK_PASS (" + passed + "/4)");
	}
}
"""


def run_live_jdk_tests() -> None:
    javac = find_tool(JAVAC_CANDIDATES, "javac")
    java = find_tool(JAVA_CANDIDATES, "java")
    cp = os.pathsep.join(discover_classpath())

    with tempfile.TemporaryDirectory(prefix="lod_selfcheck_") as tmp:
        tmp_path = Path(tmp)
        src1 = tmp_path / "net" / "minecraft" / "client" / "web" / "lod" / "LodSelfCheckRunner.java"
        src2 = tmp_path / "net" / "minecraft" / "client" / "web" / "LodSamplerSelfCheckRunner.java"
        src1.parent.mkdir(parents=True, exist_ok=True)
        src1.write_text(LOD_TEST_JAVA, encoding="utf-8", newline="\n")
        src2.write_text(SAMPLER_TEST_JAVA, encoding="utf-8", newline="\n")

        out_dir = tmp_path / "classes"
        out_dir.mkdir()

        comp = subprocess.run(
            [javac, "-encoding", "UTF-8", "-cp", cp, "-d", str(out_dir), str(src1), str(src2)],
            capture_output=True,
            text=True,
        )
        if comp.returncode != 0:
            print("JAVAC STDOUT:\n" + comp.stdout)
            print("JAVAC STDERR:\n" + comp.stderr)
            raise SystemExit(f"Failed to compile LOD selfcheck runners (exit {comp.returncode})")

        run_cp = str(out_dir) + os.pathsep + cp
        for main_cls in (
            "net.minecraft.client.web.lod.LodSelfCheckRunner",
            "net.minecraft.client.web.LodSamplerSelfCheckRunner",
        ):
            res = subprocess.run(
                [java, "-cp", run_cp, main_cls],
                capture_output=True,
                text=True,
            )
            if res.stdout:
                print(res.stdout, end="")
            if res.stderr:
                print(res.stderr, file=sys.stderr, end="")
            if res.returncode != 0:
                raise SystemExit(f"{main_cls} FAILED with exit code {res.returncode}")


def main() -> int:
    run_static_checks()
    run_live_jdk_tests()
    print("\nLOD_SELFCHECK_PASS (7 static checks + 14 live JDK 25 runtime tests)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
