package net.minecraft.client.web.lod;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.web.WebSaves;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.teavm.runtime.fs.VirtualFile;
import org.teavm.runtime.fs.VirtualFileSystem;
import org.teavm.runtime.fs.VirtualFileSystemProvider;

/**
 * Compact offline binary LOD region storage backed by {@link WebSaves} under
 * {@code /config/weblod/<worldKey>/<dimKey>/r.<rx>.<rz>.wlod}.
 *
 * <p>Because {@link WebSaves} mirrors {@code /config} to IndexedDB on the main page realm
 * (even when worker mode owns {@code /saves}), explored distant terrain persists across reloads
 * and works 100% offline in single-file {@code file://} HTML builds.
 *
 * <p>Each region file covers 16x16 chunks (256 chunks) compressed with run-length encoding for
 * heights and per-chunk color+light palettes + RLE (~25-60 KB per full 256-chunk region).
 */
final class WebLodStorage {
	private static final String ROOT_DIR = "/config/weblod";
	private static final int MAGIC = 0x574C4F44; // "WLOD"
	private static final int META_MAGIC = 0x574C4D31; // "WLM1"
	private static final int META_VERSION = 1;
	private static final int META_BYTES = 16;
	static final int MAX_MP_SEED_BUCKETS = 4;
	static final int FORMAT_VERSION = 7; // v7: multi-span overhangs (MipSpans, up to 6 spans/col) + MAT_SNOWY_STONE
	private static final int MAX_EXTRA_SPANS = 256 * WebLodChunkData.MAX_EXTRA_SPANS_PER_COL; // 1280
	private static final int REGION_SHIFT = 4; // 16x16 chunks per storage region
	private static final int REGION_SIZE = 1 << REGION_SHIFT;
	private static final int MAX_STORED_REGIONS_DESKTOP = 128;
	private static final int MAX_STORED_REGIONS_LOW_END = 48;
	static final int SAVE_INTERVAL_FRAMES_DESKTOP = 60;
	static final int SAVE_INTERVAL_FRAMES_LOW_END = 120;

	interface StorageBackend {
		boolean isDirectory(String path);
		boolean isFile(String path);
		@Nullable String[] listFiles(String dir);
		@Nullable byte[] readFile(String path);
		void writeFile(String path, byte[] bytes) throws IOException;
		long lastModified(String path);
		boolean deleteFile(String path);
		void trimFiles(String dir, int maxFiles);
		void flush();
	}

	static @Nullable StorageBackend testBackend;

	private String activeDir = "";
	private String activeWorldRootDir = "";
	private String activeMetaPath = "";
	private long activeSeedFingerprint;
	private boolean activeHasSeed;
	private boolean activeIsMultiplayer;
	private boolean activeMetaDirty;
	private final LongOpenHashSet knownDiskRegions = new LongOpenHashSet(64);
	private final LongOpenHashSet loadedDiskRegions = new LongOpenHashSet(64);
	private final LongOpenHashSet dirtyRegions = new LongOpenHashSet(32);
	private final LongOpenHashSet evictedRegions = new LongOpenHashSet(32);

	// Reusable serialization scratch buffers (zero steady-state allocations)
	private byte[] writeBuf = new byte[32768];
	private int writePos;
	private final int[] paletteScratch = new int[256];
	private final byte[] indexScratch = new byte[MAX_EXTRA_SPANS];
	private final short[] skipShortScratch = new short[MAX_EXTRA_SPANS];
	private final int[] skipIntScratch = new int[MAX_EXTRA_SPANS];
	private final byte[] skipByteScratch = new byte[MAX_EXTRA_SPANS];
	private final byte[] spanCountScratch = new byte[256];
	private final byte[] zeroMatScratch = new byte[MAX_EXTRA_SPANS];
	// Reusable O(1) open-addressed palette hash table for zero-hitch saves on Celeron Chromebooks
	private static final int PAL_HASH_SIZE = 512;
	private static final int PAL_HASH_MASK = PAL_HASH_SIZE - 1;
	private final int[] palHashKeys = new int[PAL_HASH_SIZE];
	private final short[] palHashVals = new short[PAL_HASH_SIZE];
	private final int[] palHashGen = new int[PAL_HASH_SIZE];
	private int palHashEpoch;
	private int framesSinceSave;
	private int loadedRegionCount;
	private int savedRegionCount;

	static long storageRegionKey(final int cx, final int cz) {
		return ChunkPos.pack(cx >> REGION_SHIFT, cz >> REGION_SHIFT);
	}

	void openWorld(final String worldKey, final String dimKey) {
		openWorld(worldKey, dimKey, false, 0L);
	}

	void openWorld(
		final String worldKey,
		final String dimKey,
		final boolean hasSeed,
		final long seedFingerprint
	) {
		this.knownDiskRegions.clear();
		this.loadedDiskRegions.clear();
		this.dirtyRegions.clear();
		this.evictedRegions.clear();
		this.framesSinceSave = 0;
		this.loadedRegionCount = 0;
		this.activeDir = "";
		this.activeWorldRootDir = "";
		this.activeMetaPath = "";
		this.activeHasSeed = hasSeed;
		this.activeSeedFingerprint = seedFingerprint;
		this.activeIsMultiplayer = false;
		this.activeMetaDirty = false;

		String cleanWorld = sanitizeKey(worldKey, "world");
		String cleanDim = sanitizeKey(dimKey, "minecraft_overworld");
		String worldRoot = ROOT_DIR + "/" + cleanWorld;
		this.activeWorldRootDir = worldRoot;
		boolean isSp = cleanWorld.startsWith("sp_");
		this.activeIsMultiplayer = !isSp;

		try {
			if (hasSeed) {
				if (isSp) {
					this.activeDir = worldRoot + "/" + cleanDim;
					// Stored beside <dimKey>/ so WebSaves.trimFiles(activeDir, maxFiles) never evicts metadata
					this.activeMetaPath = worldRoot + "/meta." + cleanDim + ".wlm";
					if (!metaMatches(this.activeMetaPath, seedFingerprint)) {
						int removed = fsDeleteTree(this.activeDir);
						if (fsIsFile(this.activeMetaPath) && fsDeleteSingle(this.activeMetaPath)) {
							removed++;
						}
						this.activeMetaDirty = true;
						if (removed > 0) {
							fsFlush();
						}
						return;
					}
				} else {
					String bucketName = "s_" + toUnsignedHex16(seedFingerprint);
					String bucketDir = worldRoot + "/" + bucketName;
					this.activeDir = bucketDir + "/" + cleanDim;
					this.activeMetaPath = bucketDir + "/world.meta";

					int removed = purgeLegacyMpEntries(worldRoot);
					if (fsIsDir(bucketDir)) {
						if (metaMatches(this.activeMetaPath, seedFingerprint)) {
							writeMetaQuietly(this.activeMetaPath, seedFingerprint);
						} else {
							removed += fsDeleteTree(bucketDir);
							this.activeMetaDirty = true;
						}
					} else {
						this.activeMetaDirty = true;
					}
					removed += trimMpSeedBuckets(worldRoot, bucketName);
					if (removed > 0) {
						fsFlush();
					}
					if (this.activeMetaDirty) {
						return;
					}
				}
			} else {
				this.activeDir = worldRoot + "/" + cleanDim;
			}

			if (!fsIsDir(this.activeDir)) {
				return;
			}
			String[] names = fsList(this.activeDir);
			if (names == null) {
				return;
			}
			for (int i = 0; i < names.length; i++) {
				long key = parseRegionFileName(names[i]);
				if (key != Long.MIN_VALUE) {
					this.knownDiskRegions.add(key);
				}
			}
		} catch (Throwable ignored) {
		}
	}

