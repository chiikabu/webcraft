package net.minecraft.client.web.lod;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.Predicate;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.web.WebWorkerLifecycle;
import net.minecraft.client.web.WebWorkerLodBridge;
import net.minecraft.client.web.shaderpack.ShaderBlockIds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;

/**
 * Native WasmGC Distant-Horizons-style Level-of-Detail (LOD) Engine for Webcraft 26.3.
 *
 * <p>Architecture:
 * <ol>
 *   <li><b>Surface + Water-Depth Capture</b>: Extracts compact multi-mip (16x16 / 8x8 / 4x4 / 2x2)
 *       surface summaries as chunks load/update into a bounded spatial cache covering 64-128+ chunks
 *       beyond vanilla render distance, using reusable scratch positions with zero hot-loop allocations.</li>
 *   <li><b>Offline Persistence ({@link WebLodStorage})</b>: Persists compact binary RLE + palette
 *       region files under {@code /config/weblod/<world>/<dim>/} via {@code WebSaves} so explored
 *       horizons survive reloads 100% offline in {@code file://} HTML builds.</li>
 *   <li><b>Greedy-Merged Mesher ({@link WebLodMesher})</b>: Rebuilds at most 6 4x4-chunk LOD regions
 *       per frame (prioritized nearest-first) with directional shading, seamless cross-region cliff
 *       skirts, water-depth translucency, and clean vanilla render-distance handoff.</li>
 *   <li><b>Native WebGPU + WebGL2 Renderer ({@link WebLodRenderer})</b>: Renders directly inside
 *       {@code LevelRenderer.addMainPass} via pre-baked {@code SOLID_TERRAIN} / {@code TRANSLUCENT_TERRAIN}
 *       sharing the live Reversed-Z depth buffer and smooth horizon fog.</li>
 * </ol>
 *
 * <p><b>Zero overhead when disabled</b>: all entry points exit immediately on a single static
 * boolean check ({@link #enabled}) without allocating caches or GPU resources.
 */
public final class WebLodEngine {
	public static final short EMPTY_Y = WebLodChunkData.EMPTY_Y;
	public static final int DEFAULT_LOD_DISTANCE_CHUNKS = 64;
	public static final int DESKTOP_FIRST_ENABLE_LOD_CHUNKS = 48;
	public static final int LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS = 32;
	public static final int MIN_VANILLA_RENDER_DISTANCE = 2;
	public static final int MIN_LOD_DISTANCE_CHUNKS = 16;
	public static final int MAX_LOD_DISTANCE_CHUNKS = 256;
	public static final int MAX_REAL_CHUNKS_DESKTOP = 12;
	public static final int MAX_REAL_CHUNKS_LOW_END = 8;

	static final String STORAGE_KEY_DIST = "webcraft.lod.dist";
	static final String STORAGE_KEY_GEN = "webcraft.lod.approx";
	private static final String STORAGE_KEY_GEN_LEGACY = "webcraft.lod.gen";
	static final String STORAGE_KEY_AUTO_BUMPED = "webcraft.lod.autoRd";

	/**
	 * Optional callback registered by the worker transport layer ({@code CH_LOD}) so
	 * {@link WebLodEngine} can request seed-accurate background distant-terrain sampling without
	 * coupling directly to worker transport classes.
	 */
	public interface ProceduralRequestHook {
		void onRequest(boolean enabled, int epoch, String dimKey, int camCx, int camCz, int vanillaRd, int lodDist, boolean lowEnd);
	}

	static final int MAX_CACHED_CHUNKS_DESKTOP = 12288;
	static final int MAX_CACHED_CHUNKS_DESKTOP_FAR = 262144;
	static final int MAX_CACHED_CHUNKS_LOW_END = 3072;
	static final int MAX_CACHED_CHUNKS_LOW_END_FAR = 225000;
	static final int MACRO_REGION_ENTER_DESKTOP = 68;
	static final int MACRO_REGION_EXIT_DESKTOP = 60;
	static final int MACRO_REGION_ENTER_LOW_END = 52;
	static final int MACRO_REGION_EXIT_LOW_END = 44;
	static final int PROCEDURAL_COMPACT_DIST_CHUNKS = 76;
	static final int MAX_CAPTURES_DESKTOP = 4;
	static final int MAX_CAPTURES_BURST_DESKTOP = 8;
	static final int MAX_CAPTURES_LOW_END = 2;
	static final int MAX_CAPTURES_BURST_LOW_END = 4;
	static final int MAX_MESH_BUILDS_DESKTOP = 4;
	static final int MAX_MESH_BUILDS_LOW_END = 1;
	static final int MAX_MESH_BUILDS_LOW_END_WARMUP = 2;
	static final int MAX_FAR_MESH_BUILDS_DESKTOP = 6;
	static final int MAX_FAR_MESH_BUILDS_LOW_END = 4;
	static final int MAX_SCAN_SLOTS_DESKTOP = 48;
	static final int MAX_SCAN_SLOTS_LOW_END = 16;
	static final int MAX_WATER_DEPTH_SCAN_DESKTOP = 48;
	static final int MAX_WATER_DEPTH_SCAN_LOW_END = 20;
	static final long FRAME_WORK_BUDGET_NS_DESKTOP = 2_500_000L; // 2.5 ms hard cap
	static final long FRAME_WORK_BUDGET_NS_LOW_END = 1_500_000L; // 1.5 ms hard cap (Chromebook)
	static final long BRIDGE_DRAIN_BUDGET_NS_DESKTOP = 1_200_000L; // 1.2 ms/frame RAF batch drain
	static final long BRIDGE_DRAIN_BUDGET_NS_LOW_END = 500_000L;   // 0.5 ms/frame RAF batch drain
	private static final long DISK_IO_BUDGET_CUTOFF_NS = 1_500_000L;
	static final int DISK_IO_STARVATION_FRAMES = 15;

	private static final int RECAPTURE_INTERVAL_DESKTOP = 20;
	private static final int RECAPTURE_INTERVAL_LOW_END = 40;
	private static final int RECAPTURE_AGE_DESKTOP = 600;
	private static final int RECAPTURE_AGE_LOW_END = 900;
	private static final int LIGHT_RECAPTURE_DELAY_FRAMES = 30;
	private static final int MAX_EMERGENCY_UNLOAD_CAPTURES_DESKTOP = 8;
	private static final int MAX_EMERGENCY_UNLOAD_CAPTURES_LOW_END = 4;
	private static final int MAX_CAPTURE_QUEUE = 4096;
	private static final int DEFAULT_WATER_RGB = 0x3F76E4;
	private static final int LAVA_RGB = 0xE85A14;
	// Match vanilla grayscale texture average luminance so biome-tinted LODs blend seamlessly at border
	private static final int GRASS_TEX_LUMA_256 = 220;   // ~0.86 (grass_block_top.png)
	private static final int FOLIAGE_TEX_LUMA_256 = 188; // ~0.73 (leaves)
	private static final int WATER_TEX_LUMA_256 = 212;   // ~0.83 (water_still.png)

	private static volatile boolean enabled;
	private static volatile int lodDistanceChunks = DEFAULT_LOD_DISTANCE_CHUNKS;
	// Real-chunk-first default: persist & render real visited chunks (opt-in distant terrain approx)
	private static volatile boolean proceduralGenEnabled = false;
	private static boolean syncingApproxOption;
	private static volatile boolean vanillaSliderSynced;
	private static volatile int syncedEffectiveVanillaChunks = 8;
	private static int lastSyncedSliderRd = -1;
	private static int lastSyncedEffectiveRd = -1;
	private static boolean lodDistanceUserSet;
	private static boolean settingsLoaded;
	private static boolean autoBumpChecked;
	// Cached Chromebook / low-end device flag: -1 = unknown, 0 = desktop, 1 = low-end
	private static byte cachedLowEnd = -1;
	// Test-only override: -1 = auto, 0 = force desktop, 1 = force low-end
	private static byte testLowEndOverride = -1;
	static @Nullable SettingsStorageBackend testStorageBackend;

	interface SettingsStorageBackend {
		String get(String key);
		void set(String key, String value);
		void remove(String key);
	}

	// Lazily allocated engine state (zero memory footprint when never enabled)
	private static @Nullable Long2ObjectOpenHashMap<WebLodChunkData> chunkCache;
	private static @Nullable Long2ObjectOpenHashMap<WebLodMesher.LodRegionMesh> regionMeshes;
	private static @Nullable Long2ObjectOpenHashMap<WebLodMesher.LodRegionMesh> macroRegionMeshes;
	private static @Nullable LongOpenHashSet dormantRegionKeys;
	private static @Nullable LongOpenHashSet dormantMacroKeys;
	private static @Nullable LongArrayFIFOQueue captureQueue;
	private static @Nullable LongOpenHashSet captureQueueSet;
	private static @Nullable LongArrayFIFOQueue lightRecaptureQueue;
	private static @Nullable LongOpenHashSet lightRecaptureSet;
	private static @Nullable WebLodStorage storage;
	private static @Nullable WebLodMesher mesher;
	private static @Nullable WebLodRenderer renderer;
	private static WebLodMaterials.@Nullable AtlasUvCache atlasUvCache;
	private static @Nullable ProceduralRequestHook proceduralRequestHook;

	// Reusable scratch objects (zero hot-loop allocations)
	private static BlockPos.@Nullable MutableBlockPos scratchPos;
	private static BlockPos.@Nullable MutableBlockPos scratchLightPos;
	private static WebLodMesher.LodRegionMesh[] dirtyBuildScratch = new WebLodMesher.LodRegionMesh[32];
	private static int[] dirtyBuildDistScratch = new int[32];
	private static WebLodMesher.LodRegionMesh[] farBuildScratch = new WebLodMesher.LodRegionMesh[32];
	private static int[] farBuildDistScratch = new int[32];

	// Reusable per-chunk multi-span capture scratch (zero hot-loop allocations)
	private static final Predicate<BlockState> PRED_NON_SOLID_RENDER = state -> state.isAir() || !state.isSolidRender();
	private static boolean[] secAllAirScratch = new boolean[32];
	private static boolean[] secAllSolidScratch = new boolean[32];
	private static final short[] colSpanTopScratch = new short[WebLodChunkData.MAX_SPANS_PER_COL];
	private static final short[] colSpanBotScratch = new short[WebLodChunkData.MAX_SPANS_PER_COL];
	private static final int[] colSpanCLScratch = new int[WebLodChunkData.MAX_SPANS_PER_COL];
	private static final byte[] colSpanMatScratch = new byte[WebLodChunkData.MAX_SPANS_PER_COL];
	private static final boolean[] colIsCanopyScratch = new boolean[256];

	// Dense O(1) region lists (zero per-frame HashMap iterator allocs & O(dirty) meshing pickup)
	private static WebLodMesher.LodRegionMesh[] nonEmptyRegions = new WebLodMesher.LodRegionMesh[256];
	private static int nonEmptyRegionCount;
	private static WebLodMesher.LodRegionMesh[] dirtyRegions = new WebLodMesher.LodRegionMesh[256];
	private static int dirtyRegionCount;

	// Reusable per-chunk 2x2 biome tint caches (8x8 = 64 cells; 4x fewer BiomeColors kernel calls)
	private static final int[] waterTintGen64 = new int[64];
	private static final int[] waterTintRgb64 = new int[64];
	private static final int[] solidTintGen64 = new int[64];
	private static final int[] solidTintRgb64 = new int[64];
	private static final @Nullable BlockState[] solidTintState64 = new BlockState[64];
	private static int captureTintEpoch;

	// Active world/dimension session & camera tracking
	private static @Nullable ClientLevel activeLevel;
	private static boolean blockChangeHookInstalled;
	private static String activeSessionKey = "";
	private static String activeDimKey = "";
	private static int sessionEpoch;
	private static int frameIndex;
	private static final long MAX_EMERGENCY_UNLOAD_BUDGET_NS = 600_000L;
	private static int lastCamChunkX = Integer.MIN_VALUE;
	private static int lastCamChunkZ = Integer.MIN_VALUE;
	private static int lastFullRefreshCamX = Integer.MIN_VALUE;
	private static int lastFullRefreshCamZ = Integer.MIN_VALUE;
	private static int lastVanillaRd = -1;
	private static int lastLodDist = -1;
	private static int lastVanillaMeshSeq = Integer.MIN_VALUE;
	private static int lastNearMaskRefreshFrame = -100;
	private static boolean lastShaderTagged;
	private static int lastShaderBlockVersion = -1;
	private static final WebLodStorage.RegionLoadedCallback ON_DISK_CHUNK_RESTORED = (rcx, rcz) -> {
		ensureRegionExistsForChunk(rcx, rcz);
		markRegionDirtyForChunk(rcx, rcz, true);
	};
	private static int scanCursor;
	private static int scanCenterCx = Integer.MIN_VALUE;
	private static int scanCenterCz = Integer.MIN_VALUE;
	private static int refreshCursor;
	private static int diskIoStarvedFrames;
	private static int lastEmergencyFlushFrame = -DISK_IO_STARVATION_FRAMES;
	private static int emergencyUnloadCapturesThisFrame;
	private static long emergencyUnloadNanosThisFrame;
	private static long totalChunksCaptured;
	private static long totalProceduralAccepted;
	private static long totalRegionsBuilt;

	// Procedural worker sync deduplication state
	private static boolean lastReqSent;
	private static boolean lastReqEnabled;
	private static int lastReqEpoch;
	private static String lastReqDimKey = "";
	private static int lastReqCamCx = Integer.MIN_VALUE;
	private static int lastReqCamCz = Integer.MIN_VALUE;
	private static int lastReqVanillaRd = -1;
	private static int lastReqLodDist = -1;
	private static boolean lastReqLowEnd;

	// Diagnostic telemetry (replaces silent error swallowing)
	private static int errorCount;
	private static String lastError = "";

	private WebLodEngine() {
	}

	@JSBody(script = "try {"
		+ " if (typeof window !== 'undefined' && typeof window.__minecraftWebWeakGpu === 'function' && window.__minecraftWebWeakGpu()) { return 1; }"
		+ " if (typeof navigator !== 'undefined') {"
		+ "  var ua = navigator.userAgent || '';"
		+ "  if (/\\bCrOS\\b/.test(ua)) { return 1; }"
		+ "  if (navigator.deviceMemory > 0 && navigator.deviceMemory <= 4) { return 1; }"
		+ "  if (navigator.hardwareConcurrency > 0 && navigator.hardwareConcurrency <= 4) { return 1; }"
		+ " }"
		+ " if (typeof window !== 'undefined' && window.__minecraftWebWeakGpuReady === false) { return -1; }"
		+ "} catch (e) {}"
		+ "return 0;")
	private static native int jsDetectLowEndState();

	@JSBody(params = {"key"}, script = "try {"
		+ " if (typeof window !== 'undefined' && window.localStorage) {"
		+ "  var v = window.localStorage.getItem(key);"
		+ "  return v === null || v === undefined ? '' : String(v);"
		+ " }"
		+ "} catch (e) {}"
		+ "return '';")
	private static native String jsStorageGet(String key);

	@JSBody(params = {"key", "val"}, script = "try {"
		+ " if (typeof window !== 'undefined' && window.localStorage) {"
		+ "  window.localStorage.setItem(key, val);"
		+ " }"
		+ "} catch (e) {}")
	private static native void jsStorageSet(String key, String val);

	@JSBody(params = {"key"}, script = "try {"
		+ " if (typeof window !== 'undefined' && window.localStorage) {"
		+ "  window.localStorage.removeItem(key);"
		+ " }"
		+ "} catch (e) {}")
	private static native void jsStorageRemove(String key);

	private static String storageGet(final String key) {
		SettingsStorageBackend test = testStorageBackend;
		if (test != null) {
			String v = test.get(key);
			return v == null ? "" : v;
		}
		try {
			String v = jsStorageGet(key);
			return v == null ? "" : v;
		} catch (Throwable ignored) {
			return "";
		}
	}

	private static void storageSet(final String key, final String val) {
		SettingsStorageBackend test = testStorageBackend;
		if (test != null) {
			test.set(key, val);
			return;
		}
		try {
			jsStorageSet(key, val);
		} catch (Throwable ignored) {
		}
	}

	private static void storageRemove(final String key) {
		SettingsStorageBackend test = testStorageBackend;
		if (test != null) {
			test.remove(key);
			return;
		}
		try {
			jsStorageRemove(key);
		} catch (Throwable ignored) {
		}
	}

	private static void ensureSettingsLoaded() {
		if (settingsLoaded) {
			return;
		}
		settingsLoaded = true;
		// Minecraft's normal Options.renderDistance slider is the single source of truth for distance.
		// Purge any stale legacy webcraft.lod.dist (e.g. 256 from older builds) and legacy webcraft.lod.gen
		// so returning users cleanly migrate to real-chunk-first ("Visited Chunks") LOD defaults.
		storageRemove(STORAGE_KEY_DIST);
		storageRemove(STORAGE_KEY_GEN_LEGACY);
		String rawGen = storageGet(STORAGE_KEY_GEN);
		if (!rawGen.isEmpty()) {
			String t = rawGen.trim();
			if ("0".equals(t) || "false".equalsIgnoreCase(t)) {
				proceduralGenEnabled = false;
			} else if ("1".equals(t) || "true".equalsIgnoreCase(t)) {
				proceduralGenEnabled = true;
			}
		} else {
			proceduralGenEnabled = false;
		}
	}

	/**
	 * Cached low-end / Chromebook detector ({@code CrOS}, {@code cores <= 4}, {@code deviceMemory <= 4},
	 * or {@code __minecraftWebWeakGpu()}). Waits for {@code __minecraftWebWeakGpuReady} before caching
	 * {@code false}; zero WasmGC-&gt;JS crossings per frame once resolved.
	 */
	static boolean isLowEndDevice() {
		byte ov = testLowEndOverride;
		if (ov >= 0) {
			return ov != 0;
		}
		byte c = cachedLowEnd;
		if (c >= 0) {
			return c != 0;
		}
		int state = 0;
		try {
			state = jsDetectLowEndState();
		} catch (Throwable ignored) {
			state = 0;
		}
		if (state > 0) {
			cachedLowEnd = 1;
			return true;
		}
		if (state < 0) {
			// GPU probe still pending — do not lock in false yet
			return false;
		}
		// Cache false once GPU probe / RenderSystem device is live
		boolean deviceReady = false;
		try {
			deviceReady = RenderSystem.tryGetDevice() != null;
		} catch (Throwable ignored) {
		}
		if (deviceReady) {
			cachedLowEnd = 0;
		}
		return false;
	}

	public static boolean isLowEndProfile() {
		return isLowEndDevice();
	}

	static void setLowEndOverrideForTest(final int overrideState) {
		testLowEndOverride = (byte) overrideState;
		cachedLowEnd = -1;
	}

	static void resetDistanceUserSetForTest() {
		settingsLoaded = false;
		autoBumpChecked = false;
		lodDistanceUserSet = false;
		vanillaSliderSynced = false;
		syncedEffectiveVanillaChunks = 8;
		lastSyncedSliderRd = -1;
		lastSyncedEffectiveRd = -1;
		lodDistanceChunks = DEFAULT_LOD_DISTANCE_CHUNKS;
		proceduralGenEnabled = false;
		lastLodDist = -1;
		lastReqSent = false;
	}

	static void simulateReloadSettingsForTest() {
		settingsLoaded = false;
		lodDistanceUserSet = false;
		vanillaSliderSynced = false;
		syncedEffectiveVanillaChunks = 8;
		lastSyncedSliderRd = -1;
		lastSyncedEffectiveRd = -1;
		lodDistanceChunks = DEFAULT_LOD_DISTANCE_CHUNKS;
		proceduralGenEnabled = false;
		lastLodDist = -1;
	}

	static void setActiveDimKeyForTest(final String dimKey) {
		activeDimKey = dimKey == null ? "" : dimKey;
		sessionEpoch++;
		lastReqSent = false;
	}

	static void clearErrorsForTest() {
		errorCount = 0;
		lastError = "";
	}

	static @Nullable Long2ObjectOpenHashMap<WebLodChunkData> getChunkCacheForTest() {
		return chunkCache;
	}

	static @Nullable WebLodStorage getStorageForTest() {
		return storage;
	}

	static void evictFarthestChunksForTest(final int camCx, final int camCz, final int lodDist, final boolean lowEnd) {
		evictFarthestChunksIfOverLimit(camCx, camCz, lodDist, lowEnd, false);
	}

	static void pushProceduralRequestForTest(
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final boolean lowEnd
	) {
		lastCamChunkX = camCx;
		lastCamChunkZ = camCz;
		pushProceduralRequestIfNeeded(camCx, camCz, vanillaRd, lodDist, lowEnd);
	}

	static int maxCachedChunks(final boolean lowEnd) {
		return lowEnd ? MAX_CACHED_CHUNKS_LOW_END : MAX_CACHED_CHUNKS_DESKTOP;
	}

	static int maxCachedChunks(final boolean lowEnd, final int lodDist) {
		if (lowEnd) {
			if (lodDist <= LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS) {
				return MAX_CACHED_CHUNKS_LOW_END;
			}
			long circle = (long) Math.ceil(3.2 * lodDist * lodDist);
			return (int) Math.min(MAX_CACHED_CHUNKS_LOW_END_FAR, Math.max(MAX_CACHED_CHUNKS_LOW_END, circle));
		}
		if (lodDist <= DEFAULT_LOD_DISTANCE_CHUNKS) {
			return MAX_CACHED_CHUNKS_DESKTOP;
		}
		long circle = (long) Math.ceil(3.2 * lodDist * lodDist);
		return (int) Math.min(MAX_CACHED_CHUNKS_DESKTOP_FAR, Math.max(MAX_CACHED_CHUNKS_DESKTOP, circle));
	}

