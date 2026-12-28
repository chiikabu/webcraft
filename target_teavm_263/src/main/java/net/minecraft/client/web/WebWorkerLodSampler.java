package net.minecraft.client.web;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.web.lod.WebLodMaterials;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.material.MapColor;
import org.jspecify.annotations.Nullable;

/**
 * Off-main-thread distant-terrain sampler running strictly in idle tails of the singleplayer
 * server Web Worker ({@link WebServerMain}).
 *
 * <p>Samples seed-accurate distant heights and biome surface colors out to 256 chunks using the
 * live {@link ServerLevel}'s {@link ChunkGenerator} and {@link BiomeResolver} (avoiding client-only
 * {@code GrassColor}/{@code FoliageColor} PNG tables, which are uninitialized on the server
 * worker), using 3 adaptive grids ({@code 4x4} near, {@code 2x2} mid, {@code 1x1} far &gt;64ch)
 * and a compact lazily-allocated 2-bit/chunk detail map (~83 KB covering 576x576 chunks).
 *
 * <p><b>Zero overhead when disabled</b>: {@link #tickIdle()} exits on a single boolean check.
 */
public final class WebWorkerLodSampler {
	private static final short EMPTY_Y = Short.MIN_VALUE;
	private static final long IDLE_BUDGET_DESKTOP_NS = 3_000_000L; // 3.0 ms hard cap
	private static final long IDLE_BUDGET_LOW_END_NS = 1_500_000L; // 1.5 ms hard cap (Chromebook)
	private static final long TRICKLE_BUDGET_NS = 750_000L; // 0.75 ms hard cap while WebGenLane is busy
	private static final int MAX_BATCH_CHUNKS_DESKTOP = 8;
	private static final int MAX_BATCH_CHUNKS_LOW_END = 4;
	private static final int MAX_FAR_BATCH_DESKTOP = 64;
	private static final int MAX_FAR_BATCH_LOW_END = 24;
	private static final int DETAIL_RING_DESKTOP = 24;
	private static final int DETAIL_RING_LOW_END = 16;
	private static final int MID_RING_MAX = 64;
	private static final int MAX_RADIUS_CHUNKS = 256;

	// Compact 2-bit-per-chunk detail map centered at (gridOriginCx, gridOriginCz):
	// 0 = unsent, 1 = 1x1 sent, 2 = 2x2 sent, 3 = 4x4 sent.
	// 576 x 576 chunks (radius 256 + 32-chunk walk margin) = 82,944 bytes, lazily allocated.
	private static final int TRACK_HALF = MAX_RADIUS_CHUNKS + 32; // 288
	private static final int TRACK_SIDE = TRACK_HALF * 2;         // 576
	private static final int TRACK_RECENTER_DIST = 32;
	private static final int TRACK_BYTES = (TRACK_SIDE * TRACK_SIDE + 3) >>> 2;

	// Match WebLodEngine texture luminance scaling so procedural LODs blend seamlessly at vanilla border
	private static final int GRASS_TEX_LUMA_256 = 220;
	private static final int FOLIAGE_TEX_LUMA_256 = 188;
	private static final int WATER_TEX_LUMA_256 = 212;

	private static final int DEFAULT_WATER_RGB = 0x3F76E4;
	private static final int SNOW_RGB = 0xEEF4F5;
	private static final int ICE_RGB = 0x8DB4FA;
	private static final int SPRUCE_LEAF_RGB = scaleRgb256(0x619961, FOLIAGE_TEX_LUMA_256);
	private static final int SAND_RGB = 0xDDD3A2;
	private static final int RED_SAND_RGB = 0xB8622E;
	private static final int GRAVEL_RGB = 0x8A8B84;
	private static final int STONE_RGB = 0x83868A;
	private static final int MYCELIUM_RGB = 0x7A6A72;
	private static final int PODZOL_RGB = 0x6B4E2E;
	private static final int MUD_RGB = 0x3C383C;
	private static final int CALCITE_RGB = 0xDFE0DC;
	private static final int END_STONE_RGB = 0xDBDE9E;
	private static final int CHERRY_BLOSSOM_RGB = 0xF2A8C2;
	private static final int[] BADLANDS_BANDS = {
		0xB96739, 0xC77B46, 0x9B4E2D, 0xD49D6A, 0xA6522E, 0xC28B5B, 0x8B4227
	};
	private static final byte[] BADLANDS_MATS = {
		WebLodMaterials.MAT_ORANGE_TERRACOTTA,
		WebLodMaterials.MAT_TERRACOTTA,
		WebLodMaterials.MAT_RED_TERRACOTTA,
		WebLodMaterials.MAT_YELLOW_TERRACOTTA,
		WebLodMaterials.MAT_TERRACOTTA,
		WebLodMaterials.MAT_LIGHT_GRAY_TERRACOTTA,
		WebLodMaterials.MAT_BROWN_TERRACOTTA
	};

	private static WebLifecycleMsg.@Nullable Pipe serverPipe;
	private static boolean active;
	private static boolean ringComplete;
	private static int reqEpoch;
	private static String reqDimKey = "";
	private static byte[] reqDimBytes = new byte[0];
	private static int reqCamCx;
	private static int reqCamCz;
	private static int reqVanillaRd = 4;
	private static int reqLodDist = 48;
	private static boolean reqLowEnd;

	// Dual-cursor outward spiral state (near 5x5/3x3 cursor resets on move; far L4 cursor persists across flight!)
	private static int nearRing;
	private static int nearEdge; // 0=North, 1=South, 2=West, 3=East
	private static int nearStep;
	private static boolean nearComplete;
	private static int farRing;
	private static int farEdge;
	private static int farStep;
	private static boolean farComplete;
	private static int farAnchorCx;
	private static int farAnchorCz;
	private static byte @Nullable [] sentDetailBits;
	private static int trackOriginCx;
	private static int trackOriginCz;
	private static boolean trackOriginValid;

	// Cached server-level resolver (reused across idle turns, invalidated on world/dim change)
	private static @Nullable ServerLevel cachedLevel;
	private static String cachedLevelDimKey = "";
	private static @Nullable RandomState cachedRandomState;
	private static @Nullable NoiseBiomeResolver cachedBiomeResolver;
	private static boolean cachedIsFlat;
	private static int cachedFlatY;
	private static int cachedFlatRgb;
	private static byte cachedFlatMat;

	// Reusable sampling & packet serialization scratch buffers (zero steady-state GC churn)
	private static final short[] sCornerY25 = new short[25];
	private static final short[] sCornerY9 = new short[9];
	private static final short[] sSolidY = new short[16];
	private static final int[] sSolidRgb = new int[16];
	private static final byte[] sSolidMat = new byte[16];
	private static final short[] sWaterY = new short[16];
	private static final int[] sWaterRgb = new int[16];
	private static byte lastSampledMat;
	private static final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
	private static byte[] packetBuf = new byte[4096];
	private static int packetPos;
	private static final IdentityHashMap<Biome, String> biomePathCache = new IdentityHashMap<>(128);
	private static int sampleErrorCount;

	// Fixed 8192-entry 2-way open-addressed (wx>>2, wz>>2) -> short OCEAN_FLOOR_WG height cache (~80 KB, lazily allocated).
	// Eliminates 36% redundant border evals in 5x5 and 55.6% in 3x3 while keeping O(1) bounded probe time.
	private static final int HEIGHT_CACHE_SIZE = 8192;
	private static final int HEIGHT_CACHE_MASK = HEIGHT_CACHE_SIZE - 1;
	private static final long HEIGHT_CACHE_EMPTY = Long.MIN_VALUE;
	private static long @Nullable [] heightCacheKeys;
	private static short @Nullable [] heightCacheVals;

	private WebWorkerLodSampler() {
	}

	/** Attaches the worker-side transport pipe (called from {@link WebWorkerNet#startWorker()}). */
	static void attachServer(final WebLifecycleMsg.@Nullable Pipe out) {
		serverPipe = out;
	}

	private static void clearHeightCache() {
		if (heightCacheKeys != null) {
			Arrays.fill(heightCacheKeys, HEIGHT_CACHE_EMPTY);
		}
	}

	/** Clears all active sampling state when a singleplayer world stops or LOD disables. */
	public static void reset() {
		active = false;
		ringComplete = false;
		nearComplete = false;
		farComplete = false;
		nearRing = 0;
		nearEdge = 0;
		nearStep = 0;
		farRing = MID_RING_MAX + 1;
		farEdge = 0;
		farStep = 0;
		reqDimKey = "";
		reqDimBytes = new byte[0];
		sentDetailBits = null;
		trackOriginValid = false;
		cachedLevel = null;
		cachedLevelDimKey = "";
		cachedRandomState = null;
		cachedBiomeResolver = null;
		biomePathCache.clear();
		heightCacheKeys = null;
		heightCacheVals = null;
		sampleErrorCount = 0;
	}

	private static void clearTrackAt(final int originCx, final int originCz) {
		if (sentDetailBits == null) {
			sentDetailBits = new byte[TRACK_BYTES];
		} else {
			Arrays.fill(sentDetailBits, (byte) 0);
		}
		trackOriginCx = originCx;
		trackOriginCz = originCz;
		trackOriginValid = true;
	}