	static boolean deleteWorldStorage(final @Nullable String worldKey) {
		String cleanWorld = sanitizeKey(worldKey, "");
		if (cleanWorld.isEmpty()) {
			return false;
		}
		try {
			int removed = fsDeleteTree(ROOT_DIR + "/" + cleanWorld);
			if (removed > 0) {
				fsFlush();
				return true;
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	/**
	 * Deletes all persisted {@code .wlod} files for the currently open world/dimension while keeping
	 * the active directory open so newly captured chunks immediately resume saving cleanly.
	 */
	int clearCurrentWorldStorage() {
		int removed = 0;
		if (!this.activeDir.isEmpty()) {
			try {
				removed += fsDeleteTree(this.activeDir);
				if (!this.activeMetaPath.isEmpty() && fsIsFile(this.activeMetaPath) && fsDeleteSingle(this.activeMetaPath)) {
					removed++;
				}
				if (removed > 0) {
					fsFlush();
				}
			} catch (Throwable ignored) {
			}
		}
		this.knownDiskRegions.clear();
		this.loadedDiskRegions.clear();
		this.dirtyRegions.clear();
		this.evictedRegions.clear();
		this.framesSinceSave = 0;
		this.loadedRegionCount = 0;
		this.activeMetaDirty = this.activeHasSeed;
		return removed;
	}

	String getActiveDirForTest() {
		return this.activeDir;
	}

	void closeWorld(final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache) {
		if (!this.activeDir.isEmpty() && !this.dirtyRegions.isEmpty()) {
			int flushLimit = Math.min(256, Math.max(32, this.dirtyRegions.size()));
			flushDirtyRegions(chunkCache, flushLimit, true);
		}
		this.activeDir = "";
		this.activeWorldRootDir = "";
		this.activeMetaPath = "";
		this.activeHasSeed = false;
		this.activeSeedFingerprint = 0L;
		this.activeIsMultiplayer = false;
		this.activeMetaDirty = false;
		this.knownDiskRegions.clear();
		this.loadedDiskRegions.clear();
		this.dirtyRegions.clear();
		this.evictedRegions.clear();
		this.framesSinceSave = 0;
	}

	void markChunkDirty(final int cx, final int cz) {
		if (this.activeDir.isEmpty()) {
			return;
		}
		this.dirtyRegions.add(storageRegionKey(cx, cz));
	}

	/**
	 * Records that a real (non-procedural) chunk in this storage region was evicted from RAM so
	 * returning to the area reloads the persisted {@code .wlod} file from disk and any subsequent
	 * save of this region merges on-disk chunks first rather than dropping evicted chunks.
	 */
	void markRegionEvicted(final int cx, final int cz) {
		long regionKey = storageRegionKey(cx, cz);
		this.loadedDiskRegions.remove(regionKey);
		this.evictedRegions.add(regionKey);
	}

	boolean isRegionLoadedForTest(final int cx, final int cz) {
		return this.loadedDiskRegions.contains(storageRegionKey(cx, cz));
	}

	boolean isRegionEvictedForTest(final int cx, final int cz) {
		return this.evictedRegions.contains(storageRegionKey(cx, cz));
	}

	int getLoadedRegionCount() {
		return this.loadedRegionCount;
	}

	int getDirtyRegionCount() {
		return this.dirtyRegions.size();
	}

	int getKnownDiskRegionCount() {
		return this.knownDiskRegions.size();
	}

	int getSavedRegionCount() {
		return this.savedRegionCount;
	}

	boolean hasUnloadedRegionInRange(
		final int camChunkX,
		final int camChunkZ,
		final int lodRadiusChunks
	) {
		if (this.activeDir.isEmpty() || this.knownDiskRegions.isEmpty()
			|| this.loadedDiskRegions.size() >= this.knownDiskRegions.size()) {
			return false;
		}
		final int camRx = camChunkX >> REGION_SHIFT;
		final int camRz = camChunkZ >> REGION_SHIFT;
		final int regionRadius = (lodRadiusChunks + REGION_SIZE - 1) >> REGION_SHIFT;
		LongIterator it = this.knownDiskRegions.iterator();
		while (it.hasNext()) {
			long key = it.nextLong();
			if (this.loadedDiskRegions.contains(key)) {
				continue;
			}
			int rx = ChunkPos.getX(key);
			int rz = ChunkPos.getZ(key);
			if (Math.abs(rx - camRx) <= regionRadius && Math.abs(rz - camRz) <= regionRadius) {
				return true;
			}
		}
		return false;
	}

	boolean hasPendingDiskWork(
		final int camChunkX,
		final int camChunkZ,
		final int lodRadiusChunks,
		final boolean lowEnd,
		final boolean cacheOverLimit
	) {
		if (this.activeDir.isEmpty()) {
			return false;
		}
		final int saveInterval = lowEnd ? SAVE_INTERVAL_FRAMES_LOW_END : SAVE_INTERVAL_FRAMES_DESKTOP;
		if (!this.dirtyRegions.isEmpty() && (cacheOverLimit || this.framesSinceSave >= saveInterval)) {
			return true;
		}
		return hasUnloadedRegionInRange(camChunkX, camChunkZ, lodRadiusChunks);
	}

	/**
	 * Performs bounded per-frame offline storage I/O:
	 * <ul>
	 *   <li>Loads at most 1 nearest unloaded disk region within {@code lodRadiusChunks} (skipped if
	 *       {@code allowDiskIo} is {@code false} because capture/meshing already spent the frame budget)</li>
	 *   <li>Persists at most 1 dirty region every {@value #SAVE_INTERVAL_FRAMES_DESKTOP} frames
	 *       ({@value #SAVE_INTERVAL_FRAMES_LOW_END} on low-end/Chromebook devices), or sooner when
	 *       {@code cacheOverLimit} is {@code true}</li>
	 * </ul>
	 *
	 * @return number of chunks newly loaded from offline storage this frame
	 */
	int tickFrame(
		final int camChunkX,
		final int camChunkZ,
		final int lodRadiusChunks,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int frameIndex,
		final boolean lowEnd,
		final boolean allowDiskIo,
		final boolean cacheOverLimit,
		final RegionLoadedCallback onChunkLoaded
	) {
		if (this.activeDir.isEmpty()) {
			return 0;
		}
		int loadedChunks = 0;

		// 1. Load at most 1 nearest region file from VFS per frame (skip if frame hit budget or all loaded)
		if (allowDiskIo && !this.knownDiskRegions.isEmpty()
			&& this.loadedDiskRegions.size() < this.knownDiskRegions.size()) {
			final int camRx = camChunkX >> REGION_SHIFT;
			final int camRz = camChunkZ >> REGION_SHIFT;
			final int regionRadius = (lodRadiusChunks + REGION_SIZE - 1) >> REGION_SHIFT;

			long bestKey = Long.MIN_VALUE;
			int bestDistSq = Integer.MAX_VALUE;

			LongIterator it = this.knownDiskRegions.iterator();
			while (it.hasNext()) {
				long key = it.nextLong();
				if (this.loadedDiskRegions.contains(key)) {
					continue;
				}
				int rx = ChunkPos.getX(key);
				int rz = ChunkPos.getZ(key);
				int dx = rx - camRx;
				int dz = rz - camRz;
				if (Math.abs(dx) > regionRadius || Math.abs(dz) > regionRadius) {
					continue;
				}
				int distSq = dx * dx + dz * dz;
				if (distSq < bestDistSq) {
					bestDistSq = distSq;
					bestKey = key;
				}
			}

			if (bestKey != Long.MIN_VALUE) {
				this.loadedDiskRegions.add(bestKey);
				this.evictedRegions.remove(bestKey);
				loadedChunks = loadRegionFile(bestKey, chunkCache, frameIndex, onChunkLoaded);
				if (loadedChunks > 0) {
					this.loadedRegionCount++;
				}
			}
		}

		// 2. Periodically save 1 dirty region to VFS (WebSaves mirrors /config to IndexedDB)
		final int saveInterval = lowEnd ? SAVE_INTERVAL_FRAMES_LOW_END : SAVE_INTERVAL_FRAMES_DESKTOP;
		if (!this.dirtyRegions.isEmpty()) {
			this.framesSinceSave++;
			if (allowDiskIo && (this.framesSinceSave >= saveInterval || cacheOverLimit)) {
				this.framesSinceSave = 0;
				flushDirtyRegions(chunkCache, 1, false, frameIndex, lowEnd, onChunkLoaded);
			}
		}

		return loadedChunks;
	}

	void flushDirtyRegions(
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int maxRegions,
		final boolean triggerWebSavesFlush
	) {
		flushDirtyRegions(chunkCache, maxRegions, triggerWebSavesFlush, 0, WebLodEngine.isLowEndDevice(), null);
	}

	void flushDirtyRegions(
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int maxRegions,
		final boolean triggerWebSavesFlush,
		final int frameIndex,
		final boolean lowEnd,
		final @Nullable RegionLoadedCallback onMergedChunk
	) {
		if (this.activeDir.isEmpty() || this.dirtyRegions.isEmpty()) {
			return;
		}
		int saved = 0;
		LongIterator it = this.dirtyRegions.iterator();
		while (it.hasNext() && saved < maxRegions) {
			long regionKey = it.nextLong();
			it.remove();
			if (saveRegionFile(regionKey, chunkCache, frameIndex, onMergedChunk)) {
				this.knownDiskRegions.add(regionKey);
				if (!this.evictedRegions.contains(regionKey)) {
					this.loadedDiskRegions.add(regionKey);
				}
				this.savedRegionCount++;
				saved++;
			}
		}
		if (saved > 0) {
			int maxFiles = lowEnd ? MAX_STORED_REGIONS_LOW_END : MAX_STORED_REGIONS_DESKTOP;
			try {
				fsTrimFiles(this.activeDir, maxFiles);
				if (this.knownDiskRegions.size() > maxFiles) {
					refreshKnownDiskRegions();
				}
			} catch (Throwable ignored) {
			}
			if (triggerWebSavesFlush) {
				try {
					fsFlush();
				} catch (Throwable ignored) {
				}
			}
		}
	}

	private void refreshKnownDiskRegions() {
		try {
			if (this.activeDir.isEmpty() || !fsIsDir(this.activeDir)) {
				return;
			}
			String[] names = fsList(this.activeDir);
			if (names == null) {
				return;
			}
			this.knownDiskRegions.clear();
			for (int i = 0; i < names.length; i++) {
				long key = parseRegionFileName(names[i]);
				if (key != Long.MIN_VALUE) {
					this.knownDiskRegions.add(key);
				}
			}
		} catch (Throwable ignored) {
		}
	}

	interface RegionLoadedCallback {
		void onChunkRestored(int cx, int cz);
	}

	private String regionPath(final int rx, final int rz) {
		return this.activeDir + "/r." + rx + "." + rz + ".wlod";
	}

	private int loadRegionFile(
		final long regionKey,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int frameIndex,
		final @Nullable RegionLoadedCallback callback
	) {
		int rx = ChunkPos.getX(regionKey);
		int rz = ChunkPos.getZ(regionKey);
		byte[] bytes;
		try {
			bytes = fsRead(regionPath(rx, rz));
		} catch (Throwable ignored) {
			return 0;
		}
		return deserializeRegionBytes(regionKey, bytes, chunkCache, frameIndex, callback);
	}

	int deserializeRegionBytesForTest(
		final long regionKey,
		final byte[] bytes,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int frameIndex
	) {
		return deserializeRegionBytes(regionKey, bytes, chunkCache, frameIndex, null);
	}

	private int deserializeRegionBytes(
		final long regionKey,
		final @Nullable byte[] bytes,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int frameIndex,
		final @Nullable RegionLoadedCallback callback
	) {
		if (bytes == null || bytes.length < 7) {
			return 0;
		}
		int[] pos = new int[]{0};
		int magic = readInt(bytes, pos);
		if (magic != MAGIC) {
			return 0;
		}
		int version = readByte(bytes, pos) & 0xFF;
		if (version != FORMAT_VERSION) {
			return 0;
		}
		int count = readShort(bytes, pos) & 0xFFFF;
		if (count > 256) {
			return 0;
		}

		final int rx = ChunkPos.getX(regionKey);
		final int rz = ChunkPos.getZ(regionKey);
		final int baseCx = rx << REGION_SHIFT;
		final int baseCz = rz << REGION_SHIFT;
		int restored = 0;

		for (int i = 0; i < count; i++) {
			if (pos[0] + 2 > bytes.length) {
				break;
			}
			int local = readByte(bytes, pos) & 0xFF;
			int flags = readByte(bytes, pos) & 0xFF;
			int cx = baseCx | ((local >>> 4) & 15);
			int cz = baseCz | (local & 15);
			boolean hasWater = (flags & 1) != 0;
			boolean hasOverhangs = (flags & 2) != 0;

			long chunkKey = ChunkPos.pack(cx, cz);
			WebLodChunkData existing = chunkCache.get(chunkKey);
			// Real live captures win over disk, while disk restores ALWAYS overwrite procedural placeholders
			boolean overwrite = existing == null || existing.isProcedural;
			WebLodChunkData target = overwrite ? (existing != null ? existing : new WebLodChunkData(cx, cz)) : null;
			if (target != null) {
				target.ensureBaseArrays();
				target.clearSaved3x3Source();
			}
			short[] tmpSY = target != null ? target.solidY : this.skipShortScratch;
			int[] tmpSCL = target != null ? target.solidColorLight : this.skipIntScratch;
			byte[] tmpSMat = target != null ? target.solidMat : this.skipByteScratch;

			if (!readShortRleN(bytes, pos, tmpSY, 256)) {
				break;
			}
			if (!readColorLightRleN(bytes, pos, tmpSCL, 256)) {
				break;
			}
			if (!readByteRleN(bytes, pos, tmpSMat, 256)) {
				break;
			}
			if (hasWater) {
				if (target != null) {
					target.ensureWaterArrays();
				}
				short[] tmpWY = target != null ? target.waterY : this.skipShortScratch;
				int[] tmpWCL = target != null ? target.waterColorLight : this.skipIntScratch;
				if (!readShortRleN(bytes, pos, tmpWY, 256)) {
					break;
				}
				if (!readColorLightRleN(bytes, pos, tmpWCL, 256)) {
					break;
				}
			} else if (target != null) {
				target.clearWaterArrays();
			}
			if (hasOverhangs) {
				WebLodChunkData.MipSpans spans = null;
				if (target != null) {
					spans = target.ensureMip0Spans();
					spans.reset(true);
				}
				short[] tmpBotY = spans != null ? spans.solidBottomY : this.skipShortScratch;
				if (!readShortRleN(bytes, pos, tmpBotY, 256)) {
					break;
				}
				if (pos[0] + 2 > bytes.length) {
					break;
				}
				int extraCount = readShort(bytes, pos) & 0xFFFF;
				if (extraCount > MAX_EXTRA_SPANS) {
					break;
				}
				if (extraCount > 0) {
					byte[] counts = this.spanCountScratch;
					if (!readByteRleN(bytes, pos, counts, 256)) {
						break;
					}
					int sumCounts = 0;
					boolean countsValid = true;
					for (int c = 0; c < 256; c++) {
						int cnt = counts[c] & 0xFF;
						if (cnt > WebLodChunkData.MAX_EXTRA_SPANS_PER_COL) {
							countsValid = false;
							break;
						}
						sumCounts += cnt;
					}
					if (!countsValid || sumCounts != extraCount) {
						break;
					}
					short[] tmpETop;
					short[] tmpEBot;
					int[] tmpECL;
					byte[] tmpEMat;
					if (spans != null) {
						spans.ensureExtraCap(extraCount);
						spans.extraSpanCount = extraCount;
						int off = 0;
						for (int c = 0; c < 256; c++) {
							int cnt = counts[c] & 0xFF;
							if (cnt > 0) {
								spans.setExtraSpanRange(c, off, cnt);
								off += cnt;
							}
						}
						tmpETop = spans.extraTopY;
						tmpEBot = spans.extraBotY;
						tmpECL = spans.extraCL;
						tmpEMat = spans.extraMat;
					} else {
						tmpETop = this.skipShortScratch;
						tmpEBot = this.skipShortScratch;
						tmpECL = this.skipIntScratch;
						tmpEMat = this.skipByteScratch;
					}
					if (!readShortRleN(bytes, pos, tmpETop, extraCount)) {
						break;
					}
					if (!readShortRleN(bytes, pos, tmpEBot, extraCount)) {
						break;
					}
					if (!readColorLightRleN(bytes, pos, tmpECL, extraCount)) {
						break;
					}
					if (!readByteRleN(bytes, pos, tmpEMat, extraCount)) {
						break;
					}
				}
			} else if (target != null) {
				target.clearOverhangArrays();
			}

			if (target != null) {
				target.isProcedural = false;
				target.proceduralGridN = 0;
				target.needsLightRecapture = false;
				target.dirtyModified = false;
				target.recomputeBounds();
				target.dirtyForStorage = false;
				target.lastAccessFrame = frameIndex;
				if (target.hasAnyData) {
					if (existing == null) {
						chunkCache.put(chunkKey, target);
					}
					restored++;
					if (callback != null) {
						callback.onChunkRestored(cx, cz);
					}
				}
			}
		}

		return restored;
	}

	@Nullable byte[] serializeRegionBytesForTest(
		final long regionKey,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache
	) {
		return serializeRegionBytes(regionKey, chunkCache, null, false);
	}

	/**
	 * Eviction-safe merge-on-save serializer: merges any real chunks present in {@code existingDiskBytes}
	 * that were evicted from {@code chunkCache} without overwriting fresher real chunks in {@code chunkCache}
	 * and without bloating {@code chunkCache} with evicted chunks.
	 */
	@Nullable byte[] mergeAndSerializeRegionBytesForTest(
		final long regionKey,
		final @Nullable byte[] existingDiskBytes,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache
	) {
		return mergeAndSerializeRegionBytes(regionKey, existingDiskBytes, chunkCache, 0, false);
	}

	private @Nullable byte[] mergeAndSerializeRegionBytes(
		final long regionKey,
		final @Nullable byte[] existingDiskBytes,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int frameIndex,
		final boolean clearDirtyFlags
	) {
		Long2ObjectOpenHashMap<WebLodChunkData> diskFallback = null;
		if (existingDiskBytes != null && existingDiskBytes.length >= 7) {
			diskFallback = new Long2ObjectOpenHashMap<>(64);
			deserializeRegionBytes(regionKey, existingDiskBytes, diskFallback, frameIndex, null);
			if (diskFallback.isEmpty()) {
				diskFallback = null;
			}
		}
		return serializeRegionBytes(regionKey, chunkCache, diskFallback, clearDirtyFlags);
	}

	private @Nullable byte[] serializeRegionBytes(
		final long regionKey,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final @Nullable Long2ObjectOpenHashMap<WebLodChunkData> diskFallback,
		final boolean clearDirtyFlags
	) {
		final int rx = ChunkPos.getX(regionKey);
		final int rz = ChunkPos.getZ(regionKey);
		final int baseCx = rx << REGION_SHIFT;
		final int baseCz = rz << REGION_SHIFT;

		// Count present real (non-procedural) chunks in this 16x16 region (live chunkCache wins over diskFallback)
		int count = 0;
		for (int lx = 0; lx < REGION_SIZE; lx++) {
			for (int lz = 0; lz < REGION_SIZE; lz++) {
				long ck = ChunkPos.pack(baseCx | lx, baseCz | lz);
				WebLodChunkData data = pickRealChunkForSave(ck, chunkCache, diskFallback);
				if (data != null) {
					count++;
				}
			}
		}
		if (count == 0) {
			return null;
		}

		this.writePos = 0;
		writeInt(MAGIC);
		writeByte(FORMAT_VERSION);
		writeShort(count);

		for (int lx = 0; lx < REGION_SIZE; lx++) {
			for (int lz = 0; lz < REGION_SIZE; lz++) {
				long ck = ChunkPos.pack(baseCx | lx, baseCz | lz);
				WebLodChunkData data = pickRealChunkForSave(ck, chunkCache, diskFallback);
				if (data == null) {
					continue;
				}
				boolean hasWater = data.hasWater && data.waterY != null && data.waterColorLight != null;
				WebLodChunkData.MipSpans spans = data.hasOverhangs ? data.mip0Spans : null;
				boolean hasOverhangs = spans != null && spans.solidBottomY != null;
				writeByte(((lx & 15) << 4) | (lz & 15));
				writeByte((hasWater ? 1 : 0) | (hasOverhangs ? 2 : 0));
				writeShortRleN(data.solidY, 256);
				writeColorLightRleN(data.solidColorLight, 256);
				writeByteRleN(data.solidMat != null ? data.solidMat : this.zeroMatScratch, 256);
				if (hasWater) {
					writeShortRleN(data.waterY, 256);
					writeColorLightRleN(data.waterColorLight, 256);
				}
				if (hasOverhangs) {
					writeShortRleN(spans.solidBottomY, 256);
					// Compact spans in canonical column order (col 0..255) so offset layout is 100% deterministic
					byte[] counts = this.spanCountScratch;
					int totalExtra = 0;
					for (int c = 0; c < 256; c++) {
						int cnt = spans.solidBottomY[c] != WebLodChunkData.EMPTY_Y
							? WebLodChunkData.MipSpans.metaCount(spans.extraSpanMeta[c])
							: 0;
						if (cnt > WebLodChunkData.MAX_EXTRA_SPANS_PER_COL) {
							cnt = WebLodChunkData.MAX_EXTRA_SPANS_PER_COL;
						}
						counts[c] = (byte) cnt;
						totalExtra += cnt;
					}
					writeShort(totalExtra);
					if (totalExtra > 0) {
						writeByteRleN(counts, 256);
						short[] packedTop = this.skipShortScratch;
						int[] packedCL = this.skipIntScratch;
						byte[] packedMat = this.skipByteScratch;
						// Pack topY first
						int dst = 0;
						for (int c = 0; c < 256; c++) {
							int cnt = counts[c] & 0xFF;
							if (cnt > 0) {
								int off = WebLodChunkData.MipSpans.metaOffset(spans.extraSpanMeta[c]);
								for (int k = 0; k < cnt; k++) {
									packedTop[dst++] = spans.extraTopY[off + k];
								}
							}
						}
						writeShortRleN(packedTop, totalExtra);
						// Reuse packedTop scratch to pack botY
						dst = 0;
						for (int c = 0; c < 256; c++) {
							int cnt = counts[c] & 0xFF;
							if (cnt > 0) {
								int off = WebLodChunkData.MipSpans.metaOffset(spans.extraSpanMeta[c]);
								for (int k = 0; k < cnt; k++) {
									packedTop[dst++] = spans.extraBotY[off + k];
								}
							}
						}
						writeShortRleN(packedTop, totalExtra);
						// Pack CL and mat
						dst = 0;
						final byte[] srcMat = spans.extraMat;
						for (int c = 0; c < 256; c++) {
							int cnt = counts[c] & 0xFF;
							if (cnt > 0) {
								int off = WebLodChunkData.MipSpans.metaOffset(spans.extraSpanMeta[c]);
								for (int k = 0; k < cnt; k++) {
									packedCL[dst] = spans.extraCL[off + k];
									packedMat[dst] = srcMat != null ? srcMat[off + k] : WebLodMaterials.MAT_NONE;
									dst++;
								}
							}
						}
						writeColorLightRleN(packedCL, totalExtra);
						writeByteRleN(packedMat, totalExtra);
					}
				}
				if (clearDirtyFlags) {
					data.dirtyForStorage = false;
				}
			}
		}

		return Arrays.copyOf(this.writeBuf, this.writePos);
	}

	private static @Nullable WebLodChunkData pickRealChunkForSave(
		final long chunkKey,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final @Nullable Long2ObjectOpenHashMap<WebLodChunkData> diskFallback
	) {
		WebLodChunkData live = chunkCache.get(chunkKey);
		if (live != null && live.hasAnyData && !live.isProcedural && live.solidY != null && live.solidColorLight != null) {
			return live;
		}
		if (diskFallback != null) {
			WebLodChunkData disk = diskFallback.get(chunkKey);
			if (disk != null && disk.hasAnyData && !disk.isProcedural && disk.solidY != null && disk.solidColorLight != null) {
				return disk;
			}
		}
		return null;
	}

	private boolean saveRegionFile(
		final long regionKey,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final int frameIndex,
		final @Nullable RegionLoadedCallback onMergedChunk
	) {
		final int rx = ChunkPos.getX(regionKey);
		final int rz = ChunkPos.getZ(regionKey);
		final String path = regionPath(rx, rz);
		final boolean wasEvicted = this.evictedRegions.contains(regionKey);
		final boolean needsDiskMerge = wasEvicted
			|| (this.knownDiskRegions.contains(regionKey) && !this.loadedDiskRegions.contains(regionKey));

		final byte[] exact;
		if (needsDiskMerge) {
			byte[] existingBytes = null;
			try {
				existingBytes = fsRead(path);
			} catch (Throwable ignored) {
			}
			if (wasEvicted) {
				// Eviction-safe merge-on-save: preserve all on-disk evicted chunks in the written file
				// WITHOUT re-bloating chunkCache; evictedRegions stays set so returning reloads them!
				exact = mergeAndSerializeRegionBytes(regionKey, existingBytes, chunkCache, frameIndex, true);
			} else {
				// Region was never loaded into RAM yet: load & merge into chunkCache first so prior
				// exploration stays visible and persisted.
				this.loadedDiskRegions.add(regionKey);
				if (existingBytes != null) {
					int merged = deserializeRegionBytes(regionKey, existingBytes, chunkCache, frameIndex, onMergedChunk);
					if (merged > 0) {
						this.loadedRegionCount++;
					}
				}
				exact = serializeRegionBytes(regionKey, chunkCache, null, true);
			}
		} else {
			exact = serializeRegionBytes(regionKey, chunkCache, null, true);
		}
		if (exact == null) {
			return false;
		}
		try {
			if (this.activeHasSeed && this.activeMetaDirty && !this.activeMetaPath.isEmpty()) {
				writeMetaFile(this.activeMetaPath, this.activeSeedFingerprint);
				this.activeMetaDirty = false;
				if (this.activeIsMultiplayer && !this.activeWorldRootDir.isEmpty()) {
					trimMpSeedBuckets(this.activeWorldRootDir, "s_" + toUnsignedHex16(this.activeSeedFingerprint));
				}
			}
			fsWrite(path, exact);
			return true;
		} catch (IOException ignored) {
			return false;
		}
	}

	private static boolean metaMatches(final String metaPath, final long expectedSeed) {
		byte[] bytes = fsRead(metaPath);
		if (bytes == null || bytes.length < META_BYTES) {
			return false;
		}
		int[] pos = new int[]{0};
		int magic = readInt(bytes, pos);
		int ver = readInt(bytes, pos);
		long storedSeed = readLong(bytes, pos);
		return magic == META_MAGIC && ver == META_VERSION && storedSeed == expectedSeed;
	}

	private static void writeMetaFile(final String metaPath, final long seedFingerprint) throws IOException {
		byte[] out = new byte[META_BYTES];
		putIntBE(out, 0, META_MAGIC);
		putIntBE(out, 4, META_VERSION);
		putLongBE(out, 8, seedFingerprint);
		fsWrite(metaPath, out);
	}

	private static void writeMetaQuietly(final String metaPath, final long seedFingerprint) {
		try {
			writeMetaFile(metaPath, seedFingerprint);
		} catch (Throwable ignored) {
		}
	}

	private static int purgeLegacyMpEntries(final String worldRoot) {
		if (!fsIsDir(worldRoot)) {
			return 0;
		}
		String[] names = fsList(worldRoot);
		if (names == null) {
			return 0;
		}
		int removed = 0;
		for (int i = 0; i < names.length; i++) {
			String name = names[i];
			if (name != null && !name.isEmpty() && !name.startsWith("s_")) {
				removed += fsDeleteTree(worldRoot + "/" + name);
			}
		}
		return removed;
	}

	private static int trimMpSeedBuckets(final String worldRoot, final String keepBucket) {
		if (!fsIsDir(worldRoot)) {
			return 0;
		}
		String[] names = fsList(worldRoot);
		if (names == null) {
			return 0;
		}
		List<String> others = new ArrayList<>();
		for (int i = 0; i < names.length; i++) {
			String name = names[i];
			if (name != null && name.startsWith("s_") && !name.equals(keepBucket) && fsIsDir(worldRoot + "/" + name)) {
				others.add(name);
			}
		}
		int maxOthers = Math.max(0, MAX_MP_SEED_BUCKETS - 1);
		if (others.size() <= maxOthers) {
			return 0;
		}
		others.sort((a, b) -> Long.compare(
			bucketLastModified(worldRoot + "/" + b),
			bucketLastModified(worldRoot + "/" + a)
		));
		int removed = 0;
		for (int i = maxOthers; i < others.size(); i++) {
			removed += fsDeleteTree(worldRoot + "/" + others.get(i));
		}
		return removed;
	}

	private static long bucketLastModified(final String bucketDir) {
		String meta = bucketDir + "/world.meta";
		if (fsIsFile(meta)) {
			return fsLastModified(meta);
		}
		return fsLastModified(bucketDir);
	}

	private static void putIntBE(final byte[] dst, final int off, final int v) {
		dst[off] = (byte) (v >>> 24);
		dst[off + 1] = (byte) (v >>> 16);
		dst[off + 2] = (byte) (v >>> 8);
		dst[off + 3] = (byte) v;
	}

	private static void putLongBE(final byte[] dst, final int off, final long v) {
		putIntBE(dst, off, (int) (v >>> 32));
		putIntBE(dst, off + 4, (int) v);
	}

	private static long readLong(final byte[] b, final int[] pos) {
		long hi = readInt(b, pos) & 0xFFFFFFFFL;
		long lo = readInt(b, pos) & 0xFFFFFFFFL;
		return (hi << 32) | lo;
	}

	private static String toUnsignedHex16(final long v) {
		final char[] hex = "0123456789abcdef".toCharArray();
		char[] out = new char[16];
		for (int i = 15; i >= 0; i--) {
			out[i] = hex[(int) ((v >>> ((15 - i) * 4)) & 0xFL)];
		}
		return new String(out);
	}

	private static boolean fsIsDir(final String path) {
		StorageBackend tb = testBackend;
		if (tb != null) {
			return tb.isDirectory(path);
		}
		VirtualFileSystem vfs = VirtualFileSystemProvider.getInstance();
		if (vfs == null) {
			return false;
		}
		VirtualFile f = vfs.getFile(path);
		return f != null && f.isDirectory();
	}

	private static boolean fsIsFile(final String path) {
		StorageBackend tb = testBackend;
		if (tb != null) {
			return tb.isFile(path);
		}
		VirtualFileSystem vfs = VirtualFileSystemProvider.getInstance();
		if (vfs == null) {
			return false;
		}
		VirtualFile f = vfs.getFile(path);
		return f != null && f.isFile();
	}

	private static @Nullable String[] fsList(final String dir) {
		StorageBackend tb = testBackend;
		if (tb != null) {
			return tb.listFiles(dir);
		}
		VirtualFileSystem vfs = VirtualFileSystemProvider.getInstance();
		if (vfs == null) {
			return null;
		}
		VirtualFile f = vfs.getFile(dir);
		return (f != null && f.isDirectory()) ? f.listFiles() : null;
	}

	private static @Nullable byte[] fsRead(final String path) {
		StorageBackend tb = testBackend;
		if (tb != null) {
			return tb.readFile(path);
		}
		try {
			return WebSaves.readFile(path);
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static void fsWrite(final String path, final byte[] bytes) throws IOException {
		StorageBackend tb = testBackend;
		if (tb != null) {
			tb.writeFile(path, bytes);
			return;
		}
		int slash = path.lastIndexOf('/');
		if (slash > 0) {
			WebSaves.mkdirs(path.substring(0, slash));
		}
		WebSaves.writeFile(path, bytes);
	}

	private static long fsLastModified(final String path) {
		StorageBackend tb = testBackend;
		if (tb != null) {
			return tb.lastModified(path);
		}
		VirtualFileSystem vfs = VirtualFileSystemProvider.getInstance();
		if (vfs == null) {
			return 0L;
		}
		VirtualFile f = vfs.getFile(path);
		return f != null ? f.lastModified() : 0L;
	}

	private static boolean fsDeleteSingle(final String path) {
		StorageBackend tb = testBackend;
		if (tb != null) {
			return tb.deleteFile(path);
		}
		VirtualFileSystem vfs = VirtualFileSystemProvider.getInstance();
		if (vfs == null) {
			return false;
		}
		VirtualFile f = vfs.getFile(path);
		return f != null && f.delete();
	}

	private static int fsDeleteTree(final String path) {
		int deletedFiles = 0;
		if (fsIsDir(path)) {
			String[] names = fsList(path);
			if (names != null) {
				for (int i = 0; i < names.length; i++) {
					String name = names[i];
					if (name != null && !name.isEmpty()) {
						deletedFiles += fsDeleteTree(path + "/" + name);
					}
				}
			}
			fsDeleteSingle(path);
			return deletedFiles;
		}
		if (fsIsFile(path) && fsDeleteSingle(path)) {
			return 1;
		}
		return 0;
	}

	private static void fsTrimFiles(final String dir, final int maxFiles) {
		StorageBackend tb = testBackend;
		if (tb != null) {
			tb.trimFiles(dir, maxFiles);
			return;
		}
		WebSaves.trimFiles(dir, maxFiles);
	}

	private static void fsFlush() {
		StorageBackend tb = testBackend;
		if (tb != null) {
			tb.flush();
			return;
		}
		WebSaves.flush();
	}

	private void ensureCapacity(final int extra) {
		int need = this.writePos + extra;
		if (need <= this.writeBuf.length) {
			return;
		}
		int newCap = Math.max(need, this.writeBuf.length << 1);
		this.writeBuf = Arrays.copyOf(this.writeBuf, newCap);
	}

	private void writeByte(final int v) {
		ensureCapacity(1);
		this.writeBuf[this.writePos++] = (byte) v;
	}

	private void writeShort(final int v) {
		ensureCapacity(2);
		this.writeBuf[this.writePos++] = (byte) (v >>> 8);
		this.writeBuf[this.writePos++] = (byte) v;
	}

	private void writeInt(final int v) {
		ensureCapacity(4);
		this.writeBuf[this.writePos++] = (byte) (v >>> 24);
		this.writeBuf[this.writePos++] = (byte) (v >>> 16);
		this.writeBuf[this.writePos++] = (byte) (v >>> 8);
		this.writeBuf[this.writePos++] = (byte) v;
	}

	private void writeShortRleN(final short[] arr, final int count) {
		int i = 0;
		while (i < count) {
			short val = arr[i];
			int run = 1;
			while (i + run < count && run < 128 && arr[i + run] == val) {
				run++;
			}
			if (run >= 2) {
				writeByte(run - 1); // bit7 = 0 => repeat run
				writeShort(val);
				i += run;
			} else {
				int litStart = i;
				int lit = 1;
				while (litStart + lit < count && lit < 128) {
					int next = litStart + lit;
					if (next + 1 < count && arr[next] == arr[next + 1]) {
						break;
					}
					lit++;
				}
				writeByte(0x80 | (lit - 1)); // bit7 = 1 => literal run
				ensureCapacity(lit * 2);
				for (int k = 0; k < lit; k++) {
					short v = arr[litStart + k];
					this.writeBuf[this.writePos++] = (byte) (v >>> 8);
					this.writeBuf[this.writePos++] = (byte) v;
				}
				i = litStart + lit;
			}
		}
	}

	private void writeColorLightRleN(final int[] arr, final int count) {
		int[] pal = this.paletteScratch;
		byte[] idxs = this.indexScratch;
		int[] hKeys = this.palHashKeys;
		short[] hVals = this.palHashVals;
		int[] hGen = this.palHashGen;
		int epoch = ++this.palHashEpoch;
		if (epoch == 0) {
			Arrays.fill(hGen, 0);
			epoch = 1;
			this.palHashEpoch = 1;
		}
		int palSize = 0;
		boolean overflow = false;
		int lastVal = 0;
		byte lastIdx = 0;

		for (int i = 0; i < count; i++) {
			int v = arr[i];
			if (i > 0 && v == lastVal) {
				idxs[i] = lastIdx;
				continue;
			}
			int slot = ((v * 0x9E3779B9) >>> 23) & PAL_HASH_MASK;
			int found = -1;
			while (hGen[slot] == epoch) {
				if (hKeys[slot] == v) {
					found = hVals[slot] & 0xFF;
					break;
				}
				slot = (slot + 1) & PAL_HASH_MASK;
			}
			if (found < 0) {
				if (palSize >= 256) {
					overflow = true;
					break;
				}
				found = palSize;
				pal[palSize++] = v;
				hGen[slot] = epoch;
				hKeys[slot] = v;
				hVals[slot] = (short) found;
			}
			lastVal = v;
			lastIdx = (byte) found;
			idxs[i] = lastIdx;
		}

		if (overflow) {
			// Fallback: raw count ints (palSize = 0 sentinel)
			writeShort(0);
			ensureCapacity(count * 4);
			for (int i = 0; i < count; i++) {
				int v = arr[i];
				this.writeBuf[this.writePos++] = (byte) (v >>> 24);
				this.writeBuf[this.writePos++] = (byte) (v >>> 16);
				this.writeBuf[this.writePos++] = (byte) (v >>> 8);
				this.writeBuf[this.writePos++] = (byte) v;
			}
			return;
		}

		writeShort(palSize);
		ensureCapacity(palSize * 4);
		for (int p = 0; p < palSize; p++) {
			int v = pal[p];
			this.writeBuf[this.writePos++] = (byte) (v >>> 24);
			this.writeBuf[this.writePos++] = (byte) (v >>> 16);
			this.writeBuf[this.writePos++] = (byte) (v >>> 8);
			this.writeBuf[this.writePos++] = (byte) v;
		}

		writeByteRleN(idxs, count);
	}

	private void writeByteRleN(final byte[] arr, final int count) {
		int i = 0;
		while (i < count) {
			byte val = arr[i];
			int run = 1;
			while (i + run < count && run < 128 && arr[i + run] == val) {
				run++;
			}
			if (run >= 3) {
				writeByte(run - 1); // repeat run
				writeByte(val & 0xFF);
				i += run;
			} else {
				int litStart = i;
				int lit = 1;
				while (litStart + lit < count && lit < 128) {
					int next = litStart + lit;
					if (next + 2 < count && arr[next] == arr[next + 1] && arr[next] == arr[next + 2]) {
						break;
					}
					lit++;
				}
				writeByte(0x80 | (lit - 1)); // literal run
				ensureCapacity(lit);
				System.arraycopy(arr, litStart, this.writeBuf, this.writePos, lit);
				this.writePos += lit;
				i = litStart + lit;
			}
		}
	}

	private static boolean readByteRleN(final byte[] b, final int[] pos, final byte[] out, final int count) {
		int idx = 0;
		while (idx < count) {
			if (pos[0] >= b.length) {
				return false;
			}
			int hdr = b[pos[0]++] & 0xFF;
			int len = (hdr & 0x7F) + 1;
			if (idx + len > count) {
				return false;
			}
			if ((hdr & 0x80) == 0) {
				if (pos[0] >= b.length) {
					return false;
				}
				byte val = b[pos[0]++];
				for (int k = 0; k < len; k++) {
					out[idx++] = val;
				}
			} else {
				if (pos[0] + len > b.length) {
					return false;
				}
				System.arraycopy(b, pos[0], out, idx, len);
				pos[0] += len;
				idx += len;
			}
		}
		return true;
	}

	private static int readByte(final byte[] b, final int[] pos) {
		return b[pos[0]++];
	}

	private static short readShort(final byte[] b, final int[] pos) {
		int p = pos[0];
		pos[0] = p + 2;
		return (short) (((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF));
	}

	private static int readInt(final byte[] b, final int[] pos) {
		int p = pos[0];
		pos[0] = p + 4;
		return ((b[p] & 0xFF) << 24)
			| ((b[p + 1] & 0xFF) << 16)
			| ((b[p + 2] & 0xFF) << 8)
			| (b[p + 3] & 0xFF);
	}

	private static boolean readShortRleN(final byte[] b, final int[] pos, final short[] out, final int count) {
		int idx = 0;
		while (idx < count) {
			if (pos[0] >= b.length) {
				return false;
			}
			int hdr = b[pos[0]++] & 0xFF;
			int len = (hdr & 0x7F) + 1;
			if (idx + len > count) {
				return false;
			}
			if ((hdr & 0x80) == 0) {
				if (pos[0] + 2 > b.length) {
					return false;
				}
				short val = readShort(b, pos);
				for (int k = 0; k < len; k++) {
					out[idx++] = val;
				}
			} else {
				if (pos[0] + len * 2 > b.length) {
					return false;
				}
				for (int k = 0; k < len; k++) {
					out[idx++] = readShort(b, pos);
				}
			}
		}
		return true;
	}

	private boolean readColorLightRleN(final byte[] b, final int[] pos, final int[] out, final int count) {
		if (pos[0] + 2 > b.length) {
			return false;
		}
		int palSize = readShort(b, pos) & 0xFFFF;
		if (palSize == 0) {
			if (pos[0] + count * 4 > b.length) {
				return false;
			}
			for (int i = 0; i < count; i++) {
				out[i] = readInt(b, pos);
			}
			return true;
		}
		if (palSize > 256 || pos[0] + palSize * 4 > b.length) {
			return false;
		}
		int[] pal = this.paletteScratch;
		for (int p = 0; p < palSize; p++) {
			pal[p] = readInt(b, pos);
		}
		int idx = 0;
		while (idx < count) {
			if (pos[0] >= b.length) {
				return false;
			}
			int hdr = b[pos[0]++] & 0xFF;
			int len = (hdr & 0x7F) + 1;
			if (idx + len > count) {
				return false;
			}
			if ((hdr & 0x80) == 0) {
				if (pos[0] >= b.length) {
					return false;
				}
				int pIdx = b[pos[0]++] & 0xFF;
				if (pIdx >= palSize) {
					return false;
				}
				int val = pal[pIdx];
				for (int k = 0; k < len; k++) {
					out[idx++] = val;
				}
			} else {
				if (pos[0] + len > b.length) {
					return false;
				}
				for (int k = 0; k < len; k++) {
					int pIdx = b[pos[0]++] & 0xFF;
					if (pIdx >= palSize) {
						return false;
					}
					out[idx++] = pal[pIdx];
				}
			}
		}
		return true;
	}

	private static long parseRegionFileName(final @Nullable String name) {
		if (name == null || !name.startsWith("r.") || !name.endsWith(".wlod")) {
			return Long.MIN_VALUE;
		}
		int dot2 = name.indexOf('.', 2);
		int dot3 = name.length() - 5;
		if (dot2 <= 2 || dot2 >= dot3 - 1) {
			return Long.MIN_VALUE;
		}
		try {
			int rx = Integer.parseInt(name.substring(2, dot2));
			int rz = Integer.parseInt(name.substring(dot2 + 1, dot3));
			return ChunkPos.pack(rx, rz);
		} catch (NumberFormatException ignored) {
			return Long.MIN_VALUE;
		}
	}

	private static String sanitizeKey(final @Nullable String raw, final String fallback) {
		if (raw == null || raw.isEmpty()) {
			return fallback;
		}
		StringBuilder sb = new StringBuilder(Math.min(64, raw.length()));
		for (int i = 0; i < raw.length() && sb.length() < 64; i++) {
			char c = raw.charAt(i);
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
				|| c == '_' || c == '-' || c == '.') {
				sb.append(c);
			} else {
				sb.append('_');
			}
		}
		String s = sb.toString();
		while (s.contains("..")) {
			s = s.replace("..", "_");
		}
		return s.isEmpty() ? fallback : s;
	}
}