	static int maxCapturesPerFrame(final boolean lowEnd, final int queueSize) {
		if (lowEnd) {
			return queueSize > 24 ? MAX_CAPTURES_BURST_LOW_END : MAX_CAPTURES_LOW_END;
		}
		return queueSize > 24 ? MAX_CAPTURES_BURST_DESKTOP : MAX_CAPTURES_DESKTOP;
	}

	static int maxMeshBuildsPerFrame(final boolean lowEnd, final long regionsBuiltSoFar) {
		if (lowEnd) {
			return regionsBuiltSoFar < 16L ? MAX_MESH_BUILDS_LOW_END_WARMUP : MAX_MESH_BUILDS_LOW_END;
		}
		return MAX_MESH_BUILDS_DESKTOP;
	}

	static long frameWorkBudgetNs(final boolean lowEnd) {
		return lowEnd ? FRAME_WORK_BUDGET_NS_LOW_END : FRAME_WORK_BUDGET_NS_DESKTOP;
	}

	private static void applyDefaultDistanceForProfile(final boolean lowEnd) {
		if (!lodDistanceUserSet && lowEnd && lodDistanceChunks == DEFAULT_LOD_DISTANCE_CHUNKS) {
			lodDistanceChunks = LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS;
			lastLodDist = -1;
		}
	}

	// ---- Public Configuration & Telemetry API ----

	public static void setProceduralRequestHook(final @Nullable ProceduralRequestHook hook) {
		proceduralRequestHook = hook;
		lastReqSent = false;
		if (hook != null && enabled && !activeDimKey.isEmpty() && lastCamChunkX != Integer.MIN_VALUE) {
			pushProceduralRequestIfNeeded(
				lastCamChunkX,
				lastCamChunkZ,
				lastVanillaRd > 0 ? lastVanillaRd : 4,
				lodDistanceChunks,
				isLowEndDevice()
			);
		}
	}

	/**
	 * Maximum real (server + {@code ClientChunkCache}) render distance when native LOD is enabled.
	 * Vanilla {@code Options.renderDistance} slides up to {@value #MAX_LOD_DISTANCE_CHUNKS} chunks
	 * while real loaded chunks stay capped to this safe memory/CPU budget.
	 */
	public static int maxRealChunksForVanilla() {
		return isLowEndDevice() ? MAX_REAL_CHUNKS_LOW_END : MAX_REAL_CHUNKS_DESKTOP;
	}

	/**
	 * Synchronizes LOD distance directly from Minecraft's normal vanilla Render Distance slider.
	 *
	 * <p>When {@code totalSliderChunks <= effectiveVanillaChunks}, LOD renders zero extra chunks
	 * beyond {@code totalSliderChunks} and pauses background procedural sampling while keeping
	 * explored chunks cached. When {@code totalSliderChunks > effectiveVanillaChunks}, LOD renders
	 * seamlessly from {@code effectiveVanillaChunks} out to {@code totalSliderChunks}.
	 */
	public static void syncFromVanillaRenderDistance(final int totalSliderChunks, final int effectiveVanillaChunks) {
		ensureSettingsLoaded();
		int clampedTotal = Math.max(MIN_VANILLA_RENDER_DISTANCE, Math.min(MAX_LOD_DISTANCE_CHUNKS, totalSliderChunks));
		int clampedEffective = Math.max(MIN_VANILLA_RENDER_DISTANCE, Math.min(clampedTotal, effectiveVanillaChunks));
		vanillaSliderSynced = true;
		lodDistanceUserSet = true;
		lastSyncedSliderRd = clampedTotal;
		lastSyncedEffectiveRd = clampedEffective;
		syncedEffectiveVanillaChunks = clampedEffective;

		boolean changed = (lodDistanceChunks != clampedTotal);
		lodDistanceChunks = clampedTotal;
		if (changed) {
			lastLodDist = -1;
			lastReqSent = false;
		}
		if (!enabled) {
			return;
		}
		if (clampedTotal <= clampedEffective) {
			if (renderer != null) {
				renderer.clearPreparedFrame();
			}
			pushProceduralDisable();
		} else if (changed && proceduralGenEnabled && !activeDimKey.isEmpty() && lastCamChunkX != Integer.MIN_VALUE) {
			pushProceduralRequestIfNeeded(
				lastCamChunkX,
				lastCamChunkZ,
				clampedEffective,
				clampedTotal,
				isLowEndDevice()
			);
		}
	}

	static boolean isLodRenderingActiveForCurrentDistance(final int totalDist, final int effectiveVanillaRd) {
		return totalDist > effectiveVanillaRd;
	}

	private static void syncFromMinecraftOptions(final @Nullable Minecraft mc, final boolean force) {
		if (mc == null || mc.options == null) {
			return;
		}
		try {
			net.minecraft.client.Options.web263LodApproxChangedHook = WebLodEngine::onOptionsLodApproxChanged;
			if (force && mc.options.lodDistantApprox() != null) {
				boolean optVal = Boolean.TRUE.equals(mc.options.lodDistantApprox().get());
				String storedGen = storageGet(STORAGE_KEY_GEN);
				if (storedGen.isEmpty() && optVal != proceduralGenEnabled) {
					setProceduralGenEnabled(optVal);
				} else if (optVal != proceduralGenEnabled && !syncingApproxOption) {
					syncingApproxOption = true;
					try {
						mc.options.lodDistantApprox().set(proceduralGenEnabled);
					} finally {
						syncingApproxOption = false;
					}
				}
			}
			if (mc.options.renderDistance() == null) {
				return;
			}
			Integer sliderVal = mc.options.renderDistance().get();
			if (sliderVal == null) {
				return;
			}
			int sliderRd = sliderVal.intValue();
			int effRd = Math.max(MIN_VANILLA_RENDER_DISTANCE, mc.options.getEffectiveRenderDistance());
			if (force || !vanillaSliderSynced || sliderRd != lastSyncedSliderRd || effRd != lastSyncedEffectiveRd) {
				syncFromVanillaRenderDistance(sliderRd, effRd);
			}
		} catch (Throwable ignored) {
		}
	}

	private static void onOptionsLodApproxChanged(final @Nullable Boolean value) {
		if (syncingApproxOption) {
			return;
		}
		setProceduralGenEnabled(Boolean.TRUE.equals(value));
	}