	/**
	 * Shifts the 2-bit-per-chunk {@code sentDetailBits} bitmap in-place to the new origin so
	 * already-sampled chunks in the overlapping window stay marked sent (zero 83 KB reallocation
	 * and avoids redundant full-horizon resampling every 32 chunks walked).
	 */
	static void recenterTrackAt(final int newOriginCx, final int newOriginCz) {
		byte[] bits = sentDetailBits;
		if (bits == null || !trackOriginValid) {
			clearTrackAt(newOriginCx, newOriginCz);
			return;
		}
		int dx = newOriginCx - trackOriginCx;
		int dz = newOriginCz - trackOriginCz;
		if (dx == 0 && dz == 0) {
			return;
		}
		if (Math.abs(dx) >= TRACK_SIDE || Math.abs(dz) >= TRACK_SIDE) {
			clearTrackAt(newOriginCx, newOriginCz);
			return;
		}
		if ((dx & 3) == 0) {
			final int rowBytes = TRACK_SIDE >>> 2;
			final int dxBytes = dx >> 2;
			if (dz >= 0) {
				for (int newLz = 0; newLz < TRACK_SIDE; newLz++) {
					copyOrZeroTrackRow(bits, newLz, newLz + dz, dxBytes, rowBytes);
				}
			} else {
				for (int newLz = TRACK_SIDE - 1; newLz >= 0; newLz--) {
					copyOrZeroTrackRow(bits, newLz, newLz + dz, dxBytes, rowBytes);
				}
			}
			trackOriginCx = newOriginCx;
			trackOriginCz = newOriginCz;
			return;
		}
		int deltaCell = dz * TRACK_SIDE + dx;
		if (deltaCell > 0) {
			for (int newLz = 0; newLz < TRACK_SIDE; newLz++) {
				int oldLz = newLz + dz;
				boolean zValid = oldLz >= 0 && oldLz < TRACK_SIDE;
				int newRow = newLz * TRACK_SIDE;
				int oldRow = oldLz * TRACK_SIDE;
				for (int newLx = 0; newLx < TRACK_SIDE; newLx++) {
					int oldLx = newLx + dx;
					int level = 0;
					if (zValid && oldLx >= 0 && oldLx < TRACK_SIDE) {
						int oldCell = oldRow + oldLx;
						level = (bits[oldCell >>> 2] >>> ((oldCell & 3) << 1)) & 3;
					}
					int newCell = newRow + newLx;
					int byteIdx = newCell >>> 2;
					int shift = (newCell & 3) << 1;
					bits[byteIdx] = (byte) ((bits[byteIdx] & ~(3 << shift)) | (level << shift));
				}
			}
		} else {
			for (int newLz = TRACK_SIDE - 1; newLz >= 0; newLz--) {
				int oldLz = newLz + dz;
				boolean zValid = oldLz >= 0 && oldLz < TRACK_SIDE;
				int newRow = newLz * TRACK_SIDE;
				int oldRow = oldLz * TRACK_SIDE;
				for (int newLx = TRACK_SIDE - 1; newLx >= 0; newLx--) {
					int oldLx = newLx + dx;
					int level = 0;
					if (zValid && oldLx >= 0 && oldLx < TRACK_SIDE) {
						int oldCell = oldRow + oldLx;
						level = (bits[oldCell >>> 2] >>> ((oldCell & 3) << 1)) & 3;
					}
					int newCell = newRow + newLx;
					int byteIdx = newCell >>> 2;
					int shift = (newCell & 3) << 1;
					bits[byteIdx] = (byte) ((bits[byteIdx] & ~(3 << shift)) | (level << shift));
				}
			}
		}
		trackOriginCx = newOriginCx;
		trackOriginCz = newOriginCz;
	}

	private static void copyOrZeroTrackRow(
		final byte[] bits,
		final int newLz,
		final int oldLz,
		final int dxBytes,
		final int rowBytes
	) {
		final int newRowByte = newLz * rowBytes;
		if (oldLz < 0 || oldLz >= TRACK_SIDE) {
			Arrays.fill(bits, newRowByte, newRowByte + rowBytes, (byte) 0);
			return;
		}
		final int oldRowByte = oldLz * rowBytes;
		if (dxBytes >= 0) {
			final int copyBytes = rowBytes - dxBytes;
			System.arraycopy(bits, oldRowByte + dxBytes, bits, newRowByte, copyBytes);
			if (dxBytes > 0) {
				Arrays.fill(bits, newRowByte + copyBytes, newRowByte + rowBytes, (byte) 0);
			}
		} else {
			final int pad = -dxBytes;
			final int copyBytes = rowBytes - pad;
			System.arraycopy(bits, oldRowByte, bits, newRowByte + pad, copyBytes);
			Arrays.fill(bits, newRowByte, newRowByte + pad, (byte) 0);
		}
	}

	/**
	 * Clears {@code sentDetailBits} entries strictly outside Chebyshev radius {@code keepRadius}
	 * around {@code (centerCx, centerCz)} so chunks evicted by the client cache are guaranteed to
	 * be resampled when the player flies back or expands render distance.
	 */
	static void clearOutsideRadius(final int centerCx, final int centerCz, final int keepRadius) {
		byte[] bits = sentDetailBits;
		if (bits == null || !trackOriginValid) {
			return;
		}
		final int minKeepLx = Math.max(0, centerCx - keepRadius - trackOriginCx + TRACK_HALF);
		final int maxKeepLx = Math.min(TRACK_SIDE - 1, centerCx + keepRadius - trackOriginCx + TRACK_HALF);
		final int minKeepLz = Math.max(0, centerCz - keepRadius - trackOriginCz + TRACK_HALF);
		final int maxKeepLz = Math.min(TRACK_SIDE - 1, centerCz + keepRadius - trackOriginCz + TRACK_HALF);
		if (minKeepLx > maxKeepLx || minKeepLz > maxKeepLz) {
			Arrays.fill(bits, (byte) 0);
			return;
		}
		for (int lz = 0; lz < TRACK_SIDE; lz++) {
			final int row = lz * TRACK_SIDE;
			if (lz < minKeepLz || lz > maxKeepLz) {
				int byteStart = row >>> 2;
				int byteEnd = (row + TRACK_SIDE) >>> 2;
				Arrays.fill(bits, byteStart, byteEnd, (byte) 0);
				continue;
			}
			for (int lx = 0; lx < minKeepLx; lx++) {
				int cell = row + lx;
				bits[cell >>> 2] &= (byte) ~(3 << ((cell & 3) << 1));
			}
			for (int lx = maxKeepLx + 1; lx < TRACK_SIDE; lx++) {
				int cell = row + lx;
				bits[cell >>> 2] &= (byte) ~(3 << ((cell & 3) << 1));
			}
		}
	}

	static void initTrackForTest(final int originCx, final int originCz) {
		clearTrackAt(originCx, originCz);
	}

	static int getSentDetailForTest(final int cx, final int cz) {
		return getSentDetail(cx, cz);
	}

	static void setSentDetailForTest(final int cx, final int cz, final int level) {
		setSentDetail(cx, cz, level);
	}

	static int getNearRingForTest() {
		return nearRing;
	}

	static int getFarRingForTest() {
		return farRing;
	}

	static void setFarRingForTest(final int ring) {
		farRing = ring;
		farEdge = 0;
		farStep = 0;
		farComplete = false;
	}

	static boolean isFarCompleteForTest() {
		return farComplete;
	}

	private static int getSentDetail(final int cx, final int cz) {
		byte[] bits = sentDetailBits;
		if (bits == null || !trackOriginValid) {
			return 0;
		}
		int lx = cx - trackOriginCx + TRACK_HALF;
		int lz = cz - trackOriginCz + TRACK_HALF;
		if (lx < 0 || lx >= TRACK_SIDE || lz < 0 || lz >= TRACK_SIDE) {
			return 0;
		}
		int cell = lz * TRACK_SIDE + lx;
		int byteIdx = cell >>> 2;
		int shift = (cell & 3) << 1;
		return (bits[byteIdx] >>> shift) & 3;
	}

	private static void setSentDetail(final int cx, final int cz, final int level) {
		byte[] bits = sentDetailBits;
		if (bits == null || !trackOriginValid) {
			return;
		}
		int lx = cx - trackOriginCx + TRACK_HALF;
		int lz = cz - trackOriginCz + TRACK_HALF;
		if (lx < 0 || lx >= TRACK_SIDE || lz < 0 || lz >= TRACK_SIDE) {
			return;
		}
		int cell = lz * TRACK_SIDE + lx;
		int byteIdx = cell >>> 2;
		int shift = (cell & 3) << 1;
		int cur = (bits[byteIdx] >>> shift) & 3;
		if (level > cur) {
			bits[byteIdx] = (byte) ((bits[byteIdx] & ~(3 << shift)) | ((level & 3) << shift));
		}
	}