	private static void mirrorProceduralGenToOptions(final boolean enable) {
		if (syncingApproxOption) {
			return;
		}
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.options != null && mc.options.lodDistantApprox() != null) {
				boolean cur = Boolean.TRUE.equals(mc.options.lodDistantApprox().get());
				if (cur != enable) {
					syncingApproxOption = true;
					try {
						mc.options.lodDistantApprox().set(enable);
					} finally {
						syncingApproxOption = false;
					}
				}
			}
		} catch (Throwable ignored) {
		}
	}

	public static boolean isEnabled() {
		return enabled;
	}

	static int computeFirstEnableSliderBump(
		final int currentSliderRd,
		final int maxRealChunks,
		final boolean lowEnd,
		final boolean alreadyAutoBumped
	) {
		if (alreadyAutoBumped || currentSliderRd > maxRealChunks) {
			return currentSliderRd;
		}
		return lowEnd ? LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS : DESKTOP_FIRST_ENABLE_LOD_CHUNKS;
	}

	private static void maybeBumpSliderOnFirstEnable(final @Nullable Minecraft mc, final boolean lowEnd) {
		if (autoBumpChecked) {
			return;
		}
		if ("1".equals(storageGet(STORAGE_KEY_AUTO_BUMPED))) {
			autoBumpChecked = true;
			return;
		}
		if (mc == null || mc.options == null) {
			return;
		}
		try {
			if (mc.options.renderDistance() == null) {
				return;
			}
			Integer curVal = mc.options.renderDistance().get();
			if (curVal == null) {
				return;
			}
			int curRd = curVal.intValue();
			int realCap = maxRealChunksForVanilla();
			int bumped = computeFirstEnableSliderBump(curRd, realCap, lowEnd, false);
			if (bumped != curRd) {
				// Unlock DynamicRenderDistanceRange up to 256 BEFORE set() so vanillaMax (16/32) never drops the bump!
				mc.options.web263SyncLodRenderDistance(true, realCap);
				mc.options.renderDistance().set(bumped);
				Integer afterVal = mc.options.renderDistance().get();
				if (afterVal != null && afterVal.intValue() == bumped) {
					mc.options.save();
					storageSet(STORAGE_KEY_AUTO_BUMPED, "1");
					autoBumpChecked = true;
				}
			} else {
				storageSet(STORAGE_KEY_AUTO_BUMPED, "1");
				autoBumpChecked = true;
			}
		} catch (Throwable ignored) {
		}
	}

	public static void setEnabled(final boolean enable) {
		if (enabled == enable) {
			return;
		}
		enabled = enable;
		if (enable) {
			ensureInitialized();
			ensureSettingsLoaded();
			try {
				net.minecraft.client.Options.web263LodApproxChangedHook = WebLodEngine::onOptionsLodApproxChanged;
			} catch (Throwable ignored) {
			}
			if (activeLevel != null) {
				blockChangeHookInstalled = true;
				net.minecraft.client.web.mods.WebMods.syncBlockChangeHook();
			}
			final boolean lowEnd = isLowEndDevice();
			Minecraft mc = Minecraft.getInstance();
			maybeBumpSliderOnFirstEnable(mc, lowEnd);
			syncFromMinecraftOptions(mc, true);
			applyDefaultDistanceForProfile(lowEnd);
			lastReqSent = false;
			if (mc != null && mc.level != null) {
				syncWorldSession(mc.level);
				resetLoadedChunkScan();
			}
		} else {
			if (blockChangeHookInstalled) {
				blockChangeHookInstalled = false;
				net.minecraft.client.web.mods.WebMods.syncBlockChangeHook();
			}
			try {
				net.minecraft.client.Options.web263LodApproxChangedHook = null;
			} catch (Throwable ignored) {
			}
			shutdownSession(true);
		}
	}

	public static int getLodDistanceChunks() {
		ensureSettingsLoaded();
		applyDefaultDistanceForProfile(isLowEndDevice());
		return lodDistanceChunks;
	}

	public static void setLodDistanceChunks(final int chunks) {
		ensureSettingsLoaded();
		lodDistanceUserSet = true;
		int clamped = Math.max(MIN_VANILLA_RENDER_DISTANCE, Math.min(MAX_LOD_DISTANCE_CHUNKS, chunks));
		if (lodDistanceChunks != clamped) {
			lodDistanceChunks = clamped;
			lastLodDist = -1; // Triggers clean ring update on next frame
			lastReqSent = false;
			if (enabled) {
				int effRd = lastVanillaRd > 0 ? lastVanillaRd : syncedEffectiveVanillaChunks;
				if (clamped <= effRd) {
					if (renderer != null) {
						renderer.clearPreparedFrame();
					}
					pushProceduralDisable();
				} else if (proceduralGenEnabled && !activeDimKey.isEmpty() && lastCamChunkX != Integer.MIN_VALUE) {
					pushProceduralRequestIfNeeded(
						lastCamChunkX,
						lastCamChunkZ,
						effRd,
						lodDistanceChunks,
						isLowEndDevice()
					);
				}
			}
		}
	}

	public static boolean isProceduralGenEnabled() {
		ensureSettingsLoaded();
		return proceduralGenEnabled;
	}

	public static void setProceduralGenEnabled(final boolean enable) {
		ensureSettingsLoaded();
		storageSet(STORAGE_KEY_GEN, enable ? "1" : "0");
		mirrorProceduralGenToOptions(enable);
		if (proceduralGenEnabled != enable) {
			proceduralGenEnabled = enable;
			if (!enable) {
				pushProceduralDisable();
				purgeProceduralChunks();
			} else {
				lastReqSent = false;
				if (enabled && !activeDimKey.isEmpty() && lastCamChunkX != Integer.MIN_VALUE) {
					pushProceduralRequestIfNeeded(
						lastCamChunkX,
						lastCamChunkZ,
						lastVanillaRd > 0 ? lastVanillaRd : syncedEffectiveVanillaChunks,
						lodDistanceChunks,
						isLowEndDevice()
					);
				}
			}
		} else if (!enable) {
			purgeProceduralChunks();
		}
	}

	private static int purgeProceduralChunks() {
		WebWorkerLodBridge.clearPendingBatches();
		if (chunkCache == null || chunkCache.isEmpty()) {
			return 0;
		}
		int purged = 0;
		ObjectIterator<WebLodChunkData> it = chunkCache.values().iterator();
		while (it.hasNext()) {
			WebLodChunkData d = it.next();
			if (d != null && d.isProcedural) {
				int cx = d.chunkX;
				int cz = d.chunkZ;
				it.remove();
				markRegionDirtyForChunk(cx, cz, true);
				purged++;
			}
		}
		return purged;
	}

	static int purgeProceduralChunksForTest() {
		return purgeProceduralChunks();
	}

	public static void resetConfigToDefaults() {
		settingsLoaded = true;
		autoBumpChecked = false;
		lodDistanceUserSet = false;
		vanillaSliderSynced = false;
		lastSyncedSliderRd = -1;
		lastSyncedEffectiveRd = -1;
		storageRemove(STORAGE_KEY_DIST);
		storageRemove(STORAGE_KEY_GEN);
		storageRemove(STORAGE_KEY_AUTO_BUMPED);
		boolean lowEnd = isLowEndDevice();
		int defDist = lowEnd ? LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS : DEFAULT_LOD_DISTANCE_CHUNKS;
		lodDistanceChunks = defDist;
		proceduralGenEnabled = false;
		mirrorProceduralGenToOptions(false);
		lastLodDist = -1;
		lastReqSent = false;
		pushProceduralDisable();
		purgeProceduralChunks();
	}

	public static int getCachedChunkCount() {
		return chunkCache != null ? chunkCache.size() : 0;
	}

	public static boolean isInStandby() {
		return enabled && vanillaSliderSynced
			&& !isLodRenderingActiveForCurrentDistance(lodDistanceChunks, syncedEffectiveVanillaChunks);
	}

	/**
	 * Clears all in-memory and on-disk LOD data for the currently active world/dimension and resets
	 * chunk scanning so currently loaded chunks re-capture cleanly without leaving the world.
	 *
	 * @return number of cached chunks/disk files cleared
	 */
	public static int clearCurrentWorldCache() {
		int clearedChunks = chunkCache != null ? chunkCache.size() : 0;
		int clearedDiskFiles = storage != null ? storage.clearCurrentWorldStorage() : 0;
		if (regionMeshes != null) {
			ObjectIterator<WebLodMesher.LodRegionMesh> it = regionMeshes.values().iterator();
			while (it.hasNext()) {
				it.next().close();
			}
			regionMeshes.clear();
		}
		if (macroRegionMeshes != null) {
			ObjectIterator<WebLodMesher.LodRegionMesh> it = macroRegionMeshes.values().iterator();
			while (it.hasNext()) {
				it.next().close();
			}
			macroRegionMeshes.clear();
		}
		if (mesher != null) {
			mesher.closeArena();
		}
		if (dormantRegionKeys != null) {
			dormantRegionKeys.clear();
		}
		if (dormantMacroKeys != null) {
			dormantMacroKeys.clear();
		}
		clearRegionLists();
		Arrays.fill(solidTintState64, null);
		if (chunkCache != null) {
			chunkCache.clear();
		}
		if (captureQueue != null) {
			captureQueue.clear();
		}
		if (captureQueueSet != null) {
			captureQueueSet.clear();
		}
		if (lightRecaptureQueue != null) {
			lightRecaptureQueue.clear();
		}
		if (lightRecaptureSet != null) {
			lightRecaptureSet.clear();
		}
		if (renderer != null) {
			renderer.clearPreparedFrame();
		}
		WebWorkerLodBridge.clearPendingBatches();
		pushProceduralDisable();
		sessionEpoch++;
		lastReqSent = false;
		lastCamChunkX = Integer.MIN_VALUE;
		lastCamChunkZ = Integer.MIN_VALUE;
		lastFullRefreshCamX = Integer.MIN_VALUE;
		lastFullRefreshCamZ = Integer.MIN_VALUE;
		lastVanillaRd = -1;
		lastLodDist = -1;
		lastVanillaMeshSeq = Integer.MIN_VALUE;
		lastNearMaskRefreshFrame = -100;
		emergencyUnloadCapturesThisFrame = 0;
		emergencyUnloadNanosThisFrame = 0L;
		resetLoadedChunkScan();
		return clearedChunks > 0 ? clearedChunks : clearedDiskFiles;
	}

	public static String getStatsSummary() {
		if (!enabled) {
			return "LOD Off";
		}
		int chunks = chunkCache != null ? chunkCache.size() : 0;
		if (vanillaSliderSynced && !isLodRenderingActiveForCurrentDistance(lodDistanceChunks, syncedEffectiveVanillaChunks)) {
			return "LOD standby (" + lodDistanceChunks + "ch <= vanilla " + syncedEffectiveVanillaChunks + "ch) | "
				+ chunks + " cached";
		}
		int regions = (regionMeshes != null ? regionMeshes.size() : 0)
			+ (macroRegionMeshes != null ? macroRegionMeshes.size() : 0);
		int drawn = renderer != null ? renderer.lastRegionsDrawn : 0;
		int quads = renderer != null ? (renderer.lastOpaqueQuadsDrawn + renderer.lastWaterQuadsDrawn) : 0;
		int pending = captureQueue != null ? captureQueue.size() : 0;
		boolean shadersSkip = renderer != null && renderer.lastSkippedByShaders;
		String quadStr = quads >= 1000 ? ((quads / 100) / 10.0F) + "k" : Integer.toString(quads);
		return "LOD " + lodDistanceChunks + "ch | " + chunks + " chunks | "
			+ drawn + "/" + regions + " reg | " + quadStr + " quads"
			+ (pending > 0 ? " (+" + pending + "q)" : "")
			+ (shadersSkip ? " [paused: shaders]" : "");
	}

	public static String getStatsJson() {
		int chunks = 0;
		int realChunks = 0;
		int proceduralChunks = 0;
		if (chunkCache != null) {
			chunks = chunkCache.size();
			ObjectIterator<WebLodChunkData> it = chunkCache.values().iterator();
			while (it.hasNext()) {
				WebLodChunkData d = it.next();
				if (d != null && d.isProcedural) {
					proceduralChunks++;
				} else {
					realChunks++;
				}
			}
		}
		int regions = (regionMeshes != null ? regionMeshes.size() : 0)
			+ (macroRegionMeshes != null ? macroRegionMeshes.size() : 0);
		int drawn = renderer != null ? renderer.lastRegionsDrawn : 0;
		int atlasDrawn = renderer != null ? renderer.lastAtlasRegionsDrawn : 0;
		boolean atlasReady = atlasUvCache != null && atlasUvCache.isReady();
		int opaqueQuads = renderer != null ? renderer.lastOpaqueQuadsDrawn : 0;
		int waterQuads = renderer != null ? renderer.lastWaterQuadsDrawn : 0;
		int pending = captureQueue != null ? captureQueue.size() : 0;
		int loadedDisk = storage != null ? storage.getLoadedRegionCount() : 0;
		int dirtyDisk = storage != null ? storage.getDirtyRegionCount() : 0;
		int knownDisk = storage != null ? storage.getKnownDiskRegionCount() : 0;
		boolean skippedByShaders = renderer != null && renderer.lastSkippedByShaders;
		int distChunks = getLodDistanceChunks();
		int effVanilla = lastVanillaRd > 0 ? lastVanillaRd : syncedEffectiveVanillaChunks;
		boolean lodActive = enabled && (!vanillaSliderSynced || isLodRenderingActiveForCurrentDistance(distChunks, effVanilla));
		String reportedError = !lastError.isEmpty()
			? lastError
			: (renderer != null && renderer.lastDrawError != null ? renderer.lastDrawError : "");
		return "{\"enabled\":" + enabled
			+ ",\"lodActive\":" + lodActive
			+ ",\"lowEnd\":" + (enabled && isLowEndDevice())
			+ ",\"distanceChunks\":" + distChunks
			+ ",\"effectiveVanillaChunks\":" + effVanilla
			+ ",\"maxRealChunks\":" + maxRealChunksForVanilla()
			+ ",\"maxDistanceChunks\":" + MAX_LOD_DISTANCE_CHUNKS
			+ ",\"proceduralGenEnabled\":" + isProceduralGenEnabled()
			+ ",\"atlasReady\":" + atlasReady
			+ ",\"atlasRegionsDrawn\":" + atlasDrawn
			+ ",\"cachedChunks\":" + chunks
			+ ",\"realChunks\":" + realChunks
			+ ",\"proceduralChunks\":" + proceduralChunks
			+ ",\"regionsTotal\":" + regions
			+ ",\"regionsDrawn\":" + drawn
			+ ",\"opaqueQuads\":" + opaqueQuads
			+ ",\"waterQuads\":" + waterQuads
			+ ",\"pendingCaptures\":" + pending
			+ ",\"chunksCaptured\":" + totalChunksCaptured
			+ ",\"proceduralAccepted\":" + totalProceduralAccepted
			+ ",\"regionsBuilt\":" + totalRegionsBuilt
			+ ",\"storageRegionsLoaded\":" + loadedDisk
			+ ",\"storageRegionsKnown\":" + knownDisk
			+ ",\"storageRegionsDirty\":" + dirtyDisk
			+ ",\"skippedByShaders\":" + skippedByShaders
			+ ",\"errorCount\":" + errorCount
			+ ",\"lastError\":\"" + escapeJson(reportedError) + "\""
			+ "}";
	}

	// ---- Public World & Chunk Lifecycle Hooks ----

	public static void onWorldJoin() {
		if (!enabled) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.level != null) {
			onWorldJoin(mc.level);
		}
	}

	public static void onWorldJoin(final @Nullable ClientLevel level) {
		if (!enabled || level == null) {
			return;
		}
		ensureInitialized();
		syncWorldSession(level);
		resetLoadedChunkScan();
	}

	public static void onWorldLeave() {
		if (chunkCache == null && regionMeshes == null && macroRegionMeshes == null && storage == null && renderer == null) {
			activeLevel = null;
			activeSessionKey = "";
			activeDimKey = "";
			sessionEpoch++;
			WebWorkerLodBridge.clearPendingBatches();
			pushProceduralDisable();
			return;
		}
		shutdownSession(true);
	}

	/**
	 * Deletes persisted LOD storage for a deleted or newly created singleplayer world folder so
	 * recreating a world with the same name (even with the same seed) never displays past-world LODs.
	 */
	public static boolean onSingleplayerWorldDeleted(final @Nullable String levelId) {
		if (levelId == null || levelId.isEmpty()) {
			return false;
		}
		return WebLodStorage.deleteWorldStorage("sp_" + levelId);
	}

	public static void onChunkLoad(final int cx, final int cz) {
		if (!enabled) {
			return;
		}
		ensureInitialized();
		enqueueChunkCapture(cx, cz);
		markRegionDirtyForChunk(cx, cz, true);
	}

	public static void onChunkLoad(final @Nullable ClientLevel level, final @Nullable LevelChunk chunk) {
		if (!enabled || level == null || chunk == null || chunk.isEmpty()) {
			return;
		}
		ensureInitialized();
		ChunkPos pos = chunk.getPos();
		if (pos == null) {
			return;
		}
		enqueueChunkCapture(pos.x(), pos.z());
		markRegionDirtyForChunk(pos.x(), pos.z(), true);
	}

	public static void onChunkLoaded(final @Nullable ClientLevel level, final @Nullable LevelChunk chunk) {
		onChunkLoad(level, chunk);
	}

	/**
	 * Captures a loaded chunk synchronously right BEFORE {@code ClientChunkCache.drop(pos)} if it
	 * has not yet been captured as real block data this session (bounded per frame so teleports
	 * never hitch), ensuring Bobby / Distant Horizons leave zero holes when moving fast.
	 */
	public static void onChunkUnloadBeforeDrop(final @Nullable ClientLevel level, final @Nullable LevelChunk chunk) {
		if (!enabled || level == null || chunk == null || chunk.isEmpty()) {
			return;
		}
		if (level != activeLevel || activeSessionKey.isEmpty()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.gui != null && mc.gui.screen() instanceof LevelLoadingScreen) {
			return;
		}
		ensureInitialized();
		ChunkPos pos = chunk.getPos();
		if (pos == null) {
			return;
		}
		final int cx = pos.x();
		final int cz = pos.z();
		final long key = ChunkPos.pack(cx, cz);
		WebLodChunkData existing = chunkCache.get(key);
		if (existing != null && !existing.isProcedural && existing.capturedAtFrame > 0
			&& !existing.needsLightRecapture && !existing.dirtyModified) {
			return;
		}
		final boolean lowEnd = isLowEndDevice();
		final int maxEmergency = lowEnd ? MAX_EMERGENCY_UNLOAD_CAPTURES_LOW_END : MAX_EMERGENCY_UNLOAD_CAPTURES_DESKTOP;
		if (emergencyUnloadCapturesThisFrame >= maxEmergency || emergencyUnloadNanosThisFrame >= MAX_EMERGENCY_UNLOAD_BUDGET_NS) {
			return;
		}
		emergencyUnloadCapturesThisFrame++;
		if (captureQueueSet != null) {
			captureQueueSet.remove(key);
		}
		final long t0 = System.nanoTime();
		try {
			int waterDepth = lowEnd ? MAX_WATER_DEPTH_SCAN_LOW_END : MAX_WATER_DEPTH_SCAN_DESKTOP;
			captureChunk(level, chunk, cx, cz, key, waterDepth);
		} catch (Throwable t) {
			recordError("unloadCapture", t);
		} finally {
			long dt = System.nanoTime() - t0;
			if (dt > 0L) {
				emergencyUnloadNanosThisFrame += dt;
			}
		}
	}

	public static void onChunkUnload(final int cx, final int cz) {
		if (!enabled || (regionMeshes == null && macroRegionMeshes == null)) {
			return;
		}
		// Chunk just left vanilla render area -> mark its LOD region + border neighbors dirty for seamless handoff
		markRegionDirtyForChunk(cx, cz, true);
	}

	/**
	 * Ingests a coarse procedural distant-terrain chunk sampled off-thread by the server worker.
	 *
	 * <p>Inserts only when no real captured or disk-restored chunk exists for {@code (cx, cz)}
	 * (or when upgrading an existing procedural chunk to a finer {@code gridN}). Never marks
	 * procedural chunks dirty for IndexedDB persistence.
	 */
	public static void acceptProceduralChunk(
		final String dimKey,
		final int cx,
		final int cz,
		final int gridN,
		final short[] solidY,
		final int[] solidRgb,
		final @Nullable short[] waterY,
		final @Nullable int[] waterRgb
	) {
		acceptProceduralChunk(dimKey, cx, cz, gridN, solidY, solidRgb, null, waterY, waterRgb);
	}

	public static void acceptProceduralChunk(
		final String dimKey,
		final int cx,
		final int cz,
		final int gridN,
		final short[] solidY,
		final int[] solidRgb,
		final @Nullable byte[] solidMat,
		final @Nullable short[] waterY,
		final @Nullable int[] waterRgb
	) {
		if (!enabled || !proceduralGenEnabled || dimKey == null || dimKey.isEmpty() || activeDimKey.isEmpty() || !dimKey.equals(activeDimKey)) {
			return;
		}
		ensureInitialized();
		if (lastCamChunkX != Integer.MIN_VALUE) {
			int maxRange = lodDistanceChunks + 8;
			if (Math.abs(cx - lastCamChunkX) > maxRange || Math.abs(cz - lastCamChunkZ) > maxRange) {
				return;
			}
		}
		long key = ChunkPos.pack(cx, cz);
		WebLodChunkData existing = chunkCache.get(key);
		if (existing != null) {
			if (!existing.isProcedural) {
				// Real captured or disk-restored chunk always wins over procedural terrain;
				// self-heal its owner region if previously evicted when out of range.
				ensureOwnerRegionIfMissing(cx, cz);
				return;
			}
			if (existing.proceduralGridN >= gridN) {
				ensureOwnerRegionIfMissing(cx, cz);
				return;
			}
		}
		// Use compact L4-only storage (~48B/chunk, zero 256-entry arrays) for 1x1 far horizon chunks
		WebLodChunkData data = existing != null ? existing : new WebLodChunkData(cx, cz, gridN == 1);
		int skyLight = (activeLevel != null && activeLevel.dimensionType() != null && activeLevel.dimensionType().hasCeiling())
			? 0
			: 15;
		if (!data.fillFromCoarseGrid(gridN, solidY, solidRgb, solidMat, waterY, waterRgb, skyLight)) {
			return;
		}
		data.lastAccessFrame = frameIndex;
		if (existing == null) {
			chunkCache.put(key, data);
		}
		totalProceduralAccepted++;
		ensureRegionExistsForChunk(cx, cz);
		markRegionDirtyForChunk(cx, cz, true);
	}

	/**
	 * Ingests a bilinearly-sampled 5x5-corner + 4x4-cell procedural chunk from the server worker
	 * ({@code FLAG_BILINEAR_5X5}). Interpolates continuous 1-block slopes across chunk seams,
	 * upgrades coarser {@code 1x1}/{@code 2x2}/{@code 4x4} procedural entries, and never overwrites
	 * real captured or disk-restored chunks.
	 */
	public static void acceptProceduralBilinear5x5(
		final String dimKey,
		final int cx,
		final int cz,
		final short[] cornerY25,
		final int[] cellRgb16,
		final @Nullable byte[] cellMat16,
		final @Nullable short[] cellWaterY16,
		final @Nullable int[] cellWaterRgb16
	) {
		if (!enabled || !proceduralGenEnabled || dimKey == null || dimKey.isEmpty() || activeDimKey.isEmpty() || !dimKey.equals(activeDimKey)) {
			return;
		}
		ensureInitialized();
		final boolean lowEnd = isLowEndDevice();
		final int distFromCam = lastCamChunkX != Integer.MIN_VALUE
			? Math.max(Math.abs(cx - lastCamChunkX), Math.abs(cz - lastCamChunkZ))
			: -1;
		if (distFromCam >= 0) {
			int maxRange = lodDistanceChunks + 8;
			if (distFromCam > maxRange) {
				return;
			}
		}
		// Keep full 16x16 Mip 0 bilinear slopes + 3D trees inside detailRing (r <= 16 lowEnd / <= 24 desktop)
		// so flying closer never hits blocky Mip-1 upscaling; only compact stale out-of-detailRing arrivals.
		final int compactMip1MinDist = lowEnd ? 17 : 25;
		final boolean useCompactMip1 = (distFromCam >= compactMip1MinDist);
		final int effVanillaRd = lastVanillaRd > 0 ? lastVanillaRd : syncedEffectiveVanillaChunks;
		final int atlasMaxDist = effVanillaRd + (lowEnd ? WebLodMesher.ATLAS_RING_EXTRA_LOW_END : WebLodMesher.ATLAS_RING_EXTRA_DESKTOP) + 4;
		final boolean includeMat = (distFromCam < 0 || distFromCam <= atlasMaxDist);

		long key = ChunkPos.pack(cx, cz);
		WebLodChunkData existing = chunkCache.get(key);
		if (existing != null) {
			if (!existing.isProcedural) {
				ensureOwnerRegionIfMissing(cx, cz);
				return;
			}
			if (existing.proceduralGridN > 5) {
				ensureOwnerRegionIfMissing(cx, cz);
				return;
			}
			if (existing.proceduralGridN == 5) {
				boolean needsUpgrade = existing.isCompactL4()
					|| existing.isCompactMip2()
					|| (existing.isCompactMip1() && !useCompactMip1)
					|| (existing.isCompactMip1() && includeMat && existing.mip1SolidMat == null);
				if (!needsUpgrade) {
					ensureOwnerRegionIfMissing(cx, cz);
					return;
				}
			}
		}
		WebLodChunkData data = existing != null ? existing : new WebLodChunkData(cx, cz, useCompactMip1);
		int skyLight = (activeLevel != null && activeLevel.dimensionType() != null && activeLevel.dimensionType().hasCeiling())
			? 0
			: 15;
		boolean ok = useCompactMip1
			? data.fillFromBilinear5x5CompactMip1(cornerY25, cellRgb16, cellMat16, cellWaterY16, cellWaterRgb16, skyLight, includeMat)
			: data.fillFromBilinear5x5(cornerY25, cellRgb16, cellMat16, cellWaterY16, cellWaterRgb16, skyLight);
		if (!ok) {
			return;
		}
		data.lastAccessFrame = frameIndex;
		if (existing == null) {
			chunkCache.put(key, data);
		}
		totalProceduralAccepted++;
		ensureRegionExistsForChunk(cx, cz);
		markRegionDirtyForChunk(cx, cz, true);
	}

	/**
	 * Ingests a bilinearly-sampled 3x3-corner + 2x2-cell mid-distance procedural chunk from the
	 * server worker ({@code FLAG_BILINEAR_3X3}). Interpolates smooth slopes across {@code r = detailRing+1..64}
	 * matching {@code 5x5} borders at shared corners {@code {0, 8, 16}}, upgrades {@code 1x1}/{@code 2x2}
	 * entries, and never downgrades {@code 5x5} or real captured chunks.
	 */
	public static void acceptProceduralBilinear3x3(
		final String dimKey,
		final int cx,
		final int cz,
		final short[] cornerY9,
		final int[] cellRgb4,
		final @Nullable byte[] cellMat4,
		final @Nullable short[] cellWaterY4,
		final @Nullable int[] cellWaterRgb4
	) {
		if (!enabled || !proceduralGenEnabled || dimKey == null || dimKey.isEmpty() || activeDimKey.isEmpty() || !dimKey.equals(activeDimKey)) {
			return;
		}
		ensureInitialized();
		final boolean lowEnd = isLowEndDevice();
		final int distFromCam = lastCamChunkX != Integer.MIN_VALUE
			? Math.max(Math.abs(cx - lastCamChunkX), Math.abs(cz - lastCamChunkZ))
			: -1;
		if (distFromCam >= 0) {
			int maxRange = lodDistanceChunks + 8;
			if (distFromCam > maxRange) {
				return;
			}
		}
		// Far mid-ring 3x3 chunks rendered strictly at Mip 2..3 store compact 4x4 Mip 2 arrays (~180B);
		// Mip 1 ring 3x3 chunks store compact 8x8 Mip 1 arrays (~700B vs ~4.3KB).
		final int compactMip2MinDist = lowEnd ? 26 : 34;
		final int compactMip1MinDist = lowEnd ? 13 : 20;
		final boolean useCompactMip2 = (distFromCam >= compactMip2MinDist);
		final boolean useCompactMip1 = !useCompactMip2 && (distFromCam >= compactMip1MinDist);
		final int effVanillaRd = lastVanillaRd > 0 ? lastVanillaRd : syncedEffectiveVanillaChunks;
		final int atlasMaxDist = effVanillaRd + (lowEnd ? WebLodMesher.ATLAS_RING_EXTRA_LOW_END : WebLodMesher.ATLAS_RING_EXTRA_DESKTOP) + 4;
		final boolean includeMat = (distFromCam < 0 || distFromCam <= atlasMaxDist);

		long key = ChunkPos.pack(cx, cz);
		WebLodChunkData existing = chunkCache.get(key);
		if (existing != null) {
			if (!existing.isProcedural) {
				ensureOwnerRegionIfMissing(cx, cz);
				return;
			}
			if (existing.proceduralGridN > 3) {
				ensureOwnerRegionIfMissing(cx, cz);
				return;
			}
			// Allow upgrading compact Mip 2 -> compact Mip 1 -> full 3x3 (or adding Atlas mats) if player walked closer
			if (existing.proceduralGridN == 3) {
				boolean needsUpgrade = (existing.isCompactMip2() && !useCompactMip2)
					|| (existing.isCompactMip1() && !useCompactMip2 && !useCompactMip1)
					|| (existing.isCompactMip1() && useCompactMip1 && includeMat && existing.mip1SolidMat == null);
				if (!needsUpgrade) {
					ensureOwnerRegionIfMissing(cx, cz);
					return;
				}
			}
		}
		WebLodChunkData data = existing != null ? existing : new WebLodChunkData(cx, cz, useCompactMip2 || useCompactMip1);
		int skyLight = (activeLevel != null && activeLevel.dimensionType() != null && activeLevel.dimensionType().hasCeiling())
			? 0
			: 15;
		boolean ok = useCompactMip2
			? data.fillFromBilinear3x3CompactMip2(cornerY9, cellRgb4, cellMat4, cellWaterY4, cellWaterRgb4, skyLight)
			: (useCompactMip1
				? data.fillFromBilinear3x3CompactMip1(cornerY9, cellRgb4, cellMat4, cellWaterY4, cellWaterRgb4, skyLight, includeMat)
				: data.fillFromBilinear3x3(cornerY9, cellRgb4, cellMat4, cellWaterY4, cellWaterRgb4, skyLight));
		if (!ok) {
			return;
		}
		data.lastAccessFrame = frameIndex;
		if (existing == null) {
			chunkCache.put(key, data);
		}
		totalProceduralAccepted++;
		ensureRegionExistsForChunk(cx, cz);
		markRegionDirtyForChunk(cx, cz, true);
	}

	public static boolean wantsBlockChangeHook() {
		return enabled && blockChangeHookInstalled;
	}

	public static void onBlockChanged(final int x, final int y, final int z) {
		if (!enabled) {
			return;
		}
		ensureInitialized();
		final int cx = x >> 4;
		final int cz = z >> 4;
		markChunkModifiedForRecapture(cx, cz);
		final int lx = x & 15;
		final int lz = z & 15;
		if (lx == 0) {
			markChunkModifiedForRecapture(cx - 1, cz);
		} else if (lx == 15) {
			markChunkModifiedForRecapture(cx + 1, cz);
		}
		if (lz == 0) {
			markChunkModifiedForRecapture(cx, cz - 1);
		} else if (lz == 15) {
			markChunkModifiedForRecapture(cx, cz + 1);
		}
	}

	private static void markChunkModifiedForRecapture(final int cx, final int cz) {
		if (chunkCache != null) {
			WebLodChunkData existing = chunkCache.get(ChunkPos.pack(cx, cz));
			if (existing != null && !existing.isProcedural) {
				existing.dirtyModified = true;
			}
		}
		enqueueChunkCapture(cx, cz);
	}

	static int getCaptureQueueSizeForTest() {
		return captureQueue != null ? captureQueue.size() : 0;
	}

	static boolean isChunkQueuedForCaptureForTest(final int cx, final int cz) {
		return captureQueueSet != null && captureQueueSet.contains(ChunkPos.pack(cx, cz));
	}

	/**
	 * Adjusts vanilla {@link FogData} render-distance fog so terrain at vanilla render distance
	 * (especially RD 4..12) does not turn solid fog-white right before crisp LOD terrain begins.
	 *
	 * <p>Preserves underwater, lava, powder-snow, blindness, and darkness fog untouched.
	 * Zero overhead when disabled. Designed to wire directly into {@code FogRenderer.webFogHook}.
	 */
	public static void adjustVanillaFog(final @Nullable FogData fog, final float vanillaRenderDistanceBlocks) {
		if (!enabled || fog == null) {
			return;
		}
		FogType fogType = FogType.NONE;
		try {
			Minecraft mc = Minecraft.getInstance();
			syncFromMinecraftOptions(mc, false);
			if (mc != null && mc.gameRenderer != null) {
				Camera cam = mc.gameRenderer.mainCamera();
				if (cam != null) {
					fogType = cam.getFluidInCamera();
				}
			}
		} catch (Throwable ignored) {
		}
		adjustVanillaFogInternal(fog, fogType, vanillaRenderDistanceBlocks, lodDistanceChunks * 16.0F);
	}

	static void adjustVanillaFogInternal(
		final FogData fog,
		final @Nullable FogType fogType,
		final float vanillaRenderDistanceBlocks,
		final float lodDistBlocks
	) {
		if (fogType == FogType.WATER || fogType == FogType.LAVA || fogType == FogType.POWDER_SNOW) {
			return;
		}
		if (fog.environmentalEnd > 0.0F && fog.environmentalEnd < 48.0F) {
			return;
		}
		if (lodDistBlocks <= vanillaRenderDistanceBlocks) {
			return;
		}
		fog.renderDistanceStart = Math.max(fog.renderDistanceStart, lodDistBlocks * 0.65F);
		fog.renderDistanceEnd = Math.max(fog.renderDistanceEnd, lodDistBlocks);
		// Keep vanilla fog.skyEnd untouched (clamped <= 512.0F, matching SkyRenderer.buildSkyDisc
		// radius = 512 blocks): extending skyEnd to lodDistBlocks (1024..4096) kills sky-disc edge
		// fog fade and produces a sharp white/colored horizon band seam.
		if (fog.skyEnd > 512.0F) {
			fog.skyEnd = 512.0F;
		}
		fog.cloudEnd = Math.max(fog.cloudEnd, lodDistBlocks);
		if (fog.environmentalEnd >= 256.0F) {
			fog.environmentalEnd = Math.max(fog.environmentalEnd, lodDistBlocks * 1.15F);
		}
	}

	// ---- Public Rendering Entry Points ----

	/**
	 * Runs budgeted LOD capture, offline storage I/O, greedy region meshing, frustum culling,
	 * and UBO staging BEFORE the main {@link RenderPass} opens.
	 *
	 * <p>Call once per frame inside {@code LevelRenderer.addMainPass} right before
	 * {@code prepareTranslucents()} (while {@code passOpen == false}). Zero overhead when disabled.
	 */
	public static void prepareFrame(
		final @Nullable CameraRenderState cameraState,
		final @Nullable Matrix4fc viewRot,
		final @Nullable Matrix4fc proj
	) {
		if (!enabled || cameraState == null || viewRot == null || proj == null) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return;
		}
		// Never compete with initial chunk compilation while "Loading terrain..." is active
		if (mc.gui != null && mc.gui.screen() instanceof LevelLoadingScreen) {
			if (renderer != null) {
				renderer.clearPreparedFrame();
			}
			return;
		}
		ClientLevel level = mc.level;
		ensureInitialized();

		try {
			frameIndex++;
			emergencyUnloadCapturesThisFrame = 0;
			emergencyUnloadNanosThisFrame = 0L;
			ensureSettingsLoaded();
			final boolean lowEnd = isLowEndDevice();
			if (!autoBumpChecked) {
				maybeBumpSliderOnFirstEnable(mc, lowEnd);
			}
			syncFromMinecraftOptions(mc, false);
			applyDefaultDistanceForProfile(lowEnd);
			syncWorldSession(level);

			final long workStartNs = System.nanoTime();
			final long budgetNs = frameWorkBudgetNs(lowEnd);
			final long workDeadlineNs = workStartNs + budgetNs;
			// Cap chunk captures to 50% of frame budget so tickRegionMeshing can never starve while flying
			final long captureDeadlineNs = workStartNs + (budgetNs >>> 1);

			Vec3 camPos = cameraState.pos != null ? cameraState.pos : Vec3.ZERO;
			int camCx = ((int) Math.floor(camPos.x)) >> 4;
			int camCz = ((int) Math.floor(camPos.z)) >> 4;
			int vanillaRd = mc.options != null ? Math.max(MIN_VANILLA_RENDER_DISTANCE, mc.options.getEffectiveRenderDistance()) : 8;
			int lodDist = lodDistanceChunks;
			long nowMillis = System.currentTimeMillis();
			boolean lodActiveBeyondVanilla = isLodRenderingActiveForCurrentDistance(lodDist, vanillaRd);

			// 0. Keep off-thread singleplayer procedural sampler synced (auto-paused when slider <= effective vanilla RD)
			if (lodActiveBeyondVanilla) {
				pushProceduralRequestIfNeeded(camCx, camCz, vanillaRd, lodDist, lowEnd);
				// Drain worker OP_BATCH queue on RAF frames within a hard per-frame ns cap
				// so 256-chunk bursts never starve requestAnimationFrame to 1 FPS.
				WebWorkerLodBridge.drainPendingBatches(lowEnd ? BRIDGE_DRAIN_BUDGET_NS_LOW_END : BRIDGE_DRAIN_BUDGET_NS_DESKTOP);
			} else {
				pushProceduralDisable();
			}

			// 1. Incrementally discover already-loaded vanilla chunks around camera (handles mid-session enable)
			tickLoadedChunkScanner(level, camCx, camCz, vanillaRd, lowEnd);
			tickLightRecaptureQueue(level);

			// 2. Capture budgeted queued chunks within 50% cap (zero-alloc column scan)
			tickChunkCaptures(level, lowEnd, captureDeadlineNs);

			// Refresh live AtlasIds.BLOCKS sprite UVs (O(1) reference check; auto-detects resource pack reloads)
			boolean atlasReloaded = atlasUvCache.refreshFromMinecraft(mc);

			// 3. Split state refreshes: 1-3 chunk crossings update ONLY near-vanilla skip masks (O(vanillaRd^2)),
			//    while 4-chunk crossings, teleports, or RD/atlas/shader changes run full macro/dormant/eviction scans.
			int curMeshSeq = CompiledSectionMesh.web263GlobalMeshSeq();
			boolean curShaderTagged = ShaderBlockIds.active;
			int curShaderBlockVer = ShaderBlockIds.version;
			boolean shaderStateChanged = (curShaderTagged != lastShaderTagged) || (curShaderBlockVer != lastShaderBlockVersion);
			boolean configChanged = atlasReloaded
				|| shaderStateChanged
				|| (vanillaRd != lastVanillaRd)
				|| (lodDist != lastLodDist);
			boolean camMoved = (camCx != lastCamChunkX) || (camCz != lastCamChunkZ);
			boolean fullRefreshDue = configChanged
				|| lastFullRefreshCamX == Integer.MIN_VALUE
				|| Math.abs(camCx - lastFullRefreshCamX) >= 4
				|| Math.abs(camCz - lastFullRefreshCamZ) >= 4;
			if (fullRefreshDue) {
				final int prevLodDist = lastLodDist;
				lastCamChunkX = camCx;
				lastCamChunkZ = camCz;
				lastFullRefreshCamX = camCx;
				lastFullRefreshCamZ = camCz;
				lastVanillaRd = vanillaRd;
				lastLodDist = lodDist;
				lastVanillaMeshSeq = curMeshSeq;
				lastNearMaskRefreshFrame = frameIndex;
				lastShaderTagged = curShaderTagged;
				lastShaderBlockVersion = curShaderBlockVer;
				if (prevLodDist > 0 && lodDist > prevLodDist) {
					restoreCachedRegionsInRange(camCx, camCz, lodDist);
				}
				refreshRegionStates(level, camCx, camCz, vanillaRd, lodDist, lowEnd, curShaderTagged, curShaderBlockVer);
			} else if (camMoved) {
				lastCamChunkX = camCx;
				lastCamChunkZ = camCz;
				lastVanillaMeshSeq = curMeshSeq;
				lastNearMaskRefreshFrame = frameIndex;
				refreshNearVanillaMasks(level, camCx, camCz, vanillaRd);
			} else if (curMeshSeq != lastVanillaMeshSeq && (frameIndex - lastNearMaskRefreshFrame) >= 4) {
				lastVanillaMeshSeq = curMeshSeq;
				lastNearMaskRefreshFrame = frameIndex;
				refreshNearVanillaMasks(level, camCx, camCz, vanillaRd);
			}

			// 4. Check disk-I/O starvation escape hatch: if disk loads/saves have been starved >= 15 frames
			// on a slow CPU, dedicate this frame to disk I/O (skipping meshing) so storage never starves
			// and cache eviction never thrashes.
			boolean cacheOverLimit = chunkCache.size() > maxCachedChunks(lowEnd, lodDist);
			boolean diskWorkPending = storage.hasPendingDiskWork(camCx, camCz, lodDist, lowEnd, cacheOverLimit);
			boolean forceDiskIoFrame = shouldForceDiskIoFrame(diskWorkPending, diskIoStarvedFrames);

			if (lodActiveBeyondVanilla && !forceDiskIoFrame) {
				// Rebuild budgeted nearest dirty regions within hard frame time cap
				tickRegionMeshing(level, camCx, camCz, vanillaRd, lodDist, nowMillis, lowEnd, workDeadlineNs);
			}

			// 5. Load 1 nearest offline region / periodically flush 1 dirty region
			boolean allowDiskIo = forceDiskIoFrame || ((System.nanoTime() - workStartNs) < DISK_IO_BUDGET_CUTOFF_NS);
			if (allowDiskIo || !diskWorkPending) {
				diskIoStarvedFrames = 0;
			} else {
				diskIoStarvedFrames++;
			}
			storage.tickFrame(camCx, camCz, lodDist, chunkCache, frameIndex, lowEnd, allowDiskIo, cacheOverLimit, ON_DISK_CHUNK_RESTORED);

			// 6. Keep chunk cache strictly bounded in memory
			evictFarthestChunksIfOverLimit(camCx, camCz, lodDist, lowEnd, allowDiskIo);

			// 7. Frustum cull, sort, and stage UBOs (render 0 extra chunks when slider <= effective vanilla RD)
			if (lodActiveBeyondVanilla) {
				renderer.prepareDrawList(cameraState, viewRot, proj, nonEmptyRegions, nonEmptyRegionCount, lodDist, nowMillis, lowEnd, atlasUvCache);
			} else {
				renderer.clearPreparedFrame();
			}
		} catch (Throwable t) {
			recordError("prepareFrame", t);
		}
	}

	static boolean shouldForceDiskIoFrame(final boolean diskWorkPending, final int starvedFrames) {
		return diskWorkPending && starvedFrames >= DISK_IO_STARVATION_FRAMES;
	}

	/**
	 * Draws prepared LOD opaque terrain inside the active main {@link RenderPass} (right after
	 * {@code executeSolid} and BEFORE {@code ShaderPacks.beforeTranslucent()} so shaderpacks see
	 * LOD opaque depth in {@code depthtex1} and run {@code deferred*} lighting on distant hills).
	 * Restores default uniforms before returning. Zero overhead when disabled.
	 */
	public static void renderOpaque(final @Nullable RenderPass renderPass) {
		if (!enabled || renderPass == null || renderer == null) {
			return;
		}
		try {
			renderer.drawPreparedOpaque(renderPass);
		} catch (Throwable t) {
			recordError("renderOpaque", t);
		}
	}

	/**
	 * Draws prepared LOD translucent water inside the translucent pass (AFTER
	 * {@code ShaderPacks.beforeTranslucent()} and BEFORE vanilla translucent terrain &amp; clouds/weather
	 * so shaderpacks shade distant water via {@code gbuffers_water} with exact {@code depthtex1}
	 * seabed depth). Restores default uniforms before returning. Zero overhead when disabled.
	 */
	public static void renderWater(final @Nullable RenderPass renderPass) {
		if (!enabled || renderPass == null || renderer == null) {
			return;
		}
		try {
			renderer.drawPreparedWater(renderPass);
		} catch (Throwable t) {
			recordError("renderWater", t);
		}
	}

	/**
	 * Backwards-compatible combined render entry point drawing both LOD opaque terrain and
	 * translucent water inside an active {@link RenderPass}. Zero overhead when disabled.
	 */
	public static void render(final @Nullable RenderPass renderPass) {
		if (!enabled || renderPass == null || renderer == null) {
			return;
		}
		try {
			renderer.drawPrepared(renderPass);
		} catch (Throwable t) {
			recordError("render", t);
		}
	}

	/**
	 * Standalone 3-arg render entry point for callers invoking LOD outside an active
	 * {@link RenderPass}. Zero overhead when disabled.
	 */
	public static void render(
		final @Nullable CameraRenderState cameraState,
		final @Nullable Matrix4fc viewRot,
		final @Nullable Matrix4fc proj
	) {
		if (!enabled) {
			return;
		}
		prepareFrame(cameraState, viewRot, proj);
		if (renderer != null) {
			try {
				renderer.drawStandalone();
			} catch (Throwable t) {
				recordError("renderStandalone", t);
			}
		}
	}

	// ---- Internal Engine Implementation ----

	private static void ensureInitialized() {
		if (chunkCache == null) {
			chunkCache = new Long2ObjectOpenHashMap<>(1024);
		}
		if (regionMeshes == null) {
			regionMeshes = new Long2ObjectOpenHashMap<>(256);
		}
		if (macroRegionMeshes == null) {
			macroRegionMeshes = new Long2ObjectOpenHashMap<>(256);
		}
		if (dormantRegionKeys == null) {
			dormantRegionKeys = new LongOpenHashSet(256);
		}
		if (dormantMacroKeys == null) {
			dormantMacroKeys = new LongOpenHashSet(256);
		}
		if (captureQueue == null) {
			captureQueue = new LongArrayFIFOQueue(256);
		}
		if (captureQueueSet == null) {
			captureQueueSet = new LongOpenHashSet(256);
		}
		if (lightRecaptureQueue == null) {
			lightRecaptureQueue = new LongArrayFIFOQueue(64);
		}
		if (lightRecaptureSet == null) {
			lightRecaptureSet = new LongOpenHashSet(64);
		}
		if (storage == null) {
			storage = new WebLodStorage();
		}
		if (mesher == null) {
			mesher = new WebLodMesher();
		}
		if (renderer == null) {
			renderer = new WebLodRenderer();
		}
		if (atlasUvCache == null) {
			atlasUvCache = new WebLodMaterials.AtlasUvCache();
		}
		if (scratchPos == null) {
			scratchPos = new BlockPos.MutableBlockPos();
		}
		if (scratchLightPos == null) {
			scratchLightPos = new BlockPos.MutableBlockPos();
		}
	}

	private static void shutdownSession(final boolean flushStorage) {
		if (flushStorage && storage != null && chunkCache != null) {
			storage.closeWorld(chunkCache);
		}
		if (regionMeshes != null) {
			ObjectIterator<WebLodMesher.LodRegionMesh> it = regionMeshes.values().iterator();
			while (it.hasNext()) {
				it.next().close();
			}
			regionMeshes.clear();
		}
		if (macroRegionMeshes != null) {
			ObjectIterator<WebLodMesher.LodRegionMesh> it = macroRegionMeshes.values().iterator();
			while (it.hasNext()) {
				it.next().close();
			}
			macroRegionMeshes.clear();
		}
		if (mesher != null) {
			mesher.closeArena();
		}
		if (dormantRegionKeys != null) {
			dormantRegionKeys.clear();
		}
		if (dormantMacroKeys != null) {
			dormantMacroKeys.clear();
		}
		clearRegionLists();
		Arrays.fill(solidTintState64, null);
		if (chunkCache != null) {
			chunkCache.clear();
		}
		if (captureQueue != null) {
			captureQueue.clear();
		}
		if (captureQueueSet != null) {
			captureQueueSet.clear();
		}
		if (lightRecaptureQueue != null) {
			lightRecaptureQueue.clear();
		}
		if (lightRecaptureSet != null) {
			lightRecaptureSet.clear();
		}
		if (renderer != null) {
			renderer.close();
		}
		if (atlasUvCache != null) {
			atlasUvCache.clear();
		}
		if (blockChangeHookInstalled) {
			blockChangeHookInstalled = false;
			net.minecraft.client.web.mods.WebMods.syncBlockChangeHook();
		}
		activeLevel = null;
		activeSessionKey = "";
		activeDimKey = "";
		sessionEpoch++;
		lastCamChunkX = Integer.MIN_VALUE;
		lastCamChunkZ = Integer.MIN_VALUE;
		lastFullRefreshCamX = Integer.MIN_VALUE;
		lastFullRefreshCamZ = Integer.MIN_VALUE;
		lastVanillaRd = -1;
		lastLodDist = -1;
		lastVanillaMeshSeq = Integer.MIN_VALUE;
		lastNearMaskRefreshFrame = -100;
		lastShaderTagged = false;
		lastShaderBlockVersion = -1;
		emergencyUnloadCapturesThisFrame = 0;
		emergencyUnloadNanosThisFrame = 0L;
		resetLoadedChunkScan();
		WebWorkerLodBridge.clearPendingBatches();
		pushProceduralDisable();
	}

	private static String buildSessionKey(
		final String worldKey,
		final String dimKey,
		final boolean hasSeed,
		final long seedFingerprint
	) {
		if (hasSeed) {
			return worldKey + "|" + dimKey + "|" + Long.toHexString(seedFingerprint);
		}
		return worldKey + "|" + dimKey;
	}

	private static void syncWorldSession(final ClientLevel level) {
		String worldKey = resolveWorldKey(Minecraft.getInstance());
		String dimKey = resolveDimensionKey(level);
		boolean hasSeed = false;
		long seedFingerprint = 0L;
		try {
			BiomeManager bm = level.getBiomeManager();
			if (bm != null) {
				seedFingerprint = bm.web263BiomeZoomSeed();
				hasSeed = true;
			}
		} catch (Throwable ignored) {
		}
		String sessionKey = buildSessionKey(worldKey, dimKey, hasSeed, seedFingerprint);
		if (level == activeLevel && sessionKey.equals(activeSessionKey)) {
			return;
		}
		if (!activeSessionKey.isEmpty() || activeLevel != null) {
			// Flush & clear previous world/dimension before opening the new one
			if (storage != null && chunkCache != null) {
				storage.closeWorld(chunkCache);
			}
			if (regionMeshes != null) {
				ObjectIterator<WebLodMesher.LodRegionMesh> it = regionMeshes.values().iterator();
				while (it.hasNext()) {
					it.next().close();
				}
				regionMeshes.clear();
			}
			if (macroRegionMeshes != null) {
				ObjectIterator<WebLodMesher.LodRegionMesh> it = macroRegionMeshes.values().iterator();
				while (it.hasNext()) {
					it.next().close();
				}
				macroRegionMeshes.clear();
			}
			if (mesher != null) {
				mesher.closeArena();
			}
			if (dormantRegionKeys != null) {
				dormantRegionKeys.clear();
			}
			if (dormantMacroKeys != null) {
				dormantMacroKeys.clear();
			}
			clearRegionLists();
			Arrays.fill(solidTintState64, null);
			if (chunkCache != null) {
				chunkCache.clear();
			}
			if (captureQueue != null) {
				captureQueue.clear();
			}
			if (captureQueueSet != null) {
				captureQueueSet.clear();
			}
			if (lightRecaptureQueue != null) {
				lightRecaptureQueue.clear();
			}
			if (lightRecaptureSet != null) {
				lightRecaptureSet.clear();
			}
			if (renderer != null) {
				renderer.clearPreparedFrame();
			}
			WebWorkerLodBridge.clearPendingBatches();
			pushProceduralDisable();
		}
		activeLevel = level;
		blockChangeHookInstalled = true;
		net.minecraft.client.web.mods.WebMods.syncBlockChangeHook();
		activeSessionKey = sessionKey;
		activeDimKey = dimKey;
		sessionEpoch++;
		lastReqSent = false;
		lastCamChunkX = Integer.MIN_VALUE;
		lastCamChunkZ = Integer.MIN_VALUE;
		lastFullRefreshCamX = Integer.MIN_VALUE;
		lastFullRefreshCamZ = Integer.MIN_VALUE;
		lastVanillaRd = -1;
		lastLodDist = -1;
		lastVanillaMeshSeq = Integer.MIN_VALUE;
		lastNearMaskRefreshFrame = -100;
		lastShaderTagged = false;
		lastShaderBlockVersion = -1;
		emergencyUnloadCapturesThisFrame = 0;
		emergencyUnloadNanosThisFrame = 0L;
		resetLoadedChunkScan();
		storage.openWorld(worldKey, dimKey, hasSeed, seedFingerprint);
	}

	private static void resetLoadedChunkScan() {
		scanCursor = 0;
		scanCenterCx = Integer.MIN_VALUE;
		scanCenterCz = Integer.MIN_VALUE;
		refreshCursor = 0;
		diskIoStarvedFrames = 0;
		lastEmergencyFlushFrame = -DISK_IO_STARVATION_FRAMES;
	}

	private static void tickLoadedChunkScanner(
		final ClientLevel level,
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final boolean lowEnd
	) {
		int radius = Math.min(32, Math.max(2, vanillaRd));
		int side = radius * 2 + 1;
		int totalSlots = side * side;
		int maxDistSq = (radius + 1) * (radius + 1);
		if (Math.abs(camCx - scanCenterCx) >= 2 || Math.abs(camCz - scanCenterCz) >= 2) {
			scanCenterCx = camCx;
			scanCenterCz = camCz;
			scanCursor = 0;
		}
		if (scanCursor < totalSlots) {
			final int maxScanSlots = lowEnd ? MAX_SCAN_SLOTS_LOW_END : MAX_SCAN_SLOTS_DESKTOP;
			int checked = 0;
			while (scanCursor < totalSlots && checked < maxScanSlots) {
				int idx = scanCursor++;
				int dx = (idx % side) - radius;
				int dz = (idx / side) - radius;
				if (dx * dx + dz * dz > maxDistSq) {
					continue;
				}
				int cx = scanCenterCx + dx;
				int cz = scanCenterCz + dz;
				long key = ChunkPos.pack(cx, cz);
				WebLodChunkData existing = chunkCache.get(key);
				if ((existing == null || existing.capturedAtFrame == 0) && !captureQueueSet.contains(key)) {
					LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
					if (chunk != null && !chunk.isEmpty()) {
						enqueueChunkCapture(cx, cz);
					}
				}
				checked++;
			}
			return;
		}

		// Steady-state lazy nearby refresh: silently pick up player builds/mining without hitching
		final int recaptureInterval = lowEnd ? RECAPTURE_INTERVAL_LOW_END : RECAPTURE_INTERVAL_DESKTOP;
		if ((frameIndex % recaptureInterval) != 0 || !captureQueue.isEmpty()) {
			return;
		}
		final int recaptureAge = lowEnd ? RECAPTURE_AGE_LOW_END : RECAPTURE_AGE_DESKTOP;
		int nearRad = Math.min(6, radius);
		int nearSide = nearRad * 2 + 1;
		int nearTotal = nearSide * nearSide;
		for (int step = 0; step < 8; step++) {
			int idx = refreshCursor % nearTotal;
			refreshCursor = (idx + 1) % nearTotal;
			int dx = (idx % nearSide) - nearRad;
			int dz = (idx / nearSide) - nearRad;
			int cx = camCx + dx;
			int cz = camCz + dz;
			long key = ChunkPos.pack(cx, cz);
			WebLodChunkData existing = chunkCache.get(key);
			if (existing != null && (frameIndex - existing.capturedAtFrame) >= recaptureAge) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
				if (chunk != null && !chunk.isEmpty()) {
					enqueueChunkCapture(cx, cz);
					return;
				}
			}
		}
	}

	private static void enqueueChunkCapture(final int cx, final int cz) {
		if (captureQueue == null || captureQueueSet == null) {
			return;
		}
		long key = ChunkPos.pack(cx, cz);
		if (captureQueueSet.contains(key)) {
			return;
		}
		if (captureQueue.size() >= MAX_CAPTURE_QUEUE) {
			long dropped = captureQueue.dequeueLong();
			captureQueueSet.remove(dropped);
		}
		captureQueue.enqueue(key);
		captureQueueSet.add(key);
	}

	private static void enqueueLightRecapture(final long key) {
		if (lightRecaptureQueue == null || lightRecaptureSet == null || lightRecaptureSet.contains(key)) {
			return;
		}
		if (lightRecaptureQueue.size() >= 512) {
			long dropped = lightRecaptureQueue.dequeueLong();
			lightRecaptureSet.remove(dropped);
		}
		lightRecaptureQueue.enqueue(key);
		lightRecaptureSet.add(key);
	}

	private static void tickLightRecaptureQueue(final ClientLevel level) {
		if (lightRecaptureQueue == null || lightRecaptureQueue.isEmpty() || chunkCache == null) {
			return;
		}
		int checked = 0;
		int queued = 0;
		int maxCheck = Math.min(8, lightRecaptureQueue.size());
		while (checked < maxCheck && queued < 2 && !lightRecaptureQueue.isEmpty()) {
			long key = lightRecaptureQueue.firstLong();
			WebLodChunkData data = chunkCache.get(key);
			if (data == null || !data.needsLightRecapture || data.isProcedural) {
				lightRecaptureQueue.dequeueLong();
				lightRecaptureSet.remove(key);
				checked++;
				continue;
			}
			if ((frameIndex - data.capturedAtFrame) < LIGHT_RECAPTURE_DELAY_FRAMES) {
				break; // FIFO ordered by capture time: remaining entries are even newer
			}
			lightRecaptureQueue.dequeueLong();
			lightRecaptureSet.remove(key);
			checked++;
			int cx = ChunkPos.getX(key);
			int cz = ChunkPos.getZ(key);
			LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
			if (chunk != null && !chunk.isEmpty()) {
				data.lightRecaptured = true;
				data.needsLightRecapture = false;
				enqueueChunkCapture(cx, cz);
				queued++;
			}
		}
	}

	private static void tickChunkCaptures(final ClientLevel level, final boolean lowEnd, final long workDeadlineNs) {
		if (captureQueue == null || captureQueue.isEmpty()) {
			return;
		}
		final int budget = maxCapturesPerFrame(lowEnd, captureQueue.size());
		final int maxWaterDepthScan = lowEnd ? MAX_WATER_DEPTH_SCAN_LOW_END : MAX_WATER_DEPTH_SCAN_DESKTOP;
		int captured = 0;
		int attempts = 0;
		int maxAttempts = budget * 3;
		while (!captureQueue.isEmpty() && captured < budget && attempts < maxAttempts) {
			if (captured > 0 && System.nanoTime() >= workDeadlineNs) {
				break;
			}
			attempts++;
			long key = captureQueue.dequeueLong();
			captureQueueSet.remove(key);
			int cx = ChunkPos.getX(key);
			int cz = ChunkPos.getZ(key);
			LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
			if (chunk == null || chunk.isEmpty()) {
				continue;
			}
			if (captureChunk(level, chunk, cx, cz, key, maxWaterDepthScan)) {
				captured++;
			}
		}
	}

	/**
	 * Extracts the 16x16 solid surface + water-depth column summary from a loaded {@link LevelChunk}
	 * with zero allocations in the inner 16x16 loop.
	 */
	private static boolean captureChunk(
		final ClientLevel level,
		final LevelChunk chunk,
		final int cx,
		final int cz,
		final long chunkKey,
		final int maxWaterDepthScan
	) {
		final int minY = level.getMinY();
		final int maxY = level.getMaxY();
		final int minSectionY = level.getMinSectionY();
		final LevelChunkSection[] sections = chunk.getSections();
		final int sectionCount = sections != null ? sections.length : 0;
		if (sectionCount == 0) {
			return false;
		}

		int highestNonEmptyTopY = minY - 1;
		for (int s = sectionCount - 1; s >= 0; s--) {
			LevelChunkSection sec = sections[s];
			if (sec != null && !sec.hasOnlyAir()) {
				highestNonEmptyTopY = Math.min(maxY, ((minSectionY + s) << 4) + 15);
				break;
			}
		}
		if (highestNonEmptyTopY < minY) {
			return false;
		}

		final boolean hasCeiling = level.dimensionType() != null && level.dimensionType().hasCeiling();
		// Ensure vanilla heightmaps are primed before reading
		Heightmap worldSurface = null;
		Heightmap motionBlocking = null;
		if (!hasCeiling) {
			chunk.getHeight(Heightmap.Types.WORLD_SURFACE, 0, 0);
			chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, 0, 0);
			worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
			motionBlocking = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING);
		}

		Minecraft mc = Minecraft.getInstance();
		BlockColors blockColors = mc != null ? mc.getBlockColors() : null;
		LevelLightEngine lightEngine = level.getLightEngine();
		LayerLightEventListener blockLightListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.BLOCK) : null;
		LayerLightEventListener skyLightListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.SKY) : null;

		WebLodChunkData data = chunkCache.get(chunkKey);
		if (data == null) {
			data = new WebLodChunkData(cx, cz);
			chunkCache.put(chunkKey, data);
		}
		data.ensureBaseArrays();
		data.clearSaved3x3Source();
		data.isProcedural = false;
		data.proceduralGridN = 0;
		data.dirtyModified = false;
		data.lastAccessFrame = frameIndex;
		data.capturedAtFrame = frameIndex;

		final short[] solidY = data.solidY;
		final int[] solidCL = data.solidColorLight;
		final byte[] solidMat = data.solidMat;
		Arrays.fill(solidY, WebLodChunkData.EMPTY_Y);
		Arrays.fill(solidMat, WebLodMaterials.MAT_NONE);
		if (data.waterY != null) {
			Arrays.fill(data.waterY, WebLodChunkData.EMPTY_Y);
		}
		if (data.mip0Spans != null) {
			data.mip0Spans.reset(true);
		}

		// Precompute per-section all-air and all-solid flags once per chunk so Pass 2 skips
		// entire 16-block vertical bands of uniform air or solid rock in O(1)!
		if (secAllAirScratch.length < sectionCount) {
			secAllAirScratch = new boolean[sectionCount];
			secAllSolidScratch = new boolean[sectionCount];
		}
		final boolean[] secAllAir = secAllAirScratch;
		final boolean[] secAllSolid = secAllSolidScratch;
		for (int s = 0; s < sectionCount; s++) {
			LevelChunkSection sec = sections[s];
			if (sec == null || sec.hasOnlyAir()) {
				secAllAir[s] = true;
				secAllSolid[s] = false;
			} else {
				secAllAir[s] = false;
				secAllSolid[s] = (sec.sentNonEmptyBlockCount() == 4096)
					&& !sec.hasFluid()
					&& !sec.maybeHas(PRED_NON_SOLID_RENDER);
			}
		}

		final BlockPos.MutableBlockPos pos = scratchPos;
		final BlockPos.MutableBlockPos lightPos = scratchLightPos;
		final int baseX = cx << 4;
		final int baseZ = cz << 4;
		final int defaultSky = hasCeiling ? 0 : 15;
		boolean chunkHasWater = false;
		boolean chunkHasOverhangs = false;
		int solidColCount = 0;
		int litSkyColCount = 0;
		int chunkMinSurfaceY = maxY;
		// Per-chunk last-state caches (skip ~85% of BlockColors/Tag/classifyBlockState/isSolidTerrainBlock lookups)
		BlockState lastSolidTerrainState = null;
		MapColor lastSolidTerrainMapColor = MapColor.NONE;
		BlockState lastInnerSolidState = null;
		BlockState lastSubSolidState = null;
		MapColor lastSubSolidMapColor = MapColor.NONE;
		byte lastSubSolidMat = WebLodMaterials.MAT_NONE;
		BlockState lastTintState = null;
		BlockTintSource lastTintSource = null;
		boolean lastTintIsGrass = false;
		boolean lastTintIsLeaves = false;
		byte lastSolidMat = WebLodMaterials.MAT_NONE;

		int tintEpoch = ++captureTintEpoch;
		if (tintEpoch == 0) {
			Arrays.fill(waterTintGen64, 0);
			Arrays.fill(solidTintGen64, 0);
			tintEpoch = 1;
			captureTintEpoch = 1;
		}

		// Pass 1: capture top solid + top water surface for all 256 columns and measure chunkMinSurfaceY
		for (int lz = 0; lz < 16; lz++) {
			final int wz = baseZ | lz;
			final int rowOff = lz << 4;
			final int qRow = (lz >> 1) << 3;
			for (int lx = 0; lx < 16; lx++) {
				final int wx = baseX | lx;
				final int colIdx = rowOff | lx;
				final int qIdx = qRow | (lx >> 1);
				colIsCanopyScratch[colIdx] = false;

				int startY;
				if (hasCeiling) {
					// Nether / ceiling dimensions: descend past roof bedrock into the open cavern
					startY = Math.min(highestNonEmptyTopY, minY + 120);
					boolean foundAir = false;
					while (startY >= minY) {
						int secIdx = (startY >> 4) - minSectionY;
						if (secIdx < 0 || secIdx >= sectionCount) {
							startY = ((startY >> 4) << 4) - 1;
							continue;
						}
						if (secAllAir[secIdx]) {
							foundAir = true;
							startY = ((startY >> 4) << 4) - 1;
							break;
						}
						BlockState st = sections[secIdx].getBlockState(lx, startY & 15, lz);
						if (st.isAir()) {
							foundAir = true;
							break;
						}
						startY--;
					}
					if (!foundAir) {
						startY = Math.min(highestNonEmptyTopY, minY + 64);
					}
				} else {
					startY = Math.max(
						worldSurface.getFirstAvailable(lx, lz) - 1,
						motionBlocking.getFirstAvailable(lx, lz) - 1
					);
					if (startY < minY || startY > highestNonEmptyTopY) {
						startY = highestNonEmptyTopY;
					}
				}

				int foundSolidY = WebLodChunkData.EMPTY_Y;
				BlockState foundSolidState = null;
				MapColor foundSolidMapColor = MapColor.NONE;
				boolean foundLava = false;

				int foundWaterY = WebLodChunkData.EMPTY_Y;
				boolean foundWaterIsSource = false;
				boolean skippingFallingWater = false;
				int waterScanLimitY = minY;
				boolean sawSnowLayer = false;

				int y = startY;
				while (y >= minY) {
					int secIdx = (y >> 4) - minSectionY;
					if (secIdx < 0 || secIdx >= sectionCount || secAllAir[secIdx]) {
						y = ((y >> 4) << 4) - 1;
						continue;
					}
					BlockState st = sections[secIdx].getBlockState(lx, y & 15, lz);
					if (!st.isAir()) {
						FluidState fs = st.getFluidState();
						boolean isFluid = fs != null && !fs.isEmpty();
						if (isFluid) {
							Fluid ft = fs.getType();
							if (ft == Fluids.WATER || ft == Fluids.FLOWING_WATER) {
								boolean isSrc = fs.isSource();
								if (skippingFallingWater) {
									if (!isSrc) {
										y--;
										continue;
									}
									skippingFallingWater = false;
								}
								if (foundWaterY == WebLodChunkData.EMPTY_Y) {
									foundWaterY = y;
									foundWaterIsSource = isSrc;
									waterScanLimitY = isSrc
										? Math.max(minY, y - maxWaterDepthScan)
										: Math.max(minY, y - 4);
								}
								if (y <= waterScanLimitY) {
									if (foundWaterIsSource) {
										foundSolidY = y;
										foundSolidMapColor = MapColor.STONE;
										break;
									} else {
										// Hanging FLOWING_WATER waterfall with no solid bed within 4 blocks:
										// clear hovering water and keep descending to true terrain below!
										foundWaterY = WebLodChunkData.EMPTY_Y;
										foundWaterIsSource = false;
										skippingFallingWater = true;
										y--;
										continue;
									}
								}
								y--;
								continue;
							}
							if (ft == Fluids.LAVA || ft == Fluids.FLOWING_LAVA) {
								foundSolidY = y;
								foundSolidState = st;
								foundLava = true;
								break;
							}
						}

						pos.set(wx, y, wz);
						if (st.is(Blocks.SNOW) && !st.isCollisionShapeFullBlock(level, pos)) {
							if (foundWaterY == WebLodChunkData.EMPTY_Y) {
								sawSnowLayer = true;
							}
							y--;
							continue;
						}
						if (st == lastSolidTerrainState) {
							foundSolidY = y;
							foundSolidState = st;
							foundSolidMapColor = lastSolidTerrainMapColor;
							break;
						}
						if (!isSolidTerrainBlock(level, st, pos)) {
							y--;
							continue;
						}

						MapColor mcCol = st.getMapColor(level, pos);
						if (mcCol != null && mcCol != MapColor.NONE) {
							lastSolidTerrainState = st;
							lastSolidTerrainMapColor = mcCol;
							foundSolidY = y;
							foundSolidState = st;
							foundSolidMapColor = mcCol;
							break;
						}
					}
					y--;
				}

				final boolean topIsDry = (foundWaterY == WebLodChunkData.EMPTY_Y);
				if (foundSolidState != null && isCanopyBlock(foundSolidState)) {
					colIsCanopyScratch[colIdx] = true;
				}

				if (foundWaterY != WebLodChunkData.EMPTY_Y) {
					chunkHasWater = true;
					data.ensureWaterArrays();
					int wRgb = sampleWaterRgbCached(chunk, lx, foundWaterY, lz, qIdx, tintEpoch);
					int wLightY = Math.min(maxY, foundWaterY + 1);
					lightPos.set(wx, wLightY, wz);
					int wBlk = blockLightListener != null ? (blockLightListener.getLightValue(lightPos) & 0xF) : 0;
					int wSky = skyLightListener != null ? (skyLightListener.getLightValue(lightPos) & 0xF) : defaultSky;
					data.waterY[colIdx] = (short) foundWaterY;
					data.waterColorLight[colIdx] = WebLodChunkData.packColorLight(wRgb, wBlk, wSky);
				}

				if (foundSolidY != WebLodChunkData.EMPTY_Y) {
					if (foundSolidY < chunkMinSurfaceY) {
						chunkMinSurfaceY = foundSolidY;
					}
					int rgb;
					int sBlk;
					int sSky;
					byte mat;
					if (foundLava) {
						rgb = LAVA_RGB;
						sBlk = 15;
						sSky = defaultSky;
						mat = WebLodMaterials.MAT_LAVA;
					} else if (foundSolidState == null) {
						rgb = foundSolidMapColor.col & 0xFFFFFF;
						sBlk = 0;
						sSky = Math.max(0, defaultSky - 4);
						mat = WebLodMaterials.MAT_STONE;
					} else {
						if (foundSolidState != lastTintState) {
							lastTintState = foundSolidState;
							lastTintSource = blockColors != null ? blockColors.getTintSource(foundSolidState, 0) : null;
							lastTintIsGrass = foundSolidState.is(BlockTags.GRASS_BLOCKS);
							lastTintIsLeaves = foundSolidState.is(BlockTags.LEAVES);
							lastSolidMat = WebLodMaterials.classifyBlockState(foundSolidState);
						}
						if (sawSnowLayer && topIsDry) {
							if (lastTintIsLeaves) {
								if (solidTintGen64[qIdx] == tintEpoch && solidTintState64[qIdx] == foundSolidState) {
									rgb = solidTintRgb64[qIdx];
								} else {
									pos.set(wx, foundSolidY, wz);
									rgb = resolveSurfaceColor(level, foundSolidState, foundSolidMapColor, pos,
										lastTintSource, false, true);
									solidTintGen64[qIdx] = tintEpoch;
									solidTintState64[qIdx] = foundSolidState;
									solidTintRgb64[qIdx] = rgb;
								}
								mat = WebLodMaterials.MAT_SNOWY_LEAVES;
							} else if (isSoilForSnowyGrass(foundSolidState)) {
								rgb = MapColor.SNOW.col & 0xFFFFFF;
								mat = WebLodMaterials.MAT_SNOWY_GRASS;
							} else if (isSnowOrIceSurface(foundSolidState)) {
								rgb = MapColor.SNOW.col & 0xFFFFFF;
								mat = WebLodMaterials.MAT_SNOW;
							} else {
								rgb = MapColor.SNOW.col & 0xFFFFFF;
								mat = WebLodMaterials.MAT_SNOWY_STONE;
							}
						} else {
							if (solidTintGen64[qIdx] == tintEpoch && solidTintState64[qIdx] == foundSolidState) {
								rgb = solidTintRgb64[qIdx];
							} else {
								pos.set(wx, foundSolidY, wz);
								rgb = resolveSurfaceColor(level, foundSolidState, foundSolidMapColor, pos,
									lastTintSource, lastTintIsGrass, lastTintIsLeaves);
								solidTintGen64[qIdx] = tintEpoch;
								solidTintState64[qIdx] = foundSolidState;
								solidTintRgb64[qIdx] = rgb;
							}
							mat = lastSolidMat;
						}
						int sampleY = Math.min(maxY, foundSolidY + 1);
						lightPos.set(wx, sampleY, wz);
						sBlk = blockLightListener != null ? (blockLightListener.getLightValue(lightPos) & 0xF) : 0;
						sSky = skyLightListener != null ? (skyLightListener.getLightValue(lightPos) & 0xF) : defaultSky;
						int emit = foundSolidState.getLightEmission() & 0xF;
						if (emit > sBlk) {
							sBlk = emit;
						}
						if (!topIsDry && sSky < 4 && defaultSky > 0) {
							sSky = Math.max(sSky, 6);
						}
					}
					solidY[colIdx] = (short) foundSolidY;
					solidCL[colIdx] = WebLodChunkData.packColorLight(rgb, sBlk, sSky);
					solidMat[colIdx] = mat;
					solidColCount++;
					if (sSky > 0) {
						litSkyColCount++;
					}
				}
			}
		}

		// Pass 2: Full-depth multi-span overhang/arch/floating-island/tree scan (up to 6 spans/col)
		// using O(1) section all-air/all-solid skips, including water-topped & dark-ceiling arches.
		if (!hasCeiling && solidColCount > 0) {
			final int seaLevel = level.getSeaLevel();
			final boolean isEnd = "minecraft:the_end".equals(activeDimKey);
			final int baseScanFloorY = isEnd
				? minY
				: Math.max(minY, Math.min(seaLevel - 16, chunkMinSurfaceY - 16));
			final short[] spanTop = colSpanTopScratch;
			final short[] spanBot = colSpanBotScratch;
			final int[] spanCL = colSpanCLScratch;
			final byte[] spanMat = colSpanMatScratch;

			for (int lz = 0; lz < 16; lz++) {
				final int wz = baseZ | lz;
				final int rowOff = lz << 4;
				final int qRow = (lz >> 1) << 3;
				for (int lx = 0; lx < 16; lx++) {
					final int colIdx = rowOff | lx;
					final short topY = solidY[colIdx];
					if (topY == WebLodChunkData.EMPTY_Y || topY <= minY + 2
						|| solidMat[colIdx] == WebLodMaterials.MAT_LAVA) {
						continue;
					}
					final int wx = baseX | lx;
					final int qIdx = qRow | (lx >> 1);

					int spanCount = 1;
					spanTop[0] = topY;
					spanBot[0] = WebLodChunkData.EMPTY_Y;

					int curSpanTop = topY;
					boolean curSpanIsCanopy = colIsCanopyScratch[colIdx];
					int y = topY - 1;
					int curSecIdx = -999;
					LevelChunkSection curSec = null;

					while (y >= minY && spanCount < WebLodChunkData.MAX_SPANS_PER_COL) {
						// Descend through current solid span until finding an air/fluid/non-solid gap
						int gapTop = WebLodChunkData.EMPTY_Y;
						while (y >= minY) {
							int secIdx = (y >> 4) - minSectionY;
							if (secIdx < 0 || secIdx >= sectionCount) {
								gapTop = y;
								break;
							}
							if (secAllSolid[secIdx]) {
								int nextY = ((y >> 4) << 4) - 1;
								if (nextY < baseScanFloorY && spanCount == 1) {
									y = minY - 1;
									break;
								}
								y = nextY;
								continue;
							}
							if (y < baseScanFloorY && spanCount == 1) {
								y = minY - 1;
								break;
							}
							if (secAllAir[secIdx]) {
								gapTop = y;
								break;
							}
							if (secIdx != curSecIdx) {
								curSecIdx = secIdx;
								curSec = sections[secIdx];
							}
							BlockState ost = curSec.getBlockState(lx, y & 15, lz);
							if (ost.isAir()) {
								// Bridge 1-block air slits between multi-tier conifer leaf whorls
								if (curSpanIsCanopy && y > minY) {
									int belowY = y - 1;
									int bSecIdx = (belowY >> 4) - minSectionY;
									if (bSecIdx >= 0 && bSecIdx < sectionCount && !secAllAir[bSecIdx]
										&& sections[bSecIdx].getBlockState(lx, belowY & 15, lz).is(BlockTags.LEAVES)) {
										y--;
										continue;
									}
								}
								gapTop = y;
								break;
							}
							if (ost.isSolidRender()) {
								y--;
								continue;
							}
							if (ost == lastInnerSolidState || ost == lastSolidTerrainState) {
								y--;
								continue;
							}
							FluidState ofs = ost.getFluidState();
							if (ofs != null && !ofs.isEmpty()) {
								gapTop = y;
								break;
							}
							pos.set(wx, y, wz);
							if (isSolidTerrainBlock(level, ost, pos)) {
								lastInnerSolidState = ost;
								y--;
								continue;
							}
							gapTop = y;
							break;
						}

						if (gapTop == WebLodChunkData.EMPTY_Y) {
							break;
						}

						final int curSpanBot = gapTop + 1;
						// Scan downward through open air/water gap all the way to minY (no 96-block cap!)
						int subY = WebLodChunkData.EMPTY_Y;
						BlockState subState = null;
						MapColor subMapColor = MapColor.NONE;
						boolean subLava = false;
						boolean subSawSnow = false;
						int underWaterY = WebLodChunkData.EMPTY_Y;
						boolean underWaterIsSource = false;
						boolean skippingUnderFallingWater = false;
						int underWaterLimitY = minY;

						int cy = gapTop;
						while (cy >= minY) {
							int secIdx = (cy >> 4) - minSectionY;
							if (secIdx < 0 || secIdx >= sectionCount || secAllAir[secIdx]) {
								cy = ((cy >> 4) << 4) - 1;
								continue;
							}
							if (secIdx != curSecIdx) {
								curSecIdx = secIdx;
								curSec = sections[secIdx];
							}
							BlockState cst = curSec.getBlockState(lx, cy & 15, lz);
							if (!cst.isAir()) {
								FluidState cfs = cst.getFluidState();
								if (cfs != null && !cfs.isEmpty()) {
									Fluid cft = cfs.getType();
									if (cft == Fluids.WATER || cft == Fluids.FLOWING_WATER) {
										boolean isSrc = cfs.isSource();
										if (skippingUnderFallingWater) {
											if (!isSrc) {
												cy--;
												continue;
											}
											skippingUnderFallingWater = false;
										}
										if (underWaterY == WebLodChunkData.EMPTY_Y) {
											underWaterY = cy;
											underWaterIsSource = isSrc;
											underWaterLimitY = isSrc
												? Math.max(minY, cy - maxWaterDepthScan)
												: Math.max(minY, cy - 4);
										}
										if (cy <= underWaterLimitY) {
											if (underWaterIsSource) {
												subY = cy;
												subMapColor = MapColor.STONE;
												break;
											} else {
												underWaterY = WebLodChunkData.EMPTY_Y;
												underWaterIsSource = false;
												skippingUnderFallingWater = true;
												cy--;
												continue;
											}
										}
										cy--;
										continue;
									}
									if (cft == Fluids.LAVA || cft == Fluids.FLOWING_LAVA) {
										subY = cy;
										subState = cst;
										subLava = true;
										break;
									}
								}
								pos.set(wx, cy, wz);
								if (cst.is(Blocks.SNOW) && !cst.isCollisionShapeFullBlock(level, pos)) {
									if (underWaterY == WebLodChunkData.EMPTY_Y) {
										subSawSnow = true;
									}
									cy--;
									continue;
								}
								if (cst == lastSubSolidState) {
									subY = cy;
									subState = cst;
									subMapColor = lastSubSolidMapColor;
									break;
								}
								if (isSolidTerrainBlock(level, cst, pos)) {
									MapColor subCol = cst.getMapColor(level, pos);
									if (subCol != null && subCol != MapColor.NONE) {
										lastSubSolidState = cst;
										lastSubSolidMapColor = subCol;
										lastSubSolidMat = WebLodMaterials.classifyBlockState(cst);
										subY = cy;
										subState = cst;
										subMapColor = subCol;
										break;
									}
								}
							}
							cy--;
						}

						final int airGap = (subY != WebLodChunkData.EMPTY_Y)
							? (curSpanBot - subY - 1)
							: 4;
						if (airGap < 2) {
							// 1-block slit: coalesce back into current solid span and keep scanning down
							if (subY == WebLodChunkData.EMPTY_Y || subLava) {
								break;
							}
							y = subY - 1;
							continue;
						}

						int gapSky = defaultSky;
						if (skyLightListener != null) {
							gapSky = skyLightListener.getLightValue(lightPos.set(wx, gapTop, wz)) & 0xF;
							if (gapSky == 0 && airGap >= 3) {
								int midY = subY != WebLodChunkData.EMPTY_Y
									? ((gapTop + subY + 1) >> 1)
									: Math.max(minY, gapTop - 2);
								gapSky = skyLightListener.getLightValue(lightPos.set(wx, midY, wz)) & 0xF;
							}
						}
						final int roofThick = curSpanTop - curSpanBot + 1;
						final boolean keepGap = (gapSky > 0)
							|| (gapTop >= seaLevel - 8)
							|| (gapTop >= chunkMinSurfaceY - 8)
							|| (roofThick <= 6 && gapTop >= seaLevel - 16)
							|| (underWaterY != WebLodChunkData.EMPTY_Y)
							|| curSpanIsCanopy
							|| isEnd;
						if (!keepGap) {
							// Deep sealed underground pocket well below sea/surface level: keep current span grounded
							break;
						}

						// Close current span cleanly at curSpanBot
						spanBot[spanCount - 1] = (short) curSpanBot;

						// Record water flowing beneath an arch if column has no surface water above it
						if (underWaterY != WebLodChunkData.EMPTY_Y
							&& (data.waterY == null || data.waterY[colIdx] == WebLodChunkData.EMPTY_Y)) {
							chunkHasWater = true;
							data.ensureWaterArrays();
							int wRgb = sampleWaterRgbCached(chunk, lx, underWaterY, lz, qIdx, tintEpoch);
							int wLightY = Math.min(maxY, underWaterY + 1);
							lightPos.set(wx, wLightY, wz);
							int wBlk = blockLightListener != null ? (blockLightListener.getLightValue(lightPos) & 0xF) : 0;
							int wSky = skyLightListener != null ? (skyLightListener.getLightValue(lightPos) & 0xF) : gapSky;
							data.waterY[colIdx] = (short) underWaterY;
							data.waterColorLight[colIdx] = WebLodChunkData.packColorLight(wRgb, wBlk, wSky);
						}

						if (subY == WebLodChunkData.EMPTY_Y) {
							// Floating island over void (no lower solid floor)
							break;
						}

						// Resolve color/light/material for the newly discovered lower span
						int subRgb;
						int subBlk;
						int subSky;
						byte subMat;
						if (subLava) {
							subRgb = LAVA_RGB;
							subBlk = 15;
							subSky = 0;
							subMat = WebLodMaterials.MAT_LAVA;
						} else if (subState == null) {
							subRgb = subMapColor.col & 0xFFFFFF;
							subBlk = 0;
							subSky = Math.max(0, gapSky - 2);
							subMat = WebLodMaterials.MAT_STONE;
						} else {
							pos.set(wx, subY, wz);
							if (subSawSnow && underWaterY == WebLodChunkData.EMPTY_Y) {
								if (subState.is(BlockTags.LEAVES)) {
									BlockTintSource subTint = blockColors != null ? blockColors.getTintSource(subState, 0) : null;
									subRgb = resolveSurfaceColor(level, subState, subMapColor, pos, subTint, false, true);
									subMat = WebLodMaterials.MAT_SNOWY_LEAVES;
								} else if (isSoilForSnowyGrass(subState)) {
									subRgb = MapColor.SNOW.col & 0xFFFFFF;
									subMat = WebLodMaterials.MAT_SNOWY_GRASS;
								} else if (isSnowOrIceSurface(subState)) {
									subRgb = MapColor.SNOW.col & 0xFFFFFF;
									subMat = WebLodMaterials.MAT_SNOW;
								} else {
									subRgb = MapColor.SNOW.col & 0xFFFFFF;
									subMat = WebLodMaterials.MAT_SNOWY_STONE;
								}
							} else {
								BlockTintSource subTint = blockColors != null ? blockColors.getTintSource(subState, 0) : null;
								subRgb = resolveSurfaceColor(level, subState, subMapColor, pos,
									subTint, subState.is(BlockTags.GRASS_BLOCKS), subState.is(BlockTags.LEAVES));
								subMat = (subState == lastSubSolidState)
									? lastSubSolidMat
									: WebLodMaterials.classifyBlockState(subState);
							}
							int subLightY = Math.min(maxY, subY + 1);
							lightPos.set(wx, subLightY, wz);
							subBlk = blockLightListener != null ? (blockLightListener.getLightValue(lightPos) & 0xF) : 0;
							subSky = skyLightListener != null ? (skyLightListener.getLightValue(lightPos) & 0xF) : gapSky;
							int subEmit = subState.getLightEmission() & 0xF;
							if (subEmit > subBlk) {
								subBlk = subEmit;
							}
						}

						spanTop[spanCount] = (short) subY;
						spanBot[spanCount] = WebLodChunkData.EMPTY_Y;
						spanCL[spanCount] = WebLodChunkData.packColorLight(subRgb, subBlk, subSky);
						spanMat[spanCount] = subMat;
						spanCount++;

						if (subLava) {
							break;
						}
						curSpanTop = subY;
						curSpanIsCanopy = (subState != null && isCanopyBlock(subState));
						y = subY - 1;
					}

					if (spanBot[0] != WebLodChunkData.EMPTY_Y) {
						chunkHasOverhangs = true;
						WebLodChunkData.MipSpans spans = data.ensureMip0Spans();
						spans.solidBottomY[colIdx] = spanBot[0];
						if (spanCount > 1) {
							int startOff = spans.extraSpanCount;
							for (int k = 1; k < spanCount; k++) {
								spans.appendExtraSpan(spanTop[k], spanBot[k], spanCL[k], spanMat[k]);
							}
							spans.setExtraSpanRange(colIdx, startOff, spanCount - 1);
						}
					}
				}
			}
		}

		if (!chunkHasWater) {
			data.clearWaterArrays();
		}
		if (!chunkHasOverhangs) {
			data.clearOverhangArrays();
		}
		// Light-race self-guard: if an open-sky chunk was scanned before its ClientboundLightUpdatePacket
		// applied (all surface columns read skyLight == 0), upgrade surface skyLight to 15 immediately
		// so it never renders pitch-black and schedule a one-shot recapture once real light arrives.
		if (!hasCeiling && solidColCount > 0 && litSkyColCount == 0) {
			applyOpenSkyFallback(data);
			if (!data.lightRecaptured && skyLightListener != null) {
				data.needsLightRecapture = true;
				enqueueLightRecapture(chunkKey);
			}
		} else {
			data.needsLightRecapture = false;
			data.lightRecaptured = true;
		}
		data.recomputeBounds();
		data.dirtyForStorage = true;
		storage.markChunkDirty(cx, cz);

		ensureRegionExistsForChunk(cx, cz);
		markRegionDirtyForChunk(cx, cz, true);
		totalChunksCaptured++;
		return true;
	}

	private static int sampleWaterRgbCached(
		final LevelChunk chunk,
		final int lx,
		final int wy,
		final int lz,
		final int qIdx,
		final int tintEpoch
	) {
		if (waterTintGen64[qIdx] == tintEpoch) {
			return waterTintRgb64[qIdx];
		}
		int wRgb = DEFAULT_WATER_RGB;
		try {
			// Read directly from this chunk's own noise biome grid (zero cross-chunk BiomeManager
			// lookups, eliminating unloaded-neighbor PLAINS #3F76E4 streaks & BlockTintCache poisoning).
			Holder<Biome> bh = chunk.getNoiseBiome(lx >> 2, wy >> 2, lz >> 2);
			if (bh != null && bh.isBound()) {
				Biome b = bh.value();
				if (b != null) {
					int biomeWater = b.getWaterColor() & 0xFFFFFF;
					if (biomeWater != 0) {
						wRgb = biomeWater;
					}
				}
			}
		} catch (Throwable ignored) {
		}
		wRgb = scaleRgb256(wRgb, WATER_TEX_LUMA_256);
		waterTintGen64[qIdx] = tintEpoch;
		waterTintRgb64[qIdx] = wRgb;
		return wRgb;
	}

	private static boolean isCanopyBlock(final BlockState state) {
		return state.is(BlockTags.LEAVES)
			|| state.is(Blocks.RED_MUSHROOM_BLOCK)
			|| state.is(Blocks.BROWN_MUSHROOM_BLOCK)
			|| state.is(Blocks.NETHER_WART_BLOCK)
			|| state.is(Blocks.WARPED_WART_BLOCK);
	}

	private static boolean isSnowOrIceSurface(final BlockState state) {
		return state.is(Blocks.SNOW_BLOCK)
			|| state.is(Blocks.SNOW)
			|| state.is(Blocks.POWDER_SNOW)
			|| state.is(Blocks.ICE)
			|| state.is(Blocks.PACKED_ICE)
			|| state.is(Blocks.BLUE_ICE)
			|| state.is(Blocks.FROSTED_ICE);
	}

	private static boolean isSoilForSnowyGrass(final BlockState state) {
		return state.is(Blocks.GRASS_BLOCK)
			|| state.is(Blocks.DIRT)
			|| state.is(Blocks.COARSE_DIRT)
			|| state.is(Blocks.PODZOL)
			|| state.is(Blocks.MYCELIUM);
	}

	static int resolveIceBlockRgb(final BlockState state) {
		if (state.is(Blocks.PACKED_ICE)) {
			return 0x8DB4FA;
		}
		if (state.is(Blocks.BLUE_ICE)) {
			return 0x74A7FD;
		}
		if (state.is(Blocks.ICE) || state.is(Blocks.FROSTED_ICE)) {
			return 0x91B7FA;
		}
		return -1;
	}

	private static int resolveSurfaceColor(
		final ClientLevel level,
		final BlockState state,
		final MapColor mapColor,
		final BlockPos.MutableBlockPos pos,
		final @Nullable BlockTintSource tintSource,
		final boolean stateIsGrassTag,
		final boolean isLeaves
	) {
		// Override MapColor.ICE (0xA0A0FF lavender-purple) with authentic cyan-blue vanilla texture averages
		int iceRgb = resolveIceBlockRgb(state);
		if (iceRgb >= 0) {
			return iceRgb;
		}
		int rgb = mapColor.col & 0xFFFFFF;
		boolean isGrass = mapColor == MapColor.GRASS || stateIsGrassTag;
		boolean isPlant = mapColor == MapColor.PLANT;

		if (tintSource != null) {
			try {
				int tint = tintSource.colorInWorld(state, level, pos) & 0xFFFFFF;
				if (tint != 0 && tint != 0xFFFFFF) {
					if (isLeaves) {
						return scaleRgb256(tint, FOLIAGE_TEX_LUMA_256);
					}
					if (isGrass) {
						return scaleRgb256(tint, GRASS_TEX_LUMA_256);
					}
					if (isPlant) {
						return scaleRgb256(tint, FOLIAGE_TEX_LUMA_256);
					}
					if (rgb != 0) {
						int r = (((rgb >> 16) & 0xFF) * ((tint >> 16) & 0xFF)) / 255;
						int g = (((rgb >> 8) & 0xFF) * ((tint >> 8) & 0xFF)) / 255;
						int b = ((rgb & 0xFF) * (tint & 0xFF)) / 255;
						return (r << 16) | (g << 8) | b;
					}
				}
			} catch (Throwable ignored) {
			}
		} else if (isGrass) {
			try {
				int grassBiome = BiomeColors.getAverageGrassColor(level, pos) & 0xFFFFFF;
				if (grassBiome != 0) {
					return scaleRgb256(grassBiome, GRASS_TEX_LUMA_256);
				}
			} catch (Throwable ignored) {
			}
		}
		return rgb;
	}

	/**
	 * Returns {@code true} only for solid terrain and architectural blocks, filtering out non-terrain
	 * decorations (plants, flowers, cacti, cactus_flower, dead_bush, dry_grass, bamboo, sugar_cane,
	 * vines, fences, walls, signs, torches, carpets, rails, etc.) so single-block flora never become
	 * opaque vertical LOD pillars.
	 */
	static boolean isSolidTerrainBlock(final ClientLevel level, final BlockState state, final BlockPos pos) {
		if (state.isCollisionShapeFullBlock(level, pos)) {
			return true;
		}
		return state.is(BlockTags.LEAVES)
			|| state.is(Blocks.DIRT_PATH)
			|| state.is(Blocks.FARMLAND)
			|| state.is(Blocks.SOUL_SAND)
			|| state.is(Blocks.MUD)
			|| state.is(Blocks.POWDER_SNOW)
			|| state.is(BlockTags.SLABS)
			|| state.is(BlockTags.STAIRS);
	}

	static int blendRgb256(final int baseRgb, final int topRgb, final int topWeight256) {
		int w = Math.max(0, Math.min(256, topWeight256));
		int inv = 256 - w;
		int r = ((((baseRgb >> 16) & 0xFF) * inv) + (((topRgb >> 16) & 0xFF) * w)) >> 8;
		int g = ((((baseRgb >> 8) & 0xFF) * inv) + (((topRgb >> 8) & 0xFF) * w)) >> 8;
		int b = (((baseRgb & 0xFF) * inv) + ((topRgb & 0xFF) * w)) >> 8;
		return (r << 16) | (g << 8) | b;
	}

	static int scaleRgb256(final int rgb, final int scale256) {
		int r = Math.min(255, (((rgb >> 16) & 0xFF) * scale256) >> 8);
		int g = Math.min(255, (((rgb >> 8) & 0xFF) * scale256) >> 8);
		int b = Math.min(255, ((rgb & 0xFF) * scale256) >> 8);
		return (r << 16) | (g << 8) | b;
	}

	private static void addDirtyRegion(final WebLodMesher.LodRegionMesh reg) {
		reg.dirty = true;
		if (reg.dirtyListIdx >= 0) {
			return;
		}
		reg.dirtySinceFrame = frameIndex;
		if (dirtyRegionCount >= dirtyRegions.length) {
			dirtyRegions = Arrays.copyOf(dirtyRegions, dirtyRegions.length << 1);
		}
		reg.dirtyListIdx = dirtyRegionCount;
		dirtyRegions[dirtyRegionCount++] = reg;
	}

	private static void removeDirtyRegion(final WebLodMesher.LodRegionMesh reg) {
		reg.dirty = false;
		int idx = reg.dirtyListIdx;
		if (idx < 0) {
			return;
		}
		int last = --dirtyRegionCount;
		if (idx != last) {
			WebLodMesher.LodRegionMesh swapped = dirtyRegions[last];
			dirtyRegions[idx] = swapped;
			swapped.dirtyListIdx = idx;
		}
		dirtyRegions[last] = null;
		reg.dirtyListIdx = -1;
	}

	private static void syncNonEmptyRegion(final WebLodMesher.LodRegionMesh reg) {
		if (reg.hasGeometry()) {
			if (reg.nonEmptyListIdx < 0) {
				if (nonEmptyRegionCount >= nonEmptyRegions.length) {
					nonEmptyRegions = Arrays.copyOf(nonEmptyRegions, nonEmptyRegions.length << 1);
				}
				reg.nonEmptyListIdx = nonEmptyRegionCount;
				nonEmptyRegions[nonEmptyRegionCount++] = reg;
			}
		} else if (reg.nonEmptyListIdx >= 0) {
			int idx = reg.nonEmptyListIdx;
			int last = --nonEmptyRegionCount;
			if (idx != last) {
				WebLodMesher.LodRegionMesh swapped = nonEmptyRegions[last];
				nonEmptyRegions[idx] = swapped;
				swapped.nonEmptyListIdx = idx;
			}
			nonEmptyRegions[last] = null;
			reg.nonEmptyListIdx = -1;
		}
	}

	private static void removeRegionFromLists(final WebLodMesher.LodRegionMesh reg) {
		removeDirtyRegion(reg);
		if (reg.nonEmptyListIdx >= 0) {
			int idx = reg.nonEmptyListIdx;
			int last = --nonEmptyRegionCount;
			if (idx != last) {
				WebLodMesher.LodRegionMesh swapped = nonEmptyRegions[last];
				nonEmptyRegions[idx] = swapped;
				swapped.nonEmptyListIdx = idx;
			}
			nonEmptyRegions[last] = null;
			reg.nonEmptyListIdx = -1;
		}
	}

	private static void clearRegionLists() {
		for (int i = 0; i < nonEmptyRegionCount; i++) {
			WebLodMesher.LodRegionMesh r = nonEmptyRegions[i];
			if (r != null) {
				r.nonEmptyListIdx = -1;
				nonEmptyRegions[i] = null;
			}
		}
		nonEmptyRegionCount = 0;
		for (int i = 0; i < dirtyRegionCount; i++) {
			WebLodMesher.LodRegionMesh r = dirtyRegions[i];
			if (r != null) {
				r.dirtyListIdx = -1;
				dirtyRegions[i] = null;
			}
		}
		dirtyRegionCount = 0;
	}

	static int getDirtyRegionCountForTest() {
		return dirtyRegionCount;
	}

	static int getNonEmptyRegionCountForTest() {
		return nonEmptyRegionCount;
	}

	static int getRegularRegionCountForTest() {
		return regionMeshes != null ? regionMeshes.size() : 0;
	}

	static int getMacroRegionCountForTest() {
		return macroRegionMeshes != null ? macroRegionMeshes.size() : 0;
	}

	static @Nullable Long2ObjectOpenHashMap<WebLodMesher.LodRegionMesh> getRegionMeshesForTest() {
		return regionMeshes;
	}

	static @Nullable Long2ObjectOpenHashMap<WebLodMesher.LodRegionMesh> getMacroRegionMeshesForTest() {
		return macroRegionMeshes;
	}

	static void refreshRegionStatesForTest(
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final boolean lowEnd
	) {
		ensureInitialized();
		lastCamChunkX = camCx;
		lastCamChunkZ = camCz;
		lastFullRefreshCamX = camCx;
		lastFullRefreshCamZ = camCz;
		lastVanillaRd = vanillaRd;
		lastLodDist = lodDist;
		refreshRegionStates(null, camCx, camCz, vanillaRd, lodDist, lowEnd, false, 0);
	}

	static int macroEnterDist(final boolean lowEnd, final int vanillaRd) {
		int base = lowEnd ? MACRO_REGION_ENTER_LOW_END : MACRO_REGION_ENTER_DESKTOP;
		return Math.max(base, macroExitDist(lowEnd, vanillaRd) + 8);
	}

	static int macroExitDist(final boolean lowEnd, final int vanillaRd) {
		int base = lowEnd ? MACRO_REGION_EXIT_LOW_END : MACRO_REGION_EXIT_DESKTOP;
		return Math.max(base, Math.max(0, vanillaRd) + WebLodMesher.MACRO_REGION_CHUNKS + 4);
	}

	static int macroTileDistanceChunks(final int mx, final int mz, final int camCx, final int camCz) {
		int minCx = mx << WebLodMesher.MACRO_REGION_SHIFT;
		int maxCx = minCx + WebLodMesher.MACRO_REGION_CHUNKS - 1;
		int minCz = mz << WebLodMesher.MACRO_REGION_SHIFT;
		int maxCz = minCz + WebLodMesher.MACRO_REGION_CHUNKS - 1;
		int dx = camCx < minCx ? (minCx - camCx) : (camCx > maxCx ? (camCx - maxCx) : 0);
		int dz = camCz < minCz ? (minCz - camCz) : (camCz > maxCz ? (camCz - maxCz) : 0);
		return Math.max(dx, dz);
	}

	private static boolean macroTileHasAnyChild4x4(final int mx, final int mz) {
		if (regionMeshes == null || regionMeshes.isEmpty()) {
			return false;
		}
		final int rx0 = mx << 2;
		final int rz0 = mz << 2;
		for (int dz = 0; dz < 4; dz++) {
			for (int dx = 0; dx < 4; dx++) {
				if (regionMeshes.containsKey(ChunkPos.pack(rx0 + dx, rz0 + dz))) {
					return true;
				}
			}
		}
		return false;
	}

	private static void compactMacroTileProceduralChunks(final int mx, final int mz) {
		if (chunkCache == null || chunkCache.isEmpty()) {
			return;
		}
		final int cx0 = mx << WebLodMesher.MACRO_REGION_SHIFT;
		final int cz0 = mz << WebLodMesher.MACRO_REGION_SHIFT;
		for (int dz = 0; dz < WebLodMesher.MACRO_REGION_CHUNKS; dz++) {
			int cz = cz0 + dz;
			for (int dx = 0; dx < WebLodMesher.MACRO_REGION_CHUNKS; dx++) {
				WebLodChunkData d = chunkCache.get(ChunkPos.pack(cx0 + dx, cz));
				if (d != null && d.isProcedural) {
					d.compactToL4IfProcedural();
				}
			}
		}
	}

	private static boolean subRegionHasCachedChunk(final int rx, final int rz) {
		if (chunkCache == null || chunkCache.isEmpty()) {
			return false;
		}
		final int cx0 = rx << WebLodMesher.REGION_SHIFT;
		final int cz0 = rz << WebLodMesher.REGION_SHIFT;
		for (int dz = 0; dz < WebLodMesher.REGION_CHUNKS; dz++) {
			int cz = cz0 + dz;
			for (int dx = 0; dx < WebLodMesher.REGION_CHUNKS; dx++) {
				WebLodChunkData d = chunkCache.get(ChunkPos.pack(cx0 + dx, cz));
				if (d != null && d.hasAnyData) {
					return true;
				}
			}
		}
		return false;
	}

	static int regTileDistanceChunks(final int rx, final int rz, final int camCx, final int camCz) {
		int minCx = rx << WebLodMesher.REGION_SHIFT;
		int maxCx = minCx + WebLodMesher.REGION_CHUNKS - 1;
		int minCz = rz << WebLodMesher.REGION_SHIFT;
		int maxCz = minCz + WebLodMesher.REGION_CHUNKS - 1;
		int dx = camCx < minCx ? (minCx - camCx) : (camCx > maxCx ? (camCx - maxCx) : 0);
		int dz = camCz < minCz ? (minCz - camCz) : (camCz > maxCz ? (camCz - maxCz) : 0);
		return Math.max(dx, dz);
	}

	private static boolean macroTileHasCachedChunk(final int mx, final int mz) {
		if (chunkCache == null || chunkCache.isEmpty()) {
			return false;
		}
		final int rx0 = mx << 2;
		final int rz0 = mz << 2;
		for (int dz = 0; dz < 4; dz++) {
			for (int dx = 0; dx < 4; dx++) {
				if (subRegionHasCachedChunk(rx0 + dx, rz0 + dz)) {
					return true;
				}
			}
		}
		return false;
	}

	private static void ensureOwnerRegionIfMissing(final int cx, final int cz) {
		if (macroRegionMeshes != null && macroRegionMeshes.containsKey(WebLodMesher.macroRegionKey(cx, cz))) {
			return;
		}
		if (regionMeshes != null && regionMeshes.containsKey(WebLodMesher.regionKey(cx, cz))) {
			return;
		}
		ensureRegionExistsForChunk(cx, cz);
	}

	private static void restoreCachedRegionsInRange(final int camCx, final int camCz, final int lodDist) {
		if (dormantRegionKeys != null) {
			dormantRegionKeys.clear();
		}
		if (dormantMacroKeys != null) {
			dormantMacroKeys.clear();
		}
		if (chunkCache == null || chunkCache.isEmpty()) {
			return;
		}
		ObjectIterator<WebLodChunkData> it = chunkCache.values().iterator();
		while (it.hasNext()) {
			WebLodChunkData d = it.next();
			if (d == null || !d.hasAnyData) {
				continue;
			}
			int dist = Math.max(Math.abs(d.chunkX - camCx), Math.abs(d.chunkZ - camCz));
			if (dist <= lodDist) {
				ensureOwnerRegionIfMissing(d.chunkX, d.chunkZ);
			}
		}
	}

	static void restoreCachedRegionsInRangeForTest(final int camCx, final int camCz, final int lodDist) {
		ensureInitialized();
		lastCamChunkX = camCx;
		lastCamChunkZ = camCz;
		lastLodDist = lodDist;
		restoreCachedRegionsInRange(camCx, camCz, lodDist);
	}

	private static void ensureRegionExistsForChunk(final int cx, final int cz) {
		final int mx = cx >> WebLodMesher.MACRO_REGION_SHIFT;
		final int mz = cz >> WebLodMesher.MACRO_REGION_SHIFT;
		final long mKey = ChunkPos.pack(mx, mz);
		if (macroRegionMeshes.containsKey(mKey)) {
			return;
		}
		if (lastCamChunkX != Integer.MIN_VALUE
			&& macroTileDistanceChunks(mx, mz, lastCamChunkX, lastCamChunkZ) > macroEnterDist(isLowEndDevice(), Math.max(0, lastVanillaRd))
			&& !macroTileHasAnyChild4x4(mx, mz)) {
			compactMacroTileProceduralChunks(mx, mz);
			WebLodMesher.LodRegionMesh macro = new WebLodMesher.LodRegionMesh(mx, mz, true);
			macroRegionMeshes.put(mKey, macro);
			if (dormantMacroKeys != null) {
				dormantMacroKeys.remove(mKey);
			}
			addDirtyRegion(macro);
			return;
		}
		long rKey = WebLodMesher.regionKey(cx, cz);
		if (!regionMeshes.containsKey(rKey)) {
			int rx = cx >> WebLodMesher.REGION_SHIFT;
			int rz = cz >> WebLodMesher.REGION_SHIFT;
			WebLodMesher.LodRegionMesh reg = new WebLodMesher.LodRegionMesh(rx, rz);
			regionMeshes.put(rKey, reg);
			if (dormantRegionKeys != null) {
				dormantRegionKeys.remove(rKey);
			}
			addDirtyRegion(reg);
		}
	}

	private static void markChunkOwnerDirty(final int cx, final int cz) {
		if (macroRegionMeshes != null) {
			WebLodMesher.LodRegionMesh macro = macroRegionMeshes.get(WebLodMesher.macroRegionKey(cx, cz));
			if (macro != null) {
				setRegionDirty(macro);
				return;
			}
		}
		if (regionMeshes != null) {
			WebLodMesher.LodRegionMesh reg = regionMeshes.get(WebLodMesher.regionKey(cx, cz));
			if (reg != null) {
				setRegionDirty(reg);
			}
		}
	}

	private static void markRegionDirtyForChunk(final int cx, final int cz, final boolean includeBorderNeighbors) {
		if (regionMeshes == null && macroRegionMeshes == null) {
			return;
		}
		markChunkOwnerDirty(cx, cz);

		if (includeBorderNeighbors) {
			// Checking 4-chunk boundaries also covers 16-chunk macro-region boundaries seamlessly
			int lx = cx & (WebLodMesher.REGION_CHUNKS - 1);
			int lz = cz & (WebLodMesher.REGION_CHUNKS - 1);
			if (lx == 0) markChunkOwnerDirty(cx - 1, cz);
			else if (lx == WebLodMesher.REGION_CHUNKS - 1) markChunkOwnerDirty(cx + 1, cz);
			if (lz == 0) markChunkOwnerDirty(cx, cz - 1);
			else if (lz == WebLodMesher.REGION_CHUNKS - 1) markChunkOwnerDirty(cx, cz + 1);
		}
	}

	private static void setRegionDirty(final WebLodMesher.LodRegionMesh reg) {
		addDirtyRegion(reg);
	}

	private static void splitMacroTileIntoChildren(final WebLodMesher.LodRegionMesh macro) {
		final int mx = macro.regionX;
		final int mz = macro.regionZ;
		removeRegionFromLists(macro);
		macro.close();
		final int rx0 = mx << 2;
		final int rz0 = mz << 2;
		for (int dz = 0; dz < 4; dz++) {
			for (int dx = 0; dx < 4; dx++) {
				int rx = rx0 + dx;
				int rz = rz0 + dz;
				if (subRegionHasCachedChunk(rx, rz)) {
					long rKey = ChunkPos.pack(rx, rz);
					if (!regionMeshes.containsKey(rKey)) {
						WebLodMesher.LodRegionMesh child = new WebLodMesher.LodRegionMesh(rx, rz);
						regionMeshes.put(rKey, child);
						addDirtyRegion(child);
					}
				}
			}
		}
	}

	private static void refreshNearVanillaMasks(
		final ClientLevel level,
		final int camCx,
		final int camCz,
		final int vanillaRd
	) {
		// Split any 16x16 macro-region that overlaps the near-vanilla zone so L4 macro geometry
		// can never linger inside vanilla render distance at high RD or after rapid movement.
		if (macroRegionMeshes != null && !macroRegionMeshes.isEmpty()) {
			final int macroNear = vanillaRd + WebLodMesher.MACRO_REGION_CHUNKS;
			final int minMx = (camCx - macroNear) >> WebLodMesher.MACRO_REGION_SHIFT;
			final int maxMx = (camCx + macroNear) >> WebLodMesher.MACRO_REGION_SHIFT;
			final int minMz = (camCz - macroNear) >> WebLodMesher.MACRO_REGION_SHIFT;
			final int maxMz = (camCz + macroNear) >> WebLodMesher.MACRO_REGION_SHIFT;
			for (int mz = minMz; mz <= maxMz; mz++) {
				for (int mx = minMx; mx <= maxMx; mx++) {
					long mKey = ChunkPos.pack(mx, mz);
					WebLodMesher.LodRegionMesh macro = macroRegionMeshes.get(mKey);
					if (macro != null && macroTileDistanceChunks(mx, mz, camCx, camCz) <= vanillaRd + 2) {
						macroRegionMeshes.remove(mKey);
						splitMacroTileIntoChildren(macro);
					}
				}
			}
		}
		if (regionMeshes == null || regionMeshes.isEmpty()) {
			return;
		}
		final ViewArea viewArea = WebLodMesher.resolveViewArea();
		final int nearRadius = vanillaRd + WebLodMesher.REGION_CHUNKS;
		final int minRx = (camCx - nearRadius) >> WebLodMesher.REGION_SHIFT;
		final int maxRx = (camCx + nearRadius) >> WebLodMesher.REGION_SHIFT;
		final int minRz = (camCz - nearRadius) >> WebLodMesher.REGION_SHIFT;
		final int maxRz = (camCz + nearRadius) >> WebLodMesher.REGION_SHIFT;
		for (int rz = minRz; rz <= maxRz; rz++) {
			for (int rx = minRx; rx <= maxRx; rx++) {
				WebLodMesher.LodRegionMesh reg = regionMeshes.get(ChunkPos.pack(rx, rz));
				if (reg == null || reg.dirty) {
					continue;
				}
				long masks = WebLodMesher.computeVanillaAndWaterSkipMasks(rx, rz, camCx, camCz, vanillaRd, level, viewArea);
				int wantMask = (int) (masks & 0xFFFFL);
				int wantWaterMask = (int) ((masks >>> 16) & 0xFFFFL);
				if (wantMask != reg.builtVanillaMask || wantWaterMask != reg.builtWaterMask) {
					setRegionDirty(reg);
				}
			}
		}
	}

	private static void refreshRegionStates(
		final @Nullable ClientLevel level,
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final boolean lowEnd,
		final boolean shaderTagged,
		final int shaderBlockVer
	) {
		final ViewArea viewArea = level != null ? WebLodMesher.resolveViewArea() : null;
		final int evictDistChunks = lodDist + (lowEnd ? 8 : 16);
		final int enterMacro = macroEnterDist(lowEnd, vanillaRd);
		final int exitMacro = macroExitDist(lowEnd, vanillaRd);
		final boolean atlasReady = atlasUvCache != null && atlasUvCache.isReady();
		final int atlasVer = atlasReady ? atlasUvCache.atlasVersion : 0;

		// Pass 0: Re-awaken previously evicted dormant regions/macros that came back within lodDist
		// (prevents permanent void holes when walking away & returning while chunks remain in chunkCache)
		if (dormantMacroKeys != null && !dormantMacroKeys.isEmpty()) {
			final boolean pruneFar = dormantMacroKeys.size() > 4096;
			LongIterator dit = dormantMacroKeys.iterator();
			while (dit.hasNext()) {
				long mKey = dit.nextLong();
				int mx = ChunkPos.getX(mKey);
				int mz = ChunkPos.getZ(mKey);
				int dist = macroTileDistanceChunks(mx, mz, camCx, camCz);
				if (dist <= lodDist) {
					dit.remove();
					if (macroRegionMeshes.containsKey(mKey)) {
						continue;
					}
					if (dist > enterMacro && !macroTileHasAnyChild4x4(mx, mz)) {
						if (macroTileHasCachedChunk(mx, mz)) {
							compactMacroTileProceduralChunks(mx, mz);
							WebLodMesher.LodRegionMesh macro = new WebLodMesher.LodRegionMesh(mx, mz, true);
							macroRegionMeshes.put(mKey, macro);
							addDirtyRegion(macro);
						}
					} else {
						final int rx0 = mx << 2;
						final int rz0 = mz << 2;
						for (int dz = 0; dz < 4; dz++) {
							for (int dx = 0; dx < 4; dx++) {
								int rx = rx0 + dx;
								int rz = rz0 + dz;
								long rKey = ChunkPos.pack(rx, rz);
								if (!regionMeshes.containsKey(rKey) && subRegionHasCachedChunk(rx, rz)) {
									WebLodMesher.LodRegionMesh child = new WebLodMesher.LodRegionMesh(rx, rz);
									regionMeshes.put(rKey, child);
									addDirtyRegion(child);
								}
							}
						}
					}
				} else if (pruneFar && dist > evictDistChunks + 128) {
					dit.remove();
				}
			}
		}
		if (dormantRegionKeys != null && !dormantRegionKeys.isEmpty()) {
			final boolean pruneFar = dormantRegionKeys.size() > 4096;
			LongIterator rit = dormantRegionKeys.iterator();
			while (rit.hasNext()) {
				long rKey = rit.nextLong();
				int rx = ChunkPos.getX(rKey);
				int rz = ChunkPos.getZ(rKey);
				int dist = regTileDistanceChunks(rx, rz, camCx, camCz);
				if (dist <= lodDist) {
					rit.remove();
					int mx = rx >> 2;
					int mz = rz >> 2;
					long mKey = ChunkPos.pack(mx, mz);
					if (macroRegionMeshes.containsKey(mKey) || regionMeshes.containsKey(rKey)) {
						continue;
					}
					if (!subRegionHasCachedChunk(rx, rz)) {
						continue;
					}
					if (macroTileDistanceChunks(mx, mz, camCx, camCz) > enterMacro && !macroTileHasAnyChild4x4(mx, mz)) {
						compactMacroTileProceduralChunks(mx, mz);
						WebLodMesher.LodRegionMesh macro = new WebLodMesher.LodRegionMesh(mx, mz, true);
						macroRegionMeshes.put(mKey, macro);
						addDirtyRegion(macro);
					} else {
						WebLodMesher.LodRegionMesh child = new WebLodMesher.LodRegionMesh(rx, rz);
						regionMeshes.put(rKey, child);
						addDirtyRegion(child);
					}
				} else if (pruneFar && dist > evictDistChunks + 128) {
					rit.remove();
				}
			}
		}

		// Pass 1: Evict out-of-range macro L4 regions and SPLIT macro tiles that approached within exitMacro
		if (macroRegionMeshes != null && !macroRegionMeshes.isEmpty()) {
			ObjectIterator<WebLodMesher.LodRegionMesh> mit = macroRegionMeshes.values().iterator();
			while (mit.hasNext()) {
				WebLodMesher.LodRegionMesh macro = mit.next();
				int distChunks = regionDistanceChunks(macro, camCx, camCz);
				if (distChunks > evictDistChunks) {
					removeRegionFromLists(macro);
					macro.close();
					mit.remove();
					if (dormantMacroKeys != null) {
						dormantMacroKeys.add(ChunkPos.pack(macro.regionX, macro.regionZ));
					}
					continue;
				}
				if (distChunks < exitMacro) {
					mit.remove();
					splitMacroTileIntoChildren(macro);
					continue;
				}
				boolean shaderStale = (macro.builtShaderTagged != shaderTagged)
					|| (shaderTagged && macro.builtShaderBlockVersion != shaderBlockVer);
				if (shaderStale) {
					setRegionDirty(macro);
				}
			}
		}

		// Pass 2: Evict distant 4x4 regions, COALESCE 4x4 tiles beyond enterMacro into single 16x16 L4 macro-regions
		// (compacting drifted procedural chunks to ~48 B L4 scalars), and refresh remaining 4x4 region states.
		ObjectIterator<WebLodMesher.LodRegionMesh> it = regionMeshes.values().iterator();
		while (it.hasNext()) {
			WebLodMesher.LodRegionMesh reg = it.next();
			int distChunks = regionDistanceChunks(reg, camCx, camCz);
			if (distChunks > evictDistChunks) {
				removeRegionFromLists(reg);
				reg.close();
				it.remove();
				if (dormantRegionKeys != null) {
					dormantRegionKeys.add(ChunkPos.pack(reg.regionX, reg.regionZ));
				}
				continue;
			}
			int mx = reg.regionX >> 2;
			int mz = reg.regionZ >> 2;
			if (macroTileDistanceChunks(mx, mz, camCx, camCz) > enterMacro) {
				removeRegionFromLists(reg);
				reg.close();
				it.remove();
				long mKey = ChunkPos.pack(mx, mz);
				if (!macroRegionMeshes.containsKey(mKey)) {
					compactMacroTileProceduralChunks(mx, mz);
					WebLodMesher.LodRegionMesh macro = new WebLodMesher.LodRegionMesh(mx, mz, true);
					macroRegionMeshes.put(mKey, macro);
					addDirtyRegion(macro);
				}
				continue;
			}
			int wantMip = WebLodMesher.desiredMipForDistance(distChunks, reg.builtMipLevel, lowEnd);
			long masks = WebLodMesher.computeVanillaAndWaterSkipMasks(reg.regionX, reg.regionZ, camCx, camCz, vanillaRd, level, viewArea);
			int wantMask = (int) (masks & 0xFFFFL);
			int wantWaterMask = (int) ((masks >>> 16) & 0xFFFFL);
			boolean wantAtlas = atlasReady && WebLodMesher.shouldUseAtlasTextures(distChunks, wantMip, vanillaRd, lowEnd, reg.builtTexturedAtlas);
			boolean atlasVersionStale = wantAtlas && (reg.builtAtlasVersion != atlasVer);
			boolean shaderStale = (reg.builtShaderTagged != shaderTagged)
				|| (shaderTagged && reg.builtShaderBlockVersion != shaderBlockVer);
			if (wantMip != reg.builtMipLevel || wantMask != reg.builtVanillaMask || wantWaterMask != reg.builtWaterMask
				|| wantAtlas != reg.builtTexturedAtlas || atlasVersionStale || shaderStale) {
				setRegionDirty(reg);
			}
		}
	}

	static void advanceFrameForTest(final int delta) {
		frameIndex += delta;
	}

	static void tickRegionMeshingForTest(
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final boolean lowEnd,
		final long budgetNs
	) {
		ensureInitialized();
		tickRegionMeshing(null, camCx, camCz, vanillaRd, lodDist, System.currentTimeMillis(), lowEnd, System.nanoTime() + budgetNs);
	}

	private static void tickRegionMeshing(
		final @Nullable ClientLevel level,
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final long nowMillis,
		final boolean lowEnd,
		final long workDeadlineNs
	) {
		if (dirtyRegionCount <= 0
			|| ((regionMeshes == null || regionMeshes.isEmpty()) && (macroRegionMeshes == null || macroRegionMeshes.isEmpty()))
			|| System.nanoTime() >= workDeadlineNs) {
			return;
		}
		final int maxNearBuilds = maxMeshBuildsPerFrame(lowEnd, totalRegionsBuilt);
		final int maxFarBuilds = lowEnd ? MAX_FAR_MESH_BUILDS_LOW_END : MAX_FAR_MESH_BUILDS_DESKTOP;
		final int maxNearPick = Math.min(dirtyBuildScratch.length, maxNearBuilds);
		final int maxFarPick = Math.min(farBuildScratch.length, maxFarBuilds);
		final boolean curShaderTagged = ShaderBlockIds.active;
		final int curShaderBlockVer = ShaderBlockIds.version;
		// Pick up to maxNearBuilds nearest mip<=2 regions AND separately up to maxFarBuilds nearest
		// far (isMacroL4 || mip>=3) regions in one O(dirtyCount) pass so flight never starves far horizon!
		final int maxDist = lodDist + 4;
		int nearPicked = 0;
		int farPicked = 0;

		final WebLodMesher.LodRegionMesh[] dirtyArr = dirtyRegions;
		for (int idx = 0, n = dirtyRegionCount; idx < n; idx++) {
			WebLodMesher.LodRegionMesh reg = dirtyArr[idx];
			if (reg == null || !reg.dirty) {
				continue;
			}
			int dist = regionDistanceChunks(reg, camCx, camCz);
			if (dist > maxDist) {
				continue;
			}
			if (reg.isMacroL4) {
				boolean shaderStale = (reg.builtShaderTagged != curShaderTagged)
					|| (curShaderTagged && reg.builtShaderBlockVersion != curShaderBlockVer);
				if (!shaderStale) {
					// Debounce 16x concentric-ring Macro-L4 rebuilds (16 frames between rebuilds)
					// and coalesce initial arrival burst (3 frames after first dirty stamp).
					if (reg.lastBuiltFrame > 0 && frameIndex >= reg.lastBuiltFrame && (frameIndex - reg.lastBuiltFrame) < 16) {
						continue;
					}
					if (reg.lastBuiltFrame == 0 && reg.dirtySinceFrame > 0
						&& frameIndex >= reg.dirtySinceFrame && (frameIndex - reg.dirtySinceFrame) < 3) {
						continue;
					}
				}
			}
			boolean isFar = reg.isMacroL4 || WebLodMesher.desiredMipForDistance(dist, reg.builtMipLevel, lowEnd) >= 3;
			if (!isFar) {
				if (nearPicked < maxNearPick) {
					dirtyBuildScratch[nearPicked] = reg;
					dirtyBuildDistScratch[nearPicked] = dist;
					nearPicked++;
				} else if (maxNearPick > 0) {
					int worstIdx = 0;
					int worstDist = dirtyBuildDistScratch[0];
					for (int i = 1; i < maxNearPick; i++) {
						if (dirtyBuildDistScratch[i] > worstDist) {
							worstDist = dirtyBuildDistScratch[i];
							worstIdx = i;
						}
					}
					if (dist < worstDist) {
						dirtyBuildScratch[worstIdx] = reg;
						dirtyBuildDistScratch[worstIdx] = dist;
					}
				}
			} else {
				if (farPicked < maxFarPick) {
					farBuildScratch[farPicked] = reg;
					farBuildDistScratch[farPicked] = dist;
					farPicked++;
				} else if (maxFarPick > 0) {
					int worstIdx = 0;
					int worstDist = farBuildDistScratch[0];
					for (int i = 1; i < maxFarPick; i++) {
						if (farBuildDistScratch[i] > worstDist) {
							worstDist = farBuildDistScratch[i];
							worstIdx = i;
						}
					}
					if (dist < worstDist) {
						farBuildScratch[worstIdx] = reg;
						farBuildDistScratch[worstIdx] = dist;
					}
				}
			}
		}

		if (nearPicked == 0 && farPicked == 0) {
			return;
		}

		// Insertion-sort both buckets nearest-first
		for (int i = 1; i < nearPicked; i++) {
			WebLodMesher.LodRegionMesh keyReg = dirtyBuildScratch[i];
			int keyDist = dirtyBuildDistScratch[i];
			int j = i - 1;
			while (j >= 0 && dirtyBuildDistScratch[j] > keyDist) {
				dirtyBuildScratch[j + 1] = dirtyBuildScratch[j];
				dirtyBuildDistScratch[j + 1] = dirtyBuildDistScratch[j];
				j--;
			}
			dirtyBuildScratch[j + 1] = keyReg;
			dirtyBuildDistScratch[j + 1] = keyDist;
		}
		for (int i = 1; i < farPicked; i++) {
			WebLodMesher.LodRegionMesh keyReg = farBuildScratch[i];
			int keyDist = farBuildDistScratch[i];
			int j = i - 1;
			while (j >= 0 && farBuildDistScratch[j] > keyDist) {
				farBuildScratch[j + 1] = farBuildScratch[j];
				farBuildDistScratch[j + 1] = farBuildDistScratch[j];
				j--;
			}
			farBuildScratch[j + 1] = keyReg;
			farBuildDistScratch[j + 1] = keyDist;
		}

		final int worldMinY = level != null ? level.getMinY() : -64;
		final ViewArea viewArea = level != null ? WebLodMesher.resolveViewArea() : null;
		final long nowNs = System.nanoTime();
		final long remNs = Math.max(0L, workDeadlineNs - nowNs);
		final long nearDeadlineNs = farPicked > 0 ? (nowNs + ((remNs * 3L) >> 2)) : workDeadlineNs;

		int nearBuilt = 0;
		for (int i = 0; i < nearPicked; i++) {
			WebLodMesher.LodRegionMesh reg = dirtyBuildScratch[i];
			dirtyBuildScratch[i] = null;
			long curNs = System.nanoTime();
			if (nearBuilt > 0 && curNs >= nearDeadlineNs) {
				for (int k = i + 1; k < nearPicked; k++) {
					dirtyBuildScratch[k] = null;
				}
				break;
			}
			int dist = dirtyBuildDistScratch[i];
			int mip = WebLodMesher.desiredMipForDistance(dist, reg.builtMipLevel, lowEnd);
			if (nearBuilt == 0 && mip == 0 && totalRegionsBuilt > 0 && (workDeadlineNs - curNs) < 400_000L) {
				for (int k = i + 1; k < nearPicked; k++) {
					dirtyBuildScratch[k] = null;
				}
				break;
			}
			long masks = WebLodMesher.computeVanillaAndWaterSkipMasks(reg.regionX, reg.regionZ, camCx, camCz, vanillaRd, level, viewArea);
			int vanillaMask = (int) (masks & 0xFFFFL);
			int waterMask = (int) ((masks >>> 16) & 0xFFFFL);
			boolean wantAtlas = atlasUvCache != null && atlasUvCache.isReady()
				&& WebLodMesher.shouldUseAtlasTextures(dist, mip, vanillaRd, lowEnd, reg.builtTexturedAtlas);
			mesher.rebuildRegion(reg, mip, vanillaMask, waterMask, camCx, camCz, vanillaRd, worldMinY, chunkCache, nowMillis,
				wantAtlas, atlasUvCache, lowEnd);
			reg.lastBuiltFrame = frameIndex;
			removeDirtyRegion(reg);
			syncNonEmptyRegion(reg);
			totalRegionsBuilt++;
			nearBuilt++;
		}

		int farBuilt = 0;
		for (int i = 0; i < farPicked; i++) {
			WebLodMesher.LodRegionMesh reg = farBuildScratch[i];
			farBuildScratch[i] = null;
			if ((farBuilt > 0 || nearBuilt > 0) && System.nanoTime() >= workDeadlineNs) {
				for (int k = i + 1; k < farPicked; k++) {
					farBuildScratch[k] = null;
				}
				break;
			}
			if (reg.isMacroL4) {
				mesher.rebuildMacroRegionL4(reg, camCx, camCz, vanillaRd, level, viewArea, worldMinY, chunkCache, nowMillis);
			} else {
				int dist = farBuildDistScratch[i];
				int mip = WebLodMesher.desiredMipForDistance(dist, reg.builtMipLevel, lowEnd);
				long masks = WebLodMesher.computeVanillaAndWaterSkipMasks(reg.regionX, reg.regionZ, camCx, camCz, vanillaRd, level, viewArea);
				int vanillaMask = (int) (masks & 0xFFFFL);
				int waterMask = (int) ((masks >>> 16) & 0xFFFFL);
				mesher.rebuildRegion(reg, mip, vanillaMask, waterMask, camCx, camCz, vanillaRd, worldMinY, chunkCache, nowMillis,
					false, atlasUvCache, lowEnd);
			}
			reg.lastBuiltFrame = frameIndex;
			removeDirtyRegion(reg);
			syncNonEmptyRegion(reg);
			totalRegionsBuilt++;
			farBuilt++;
		}
	}

	private static void evictFarthestChunksIfOverLimit(
		final int camCx,
		final int camCz,
		final int lodDist,
		final boolean lowEnd,
		final boolean allowDiskIo
	) {
		final int maxCached = maxCachedChunks(lowEnd, lodDist);
		if (chunkCache == null || chunkCache.size() <= maxCached) {
			return;
		}
		int evictRadius = lodDist + (lowEnd ? 8 : 16);
		int targetRemove = Math.min(256, chunkCache.size() - maxCached + 128);
		int removed = 0;

		ObjectIterator<WebLodChunkData> it = chunkCache.values().iterator();
		while (it.hasNext() && removed < targetRemove) {
			WebLodChunkData d = it.next();
			int dist = Math.max(Math.abs(d.chunkX - camCx), Math.abs(d.chunkZ - camCz));
			if (dist > evictRadius && (d.isProcedural || !d.dirtyForStorage)) {
				boolean wasReal = !d.isProcedural;
				int evCx = d.chunkX;
				int evCz = d.chunkZ;
				it.remove();
				if (wasReal && storage != null) {
					storage.markRegionEvicted(evCx, evCz);
				}
				removed++;
			} else if (d.isProcedural && dist > PROCEDURAL_COMPACT_DIST_CHUNKS) {
				d.compactToL4IfProcedural();
			}
		}
		// Second pass: prefer evicting procedural placeholders inside evictRadius (cheap to resample, zero disk I/O)
		if (chunkCache.size() > maxCached && removed < targetRemove) {
			int innerKeep = Math.max(8, lodDist >>> 1);
			ObjectIterator<WebLodChunkData> itProc = chunkCache.values().iterator();
			while (itProc.hasNext() && removed < targetRemove) {
				WebLodChunkData d = itProc.next();
				if (!d.isProcedural) {
					continue;
				}
				int dist = Math.max(Math.abs(d.chunkX - camCx), Math.abs(d.chunkZ - camCz));
				if (dist > innerKeep) {
					itProc.remove();
					removed++;
				}
			}
		}
		// Third pass if dense real exploration inside evictRadius still exceeds memory cap
		if (chunkCache.size() > maxCached && removed < targetRemove) {
			int innerKeep = Math.max(8, lodDist >>> 1);
			ObjectIterator<WebLodChunkData> it2 = chunkCache.values().iterator();
			while (it2.hasNext() && removed < targetRemove) {
				WebLodChunkData d = it2.next();
				int dist = Math.max(Math.abs(d.chunkX - camCx), Math.abs(d.chunkZ - camCz));
				if (dist > innerKeep && !d.dirtyForStorage) {
					boolean wasReal = !d.isProcedural;
					int evCx = d.chunkX;
					int evCz = d.chunkZ;
					it2.remove();
					if (wasReal && storage != null) {
						storage.markRegionEvicted(evCx, evCz);
					}
					removed++;
				}
			}
		}
		// If still over cap (all dirty), flush on a budgeted disk-I/O frame (never thrash every frame)
		if (allowDiskIo && chunkCache.size() > maxCached && storage != null
			&& (frameIndex - lastEmergencyFlushFrame) >= DISK_IO_STARVATION_FRAMES) {
			lastEmergencyFlushFrame = frameIndex;
			storage.flushDirtyRegions(chunkCache, lowEnd ? 1 : 2, false);
		}
	}

	private static int regionDistanceChunks(final WebLodMesher.LodRegionMesh reg, final int camCx, final int camCz) {
		final int shift = reg.isMacroL4 ? WebLodMesher.MACRO_REGION_SHIFT : WebLodMesher.REGION_SHIFT;
		final int size = reg.regionChunks;
		int minCx = reg.regionX << shift;
		int maxCx = minCx + size - 1;
		int minCz = reg.regionZ << shift;
		int maxCz = minCz + size - 1;
		int dx = camCx < minCx ? (minCx - camCx) : (camCx > maxCx ? (camCx - maxCx) : 0);
		int dz = camCz < minCz ? (minCz - camCz) : (camCz > maxCz ? (camCz - maxCz) : 0);
		return Math.max(dx, dz);
	}

	static String resolveWorldKeyParts(
		final @Nullable String spLevelName,
		final @Nullable String workerId,
		final @Nullable String workerName,
		final @Nullable String mpIp,
		final @Nullable String mpName
	) {
		// Prefer unique world folder ID (workerId / storage levelId) over non-unique display name
		if (workerId != null && !workerId.isEmpty()) {
			return "sp_" + workerId;
		}
		if (spLevelName != null && !spLevelName.isEmpty()) {
			return "sp_" + spLevelName;
		}
		if (workerName != null && !workerName.isEmpty()) {
			return "sp_" + workerName;
		}
		if (mpIp != null && !mpIp.isEmpty()) {
			boolean transientP2pCode = mpIp.regionMatches(true, 0, "p2p", 0, 3) || mpIp.length() > 48;
			if (transientP2pCode && mpName != null && !mpName.isEmpty()) {
				return "mp_" + mpName;
			}
			if (transientP2pCode) {
				return "mp_lan_" + Integer.toHexString(mpIp.hashCode());
			}
			return "mp_" + mpIp;
		}
		if (mpName != null && !mpName.isEmpty()) {
			return "mp_" + mpName;
		}
		return "world";
	}

	private static String resolveWorldKey(final @Nullable Minecraft mc) {
		if (mc == null) {
			return "world";
		}
		String spName = null;
		String workerId = null;
		String workerName = null;
		try {
			if (WebWorkerLifecycle.active()) {
				workerId = WebWorkerLifecycle.currentWorldId();
				workerName = WebWorkerLifecycle.currentWorldName();
			}
		} catch (Throwable ignored) {
		}
		try {
			if (mc.getSingleplayerServer() != null) {
				if (workerId == null || workerId.isEmpty()) {
					Path rootPath = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT);
					if (rootPath != null) {
						Path norm = rootPath.normalize();
						Path fileName = norm.getFileName();
						if (fileName != null) {
							workerId = fileName.toString();
						}
					}
				}
				if (mc.getSingleplayerServer().getWorldData() != null) {
					spName = mc.getSingleplayerServer().getWorldData().getLevelName();
				}
			}
		} catch (Throwable ignored) {
		}
		String mpIp = null;
		String mpName = null;
		try {
			ServerData sd = mc.getCurrentServer();
			if (sd != null) {
				mpIp = sd.ip;
				mpName = sd.name;
			}
		} catch (Throwable ignored) {
		}
		return resolveWorldKeyParts(spName, workerId, workerName, mpIp, mpName);
	}

	private static String resolveDimensionKey(final ClientLevel level) {
		try {
			if (level.dimension() != null && level.dimension().identifier() != null) {
				return level.dimension().identifier().toString();
			}
		} catch (Throwable ignored) {
		}
		return "minecraft:overworld";
	}

	static void applyOpenSkyFallback(final WebLodChunkData data) {
		if (data.solidY == null || data.solidColorLight == null) {
			if (data.mip1SolidY != null && data.mip1SolidCL != null) {
				short[] sy = data.mip1SolidY;
				int[] scl = data.mip1SolidCL;
				for (int i = 0; i < 64; i++) {
					if (sy[i] != WebLodChunkData.EMPTY_Y) {
						scl[i] = (scl[i] & 0x0FFFFFFF) | (15 << 28);
					}
				}
				if (data.mip1WaterY != null && data.mip1WaterCL != null) {
					short[] wy = data.mip1WaterY;
					int[] wcl = data.mip1WaterCL;
					for (int i = 0; i < 64; i++) {
						if (wy[i] != WebLodChunkData.EMPTY_Y) {
							wcl[i] = (wcl[i] & 0x0FFFFFFF) | (15 << 28);
						}
					}
				}
				return;
			}
			if (data.mip2SolidY != null && data.mip2SolidCL != null) {
				short[] sy = data.mip2SolidY;
				int[] scl = data.mip2SolidCL;
				for (int i = 0; i < 16; i++) {
					if (sy[i] != WebLodChunkData.EMPTY_Y) {
						scl[i] = (scl[i] & 0x0FFFFFFF) | (15 << 28);
					}
				}
				if (data.mip2WaterY != null && data.mip2WaterCL != null) {
					short[] wy = data.mip2WaterY;
					int[] wcl = data.mip2WaterCL;
					for (int i = 0; i < 16; i++) {
						if (wy[i] != WebLodChunkData.EMPTY_Y) {
							wcl[i] = (wcl[i] & 0x0FFFFFFF) | (15 << 28);
						}
					}
				}
				return;
			}
			if (data.l4SolidY != WebLodChunkData.EMPTY_Y) {
				data.l4SolidCL = (data.l4SolidCL & 0x0FFFFFFF) | (15 << 28);
			}
			if (data.l4SubSolidY != WebLodChunkData.EMPTY_Y && ((data.l4SubSolidCL >>> 28) & 0xF) == 0) {
				data.l4SubSolidCL = (data.l4SubSolidCL & 0x0FFFFFFF) | (12 << 28);
			}
			if (data.l4WaterY != WebLodChunkData.EMPTY_Y) {
				data.l4WaterCL = (data.l4WaterCL & 0x0FFFFFFF) | (15 << 28);
			}
			return;
		}
		short[] sy = data.solidY;
		int[] scl = data.solidColorLight;
		for (int i = 0; i < 256; i++) {
			if (sy[i] != WebLodChunkData.EMPTY_Y) {
				scl[i] = (scl[i] & 0x0FFFFFFF) | (15 << 28);
			}
		}
		if (data.waterY != null && data.waterColorLight != null) {
			short[] wy = data.waterY;
			int[] wcl = data.waterColorLight;
			for (int i = 0; i < 256; i++) {
				if (wy[i] != WebLodChunkData.EMPTY_Y) {
					wcl[i] = (wcl[i] & 0x0FFFFFFF) | (15 << 28);
				}
			}
		}
		WebLodChunkData.MipSpans sp = data.mip0Spans;
		if (sp != null && sp.extraCL != null && sp.extraSpanCount > 0) {
			int[] ecl = sp.extraCL;
			for (int k = 0, n = sp.extraSpanCount; k < n; k++) {
				if (((ecl[k] >>> 28) & 0xF) == 0) {
					ecl[k] = (ecl[k] & 0x0FFFFFFF) | (12 << 28);
				}
			}
		}
	}

	private static void pushProceduralRequestIfNeeded(
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final boolean lowEnd
	) {
		ProceduralRequestHook hook = proceduralRequestHook;
		if (hook == null || !enabled || activeDimKey.isEmpty()) {
			return;
		}
		if (!proceduralGenEnabled || lodDist <= vanillaRd) {
			pushProceduralDisable();
			return;
		}
		if (lastReqSent
			&& lastReqEnabled
			&& lastReqEpoch == sessionEpoch
			&& activeDimKey.equals(lastReqDimKey)
			&& camCx == lastReqCamCx
			&& camCz == lastReqCamCz
			&& vanillaRd == lastReqVanillaRd
			&& lodDist == lastReqLodDist
			&& lowEnd == lastReqLowEnd) {
			return;
		}
		lastReqSent = true;
		lastReqEnabled = true;
		lastReqEpoch = sessionEpoch;
		lastReqDimKey = activeDimKey;
		lastReqCamCx = camCx;
		lastReqCamCz = camCz;
		lastReqVanillaRd = vanillaRd;
		lastReqLodDist = lodDist;
		lastReqLowEnd = lowEnd;
		try {
			hook.onRequest(true, sessionEpoch, activeDimKey, camCx, camCz, vanillaRd, lodDist, lowEnd);
		} catch (Throwable t) {
			recordError("proceduralHook", t);
		}
	}

	private static void pushProceduralDisable() {
		ProceduralRequestHook hook = proceduralRequestHook;
		if (hook == null) {
			if (!lastReqSent || lastReqEnabled) {
				sessionEpoch++;
			}
			lastReqSent = false;
			lastReqEnabled = false;
			return;
		}
		if (!lastReqSent || lastReqEnabled) {
			sessionEpoch++;
			lastReqSent = true;
			lastReqEnabled = false;
			lastReqEpoch = sessionEpoch;
			lastReqDimKey = "";
			lastReqCamCx = Integer.MIN_VALUE;
			lastReqCamCz = Integer.MIN_VALUE;
			lastReqVanillaRd = -1;
			lastReqLodDist = -1;
			try {
				hook.onRequest(false, sessionEpoch, "", 0, 0, 0, lodDistanceChunks, isLowEndDevice());
			} catch (Throwable t) {
				recordError("proceduralHookDisable", t);
			}
		}
	}

	private static void recordError(final String phase, final Throwable t) {
		errorCount++;
		String type = t != null ? t.getClass().getSimpleName() : "Error";
		String msg = t != null && t.getMessage() != null ? t.getMessage() : "";
		String combined = msg.isEmpty() ? (phase + ": " + type) : (phase + ": " + type + " - " + msg);
		if (combined.length() > 160) {
			combined = combined.substring(0, 160);
		}
		lastError = combined;
		if (errorCount <= 5 || (errorCount % 100) == 0) {
			System.out.println("[weblod] ERROR (#" + errorCount + ") " + combined);
		}
	}

	private static String escapeJson(final @Nullable String s) {
		if (s == null || s.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(s.length() + 8);
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
				case '"':
					sb.append("\\\"");
					break;
				case '\\':
					sb.append("\\\\");
					break;
				case '\n':
					sb.append("\\n");
					break;
				case '\r':
					sb.append("\\r");
					break;
				case '\t':
					sb.append("\\t");
					break;
				default:
					if (c >= 0x20) {
						sb.append(c);
					}
					break;
			}
		}
		return sb.toString();
	}
}