	/** Handles {@code CH_LOD} control messages from the client page thread. */
	static void receiveOnServer(final byte[] msg) {
		if (msg == null || msg.length < 1) {
			return;
		}
		byte op = msg[0];
		if (op == WebWorkerLodBridge.OP_STOP) {
			reset();
			return;
		}
		if (op != WebWorkerLodBridge.OP_CONFIG || msg.length < 20) {
			return;
		}
		int p = 1;
		int epoch = WebWorkerLodBridge.readInt(msg, p);
		p += 4;
		int camCx = WebWorkerLodBridge.readInt(msg, p);
		p += 4;
		int camCz = WebWorkerLodBridge.readInt(msg, p);
		p += 4;
		int vanillaRd = Math.max(2, WebWorkerLodBridge.readUnsignedShort(msg, p));
		p += 2;
		int lodDist = Math.max(0, Math.min(MAX_RADIUS_CHUNKS, WebWorkerLodBridge.readUnsignedShort(msg, p)));
		p += 2;
		boolean lowEnd = msg[p++] != 0;
		int dimLen = WebWorkerLodBridge.readUnsignedShort(msg, p);
		p += 2;
		if (p + dimLen > msg.length) {
			return;
		}
		String dimKey = new String(msg, p, dimLen, StandardCharsets.UTF_8);

		final int prevCamCx = reqCamCx;
		final int prevCamCz = reqCamCz;
		final int prevLodDist = reqLodDist;

		boolean sessionChanged = (epoch != reqEpoch) || !dimKey.equals(reqDimKey);
		boolean movedOrResized = sessionChanged
			|| camCx != reqCamCx
			|| camCz != reqCamCz
			|| vanillaRd != reqVanillaRd
			|| lodDist != reqLodDist
			|| lowEnd != reqLowEnd;

		reqEpoch = epoch;
		if (!dimKey.equals(reqDimKey)) {
			reqDimKey = dimKey;
			reqDimBytes = dimKey.getBytes(StandardCharsets.UTF_8);
		}
		reqCamCx = camCx;
		reqCamCz = camCz;
		reqVanillaRd = vanillaRd;
		reqLodDist = lodDist;
		reqLowEnd = lowEnd;
		active = !dimKey.isEmpty() && lodDist > vanillaRd;

		if (!active) {
			nearComplete = true;
			farComplete = true;
			ringComplete = true;
			return;
		}

		if (sessionChanged || !trackOriginValid) {
			clearTrackAt(camCx, camCz);
			clearHeightCache();
			cachedLevel = null;
			cachedRandomState = null;
			cachedBiomeResolver = null;
			biomePathCache.clear();
			nearRing = computeStartRing(vanillaRd);
			nearEdge = 0;
			nearStep = 0;
			nearComplete = false;
			farRing = MID_RING_MAX + 1;
			farEdge = 0;
			farStep = 0;
			farComplete = (lodDist <= MID_RING_MAX);
			farAnchorCx = camCx;
			farAnchorCz = camCz;
			ringComplete = false;
			return;
		}

		if (Math.abs(camCx - trackOriginCx) > TRACK_RECENTER_DIST
			|| Math.abs(camCz - trackOriginCz) > TRACK_RECENTER_DIST) {
			// Keep horizontal delta a multiple of 4 so recenterTrackAt always takes the byte-aligned System.arraycopy path.
			int alignedCx = trackOriginCx + (((camCx - trackOriginCx) / 4) * 4);
			recenterTrackAt(alignedCx, camCz);
			clearOutsideRadius(camCx, camCz, lodDist + 4);
		}
		if (lodDist < prevLodDist) {
			// Client cache will evict chunks outside the shrunk radius; clear their sent bits immediately
			clearOutsideRadius(camCx, camCz, lodDist + 4);
		} else if (lodDist > prevLodDist) {
			// Expanding horizon: clear any stale bits outside previous radius and resume far sweep cleanly
			clearOutsideRadius(camCx, camCz, prevLodDist + 4);
			if (lodDist > MID_RING_MAX) {
				int resumeRing = Math.max(MID_RING_MAX + 1, Math.min(farRing, prevLodDist + 1));
				if (farComplete || farRing > resumeRing || farRing < MID_RING_MAX + 1) {
					farRing = resumeRing;
					farEdge = 0;
					farStep = 0;
				}
				farComplete = false;
			}
		}

		if (movedOrResized) {
			// Always reset near cursor so 5x5 / 3x3 detail around moving camera upgrades immediately
			nearRing = computeStartRing(vanillaRd);
			nearEdge = 0;
			nearStep = 0;
			nearComplete = false;

			// Persistent far cursor: NEVER reset farRing on normal flight steps so r=65..256 never starves!
			if (lodDist <= MID_RING_MAX) {
				farComplete = true;
			} else {
				boolean teleported = Math.abs(camCx - prevCamCx) > 48 || Math.abs(camCz - prevCamCz) > 48;
				if (teleported || farComplete || farRing < MID_RING_MAX + 1 || farRing > lodDist) {
					farRing = MID_RING_MAX + 1;
					farEdge = 0;
					farStep = 0;
					farAnchorCx = camCx;
					farAnchorCz = camCz;
					farComplete = false;
				}
			}
			ringComplete = nearComplete && farComplete;
		}
	}

	/**
	 * Starting Chebyshev ring for outward procedural spiral. Strictly inside
	 * {@code computeInnerSkipRadius(vanillaRd) / sqrt(2)} for all {@code vanillaRd >= 2} so
	 * zero circle-vs-square diagonal moats or startup/teleport rings are ever left unsampled.
	 */
	static int computeStartRing(final int vanillaRd) {
		return Math.max(1, Math.min(vanillaRd - 3, 4));
	}

	/**
	 * Inner circular skip radius (chunks). Chunks strictly inside {@code r < innerSkip} are
	 * skipped as immediately compiled vanilla terrain; everything at {@code r >= innerSkip}
	 * receives procedural backstop coverage (cleanly overridden once real chunks compile/capture).
	 */
	static int computeInnerSkipRadius(final int vanillaRd) {
		return Math.max(1, Math.min(vanillaRd - 2, 5));
	}

	/**
	 * Outer ring for high-detail 5x5 bilinear corner sampling, aligned tightly to the near-ring
	 * atlas reach so 2x2/1x1 full-360° distant horizons stream in rapidly.
	 */
	static int computeDetailRing(final int vanillaRd, final boolean lowEnd) {
		return lowEnd
			? Math.min(DETAIL_RING_LOW_END, Math.max(12, vanillaRd + 8))
			: Math.min(DETAIL_RING_DESKTOP, Math.max(20, vanillaRd + 14));
	}

	static boolean isSurfaceWaterBiome(final String bPath) {
		return bPath.contains("ocean");
	}

	/**
	 * Runs a strictly budgeted idle sampling slice inside {@link WebServerMain#loop()}.
	 * Returns {@code true} when work was performed and additional chunks remain in the current horizon.
	 */
	public static boolean tickIdle() {
		return tickIdle(false);
	}

	/**
	 * Runs a strictly budgeted sampling slice inside {@link WebServerMain#loop()}.
	 * When {@code genBusy} is true (off-thread {@link WebGenLane} workers have chunks in flight while
	 * the server worker itself is idle between ticks), uses a tiny {@code 0.75 ms} trickle cap so
	 * distant horizons continue streaming smoothly during fast flight without delaying server ticks.
	 */
	public static boolean tickIdle(final boolean genBusy) {
		if (!active || ringComplete || serverPipe == null) {
			return false;
		}
		MinecraftServer server = WebWorkerServer.current();
		if (server == null || server.isPaused()) {
			return false;
		}
		ServerLevel level = resolveLevel(server, reqDimKey);
		if (level == null) {
			return false;
		}
		// Skip ceiling dimensions (e.g. Nether) where top-down OCEAN_FLOOR_WG hits the Y=127 bedrock roof
		if (level.dimensionType().hasCeiling()) {
			ringComplete = true;
			return false;
		}

		ServerChunkCache scc = level.getChunkSource();
		ChunkGenerator gen = scc.getGenerator();
		RandomState rs = scc.randomState();
		if (gen == null || rs == null) {
			return false;
		}
		ensureCachedResolver(level, gen, rs);
		if (cachedBiomeResolver == null) {
			return false;
		}

		final boolean lowEnd = reqLowEnd;
		final long budgetNs = genBusy
			? TRICKLE_BUDGET_NS
			: (lowEnd ? IDLE_BUDGET_LOW_END_NS : IDLE_BUDGET_DESKTOP_NS);
		final long startNs = System.nanoTime();
		final long deadlineNs = startNs + budgetNs;
		final int maxR = Math.min(reqLodDist, MAX_RADIUS_CHUNKS);
		final int maxRadSq = (maxR + 1) * (maxR + 1);
		final int innerSkip = computeInnerSkipRadius(reqVanillaRd);
		final int innerSkipSq = innerSkip * innerSkip;
		final int detailRing = computeDetailRing(reqVanillaRd, lowEnd);
		final int maxBatchNear = genBusy
			? (lowEnd ? 1 : 2)
			: (lowEnd ? MAX_BATCH_CHUNKS_LOW_END : MAX_BATCH_CHUNKS_DESKTOP);
		final int maxBatchFar = genBusy
			? (lowEnd ? 6 : 16)
			: (lowEnd ? MAX_FAR_BATCH_LOW_END : MAX_FAR_BATCH_DESKTOP);
		final boolean farPending = (maxR > MID_RING_MAX) && !farComplete;
		final int nearCap = farPending ? Math.max(1, maxBatchNear >>> 1) : maxBatchNear;
		final long nearDeadlineNs = farPending ? (startNs + (budgetNs >>> 1)) : deadlineNs;
		final int maxSkipCheck = genBusy ? 512 : 2048;
		final int nearMaxR = Math.min(maxR, MID_RING_MAX);
		final boolean isEnd = "minecraft:the_end".equals(reqDimKey);
		final int seaLevel = gen.getSeaLevel();
		final int minY = level.getMinY();

		byte[] dimBytes = reqDimBytes;
		int dimLen = Math.min(dimBytes.length, 0xFFFF);
		int headerSize = 1 + 4 + 2 + dimLen + 2;
		ensurePacketCap(headerSize + nearCap * 192 + maxBatchFar * 32);
		packetBuf[0] = WebWorkerLodBridge.OP_BATCH;
		WebWorkerLodBridge.writeInt(packetBuf, 1, reqEpoch);
		WebWorkerLodBridge.writeShort(packetBuf, 5, dimLen);
		System.arraycopy(dimBytes, 0, packetBuf, 7, dimLen);
		int countOffset = 7 + dimLen;
		packetPos = headerSize;

		int batchCount = 0;
		int nearSent = 0;
		int skippedThisTurn = 0;

		// Phase 1: Near/mid cursor (innerSkip .. min(maxR, 64)) for 5x5 / 3x3 detail
		// Capped to half budget & nearCap when far horizon is still filling so flight never starves Phase 2!
		while (!nearComplete && nearRing <= nearMaxR) {
			if (nearSent >= nearCap) {
				break;
			}
			if (nearSent > 0 && System.nanoTime() >= nearDeadlineNs) {
				break;
			}
			if (skippedThisTurn >= maxSkipCheck && System.nanoTime() >= nearDeadlineNs) {
				break;
			}

			int r = nearRing;
			int dx;
			int dz;
			if (nearEdge == 0) {
				dx = -r + nearStep;
				dz = -r;
				if (++nearStep > 2 * r) {
					nearEdge = 1;
					nearStep = 0;
				}
			} else if (nearEdge == 1) {
				dx = -r + nearStep;
				dz = r;
				if (++nearStep > 2 * r) {
					nearEdge = 2;
					nearStep = 0;
				}
			} else if (nearEdge == 2) {
				dx = -r;
				dz = -(r - 1) + nearStep;
				if (++nearStep >= 2 * r - 1) {
					nearEdge = 3;
					nearStep = 0;
				}
			} else {
				dx = r;
				dz = -(r - 1) + nearStep;
				if (++nearStep >= 2 * r - 1) {
					nearRing++;
					nearEdge = 0;
					nearStep = 0;
				}
			}

			final int distSq = dx * dx + dz * dz;
			if (distSq < innerSkipSq || distSq > maxRadSq) {
				skippedThisTurn++;
				continue;
			}
			int cx = reqCamCx + dx;
			int cz = reqCamCz + dz;

			int gridN;
			int wantDetail;
			boolean useBilinear5x5 = false;
			boolean useBilinear3x3 = false;
			if (cachedIsFlat) {
				gridN = 1;
				wantDetail = 3;
			} else if (r <= detailRing) {
				gridN = 4;
				wantDetail = 3;
				useBilinear5x5 = true;
			} else {
				gridN = 2;
				wantDetail = 2;
				useBilinear3x3 = true;
			}

			if (getSentDetail(cx, cz) >= wantDetail) {
				skippedThisTurn++;
				continue;
			}

			try {
				if (useBilinear5x5) {
					boolean hasWater = sampleChunkBilinear5x5(level, gen, rs, cachedBiomeResolver, cx, cz, seaLevel, minY, isEnd);
					appendBilinear5x5ToPacket(cx, cz, hasWater);
				} else if (useBilinear3x3) {
					boolean hasWater = sampleChunkBilinear3x3(level, gen, rs, cachedBiomeResolver, cx, cz, seaLevel, minY, isEnd);
					appendBilinear3x3ToPacket(cx, cz, hasWater);
				} else {
					boolean hasWater = sampleChunk(level, gen, rs, cachedBiomeResolver, cx, cz, gridN, seaLevel, minY, isEnd);
					appendChunkToPacket(cx, cz, gridN, hasWater);
				}
				setSentDetail(cx, cz, wantDetail);
				nearSent++;
				batchCount++;
			} catch (Throwable t) {
				if (sampleErrorCount < 3) {
					sampleErrorCount++;
					System.out.println("[weblod-srv] sample error at (" + cx + "," + cz + "): " + t);
				}
				setSentDetail(cx, cz, wantDetail);
				break;
			}
		}
		if (nearRing > nearMaxR) {
			nearComplete = true;
		}

		// Phase 2: Persistent far cursor (65 .. maxR) for 1x1 L4 horizon (runs concurrently with
		// Phase 1 in every tick whenever deadline has headroom -> 256ch fills smoothly even during flight!)
		if (maxR <= MID_RING_MAX) {
			farComplete = true;
		} else if (!farComplete && System.nanoTime() < deadlineNs) {
			if (farRing <= MID_RING_MAX) {
				farRing = MID_RING_MAX + 1;
				farEdge = 0;
				farStep = 0;
			}
			int farSent = 0;
			while (farRing <= maxR) {
				if (farSent >= maxBatchFar) {
					break;
				}
				if (farSent > 0 && System.nanoTime() >= deadlineNs) {
					break;
				}
				if (skippedThisTurn >= maxSkipCheck && System.nanoTime() >= deadlineNs) {
					break;
				}

				int r = farRing;
				int dx;
				int dz;
				if (farEdge == 0) {
					dx = -r + farStep;
					dz = -r;
					if (++farStep > 2 * r) {
						farEdge = 1;
						farStep = 0;
					}
				} else if (farEdge == 1) {
					dx = -r + farStep;
					dz = r;
					if (++farStep > 2 * r) {
						farEdge = 2;
						farStep = 0;
					}
				} else if (farEdge == 2) {
					dx = -r;
					dz = -(r - 1) + farStep;
					if (++farStep >= 2 * r - 1) {
						farEdge = 3;
						farStep = 0;
					}
				} else {
					dx = r;
					dz = -(r - 1) + farStep;
					if (++farStep >= 2 * r - 1) {
						farRing++;
						farEdge = 0;
						farStep = 0;
					}
				}

				final int distSq = dx * dx + dz * dz;
				if (distSq < innerSkipSq || distSq > maxRadSq) {
					skippedThisTurn++;
					continue;
				}
				int cx = reqCamCx + dx;
				int cz = reqCamCz + dz;
				final int wantDetail = cachedIsFlat ? 3 : 1;
				if (getSentDetail(cx, cz) >= wantDetail) {
					skippedThisTurn++;
					continue;
				}

				try {
					boolean hasWater = sampleChunk(level, gen, rs, cachedBiomeResolver, cx, cz, 1, seaLevel, minY, isEnd);
					appendChunkToPacket(cx, cz, 1, hasWater);
					setSentDetail(cx, cz, wantDetail);
					farSent++;
					batchCount++;
				} catch (Throwable t) {
					if (sampleErrorCount < 3) {
						sampleErrorCount++;
						System.out.println("[weblod-srv] sample error at (" + cx + "," + cz + "): " + t);
					}
					setSentDetail(cx, cz, wantDetail);
					break;
				}
			}

			if (farRing > maxR) {
				if (reqCamCx != farAnchorCx || reqCamCz != farAnchorCz) {
					// Player moved during far sweep -> re-anchor once to fill leading/trailing crescent
					farAnchorCx = reqCamCx;
					farAnchorCz = reqCamCz;
					farRing = MID_RING_MAX + 1;
					farEdge = 0;
					farStep = 0;
				} else {
					farComplete = true;
				}
			}
		}

		ringComplete = nearComplete && farComplete;

		if (batchCount > 0) {
			WebWorkerLodBridge.writeShort(packetBuf, countOffset, batchCount);
			serverPipe.post(packetBuf, 0, packetPos);
		}
		return !ringComplete && (batchCount > 0 || skippedThisTurn > 0);
	}

	private static @Nullable ServerLevel resolveLevel(final MinecraftServer server, final String dimKey) {
		if (cachedLevel != null && cachedLevel.getServer() == server) {
			if (dimKey.equals(cachedLevelDimKey)) {
				return cachedLevel;
			}
		}
		for (ServerLevel lvl : server.getAllLevels()) {
			if (lvl != null) {
				String key = lvl.dimension().identifier().toString();
				if (dimKey.equals(key)) {
					cachedLevelDimKey = key;
					return lvl;
				}
			}
		}
		return null;
	}

	private static void ensureCachedResolver(final ServerLevel level, final ChunkGenerator gen, final RandomState rs) {
		if (cachedLevel == level && cachedRandomState == rs && cachedBiomeResolver != null) {
			return;
		}
		clearHeightCache();
		cachedLevel = level;
		cachedRandomState = rs;
		cachedBiomeResolver = gen.getBiomeSource().createCachingResolver(rs);
		cachedIsFlat = gen instanceof FlatLevelSource;
		if (cachedIsFlat) {
			FlatLevelSource flat = (FlatLevelSource) gen;
			List<BlockState> layers = flat.settings().getLayers();
			int topIdx = -1;
			BlockState topState = null;
			for (int i = layers.size() - 1; i >= 0; i--) {
				BlockState st = layers.get(i);
				if (st != null && !st.isAir()) {
					topIdx = i;
					topState = st;
					break;
				}
			}
			cachedFlatY = topIdx >= 0 ? (level.getMinY() + topIdx) : EMPTY_Y;
			cachedFlatRgb = resolveFlatTopRgb(level, topState, flat.settings().getBiome());
			cachedFlatMat = WebLodMaterials.classifyBlockState(topState);
		}
	}

	private static int sampleOceanFloorHeightCached(
		final ServerLevel level,
		final ChunkGenerator gen,
		final RandomState rs,
		final int wx,
		final int wz
	) {
		long[] keys = heightCacheKeys;
		short[] vals = heightCacheVals;
		if (keys == null) {
			keys = new long[HEIGHT_CACHE_SIZE];
			Arrays.fill(keys, HEIGHT_CACHE_EMPTY);
			vals = new short[HEIGHT_CACHE_SIZE];
			heightCacheKeys = keys;
			heightCacheVals = vals;
		}
		final int qx = wx >> 2;
		final int qz = wz >> 2;
		final long key = (((long) qx) << 32) | (qz & 0xFFFFFFFFL);
		int hash = (qx * 0x9E3779B9) ^ (qz * 0x85EBCA6B);
		hash ^= (hash >>> 16);
		final int slot = (hash & HEIGHT_CACHE_MASK) & ~1;
		if (keys[slot] == key) {
			return vals[slot];
		}
		if (keys[slot + 1] == key) {
			return vals[slot + 1];
		}
		final int h = gen.getFirstFreeHeight(wx, wz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) - 1;
		final short sh = (short) h;
		if (keys[slot] == HEIGHT_CACHE_EMPTY) {
			keys[slot] = key;
			vals[slot] = sh;
		} else if (keys[slot + 1] == HEIGHT_CACHE_EMPTY) {
			keys[slot + 1] = key;
			vals[slot + 1] = sh;
		} else {
			keys[slot + 1] = keys[slot];
			vals[slot + 1] = vals[slot];
			keys[slot] = key;
			vals[slot] = sh;
		}
		return sh;
	}

	private static int resolveFlatTopRgb(
		final ServerLevel level,
		final @Nullable BlockState topState,
		final @Nullable Holder<Biome> biomeHolder
	) {
		if (topState == null) {
			return 0x79A64C;
		}
		if (topState.is(Blocks.GRASS_BLOCK)) {
			Biome biome = biomeHolder != null ? biomeHolder.value() : null;
			String path = biomeHolder != null ? biomePath(biomeHolder) : "plains";
			return scaleRgb256(resolveGrassRgb(biome, path), GRASS_TEX_LUMA_256);
		}
		MapColor mc = topState.getMapColor(level, BlockPos.ZERO);
		if (mc != null && mc != MapColor.NONE) {
			return mc.col & 0xFFFFFF;
		}
		return 0x79A64C;
	}

	/**
	 * Resolves safe water surface Y for a column whose {@code OCEAN_FLOOR_WG - 1} equals
	 * {@code floorY} and whose {@code WORLD_SURFACE_WG - 1} at the <b>exact same (x, z)</b>
	 * equals {@code rawSurfYAtFloor}. Clamps strictly to {@code seaLevel - 1} so cliff-adjacent
	 * river/ocean cells can never synthesize water towers above sea level.
	 */
	static int resolveSubmergedSurfaceY(final int floorY, final int rawSurfYAtFloor, final int seaLevel) {
		if (floorY >= seaLevel) {
			return EMPTY_Y;
		}
		int clamped = Math.min(rawSurfYAtFloor, seaLevel - 1);
		return clamped > floorY ? clamped : EMPTY_Y;
	}

	private static final short[] sCornerClampScratch = new short[25];

	/**
	 * Lower median (2nd smallest) of 4 heights: rejects both single-point and 2-point vertical
	 * spires as well as single-point cave/ravine pits while preserving 3-of-4 plateaus and slopes.
	 */
	static int lowerMedian4(int a, int b, int c, int d) {
		int t;
		if (a > b) { t = a; a = b; b = t; }
		if (c > d) { t = c; c = d; d = t; }
		if (a > c) { t = a; a = c; c = t; }
		if (b > d) { t = b; b = d; d = t; }
		if (b > c) { t = b; b = c; c = t; }
		return b;
	}

	/**
	 * Clamps isolated interior corner spikes ({@code 1 <= gx, gz <= side - 2}) without modifying
	 * any boundary corner ({@code 0} or {@code side - 1}), keeping chunk seams 100% crack-free
	 * while suppressing narrow procedural terrain spires.
	 */
	static void clampInteriorCornerSpikes(final short[] corners, final int side, final int maxExcess) {
		if (corners == null || side < 3 || corners.length < side * side) {
			return;
		}
		final int total = side * side;
		for (int i = 0; i < total; i++) {
			sCornerClampScratch[i] = corners[i];
		}
		for (int gz = 1; gz < side - 1; gz++) {
			final int row = gz * side;
			for (int gx = 1; gx < side - 1; gx++) {
				final short cur = sCornerClampScratch[row + gx];
				if (cur == EMPTY_Y) {
					continue;
				}
				final short n0 = sCornerClampScratch[row - side + gx];
				final short n1 = sCornerClampScratch[row + side + gx];
				final short n2 = sCornerClampScratch[row + gx - 1];
				final short n3 = sCornerClampScratch[row + gx + 1];
				if (n0 == EMPTY_Y || n1 == EMPTY_Y || n2 == EMPTY_Y || n3 == EMPTY_Y) {
					continue;
				}
				int maxN = n0;
				if (n1 > maxN) maxN = n1;
				if (n2 > maxN) maxN = n2;
				if (n3 > maxN) maxN = n3;
				int cap = maxN + maxExcess;
				if (cur > cap) {
					corners[row + gx] = (short) cap;
				}
			}
		}
	}

	/**
	 * Samples a chunk-border-continuous 5x5 corner height grid ({@code lx, lz in 0,4,8,12,16})
	 * paired with 4x4 cell biome/material/water properties so {@code WebLodChunkData.fillFromBilinear5x5}
	 * reconstructs smooth 1-block-per-step Minecraft mountain slopes with zero 4x4 pillars and zero
	 * chunk-border cracks at only 25 {@code getBaseHeight} evaluations per chunk.
	 */
	private static boolean sampleChunkBilinear5x5(
		final ServerLevel level,
		final ChunkGenerator gen,
		final RandomState rs,
		final NoiseBiomeResolver biomeResolver,
		final int cx,
		final int cz,
		final int seaLevel,
		final int minY,
		final boolean isEnd
	) {
		final int baseX = cx << 4;
		final int baseZ = cz << 4;

		// 1. Sample 5x5 exact corner heights (indices 0..4 => local 0, 4, 8, 12, 16)
		for (int gz = 0; gz < 5; gz++) {
			final int wz = baseZ + (gz << 2);
			final int row = gz * 5;
			for (int gx = 0; gx < 5; gx++) {
				final int wx = baseX + (gx << 2);
				final int h = sampleOceanFloorHeightCached(level, gen, rs, wx, wz);
				if (isEnd) {
					sCornerY25[row + gx] = (h <= minY) ? EMPTY_Y : (short) h;
				} else {
					sCornerY25[row + gx] = (short) Math.max(minY, h);
				}
			}
		}
		if (!isEnd) {
			clampInteriorCornerSpikes(sCornerY25, 5, 24);
		}

		// 2. Sample 4x4 cell biome / material / water using the 4 bounding corners (zero extra solid height calls!)
		boolean hasWater = false;
		for (int gz = 0; gz < 4; gz++) {
			final int wz = baseZ + (gz << 2) + 2;
			final int cRow0 = gz * 5;
			final int cRow1 = cRow0 + 5;
			final int dstRow = gz << 2;
			for (int gx = 0; gx < 4; gx++) {
				final int wx = baseX + (gx << 2) + 2;
				final int idx = dstRow + gx;
				final short c00 = sCornerY25[cRow0 + gx];
				final short c10 = sCornerY25[cRow0 + gx + 1];
				final short c01 = sCornerY25[cRow1 + gx];
				final short c11 = sCornerY25[cRow1 + gx + 1];

				if (isEnd) {
					boolean anySolid = c00 != EMPTY_Y || c10 != EMPTY_Y || c01 != EMPTY_Y || c11 != EMPTY_Y;
					sSolidRgb[idx] = anySolid ? END_STONE_RGB : 0;
					sSolidMat[idx] = anySolid ? WebLodMaterials.MAT_END_STONE : WebLodMaterials.MAT_NONE;
					sWaterY[idx] = EMPTY_Y;
					sWaterRgb[idx] = 0;
					continue;
				}

				int avgY = (c00 + c10 + c01 + c11 + 2) >> 2;
				int minC = c00;
				int maxC = c00;
				int lowWx = baseX + (gx << 2);
				int lowWz = baseZ + (gz << 2);
				if (c10 < minC) { minC = c10; lowWx = baseX + ((gx + 1) << 2); lowWz = baseZ + (gz << 2); }
				if (c10 > maxC) { maxC = c10; }
				if (c01 < minC) { minC = c01; lowWx = baseX + (gx << 2); lowWz = baseZ + ((gz + 1) << 2); }
				if (c01 > maxC) { maxC = c01; }
				if (c11 < minC) { minC = c11; lowWx = baseX + ((gx + 1) << 2); lowWz = baseZ + ((gz + 1) << 2); }
				if (c11 > maxC) { maxC = c11; }

				int sampleBiomeY = Math.max(avgY, seaLevel);
				Holder<Biome> holder = biomeResolver.getNoiseBiome(wx >> 2, sampleBiomeY >> 2, wz >> 2);
				Biome biome = holder != null ? holder.value() : null;
				String bPath = holder != null ? biomePath(holder) : "";

				boolean steepDryCliff = (maxC - minC) >= 24
					&& !isSurfaceWaterBiome(bPath)
					&& !bPath.contains("river")
					&& !bPath.contains("swamp")
					&& !bPath.contains("beach");
				if (minC < seaLevel && !steepDryCliff) {
					int surfY;
					if (isSurfaceWaterBiome(bPath)) {
						surfY = seaLevel - 1;
					} else {
						// Always compare WORLD_SURFACE_WG at (lowWx, lowWz) — the exact same (x, z)
						// where minC (OCEAN_FLOOR_WG) was measured — and clamp <= seaLevel - 1 so
						// cliff walls bordering rivers/bays never produce water towers.
						int rawSurf = gen.getFirstFreeHeight(lowWx, lowWz, Heightmap.Types.WORLD_SURFACE_WG, level, rs) - 1;
						surfY = resolveSubmergedSurfaceY(minC, rawSurf, seaLevel);
					}
					if (surfY != EMPTY_Y && surfY > minC) {
						hasWater = true;
						sWaterY[idx] = (short) surfY;
						int wRgb = biome != null ? (biome.getWaterColor() & 0xFFFFFF) : DEFAULT_WATER_RGB;
						if (wRgb == 0) {
							wRgb = DEFAULT_WATER_RGB;
						}
						sWaterRgb[idx] = scaleRgb256(wRgb, WATER_TEX_LUMA_256);
						if (avgY < surfY) {
							int depth = surfY - avgY;
							if (bPath.contains("badlands")) {
								sSolidRgb[idx] = RED_SAND_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_RED_SAND;
							} else if (depth <= 5 || bPath.contains("warm") || bPath.contains("beach") || bPath.contains("desert")) {
								sSolidRgb[idx] = SAND_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_SAND;
							} else if (bPath.contains("mangrove") || bPath.contains("swamp")) {
								sSolidRgb[idx] = MUD_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_MUD;
							} else {
								sSolidRgb[idx] = GRAVEL_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_GRAVEL;
							}
						} else {
							// Mostly dry shoreline: keep natural shore material while submerged sub-blocks stay underwater
							sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, avgY, wz, seaLevel);
							sSolidMat[idx] = lastSampledMat;
						}
					} else {
						sWaterY[idx] = EMPTY_Y;
						sWaterRgb[idx] = 0;
						sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, avgY, wz, seaLevel);
						sSolidMat[idx] = lastSampledMat;
					}
				} else {
					sWaterY[idx] = EMPTY_Y;
					sWaterRgb[idx] = 0;
					sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, avgY, wz, seaLevel);
					sSolidMat[idx] = lastSampledMat;
				}
			}
		}
		return hasWater;
	}

	/**
	 * Samples a chunk-border-continuous 3x3 corner height grid ({@code lx, lz in 0, 8, 16})
	 * paired with 2x2 cell biome/material/water properties for the mid-range ring
	 * ({@code detailRing < r <= 64}) so {@code Mip 1} (2x2) and {@code Mip 2} (4x4) hills and
	 * mountains interpolate smooth diagonal slopes instead of flat 8x8 monolith towers, while
	 * sharing exact boundary corners with adjacent 5x5 and 3x3 chunks at only 9 height queries.
	 */
	private static boolean sampleChunkBilinear3x3(
		final ServerLevel level,
		final ChunkGenerator gen,
		final RandomState rs,
		final NoiseBiomeResolver biomeResolver,
		final int cx,
		final int cz,
		final int seaLevel,
		final int minY,
		final boolean isEnd
	) {
		final int baseX = cx << 4;
		final int baseZ = cz << 4;

		// 1. Sample 3x3 exact corner heights (indices 0..2 => local 0, 8, 16)
		for (int gz = 0; gz < 3; gz++) {
			final int wz = baseZ + (gz << 3);
			final int row = gz * 3;
			for (int gx = 0; gx < 3; gx++) {
				final int wx = baseX + (gx << 3);
				final int h = sampleOceanFloorHeightCached(level, gen, rs, wx, wz);
				if (isEnd) {
					sCornerY9[row + gx] = (h <= minY) ? EMPTY_Y : (short) h;
				} else {
					sCornerY9[row + gx] = (short) Math.max(minY, h);
				}
			}
		}
		if (!isEnd) {
			clampInteriorCornerSpikes(sCornerY9, 3, 28);
		}

		// 2. Sample 2x2 cell biome / material / water using the 4 bounding corners
		boolean hasWater = false;
		for (int gz = 0; gz < 2; gz++) {
			final int wz = baseZ + (gz << 3) + 4;
			final int cRow0 = gz * 3;
			final int cRow1 = cRow0 + 3;
			final int dstRow = gz << 1;
			for (int gx = 0; gx < 2; gx++) {
				final int wx = baseX + (gx << 3) + 4;
				final int idx = dstRow + gx;
				final short c00 = sCornerY9[cRow0 + gx];
				final short c10 = sCornerY9[cRow0 + gx + 1];
				final short c01 = sCornerY9[cRow1 + gx];
				final short c11 = sCornerY9[cRow1 + gx + 1];

				if (isEnd) {
					boolean anySolid = c00 != EMPTY_Y || c10 != EMPTY_Y || c01 != EMPTY_Y || c11 != EMPTY_Y;
					sSolidRgb[idx] = anySolid ? END_STONE_RGB : 0;
					sSolidMat[idx] = anySolid ? WebLodMaterials.MAT_END_STONE : WebLodMaterials.MAT_NONE;
					sWaterY[idx] = EMPTY_Y;
					sWaterRgb[idx] = 0;
					continue;
				}

				int avgY = (c00 + c10 + c01 + c11 + 2) >> 2;
				int minC = c00;
				int maxC = c00;
				int lowWx = baseX + (gx << 3);
				int lowWz = baseZ + (gz << 3);
				if (c10 < minC) { minC = c10; lowWx = baseX + ((gx + 1) << 3); lowWz = baseZ + (gz << 3); }
				if (c10 > maxC) { maxC = c10; }
				if (c01 < minC) { minC = c01; lowWx = baseX + (gx << 3); lowWz = baseZ + ((gz + 1) << 3); }
				if (c01 > maxC) { maxC = c01; }
				if (c11 < minC) { minC = c11; lowWx = baseX + ((gx + 1) << 3); lowWz = baseZ + ((gz + 1) << 3); }
				if (c11 > maxC) { maxC = c11; }

				int sampleBiomeY = Math.max(avgY, seaLevel);
				Holder<Biome> holder = biomeResolver.getNoiseBiome(wx >> 2, sampleBiomeY >> 2, wz >> 2);
				Biome biome = holder != null ? holder.value() : null;
				String bPath = holder != null ? biomePath(holder) : "";

				boolean steepDryCliff = (maxC - minC) >= 24
					&& !isSurfaceWaterBiome(bPath)
					&& !bPath.contains("river")
					&& !bPath.contains("swamp")
					&& !bPath.contains("beach");
				if (minC < seaLevel && !steepDryCliff) {
					int surfY;
					if (isSurfaceWaterBiome(bPath)) {
						surfY = seaLevel - 1;
					} else {
						// Always compare WORLD_SURFACE_WG at (lowWx, lowWz) — the exact same (x, z)
						// where minC (OCEAN_FLOOR_WG) was measured — and clamp <= seaLevel - 1 so
						// cliff walls bordering rivers/bays never produce water towers.
						int rawSurf = gen.getFirstFreeHeight(lowWx, lowWz, Heightmap.Types.WORLD_SURFACE_WG, level, rs) - 1;
						surfY = resolveSubmergedSurfaceY(minC, rawSurf, seaLevel);
					}
					if (surfY != EMPTY_Y && surfY > minC) {
						hasWater = true;
						sWaterY[idx] = (short) surfY;
						int wRgb = biome != null ? (biome.getWaterColor() & 0xFFFFFF) : DEFAULT_WATER_RGB;
						if (wRgb == 0) {
							wRgb = DEFAULT_WATER_RGB;
						}
						sWaterRgb[idx] = scaleRgb256(wRgb, WATER_TEX_LUMA_256);
						if (avgY < surfY) {
							int depth = surfY - avgY;
							if (bPath.contains("badlands")) {
								sSolidRgb[idx] = RED_SAND_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_RED_SAND;
							} else if (depth <= 5 || bPath.contains("warm") || bPath.contains("beach") || bPath.contains("desert")) {
								sSolidRgb[idx] = SAND_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_SAND;
							} else if (bPath.contains("mangrove") || bPath.contains("swamp")) {
								sSolidRgb[idx] = MUD_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_MUD;
							} else {
								sSolidRgb[idx] = GRAVEL_RGB;
								sSolidMat[idx] = WebLodMaterials.MAT_GRAVEL;
							}
						} else {
							sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, avgY, wz, seaLevel);
							sSolidMat[idx] = lastSampledMat;
						}
					} else {
						sWaterY[idx] = EMPTY_Y;
						sWaterRgb[idx] = 0;
						sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, avgY, wz, seaLevel);
						sSolidMat[idx] = lastSampledMat;
					}
				} else {
					sWaterY[idx] = EMPTY_Y;
					sWaterRgb[idx] = 0;
					sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, avgY, wz, seaLevel);
					sSolidMat[idx] = lastSampledMat;
				}
			}
		}
		return hasWater;
	}

	private static boolean sampleChunk(
		final ServerLevel level,
		final ChunkGenerator gen,
		final RandomState rs,
		final NoiseBiomeResolver biomeResolver,
		final int cx,
		final int cz,
		final int gridN,
		final int seaLevel,
		final int minY,
		final boolean isEnd
	) {
		final int cells = gridN * gridN;
		if (cachedIsFlat) {
			Arrays.fill(sSolidY, 0, cells, (short) cachedFlatY);
			Arrays.fill(sSolidRgb, 0, cells, cachedFlatRgb);
			Arrays.fill(sSolidMat, 0, cells, cachedFlatMat);
			return false;
		}

		final int step = 16 / gridN;
		final int halfStep = step >>> 1;
		final int baseX = cx << 4;
		final int baseZ = cz << 4;
		boolean hasWater = false;

		for (int gz = 0; gz < gridN; gz++) {
			final int wz = baseZ + gz * step + halfStep;
			final int row = gz * gridN;
			for (int gx = 0; gx < gridN; gx++) {
				final int wx = baseX + gx * step + halfStep;
				final int idx = row + gx;
				final int h;
				int surfSampleX = wx;
				int surfSampleZ = wz;
				if (gridN == 1 && !isEnd) {
					// 4-quadrant lower-median sampling prevents a single narrow mountain/badlands spire
					// at (baseX+8, baseZ+8) from lifting an entire 16x16 L4 chunk column into the sky.
					int h0 = sampleOceanFloorHeightCached(level, gen, rs, baseX + 4, baseZ + 4);
					int h1 = sampleOceanFloorHeightCached(level, gen, rs, baseX + 12, baseZ + 4);
					int h2 = sampleOceanFloorHeightCached(level, gen, rs, baseX + 4, baseZ + 12);
					int h3 = sampleOceanFloorHeightCached(level, gen, rs, baseX + 12, baseZ + 12);
					h = lowerMedian4(h0, h1, h2, h3);
					if (h == h0) {
						surfSampleX = baseX + 4;
						surfSampleZ = baseZ + 4;
					} else if (h == h1) {
						surfSampleX = baseX + 12;
						surfSampleZ = baseZ + 4;
					} else if (h == h2) {
						surfSampleX = baseX + 4;
						surfSampleZ = baseZ + 12;
					} else {
						surfSampleX = baseX + 12;
						surfSampleZ = baseZ + 12;
					}
				} else if (((wx | wz) & 3) == 0) {
					h = sampleOceanFloorHeightCached(level, gen, rs, wx, wz);
				} else {
					h = gen.getFirstFreeHeight(wx, wz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs) - 1;
				}

				if (isEnd) {
					if (h <= minY) {
						sSolidY[idx] = EMPTY_Y;
						sSolidRgb[idx] = 0;
						sSolidMat[idx] = WebLodMaterials.MAT_NONE;
					} else {
						sSolidY[idx] = (short) h;
						sSolidRgb[idx] = END_STONE_RGB;
						sSolidMat[idx] = WebLodMaterials.MAT_END_STONE;
					}
					sWaterY[idx] = EMPTY_Y;
					sWaterRgb[idx] = 0;
					continue;
				}

				int solidY = Math.max(minY, h);
				int sampleBiomeY = Math.max(solidY, seaLevel);
				Holder<Biome> holder = biomeResolver.getNoiseBiome(wx >> 2, sampleBiomeY >> 2, wz >> 2);
				Biome biome = holder != null ? holder.value() : null;
				String bPath = holder != null ? biomePath(holder) : "";

				if (solidY != EMPTY_Y && solidY < seaLevel) {
					int surfY = isSurfaceWaterBiome(bPath)
						? (seaLevel - 1)
						: resolveSubmergedSurfaceY(solidY, gen.getFirstFreeHeight(surfSampleX, surfSampleZ, Heightmap.Types.WORLD_SURFACE_WG, level, rs) - 1, seaLevel);
					if (surfY != EMPTY_Y && surfY <= seaLevel - 1 && solidY < surfY) {
						hasWater = true;
						sWaterY[idx] = (short) surfY;
						int wRgb = biome != null ? (biome.getWaterColor() & 0xFFFFFF) : DEFAULT_WATER_RGB;
						if (wRgb == 0) {
							wRgb = DEFAULT_WATER_RGB;
						}
						sWaterRgb[idx] = scaleRgb256(wRgb, WATER_TEX_LUMA_256);
						int depth = surfY - solidY;
						sSolidY[idx] = (short) solidY;
						if (bPath.contains("badlands")) {
							sSolidRgb[idx] = RED_SAND_RGB;
							sSolidMat[idx] = WebLodMaterials.MAT_RED_SAND;
						} else if (depth <= 5 || bPath.contains("warm") || bPath.contains("beach") || bPath.contains("desert")) {
							sSolidRgb[idx] = SAND_RGB;
							sSolidMat[idx] = WebLodMaterials.MAT_SAND;
						} else if (bPath.contains("mangrove") || bPath.contains("swamp")) {
							sSolidRgb[idx] = MUD_RGB;
							sSolidMat[idx] = WebLodMaterials.MAT_MUD;
						} else {
							sSolidRgb[idx] = GRAVEL_RGB;
							sSolidMat[idx] = WebLodMaterials.MAT_GRAVEL;
						}
					} else {
						// Dry inland depression/ravine below sea level: render dry terrain, not fake water
						sWaterY[idx] = EMPTY_Y;
						sWaterRgb[idx] = 0;
						sSolidY[idx] = (short) solidY;
						sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, solidY, wz, seaLevel);
						sSolidMat[idx] = lastSampledMat;
					}
				} else {
					sWaterY[idx] = EMPTY_Y;
					sWaterRgb[idx] = 0;
					sSolidY[idx] = (short) solidY;
					sSolidRgb[idx] = resolveOverworldSurfaceRgb(biome, bPath, wx, solidY, wz, seaLevel);
					sSolidMat[idx] = lastSampledMat;
				}
			}
		}
		return hasWater;
	}

	private static String biomePath(final Holder<Biome> holder) {
		Biome b = holder.value();
		if (b != null) {
			String cached = biomePathCache.get(b);
			if (cached != null) {
				return cached;
			}
			String path = holder.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
			if (biomePathCache.size() < 256) {
				biomePathCache.put(b, path);
			}
			return path;
		}
		return holder.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
	}

	static byte lastSampledMatForTest() {
		return lastSampledMat;
	}

	static int resolveOverworldSurfaceRgb(
		final @Nullable Biome biome,
		final String path,
		final int wx,
		final int wy,
		final int wz,
		final int seaLevel
	) {
		if (path.contains("desert")) {
			lastSampledMat = WebLodMaterials.MAT_SAND;
			return SAND_RGB;
		}
		if (path.contains("badlands")) {
			if (path.contains("wooded_badlands") && wy >= 84) {
				int grassRgb = scaleRgb256(resolveGrassRgb(biome, path), GRASS_TEX_LUMA_256);
				int foliageRgb = scaleRgb256(resolveFoliageRgb(biome, path), FOLIAGE_TEX_LUMA_256);
				int h = hash2d(wx >> 3, wz >> 3) & 7;
				lastSampledMat = WebLodMaterials.MAT_OAK_LEAVES;
				return blendRgb256(grassRgb, foliageRgb, 160 + (h << 3));
			}
			if (wy <= seaLevel + 10) {
				lastSampledMat = WebLodMaterials.MAT_RED_SAND;
				return RED_SAND_RGB;
			}
			int band = (wy + ((wx >> 4) ^ (wz >> 4))) % BADLANDS_BANDS.length;
			if (band < 0) {
				band += BADLANDS_BANDS.length;
			}
			lastSampledMat = BADLANDS_MATS[band];
			return BADLANDS_BANDS[band];
		}
		if (path.contains("ice_spikes")) {
			if ((hash2d(wx >> 2, wz >> 2) & 3) == 0) {
				lastSampledMat = WebLodMaterials.MAT_ICE;
				return ICE_RGB;
			}
			lastSampledMat = WebLodMaterials.MAT_SNOW;
			return SNOW_RGB;
		}
		if (path.contains("stony")) {
			if (path.contains("peaks") && wy >= 100 && ((hash2d(wx >> 3, wz >> 3) & 3) == 0)) {
				lastSampledMat = WebLodMaterials.MAT_CALCITE;
				return CALCITE_RGB;
			}
			lastSampledMat = WebLodMaterials.MAT_STONE;
			return STONE_RGB;
		}
		if (path.contains("beach") && !path.contains("snowy")) {
			lastSampledMat = WebLodMaterials.MAT_SAND;
			return SAND_RGB;
		}
		if (path.contains("mushroom")) {
			lastSampledMat = WebLodMaterials.MAT_MYCELIUM;
			return MYCELIUM_RGB;
		}

		// Snowy conifer forests (snowy_taiga, grove): keep 3D snow-dusted spruce canopy below timberline
		if ((path.contains("snowy_taiga") || path.contains("grove")) && wy < 138) {
			lastSampledMat = WebLodMaterials.MAT_SNOWY_LEAVES;
			return SPRUCE_LEAF_RGB;
		}

		// High peaks / snowline check
		boolean snowyBiome = path.contains("snowy") || path.contains("frozen")
			|| path.contains("jagged_peaks") || path.contains("grove");
		if (!snowyBiome && biome != null) {
			scratchPos.set(wx, wy, wz);
			try {
				if (biome.coldEnoughToSnow(scratchPos, seaLevel)) {
					snowyBiome = true;
				}
			} catch (Throwable ignored) {
			}
		}
		if (snowyBiome) {
			if (path.contains("jagged_peaks") && wy >= 132 && ((hash2d(wx >> 2, wz >> 2) & 3) == 0)) {
				lastSampledMat = WebLodMaterials.MAT_STONE;
				return STONE_RGB;
			}
			lastSampledMat = WebLodMaterials.MAT_SNOW;
			return SNOW_RGB;
		}
		if (wy >= 126 || (path.contains("windswept") && wy >= 92)) {
			if ((hash2d(wx >> 2, wz >> 2) & 3) == 0) {
				lastSampledMat = WebLodMaterials.MAT_GRAVEL;
				return GRAVEL_RGB;
			}
			lastSampledMat = WebLodMaterials.MAT_STONE;
			return STONE_RGB;
		}

		if (path.contains("mangrove")) {
			if (wy < seaLevel) {
				lastSampledMat = WebLodMaterials.MAT_MUD;
				return MUD_RGB;
			}
			int h = hash2d(wx >> 3, wz >> 3) & 7;
			int grassRgb = scaleRgb256(resolveGrassRgb(biome, path), GRASS_TEX_LUMA_256);
			int foliageRgb = scaleRgb256(resolveFoliageRgb(biome, path), FOLIAGE_TEX_LUMA_256);
			lastSampledMat = WebLodMaterials.MAT_MANGROVE_LEAVES;
			return blendRgb256(grassRgb, foliageRgb, 168 + (h << 3));
		}
		if ((path.contains("old_growth_pine") || path.contains("old_growth_spruce")) && ((hash2d(wx >> 3, wz >> 3) & 3) == 0)) {
			lastSampledMat = WebLodMaterials.MAT_PODZOL;
			return PODZOL_RGB;
		}

		int grassRgb = scaleRgb256(resolveGrassRgb(biome, path), GRASS_TEX_LUMA_256);

		// Emit true canopy foliage colors & leaf materials so WebLodChunkData stamps deterministic 3D
		// biome trees over natural ground at Mip 0/1 and dappled wooded canopies at Mip 2..L4.
		int h = hash2d(wx >> 3, wz >> 3) & 7;
		int canopyWeight = 160 + (h << 3);
		if (path.contains("cherry_grove")) {
			lastSampledMat = WebLodMaterials.MAT_CHERRY_LEAVES;
			return CHERRY_BLOSSOM_RGB;
		}
		if (path.contains("pale_garden")) {
			lastSampledMat = WebLodMaterials.MAT_PALE_OAK_LEAVES;
			return blendRgb256(grassRgb, 0x6E766D, canopyWeight);
		}
		if (path.contains("birch")) {
			lastSampledMat = WebLodMaterials.MAT_BIRCH_LEAVES;
			return blendRgb256(grassRgb, scaleRgb256(0x80A755, FOLIAGE_TEX_LUMA_256), canopyWeight);
		}
		if (path.contains("dark_forest")) {
			lastSampledMat = WebLodMaterials.MAT_DARK_OAK_LEAVES;
			return blendRgb256(grassRgb, scaleRgb256(0x4A722F, FOLIAGE_TEX_LUMA_256), Math.min(256, canopyWeight + 32));
		}
		if (path.contains("taiga")) {
			lastSampledMat = WebLodMaterials.MAT_SPRUCE_LEAVES;
			return SPRUCE_LEAF_RGB;
		}
		if (path.contains("jungle") || path.contains("bamboo")) {
			if (path.contains("sparse_jungle") && (hash2d(wx >> 3, wz >> 3) & 1) == 0) {
				lastSampledMat = WebLodMaterials.MAT_GRASS;
				return grassRgb;
			}
			lastSampledMat = WebLodMaterials.MAT_JUNGLE_LEAVES;
			return blendRgb256(grassRgb, scaleRgb256(0x30BB0B, FOLIAGE_TEX_LUMA_256), Math.min(256, canopyWeight + 24));
		}
		if (path.contains("savanna")) {
			lastSampledMat = WebLodMaterials.MAT_ACACIA_LEAVES;
			return scaleRgb256(0xAEA42A, FOLIAGE_TEX_LUMA_256);
		}
		if (path.contains("forest") || path.contains("swamp")) {
			lastSampledMat = WebLodMaterials.MAT_OAK_LEAVES;
			int foliageRgb = scaleRgb256(resolveFoliageRgb(biome, path), FOLIAGE_TEX_LUMA_256);
			return blendRgb256(grassRgb, foliageRgb, canopyWeight);
		}
		lastSampledMat = WebLodMaterials.MAT_GRASS;
		return grassRgb;
	}

	/**
	 * Server-safe grass tint resolver: uses JSON {@code grassColorOverride} when present, then
	 * exact vanilla biome palette + temperature fallback without touching client-only {@code GrassColor.pixels}.
	 */
	private static int resolveGrassRgb(final @Nullable Biome biome, final String path) {
		if (biome != null) {
			BiomeSpecialEffects fx = biome.getSpecialEffects();
			if (fx != null) {
				Optional<Integer> ov = fx.grassColorOverride();
				if (ov != null && ov.isPresent()) {
					return ov.get().intValue() & 0xFFFFFF;
				}
			}
		}
		if (path.contains("swamp") || path.contains("mangrove")) return 0x6A7039;
		if (path.contains("savanna")) return 0xBFB755;
		if (path.contains("jungle") || path.contains("bamboo")) return 0x59C93C;
		if (path.contains("dark_forest")) return 0x507A32;
		if (path.contains("birch")) return 0x88BB67;
		if (path.contains("forest")) return 0x79C05A;
		if (path.contains("meadow")) return 0x83BB6D;
		if (path.contains("taiga") || path.contains("windswept") || path.contains("mountain")) return 0x86B783;
		if (path.contains("plains") || path.contains("river") || path.contains("ocean")) return 0x91BD59;
		float temp = biome != null ? biome.getBaseTemperature() : 0.8F;
		if (temp <= 0.25F) return 0x80B497;
		if (temp <= 0.55F) return 0x86B783;
		if (temp >= 1.1F) return 0xBFB755;
		return 0x91BD59;
	}

	private static int resolveFoliageRgb(final @Nullable Biome biome, final String path) {
		if (biome != null) {
			BiomeSpecialEffects fx = biome.getSpecialEffects();
			if (fx != null) {
				Optional<Integer> ov = fx.foliageColorOverride();
				if (ov != null && ov.isPresent()) {
					return ov.get().intValue() & 0xFFFFFF;
				}
			}
		}
		if (path.contains("swamp") || path.contains("mangrove")) return 0x6A7039;
		if (path.contains("savanna")) return 0xAEA42A;
		if (path.contains("jungle") || path.contains("bamboo")) return 0x30BB0B;
		if (path.contains("forest")) return 0x59AE30;
		return 0x68A842;
	}

	private static int hash2d(final int x, final int z) {
		int h = x * 374761393 + z * 668265263;
		h = (h ^ (h >>> 13)) * 1274126177;
		return h ^ (h >>> 16);
	}

	private static int scaleRgb256(final int rgb, final int scale256) {
		int r = Math.min(255, (((rgb >> 16) & 0xFF) * scale256) >> 8);
		int g = Math.min(255, (((rgb >> 8) & 0xFF) * scale256) >> 8);
		int b = Math.min(255, ((rgb & 0xFF) * scale256) >> 8);
		return (r << 16) | (g << 8) | b;
	}

	private static int blendRgb256(final int rgbA, final int rgbB, final int weightB256) {
		int wB = Math.max(0, Math.min(256, weightB256));
		int wA = 256 - wB;
		int r = ((((rgbA >> 16) & 0xFF) * wA) + (((rgbB >> 16) & 0xFF) * wB)) >> 8;
		int g = ((((rgbA >> 8) & 0xFF) * wA) + (((rgbB >> 8) & 0xFF) * wB)) >> 8;
		int b = (((rgbA & 0xFF) * wA) + ((rgbB & 0xFF) * wB)) >> 8;
		return (r << 16) | (g << 8) | b;
	}

	private static void appendBilinear5x5ToPacket(final int cx, final int cz, final boolean hasWater) {
		final int cells = 16;
		final int recordBytes = 10 + 50 + cells * 4 + (hasWater ? cells * 5 : 0);
		ensurePacketCap(packetPos + recordBytes);
		int p = packetPos;
		WebWorkerLodBridge.writeInt(packetBuf, p, cx);
		p += 4;
		WebWorkerLodBridge.writeInt(packetBuf, p, cz);
		p += 4;
		packetBuf[p++] = (byte) 4;
		packetBuf[p++] = (byte) (WebWorkerLodBridge.FLAG_BILINEAR_5X5 | WebWorkerLodBridge.FLAG_HAS_MATERIALS | (hasWater ? WebWorkerLodBridge.FLAG_HAS_WATER : 0));
		for (int i = 0; i < 25; i++) {
			WebWorkerLodBridge.writeShort(packetBuf, p, sCornerY25[i]);
			p += 2;
		}
		for (int i = 0; i < cells; i++) {
			int rgb = sSolidRgb[i];
			packetBuf[p++] = (byte) (rgb >>> 16);
			packetBuf[p++] = (byte) (rgb >>> 8);
			packetBuf[p++] = (byte) rgb;
		}
		System.arraycopy(sSolidMat, 0, packetBuf, p, cells);
		p += cells;
		if (hasWater) {
			for (int i = 0; i < cells; i++) {
				WebWorkerLodBridge.writeShort(packetBuf, p, sWaterY[i]);
				p += 2;
			}
			for (int i = 0; i < cells; i++) {
				int rgb = sWaterRgb[i];
				packetBuf[p++] = (byte) (rgb >>> 16);
				packetBuf[p++] = (byte) (rgb >>> 8);
				packetBuf[p++] = (byte) rgb;
			}
		}
		packetPos = p;
	}

	private static void appendBilinear3x3ToPacket(final int cx, final int cz, final boolean hasWater) {
		final int cells = 4;
		final int recordBytes = 10 + 18 + cells * 4 + (hasWater ? cells * 5 : 0);
		ensurePacketCap(packetPos + recordBytes);
		int p = packetPos;
		WebWorkerLodBridge.writeInt(packetBuf, p, cx);
		p += 4;
		WebWorkerLodBridge.writeInt(packetBuf, p, cz);
		p += 4;
		packetBuf[p++] = (byte) 2;
		packetBuf[p++] = (byte) (WebWorkerLodBridge.FLAG_BILINEAR_3X3 | WebWorkerLodBridge.FLAG_HAS_MATERIALS | (hasWater ? WebWorkerLodBridge.FLAG_HAS_WATER : 0));
		for (int i = 0; i < 9; i++) {
			WebWorkerLodBridge.writeShort(packetBuf, p, sCornerY9[i]);
			p += 2;
		}
		for (int i = 0; i < cells; i++) {
			int rgb = sSolidRgb[i];
			packetBuf[p++] = (byte) (rgb >>> 16);
			packetBuf[p++] = (byte) (rgb >>> 8);
			packetBuf[p++] = (byte) rgb;
		}
		System.arraycopy(sSolidMat, 0, packetBuf, p, cells);
		p += cells;
		if (hasWater) {
			for (int i = 0; i < cells; i++) {
				WebWorkerLodBridge.writeShort(packetBuf, p, sWaterY[i]);
				p += 2;
			}
			for (int i = 0; i < cells; i++) {
				int rgb = sWaterRgb[i];
				packetBuf[p++] = (byte) (rgb >>> 16);
				packetBuf[p++] = (byte) (rgb >>> 8);
				packetBuf[p++] = (byte) rgb;
			}
		}
		packetPos = p;
	}

	private static void appendChunkToPacket(final int cx, final int cz, final int gridN, final boolean hasWater) {
		int cells = gridN * gridN;
		int recordBytes = 10 + cells * 6 + (hasWater ? cells * 5 : 0);
		ensurePacketCap(packetPos + recordBytes);
		int p = packetPos;
		WebWorkerLodBridge.writeInt(packetBuf, p, cx);
		p += 4;
		WebWorkerLodBridge.writeInt(packetBuf, p, cz);
		p += 4;
		packetBuf[p++] = (byte) gridN;
		packetBuf[p++] = (byte) (WebWorkerLodBridge.FLAG_HAS_MATERIALS | (hasWater ? WebWorkerLodBridge.FLAG_HAS_WATER : 0));
		for (int i = 0; i < cells; i++) {
			WebWorkerLodBridge.writeShort(packetBuf, p, sSolidY[i]);
			p += 2;
		}
		for (int i = 0; i < cells; i++) {
			int rgb = sSolidRgb[i];
			packetBuf[p++] = (byte) (rgb >>> 16);
			packetBuf[p++] = (byte) (rgb >>> 8);
			packetBuf[p++] = (byte) rgb;
		}
		System.arraycopy(sSolidMat, 0, packetBuf, p, cells);
		p += cells;
		if (hasWater) {
			for (int i = 0; i < cells; i++) {
				WebWorkerLodBridge.writeShort(packetBuf, p, sWaterY[i]);
				p += 2;
			}
			for (int i = 0; i < cells; i++) {
				int rgb = sWaterRgb[i];
				packetBuf[p++] = (byte) (rgb >>> 16);
				packetBuf[p++] = (byte) (rgb >>> 8);
				packetBuf[p++] = (byte) rgb;
			}
		}
		packetPos = p;
	}

	private static void ensurePacketCap(final int need) {
		if (packetBuf.length < need) {
			packetBuf = Arrays.copyOf(packetBuf, Math.max(need, packetBuf.length << 1));
		}
	}
}
