// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.pipeline.IndexType;
import java.nio.ByteBuffer;
import java.util.List;
import net.minecraft.client.renderer.Web263Culling;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.teavm.jso.JSBody;

/**
 * Zero-copy bridge from TeaVM WasmGC Java to the standalone WASM-SIMD128 compute module
 * published at {@code globalThis.__mcWebSimd} (or {@code __twitSimd}) over shared
 * {@code globalThis.__teavmMemory}.
 */
public final class WebSimdKernels {
	public static final int MIN_BATCH_SIZE = 16;

	private static final int FLOAT_EXACT_INT_MAX = 16_777_216;
	private static final int BEARD_KERNEL_FLOATS = 13_824;
	private static final int PERLIN_PERM_SLOTS = 1024;
	private static final int PERLIN_PERM_MAX_LOAD = 768;
	private static final int LZ4_HASH_TABLE_BYTES = 4096 * 4;
	private static final int INFLATE_SCRATCH_BYTES = 16_384;
	private static final int INFLATE_MAX_STAGING_BYTES = 32 * 1024 * 1024;
	private static final int INFLATE_TRIM_THRESHOLD = 1024 * 1024;
	private static final int SORT_SHRINK_THRESHOLD = 4096;
	private static final int SORT_SHRINK_COOLDOWN = 60;

	private static int simdState;
	private static int perlinState;
	private static int perlinShiftedState;
	private static int lz4State;
	private static int sortCentroidsState;
	private static int inflateState;
	private static int bigIntState;
	private static boolean worldgenInstalled;
	private static boolean clientInstalled;
	private static long wasmStackPtr;

	private static long perlinPermArenaPtr;
	private static final byte[][] perlinPermKeys = new byte[PERLIN_PERM_SLOTS][];
	private static int perlinPermCount;
	private static long perlinOutPtr;
	private static int perlinOutCap;
	private static long perlinShiftPtr;
	private static int perlinShiftCap;

	private static long lz4HashTablePtr;
	private static long lz4SrcPtr;
	private static int lz4SrcCap;
	private static long lz4DstPtr;
	private static int lz4DstCap;

	private static long inflateScratchPtr;
	private static long inflateSrcPtr;
	private static int inflateSrcCap;
	private static long inflateDstPtr;
	private static int inflateDstCap;

	private static long aquiferCellPtr;
	private static int aquiferCellCap;
	private static long aquiferQueryPtr;
	private static int aquiferQueryCap;
	private static long aquiferOutPtr;
	private static int aquiferOutCap;

	private static long beardKernelPtr;
	private static long beardRigidsPtr;
	private static int beardRigidsCap;
	private static long beardJunctionsPtr;
	private static int beardJunctionsCap;
	private static long beardOutPtr;
	private static int beardOutCap;

	private static long biomeArenaPtr;
	private static int biomeArenaCap;

	private static long cullPassPlanesPtr;
	private static long cullPlanesPtr;
	private static long cullBoxesPtr;
	private static int cullBoxesCap;
	private static long cullMaskPtr;
	private static int cullMaskWordsCap;

	private static long sortScratchPtr;
	private static int sortScratchCap;
	private static long sortCentroidsPtr;
	private static int sortCentroidsCap;
	private static int sortOversizeIdleCalls;

	private static long mat4ArenaPtr;
	private static int mat4ArenaCap;

	private WebSimdKernels() {
	}

	@SuppressWarnings("deprecation")
	public static void install() {
		if (worldgenInstalled) {
			return;
		}
		worldgenInstalled = true;
		if (!MemoryUtil.LINEAR) {
			simdState = -1;
			return;
		}
		boolean ok = ready();
		if (!ok) {
			System.out.println("[26.3-simd] worldgen SIMD unavailable; using vanilla Java fallback");
			return;
		}
		PerlinNoise.simdVolumeHook = WebSimdKernels::perlinAddToVolume;
		SmearedPerlinNoise.simdSmearedVolumeHook = WebSimdKernels::smearedPerlinAddToVolume;
		NoiseStack.simdPerlinStackHook = WebSimdKernels::perlinStackEvalVolume;
		NoiseStack.simdSmearedPerlinStackHook = WebSimdKernels::smearedPerlinStackEvalVolume;
		NoiseStack.simdShiftedXzPerlinStackHook = WebSimdKernels::perlinShiftedXzStack;
		Aquifer.SimdHooks.voronoiHook = WebSimdKernels::aquiferVoronoiBatchScatter;
		Beardifier.simdVolumeHook = WebSimdKernels::beardifierVolume;
		BiomeManager.simdFiddleBatchHook = WebSimdKernels::biomeFiddleBatch;
		System.out.println("[26.3-simd] worldgen SIMD kernels installed (PerlinNoise, SmearedPerlinNoise, NoiseStack, ShiftedXz, Aquifer, Beardifier, BiomeManager)");
	}

	public static void installClient() {
		install();
		if (clientInstalled) {
			return;
		}
		clientInstalled = true;
		if (!MemoryUtil.LINEAR || !ready()) {
			return;
		}
		Web263Culling.simdCullHook = WebSimdKernels::cullAabbsFrustumFog;
		Web263Culling.simdSortHook = WebSimdKernels::createDistanceSorting;
		Web263Culling.simdResortHook = WebSimdKernels::buildSortedIndexBufferIfDistance;
		System.out.println("[26.3-simd] client SIMD kernels installed (Fog/Frustum Cull, Translucent Sort)");
	}

	public static boolean ready() {
		int s = simdState;
		if (s != 0) {
			return s > 0;
		}
		if (!MemoryUtil.LINEAR) {
			simdState = -1;
			return false;
		}
		if (ensureJs() != 0) {
			if (wasmStackPtr == MemoryUtil.NULL) {
				wasmStackPtr = MemoryUtil.nmemAlloc(4096L);
			}
			setScratchJs((int) ((wasmStackPtr + 4096L) & ~15L));
			simdState = 1;
			return true;
		}
		simdState = -1;
		return false;
	}

	public static void resetProbe() {
		simdState = 0;
		perlinState = 0;
		perlinShiftedState = 0;
		lz4State = 0;
		sortCentroidsState = 0;
		inflateState = 0;
		bigIntState = 0;
	}

	private static boolean perlinReady() {
		int p = perlinState;
		if (p != 0) {
			return p > 0;
		}
		if (!ready()) {
			perlinState = -1;
			return false;
		}
		int avail = hasPerlinJs();
		perlinState = avail != 0 ? 1 : -1;
		return avail != 0;
	}

	private static boolean perlinShiftedReady() {
		int p = perlinShiftedState;
		if (p != 0) {
			return p > 0;
		}
		if (!ready()) {
			perlinShiftedState = -1;
			return false;
		}
		int avail = hasPerlinShiftedJs();
		perlinShiftedState = avail != 0 ? 1 : -1;
		return avail != 0;
	}

	private static boolean lz4Ready() {
		int l = lz4State;
		if (l != 0) {
			return l > 0;
		}
		if (!ready()) {
			lz4State = -1;
			return false;
		}
		int avail = hasLz4Js();
		lz4State = avail != 0 ? 1 : -1;
		return avail != 0;
	}

	private static boolean sortCentroidsReady() {
		int sc = sortCentroidsState;
		if (sc != 0) {
			return sc > 0;
		}
		if (!ready()) {
			sortCentroidsState = -1;
			return false;
		}
		int avail = hasSortCentroidsJs();
		sortCentroidsState = avail != 0 ? 1 : -1;
		return avail != 0;
	}

	public static boolean inflateReady() {
		int inf = inflateState;
		if (inf != 0) {
			return inf > 0;
		}
		if (!ready()) {
			inflateState = -1;
			return false;
		}
		int avail = hasInflateJs();
		inflateState = avail != 0 ? 1 : -1;
		return avail != 0;
	}

	private static boolean hasBigInt() {
		int b = bigIntState;
		if (b != 0) {
			return b > 0;
		}
		int avail = hasBigIntJs();
		bigIntState = avail != 0 ? 1 : -1;
		return avail != 0;
	}

	private static long align16(final long bytes) {
		return (bytes + 15L) & ~15L;
	}

	private static int growCap(final int current, final int needed, final int floor) {
		int cap = current > 0 ? current : floor;
		while (cap < needed) {
			int next = cap << 1;
			if (next <= cap) {
				return needed;
			}
			cap = next;
		}
		return cap;
	}

	private static void copyBytesInFast(final byte[] src, final int srcOff, final long dstPtr, final int len) {
		int i = 0;
		int limit8 = len & ~7;
		long p = dstPtr;
		while (i < limit8) {
			int idx = srcOff + i;
			long lo = ((long) (src[idx] & 0xFF))
				| (((long) (src[idx + 1] & 0xFF)) << 8)
				| (((long) (src[idx + 2] & 0xFF)) << 16)
				| (((long) (src[idx + 3] & 0xFF)) << 24);
			long hi = ((long) (src[idx + 4] & 0xFF))
				| (((long) (src[idx + 5] & 0xFF)) << 8)
				| (((long) (src[idx + 6] & 0xFF)) << 16)
				| (((long) (src[idx + 7] & 0xFF)) << 24);
			MemoryUtil.memPutLong(p, lo | (hi << 32));
			p += 8L;
			i += 8;
		}
		if ((len - i) >= 4) {
			int idx = srcOff + i;
			int word = (src[idx] & 0xFF)
				| ((src[idx + 1] & 0xFF) << 8)
				| ((src[idx + 2] & 0xFF) << 16)
				| ((src[idx + 3] & 0xFF) << 24);
			MemoryUtil.memPutInt(p, word);
			p += 4L;
			i += 4;
		}
		while (i < len) {
			MemoryUtil.memPutByte(p, src[srcOff + i]);
			p += 1L;
			i++;
		}
	}

	private static void copyBytesOutFast(final long srcPtr, final byte[] dst, final int dstOff, final int len) {
		int i = 0;
		int limit8 = len & ~7;
		long p = srcPtr;
		while (i < limit8) {
			long word = MemoryUtil.memGetLong(p);
			int lo = (int) word;
			int hi = (int) (word >>> 32);
			int idx = dstOff + i;
			dst[idx] = (byte) lo;
			dst[idx + 1] = (byte) (lo >>> 8);
			dst[idx + 2] = (byte) (lo >>> 16);
			dst[idx + 3] = (byte) (lo >>> 24);
			dst[idx + 4] = (byte) hi;
			dst[idx + 5] = (byte) (hi >>> 8);
			dst[idx + 6] = (byte) (hi >>> 16);
			dst[idx + 7] = (byte) (hi >>> 24);
			p += 8L;
			i += 8;
		}
		if ((len - i) >= 4) {
			int word = MemoryUtil.memGetInt(p);
			int idx = dstOff + i;
			dst[idx] = (byte) word;
			dst[idx + 1] = (byte) (word >>> 8);
			dst[idx + 2] = (byte) (word >>> 16);
			dst[idx + 3] = (byte) (word >>> 24);
			p += 4L;
			i += 4;
		}
		while (i < len) {
			dst[dstOff + i] = MemoryUtil.memGetByte(p);
			p += 1L;
			i++;
		}
	}

	private static long resolvePerlinPermPtr(final byte[] perms) {
		if (perlinPermArenaPtr == MemoryUtil.NULL) {
			perlinPermArenaPtr = MemoryUtil.nmemAlloc((long) PERLIN_PERM_SLOTS * 256L);
		}
		int mask = PERLIN_PERM_SLOTS - 1;
		int h = System.identityHashCode(perms);
		int slot = (h ^ (h >>> 10)) & mask;
		byte[][] keys = perlinPermKeys;
		while (true) {
			byte[] k = keys[slot];
			if (k == perms) {
				return perlinPermArenaPtr + ((long) slot << 8);
			}
			if (k == null) {
				if (perlinPermCount >= PERLIN_PERM_MAX_LOAD) {
					java.util.Arrays.fill(keys, null);
					perlinPermCount = 0;
					slot = (h ^ (h >>> 10)) & mask;
				}
				long ptr = perlinPermArenaPtr + ((long) slot << 8);
				copyBytesInFast(perms, 0, ptr, 256);
				keys[slot] = perms;
				perlinPermCount++;
				return ptr;
			}
			slot = (slot + 1) & mask;
		}
	}

	private static void ensurePerlinOut(final int total) {
		if (perlinOutPtr == MemoryUtil.NULL || perlinOutCap < total) {
			if (perlinOutPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(perlinOutPtr);
			}
			int cap = growCap(perlinOutCap, total, 1024);
			perlinOutPtr = MemoryUtil.nmemAlloc((long) cap * 4L);
			perlinOutCap = cap;
		}
	}

	public static boolean perlinAddToVolume(
		final byte[] perms,
		final double offsetX, final double offsetY, final double offsetZ,
		final DensityBuffer buffer,
		final DensityVolume volume,
		final double xzScale, final double yScale,
		final float amplitude
	) {
		if (!MemoryUtil.LINEAR || !perlinReady() || perms == null || perms.length < 256 || buffer == null || volume == null) {
			return false;
		}
		int nx = volume.sizeX();
		int ny = volume.sizeY();
		int nz = volume.sizeZ();
		if (nx <= 0 || ny <= 0 || nz <= 0) {
			return true;
		}
		long totalLong = (long) nx * (long) ny * (long) nz;
		if (totalLong < MIN_BATCH_SIZE || totalLong > Integer.MAX_VALUE || (int) totalLong > buffer.size()) {
			return false;
		}
		int total = (int) totalLong;
		ensurePerlinOut(total);
		long permPtr = resolvePerlinPermPtr(perms);
		jsPerlinAddToVolume(
			(int) permPtr,
			offsetX, offsetY, offsetZ,
			volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(),
			volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ(),
			nx, ny, nz,
			xzScale, yScale,
			amplitude,
			(int) perlinOutPtr,
			0
		);
		long op = perlinOutPtr;
		float[] bufArr = SamplerContext.web263RawValues(buffer);
		for (int iz = 0; iz < nz; iz++) {
			for (int ix = 0; ix < nx; ix++) {
				int base = volume.indexUnchecked(ix, 0, iz);
				for (int iy = 0; iy < ny; iy++) {
					bufArr[base + iy] += MemoryUtil.memGetFloat(op);
					op += 4L;
				}
			}
		}
		return true;
	}

	public static boolean smearedPerlinAddToVolume(
		final byte[] perms,
		final double offsetX, final double offsetY, final double offsetZ,
		final double fudgeYScale,
		final DensityBuffer buffer,
		final DensityVolume volume,
		final double xzScale, final double yScale,
		final float amplitude
	) {
		if (!MemoryUtil.LINEAR || !perlinReady() || perms == null || perms.length < 256 || buffer == null || volume == null) {
			return false;
		}
		int nx = volume.sizeX();
		int ny = volume.sizeY();
		int nz = volume.sizeZ();
		if (nx <= 0 || ny <= 0 || nz <= 0) {
			return true;
		}
		long totalLong = (long) nx * (long) ny * (long) nz;
		if (totalLong < MIN_BATCH_SIZE || totalLong > Integer.MAX_VALUE || (int) totalLong > buffer.size()) {
			return false;
		}
		int total = (int) totalLong;
		ensurePerlinOut(total);
		long permPtr = resolvePerlinPermPtr(perms);
		jsSmearedPerlinAddToVolume(
			(int) permPtr,
			offsetX, offsetY, offsetZ,
			fudgeYScale,
			volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(),
			volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ(),
			nx, ny, nz,
			xzScale, yScale,
			amplitude,
			(int) perlinOutPtr,
			0
		);
		long op = perlinOutPtr;
		float[] bufArr = SamplerContext.web263RawValues(buffer);
		for (int iz = 0; iz < nz; iz++) {
			for (int ix = 0; ix < nx; ix++) {
				int base = volume.indexUnchecked(ix, 0, iz);
				for (int iy = 0; iy < ny; iy++) {
					bufArr[base + iy] += MemoryUtil.memGetFloat(op);
					op += 4L;
				}
			}
		}
		return true;
	}

	private static void ensurePerlinShift(final int total) {
		if (perlinShiftPtr == MemoryUtil.NULL || perlinShiftCap < total) {
			if (perlinShiftPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(perlinShiftPtr);
			}
			int cap = growCap(perlinShiftCap, total, 1024);
			long halfBytes = align16((long) cap * 4L);
			perlinShiftPtr = MemoryUtil.nmemAlloc(halfBytes * 2L);
			perlinShiftCap = cap;
		}
	}

	public static boolean perlinStackEvalVolume(
		final byte[][] perms,
		final double[] offsetX, final double[] offsetY, final double[] offsetZ,
		final double[] frequencies, final float[] amplitudes,
		final DensityBuffer buffer,
		final DensityVolume volume,
		final double xzScale, final double yScale,
		final float amplitude,
		final boolean overwrite
	) {
		if (!MemoryUtil.LINEAR || !perlinReady() || perms == null || buffer == null || volume == null) {
			return false;
		}
		int count = perms.length;
		if (count == 0) {
			if (overwrite) {
				buffer.fill(0.0F);
			}
			return true;
		}
		int nx = volume.sizeX();
		int ny = volume.sizeY();
		int nz = volume.sizeZ();
		if (nx <= 0 || ny <= 0 || nz <= 0) {
			return true;
		}
		long totalLong = (long) nx * (long) ny * (long) nz;
		if (totalLong < MIN_BATCH_SIZE || totalLong > Integer.MAX_VALUE || (int) totalLong > buffer.size()) {
			return false;
		}
		int total = (int) totalLong;
		ensurePerlinOut(total);
		float[] bufArr = SamplerContext.web263RawValues(buffer);
		int minX = volume.minBlockX();
		int minY = volume.minBlockY();
		int minZ = volume.minBlockZ();
		int stepX = volume.stepBlockX();
		int stepY = volume.stepBlockY();
		int stepZ = volume.stepBlockZ();
		int outAddr = (int) perlinOutPtr;

		if (!overwrite && count == 1) {
			long permPtr = resolvePerlinPermPtr(perms[0]);
			double freq = frequencies[0];
			jsPerlinAddToVolume(
				(int) permPtr,
				offsetX[0], offsetY[0], offsetZ[0],
				minX, minY, minZ,
				stepX, stepY, stepZ,
				nx, ny, nz,
				xzScale * freq, yScale * freq,
				amplitude * amplitudes[0],
				outAddr, 0
			);
			long op = perlinOutPtr;
			for (int iz = 0; iz < nz; iz++) {
				for (int ix = 0; ix < nx; ix++) {
					int base = volume.indexUnchecked(ix, 0, iz);
					for (int iy = 0; iy < ny; iy++) {
						bufArr[base + iy] += MemoryUtil.memGetFloat(op);
						op += 4L;
					}
				}
			}
			return true;
		}

		if (!overwrite) {
			long op = perlinOutPtr;
			for (int iz = 0; iz < nz; iz++) {
				for (int ix = 0; ix < nx; ix++) {
					int base = volume.indexUnchecked(ix, 0, iz);
					for (int iy = 0; iy < ny; iy++) {
						MemoryUtil.memPutFloat(op, bufArr[base + iy]);
						op += 4L;
					}
				}
			}
		}

		for (int k = 0; k < count; k++) {
			long permPtr = resolvePerlinPermPtr(perms[k]);
			double freq = frequencies[k];
			jsPerlinAddToVolume(
				(int) permPtr,
				offsetX[k], offsetY[k], offsetZ[k],
				minX, minY, minZ,
				stepX, stepY, stepZ,
				nx, ny, nz,
				xzScale * freq, yScale * freq,
				amplitude * amplitudes[k],
				outAddr, (overwrite && k == 0) ? 0 : 1
			);
		}

		long op = perlinOutPtr;
		for (int iz = 0; iz < nz; iz++) {
			for (int ix = 0; ix < nx; ix++) {
				int base = volume.indexUnchecked(ix, 0, iz);
				for (int iy = 0; iy < ny; iy++) {
					bufArr[base + iy] = MemoryUtil.memGetFloat(op);
					op += 4L;
				}
			}
		}
		return true;
	}

	public static boolean smearedPerlinStackEvalVolume(
		final byte[][] perms,
		final double[] offsetX, final double[] offsetY, final double[] offsetZ,
		final double[] fudgeYScales,
		final double[] frequencies, final float[] amplitudes,
		final DensityBuffer buffer,
		final DensityVolume volume,
		final double xzScale, final double yScale,
		final float amplitude,
		final boolean overwrite
	) {
		if (!MemoryUtil.LINEAR || !perlinReady() || perms == null || buffer == null || volume == null) {
			return false;
		}
		int count = perms.length;
		if (count == 0) {
			if (overwrite) {
				buffer.fill(0.0F);
			}
			return true;
		}
		int nx = volume.sizeX();
		int ny = volume.sizeY();
		int nz = volume.sizeZ();
		if (nx <= 0 || ny <= 0 || nz <= 0) {
			return true;
		}
		long totalLong = (long) nx * (long) ny * (long) nz;
		if (totalLong < MIN_BATCH_SIZE || totalLong > Integer.MAX_VALUE || (int) totalLong > buffer.size()) {
			return false;
		}
		int total = (int) totalLong;
		ensurePerlinOut(total);
		float[] bufArr = SamplerContext.web263RawValues(buffer);
		int minX = volume.minBlockX();
		int minY = volume.minBlockY();
		int minZ = volume.minBlockZ();
		int stepX = volume.stepBlockX();
		int stepY = volume.stepBlockY();
		int stepZ = volume.stepBlockZ();
		int outAddr = (int) perlinOutPtr;

		if (!overwrite && count == 1) {
			long permPtr = resolvePerlinPermPtr(perms[0]);
			double freq = frequencies[0];
			jsSmearedPerlinAddToVolume(
				(int) permPtr,
				offsetX[0], offsetY[0], offsetZ[0],
				fudgeYScales[0],
				minX, minY, minZ,
				stepX, stepY, stepZ,
				nx, ny, nz,
				xzScale * freq, yScale * freq,
				amplitude * amplitudes[0],
				outAddr, 0
			);
			long op = perlinOutPtr;
			for (int iz = 0; iz < nz; iz++) {
				for (int ix = 0; ix < nx; ix++) {
					int base = volume.indexUnchecked(ix, 0, iz);
					for (int iy = 0; iy < ny; iy++) {
						bufArr[base + iy] += MemoryUtil.memGetFloat(op);
						op += 4L;
					}
				}
			}
			return true;
		}

		if (!overwrite) {
			long op = perlinOutPtr;
			for (int iz = 0; iz < nz; iz++) {
				for (int ix = 0; ix < nx; ix++) {
					int base = volume.indexUnchecked(ix, 0, iz);
					for (int iy = 0; iy < ny; iy++) {
						MemoryUtil.memPutFloat(op, bufArr[base + iy]);
						op += 4L;
					}
				}
			}
		}

		for (int k = 0; k < count; k++) {
			long permPtr = resolvePerlinPermPtr(perms[k]);
			double freq = frequencies[k];
			jsSmearedPerlinAddToVolume(
				(int) permPtr,
				offsetX[k], offsetY[k], offsetZ[k],
				fudgeYScales[k],
				minX, minY, minZ,
				stepX, stepY, stepZ,
				nx, ny, nz,
				xzScale * freq, yScale * freq,
				amplitude * amplitudes[k],
				outAddr, (overwrite && k == 0) ? 0 : 1
			);
		}

		long op = perlinOutPtr;
		for (int iz = 0; iz < nz; iz++) {
			for (int ix = 0; ix < nx; ix++) {
				int base = volume.indexUnchecked(ix, 0, iz);
				for (int iy = 0; iy < ny; iy++) {
					bufArr[base + iy] = MemoryUtil.memGetFloat(op);
					op += 4L;
				}
			}
		}
		return true;
	}

	public static boolean perlinShiftedXzStack(
		final byte[][] perms,
		final double[] offsetX, final double[] offsetY, final double[] offsetZ,
		final double[] frequencies, final float[] amplitudes,
		final DensityBuffer shiftXAndOut,
		final DensityBuffer shiftZ,
		final DensityVolume volume,
		final double xzScale, final double yScale
	) {
		if (!MemoryUtil.LINEAR || !perlinShiftedReady() || perms == null || shiftXAndOut == null || shiftZ == null || volume == null) {
			return false;
		}
		int count = perms.length;
		if (count == 0) {
			shiftXAndOut.fill(0.0F);
			return true;
		}
		int nx = volume.sizeX();
		int ny = volume.sizeY();
		int nz = volume.sizeZ();
		if (nx <= 0 || ny <= 0 || nz <= 0) {
			return true;
		}
		long totalLong = (long) nx * (long) ny * (long) nz;
		if (totalLong < MIN_BATCH_SIZE || totalLong > Integer.MAX_VALUE
			|| (int) totalLong > shiftXAndOut.size() || (int) totalLong > shiftZ.size()) {
			return false;
		}
		int total = (int) totalLong;
		ensurePerlinOut(total);
		ensurePerlinShift(total);
		float[] sxArr = SamplerContext.web263RawValues(shiftXAndOut);
		float[] szArr = SamplerContext.web263RawValues(shiftZ);
		long shxPtr = perlinShiftPtr;
		long shzPtr = perlinShiftPtr + align16((long) perlinShiftCap * 4L);
		long sxp = shxPtr;
		long szp = shzPtr;
		for (int iz = 0; iz < nz; iz++) {
			for (int ix = 0; ix < nx; ix++) {
				int base = volume.indexUnchecked(ix, 0, iz);
				for (int iy = 0; iy < ny; iy++) {
					MemoryUtil.memPutFloat(sxp, sxArr[base + iy]);
					MemoryUtil.memPutFloat(szp, szArr[base + iy]);
					sxp += 4L;
					szp += 4L;
				}
			}
		}

		int minX = volume.minBlockX();
		int minY = volume.minBlockY();
		int minZ = volume.minBlockZ();
		int stepX = volume.stepBlockX();
		int stepY = volume.stepBlockY();
		int stepZ = volume.stepBlockZ();
		int shxAddr = (int) shxPtr;
		int shzAddr = (int) shzPtr;
		int outAddr = (int) perlinOutPtr;
		for (int k = 0; k < count; k++) {
			long permPtr = resolvePerlinPermPtr(perms[k]);
			jsPerlinShiftedXzVolume(
				(int) permPtr,
				offsetX[k], offsetY[k], offsetZ[k],
				minX, minY, minZ,
				stepX, stepY, stepZ,
				nx, ny, nz,
				xzScale, yScale, frequencies[k],
				amplitudes[k],
				shxAddr, shzAddr,
				outAddr, k == 0 ? 0 : 1
			);
		}

		long op = perlinOutPtr;
		for (int iz = 0; iz < nz; iz++) {
			for (int ix = 0; ix < nx; ix++) {
				int base = volume.indexUnchecked(ix, 0, iz);
				for (int iy = 0; iy < ny; iy++) {
					sxArr[base + iy] = MemoryUtil.memGetFloat(op);
					op += 4L;
				}
			}
		}
		return true;
	}

	private static void ensureLz4Buffers(final int srcNeeded, final int dstNeeded) {
		if (lz4HashTablePtr == MemoryUtil.NULL) {
			lz4HashTablePtr = MemoryUtil.nmemAlloc((long) LZ4_HASH_TABLE_BYTES);
		}
		if (srcNeeded > 0 && (lz4SrcPtr == MemoryUtil.NULL || lz4SrcCap < srcNeeded)) {
			if (lz4SrcPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(lz4SrcPtr);
			}
			int cap = growCap(lz4SrcCap, srcNeeded, 65_536);
			lz4SrcPtr = MemoryUtil.nmemAlloc(align16((long) cap));
			lz4SrcCap = cap;
		}
		if (dstNeeded > 0 && (lz4DstPtr == MemoryUtil.NULL || lz4DstCap < dstNeeded)) {
			if (lz4DstPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(lz4DstPtr);
			}
			int cap = growCap(lz4DstCap, dstNeeded, 65_536);
			lz4DstPtr = MemoryUtil.nmemAlloc(align16((long) cap));
			lz4DstCap = cap;
		}
	}

	/**
	 * Compresses {@code src[srcOff..srcOff+srcLen)} into {@code dst[dstOff..dstOff+dstCap)}
	 * and writes the full 32-bit XXHash32 of {@code src} into {@code hashOut[0]}.
	 * Returns {@link Integer#MIN_VALUE} when WASM LZ4 is unavailable so the caller can fall back to Java.
	 */
	public static int lz4CompressBlockWithHash(
		final byte[] src, final int srcOff, final int srcLen,
		final byte[] dst, final int dstOff, final int dstCap,
		final int seed, final int[] hashOut
	) {
		if (!MemoryUtil.LINEAR || !lz4Ready()) {
			return Integer.MIN_VALUE;
		}
		ensureLz4Buffers(srcLen, Math.max(dstCap, 16));
		if (srcLen > 0) {
			copyBytesInFast(src, srcOff, lz4SrcPtr, srcLen);
		}
		hashOut[0] = jsXxHash32((int) lz4SrcPtr, srcLen, seed);
		if (dstCap <= 0 || srcLen <= 0) {
			return 0;
		}
		int compLen = jsLz4CompressBlock((int) lz4SrcPtr, srcLen, (int) lz4DstPtr, dstCap, (int) lz4HashTablePtr);
		if (compLen > 0) {
			copyBytesOutFast(lz4DstPtr, dst, dstOff, compLen);
		}
		return compLen;
	}

	/**
	 * Decompresses {@code src[srcOff..srcOff+srcLen)} into {@code dst[dstOff..dstOff+expectedLen)}
	 * and writes the full 32-bit XXHash32 of the decompressed output into {@code hashOut[0]}.
	 * Returns {@link Integer#MIN_VALUE} when WASM LZ4 is unavailable, {@code -1} on corrupt input,
	 * or {@code expectedLen} on success.
	 */
	public static int lz4DecompressBlockWithHash(
		final byte[] src, final int srcOff, final int srcLen,
		final byte[] dst, final int dstOff, final int expectedLen,
		final int seed, final int[] hashOut
	) {
		if (!MemoryUtil.LINEAR || !lz4Ready()) {
			return Integer.MIN_VALUE;
		}
		ensureLz4Buffers(srcLen, expectedLen);
		if (srcLen > 0) {
			copyBytesInFast(src, srcOff, lz4SrcPtr, srcLen);
		}
		int decLen = jsLz4DecompressBlock((int) lz4SrcPtr, srcLen, (int) lz4DstPtr, expectedLen);
		if (decLen != expectedLen) {
			return -1;
		}
		hashOut[0] = jsXxHash32((int) lz4DstPtr, expectedLen, seed);
		if (expectedLen > 0) {
			copyBytesOutFast(lz4DstPtr, dst, dstOff, expectedLen);
		}
		return decLen;
	}

	public static boolean xxHash32(
		final byte[] src, final int srcOff, final int len,
		final int seed, final int[] hashOut
	) {
		if (!MemoryUtil.LINEAR || !lz4Ready() || len < 256) {
			return false;
		}
		ensureLz4Buffers(len, 0);
		copyBytesInFast(src, srcOff, lz4SrcPtr, len);
		hashOut[0] = jsXxHash32((int) lz4SrcPtr, len, seed);
		return true;
	}

	private static void ensureInflateBuffers(final int srcNeeded, final int dstNeeded) {
		if (inflateScratchPtr == MemoryUtil.NULL) {
			inflateScratchPtr = MemoryUtil.nmemAlloc((long) INFLATE_SCRATCH_BYTES);
		}
		if (srcNeeded > 0 && (inflateSrcPtr == MemoryUtil.NULL || inflateSrcCap < srcNeeded)) {
			if (inflateSrcPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(inflateSrcPtr);
			}
			int cap = growCap(inflateSrcCap, srcNeeded, 16_384);
			inflateSrcPtr = MemoryUtil.nmemAlloc(align16((long) cap));
			inflateSrcCap = cap;
		}
		int dstReq = dstNeeded > 0 ? dstNeeded : 16;
		if (inflateDstPtr == MemoryUtil.NULL || inflateDstCap < dstReq) {
			if (inflateDstPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(inflateDstPtr);
			}
			int cap = growCap(inflateDstCap, dstReq, 65_536);
			inflateDstPtr = MemoryUtil.nmemAlloc(align16((long) cap));
			inflateDstCap = cap;
		}
	}

	/**
	 * Inflates {@code src[offset..offset+length)} via WASM-SIMD128 {@code wasm_inflate}
	 * over TeaVM linear memory ({@code mode}: 0=zlib, 1=gzip, 2=raw).
	 * Returns {@code null} only when WASM inflate is unavailable or payload exceeds linear staging limit.
	 */
	public static byte @Nullable [] wasmInflate(
		final byte[] src, final int offset, final int length, final int mode, final int maxOutput
	) {
		if (!MemoryUtil.LINEAR || !inflateReady() || src == null || offset < 0 || length < 0
			|| offset + length > src.length || length > INFLATE_MAX_STAGING_BYTES) {
			return null;
		}
		int maxCap = maxOutput >= 0 ? maxOutput : Integer.MAX_VALUE;
		int cap;
		if (maxCap <= INFLATE_MAX_STAGING_BYTES) {
			cap = maxCap;
		} else if (mode == 1 && length >= 18) {
			int isize = (src[offset + length - 4] & 0xFF)
				| ((src[offset + length - 3] & 0xFF) << 8)
				| ((src[offset + length - 2] & 0xFF) << 16)
				| ((src[offset + length - 1] & 0xFF) << 24);
			if (isize > 0 && isize <= INFLATE_MAX_STAGING_BYTES) {
				cap = isize;
			} else {
				long est = (long) length * 6L;
				cap = est < 65_536L ? 65_536 : (int) Math.min(est, INFLATE_MAX_STAGING_BYTES);
			}
		} else {
			long est = (long) length * 6L;
			cap = est < 65_536L ? 65_536 : (int) Math.min(est, INFLATE_MAX_STAGING_BYTES);
		}
		if (cap > maxCap) {
			cap = maxCap;
		}
		if (cap > INFLATE_MAX_STAGING_BYTES) {
			cap = INFLATE_MAX_STAGING_BYTES;
		}

		ensureInflateBuffers(length, cap);
		if (length > 0) {
			copyBytesInFast(src, offset, inflateSrcPtr, length);
		}
		try {
			while (true) {
				int outLen = jsWasmInflateTimed(
					(int) inflateSrcPtr, length,
					(int) inflateDstPtr, cap,
					mode, (int) inflateScratchPtr
				);
				if (outLen >= 0) {
					byte[] out = new byte[outLen];
					if (outLen > 0) {
						copyBytesOutFast(inflateDstPtr, out, 0, outLen);
					}
					return out;
				}
				if (outLen == -2) {
					if (cap >= maxCap) {
						throw new IllegalArgumentException("inflate: output limit exceeded");
					}
					long nextLong = cap < 65_536 ? 65_536L : ((long) cap << 1);
					if (nextLong > maxCap) {
						nextLong = maxCap;
					}
					if (nextLong > INFLATE_MAX_STAGING_BYTES) {
						return null;
					}
					cap = (int) nextLong;
					ensureInflateBuffers(0, cap);
					continue;
				}
				throw new IllegalArgumentException("inflate: data error");
			}
		} finally {
			if (inflateSrcCap > INFLATE_TRIM_THRESHOLD && inflateSrcPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(inflateSrcPtr);
				inflateSrcPtr = MemoryUtil.NULL;
				inflateSrcCap = 0;
			}
			if (inflateDstCap > INFLATE_TRIM_THRESHOLD && inflateDstPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(inflateDstPtr);
				inflateDstPtr = MemoryUtil.NULL;
				inflateDstCap = 0;
			}
		}
	}

	private static void ensureAquiferArenas(final int cellCount, final int queryCount) {
		if (aquiferCellPtr == MemoryUtil.NULL || aquiferCellCap < cellCount) {
			if (aquiferCellPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(aquiferCellPtr);
			}
			int cap = growCap(aquiferCellCap, cellCount, 16);
			aquiferCellPtr = MemoryUtil.nmemAlloc((long) cap * 12L);
			aquiferCellCap = cap;
		}
		if (aquiferQueryPtr == MemoryUtil.NULL || aquiferQueryCap < queryCount) {
			if (aquiferQueryPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(aquiferQueryPtr);
			}
			int cap = growCap(aquiferQueryCap, queryCount, 256);
			aquiferQueryPtr = MemoryUtil.nmemAlloc((long) cap * 12L);
			aquiferQueryCap = cap;
		}
		if (aquiferOutPtr == MemoryUtil.NULL || aquiferOutCap < queryCount) {
			if (aquiferOutPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(aquiferOutPtr);
			}
			int cap = growCap(aquiferOutCap, queryCount, 256);
			long halfBytes = align16((long) cap * 16L);
			aquiferOutPtr = MemoryUtil.nmemAlloc(halfBytes * 2L);
			aquiferOutCap = cap;
		}
	}

	public static boolean aquiferVoronoiBatch(
		final int[] cellXyz, final int cellCount,
		final int[] queryXyz, final int queryStart, final int queryCount,
		final int[] outBestIdx4, final int[] outBestDist4
	) {
		if (!MemoryUtil.LINEAR || !ready() || cellXyz == null || queryXyz == null || outBestIdx4 == null || outBestDist4 == null) {
			return false;
		}
		if (cellCount <= 0 || queryCount < MIN_BATCH_SIZE || queryStart < 0) {
			return false;
		}
		if (cellXyz.length < cellCount * 3 || queryXyz.length < (queryStart + queryCount) * 3
			|| outBestIdx4.length < queryCount * 4 || outBestDist4.length < queryCount * 4) {
			return false;
		}
		ensureAquiferArenas(cellCount, queryCount);

		long cp = aquiferCellPtr;
		int cellInts = cellCount * 3;
		for (int i = 0; i < cellInts; i++) {
			MemoryUtil.memPutInt(cp, cellXyz[i]);
			cp += 4L;
		}
		long qp = aquiferQueryPtr;
		int qBase = queryStart * 3;
		int qInts = queryCount * 3;
		for (int i = 0; i < qInts; i++) {
			MemoryUtil.memPutInt(qp, queryXyz[qBase + i]);
			qp += 4L;
		}

		long outIdxPtr = aquiferOutPtr;
		long outDistPtr = aquiferOutPtr + align16((long) aquiferOutCap * 16L);
		jsAquiferVoronoiBatch(
			(int) aquiferCellPtr, cellCount,
			(int) aquiferQueryPtr, queryCount,
			(int) outIdxPtr, (int) outDistPtr
		);

		int outInts = queryCount * 4;
		long ip = outIdxPtr;
		long dp = outDistPtr;
		for (int i = 0; i < outInts; i++) {
			outBestIdx4[i] = MemoryUtil.memGetInt(ip);
			outBestDist4[i] = MemoryUtil.memGetInt(dp);
			ip += 4L;
			dp += 4L;
		}
		return true;
	}

	public static boolean aquiferVoronoiBatchScatter(
		final int[] cellXyz, final int[] cellGridIdx, final int cellCount,
		final int[] queryXyz, final int[] querySlot, final int queryStart, final int queryCount,
		final int[] outSlotIdx4, final int[] outSlotDist4, final boolean[] outSlotValid
	) {
		if (!MemoryUtil.LINEAR || !ready() || cellXyz == null || cellGridIdx == null
			|| queryXyz == null || querySlot == null || outSlotIdx4 == null || outSlotDist4 == null || outSlotValid == null) {
			return false;
		}
		if (cellCount <= 0 || queryCount < MIN_BATCH_SIZE || queryStart < 0) {
			return false;
		}
		if (cellXyz.length < cellCount * 3 || cellGridIdx.length < cellCount
			|| queryXyz.length < (queryStart + queryCount) * 3 || querySlot.length < queryStart + queryCount) {
			return false;
		}
		ensureAquiferArenas(cellCount, queryCount);

		long cp = aquiferCellPtr;
		int cellInts = cellCount * 3;
		for (int i = 0; i < cellInts; i++) {
			MemoryUtil.memPutInt(cp, cellXyz[i]);
			cp += 4L;
		}
		long qp = aquiferQueryPtr;
		int qBase = queryStart * 3;
		int qInts = queryCount * 3;
		for (int i = 0; i < qInts; i++) {
			MemoryUtil.memPutInt(qp, queryXyz[qBase + i]);
			qp += 4L;
		}

		long outIdxPtr = aquiferOutPtr;
		long outDistPtr = aquiferOutPtr + align16((long) aquiferOutCap * 16L);
		jsAquiferVoronoiBatch(
			(int) aquiferCellPtr, cellCount,
			(int) aquiferQueryPtr, queryCount,
			(int) outIdxPtr, (int) outDistPtr
		);

		long ip = outIdxPtr;
		long dp = outDistPtr;
		for (int i = 0; i < queryCount; i++) {
			int s = querySlot[queryStart + i];
			int s4 = s << 2;
			outSlotIdx4[s4] = cellGridIdx[MemoryUtil.memGetInt(ip)];
			outSlotIdx4[s4 + 1] = cellGridIdx[MemoryUtil.memGetInt(ip + 4L)];
			outSlotIdx4[s4 + 2] = cellGridIdx[MemoryUtil.memGetInt(ip + 8L)];
			outSlotIdx4[s4 + 3] = cellGridIdx[MemoryUtil.memGetInt(ip + 12L)];
			outSlotDist4[s4] = MemoryUtil.memGetInt(dp);
			outSlotDist4[s4 + 1] = MemoryUtil.memGetInt(dp + 4L);
			outSlotDist4[s4 + 2] = MemoryUtil.memGetInt(dp + 8L);
			outSlotDist4[s4 + 3] = MemoryUtil.memGetInt(dp + 12L);
			outSlotValid[s] = true;
			ip += 16L;
			dp += 16L;
		}
		return true;
	}

	public static boolean aquiferVoronoiBatchLinear(
		final long cellPtr, final int cellCount,
		final long queryPtr, final int queryCount,
		final long outBestIdx4Ptr, final long outBestDist4Ptr
	) {
		if (!MemoryUtil.LINEAR || !ready()
			|| cellPtr == MemoryUtil.NULL || queryPtr == MemoryUtil.NULL
			|| outBestIdx4Ptr == MemoryUtil.NULL || outBestDist4Ptr == MemoryUtil.NULL) {
			return false;
		}
		if (cellCount <= 0 || queryCount <= 0) {
			return true;
		}
		jsAquiferVoronoiBatch(
			(int) cellPtr, cellCount,
			(int) queryPtr, queryCount,
			(int) outBestIdx4Ptr, (int) outBestDist4Ptr
		);
		return true;
	}

	private static boolean exceedsFloatExactInt(final int v) {
		return v < -FLOAT_EXACT_INT_MAX || v > FLOAT_EXACT_INT_MAX;
	}

	private static int terrainAdjustmentCode(final TerrainAdjustment adj) {
		return switch (adj) {
			case NONE -> 0;
			case BURY -> 1;
			case BEARD_THIN -> 2;
			case BEARD_BOX -> 3;
			case ENCAPSULATE -> 4;
		};
	}

	public static boolean beardifierVolume(
		final List<Beardifier.Rigid> pieces,
		final List<JigsawJunction> junctions,
		final float[] beardKernel,
		final int minBlockX, final int minBlockY, final int minBlockZ,
		final int nx, final int ny, final int nz,
		final DensityBuffer outputBuffer,
		final DensityVolume volume,
		final int startX, final int startY, final int startZ,
		final boolean accumulate
	) {
		if (!MemoryUtil.LINEAR || !ready() || beardKernel == null || beardKernel.length < BEARD_KERNEL_FLOATS) {
			return false;
		}
		if (nx <= 0 || ny <= 0 || nz <= 0) {
			return true;
		}
		int rigidCount = pieces.size();
		int junctionCount = junctions.size();
		if (rigidCount == 0 && junctionCount == 0) {
			return true;
		}
		long totalLong = (long) nx * (long) ny * (long) nz;
		if (totalLong < MIN_BATCH_SIZE || totalLong > Integer.MAX_VALUE) {
			return false;
		}
		int total = (int) totalLong;

		if (beardKernelPtr == MemoryUtil.NULL) {
			long kPtr = MemoryUtil.nmemAlloc((long) BEARD_KERNEL_FLOATS * 4L);
			long p = kPtr;
			for (int i = 0; i < BEARD_KERNEL_FLOATS; i++) {
				MemoryUtil.memPutFloat(p, beardKernel[i]);
				p += 4L;
			}
			beardKernelPtr = kPtr;
		}

		if (rigidCount > 0 && (beardRigidsPtr == MemoryUtil.NULL || beardRigidsCap < rigidCount)) {
			if (beardRigidsPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(beardRigidsPtr);
			}
			int cap = growCap(beardRigidsCap, rigidCount, 64);
			beardRigidsPtr = MemoryUtil.nmemAlloc((long) cap * 32L);
			beardRigidsCap = cap;
		}
		if (junctionCount > 0 && (beardJunctionsPtr == MemoryUtil.NULL || beardJunctionsCap < junctionCount)) {
			if (beardJunctionsPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(beardJunctionsPtr);
			}
			int cap = growCap(beardJunctionsCap, junctionCount, 64);
			beardJunctionsPtr = MemoryUtil.nmemAlloc((long) cap * 12L);
			beardJunctionsCap = cap;
		}
		if (beardOutPtr == MemoryUtil.NULL || beardOutCap < total) {
			if (beardOutPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(beardOutPtr);
			}
			int cap = growCap(beardOutCap, total, 4096);
			beardOutPtr = MemoryUtil.nmemAlloc((long) cap * 4L);
			beardOutCap = cap;
		}

		if (rigidCount > 0) {
			long rp = beardRigidsPtr;
			for (int i = 0; i < rigidCount; i++) {
				Beardifier.Rigid rigid = pieces.get(i);
				BoundingBox box = rigid.box();
				int bMinX = box.minX();
				int bMinY = box.minY();
				int bMinZ = box.minZ();
				int bMaxX = box.maxX();
				int bMaxY = box.maxY();
				int bMaxZ = box.maxZ();
				int gDelta = rigid.groundLevelDelta();
				if (exceedsFloatExactInt(bMinX) || exceedsFloatExactInt(bMinY) || exceedsFloatExactInt(bMinZ)
					|| exceedsFloatExactInt(bMaxX) || exceedsFloatExactInt(bMaxY) || exceedsFloatExactInt(bMaxZ)
					|| exceedsFloatExactInt(gDelta)) {
					return false;
				}
				int adjCode = terrainAdjustmentCode(rigid.terrainAdjustment());
				MemoryUtil.memPutFloat(rp, (float) bMinX);
				MemoryUtil.memPutFloat(rp + 4L, (float) bMinY);
				MemoryUtil.memPutFloat(rp + 8L, (float) bMinZ);
				MemoryUtil.memPutFloat(rp + 12L, (float) bMaxX);
				MemoryUtil.memPutFloat(rp + 16L, (float) bMaxY);
				MemoryUtil.memPutFloat(rp + 20L, (float) bMaxZ);
				MemoryUtil.memPutFloat(rp + 24L, (float) gDelta);
				MemoryUtil.memPutFloat(rp + 28L, (float) adjCode);
				rp += 32L;
			}
		}

		if (junctionCount > 0) {
			long jp = beardJunctionsPtr;
			for (int i = 0; i < junctionCount; i++) {
				JigsawJunction junction = junctions.get(i);
				int jx = junction.getSourceX();
				int jy = junction.getSourceGroundY();
				int jz = junction.getSourceZ();
				if (exceedsFloatExactInt(jx) || exceedsFloatExactInt(jy) || exceedsFloatExactInt(jz)) {
					return false;
				}
				MemoryUtil.memPutFloat(jp, (float) jx);
				MemoryUtil.memPutFloat(jp + 4L, (float) jy);
				MemoryUtil.memPutFloat(jp + 8L, (float) jz);
				jp += 12L;
			}
		}

		jsBeardifierVolume(
			rigidCount > 0 ? (int) beardRigidsPtr : 0, rigidCount,
			junctionCount > 0 ? (int) beardJunctionsPtr : 0, junctionCount,
			(int) beardKernelPtr,
			minBlockX, minBlockY, minBlockZ,
			nx, ny, nz,
			(int) beardOutPtr
		);

		long op = beardOutPtr;
		float[] outArr = net.minecraft.world.level.levelgen.densityfunction.SamplerContext.web263RawValues(outputBuffer);
		if (accumulate) {
			for (int iz = 0; iz < nz; iz++) {
				int vz = startZ + iz;
				for (int ix = 0; ix < nx; ix++) {
					int baseIdx = volume.indexUnchecked(startX + ix, startY, vz);
					for (int iy = 0; iy < ny; iy++) {
						float v = MemoryUtil.memGetFloat(op);
						op += 4L;
						if (v != 0.0F) {
							outArr[baseIdx + iy] += v;
						}
					}
				}
			}
		} else {
			for (int iz = 0; iz < nz; iz++) {
				int vz = startZ + iz;
				for (int ix = 0; ix < nx; ix++) {
					int baseIdx = volume.indexUnchecked(startX + ix, startY, vz);
					for (int iy = 0; iy < ny; iy++) {
						float v = MemoryUtil.memGetFloat(op);
						op += 4L;
						if (v != 0.0F) {
							outArr[baseIdx + iy] = v;
						}
					}
				}
			}
		}
		return true;
	}

	public static boolean beardifierVolumeLinear(
		final long rigidsPtr, final int rigidCount,
		final long junctionsPtr, final int junctionCount,
		final long kernelPtr,
		final int minBlockX, final int minBlockY, final int minBlockZ,
		final int nx, final int ny, final int nz,
		final long outPtr
	) {
		if (!MemoryUtil.LINEAR || !ready() || kernelPtr == MemoryUtil.NULL || outPtr == MemoryUtil.NULL) {
			return false;
		}
		if (nx <= 0 || ny <= 0 || nz <= 0) {
			return true;
		}
		jsBeardifierVolume(
			rigidCount > 0 ? (int) rigidsPtr : 0, rigidCount,
			junctionCount > 0 ? (int) junctionsPtr : 0, junctionCount,
			(int) kernelPtr,
			minBlockX, minBlockY, minBlockZ,
			nx, ny, nz,
			(int) outPtr
		);
		return true;
	}

	public static boolean biomeFiddleBatch(
		final long seed,
		final int[] coordsXyz,
		final int count,
		final int[] outQuartXyz
	) {
		if (!MemoryUtil.LINEAR || !ready() || !hasBigInt() || coordsXyz == null || outQuartXyz == null) {
			return false;
		}
		if (count < MIN_BATCH_SIZE || coordsXyz.length < count * 3 || outQuartXyz.length < count * 3) {
			return false;
		}
		if (biomeArenaPtr == MemoryUtil.NULL || biomeArenaCap < count) {
			if (biomeArenaPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(biomeArenaPtr);
			}
			int cap = growCap(biomeArenaCap, count, 256);
			long halfBytes = align16((long) cap * 12L);
			biomeArenaPtr = MemoryUtil.nmemAlloc(halfBytes * 2L);
			biomeArenaCap = cap;
		}

		long coordsPtr = biomeArenaPtr;
		long outPtr = biomeArenaPtr + align16((long) biomeArenaCap * 12L);
		int ints = count * 3;
		long cp = coordsPtr;
		for (int i = 0; i < ints; i++) {
			MemoryUtil.memPutInt(cp, coordsXyz[i]);
			cp += 4L;
		}

		jsBiomeFiddleBatch((int) seed, (int) (seed >>> 32), (int) coordsPtr, count, (int) outPtr);

		long op = outPtr;
		for (int i = 0; i < ints; i++) {
			outQuartXyz[i] = MemoryUtil.memGetInt(op);
			op += 4L;
		}
		return true;
	}

	private static void ensureCullArena(final int count) {
		if (cullPassPlanesPtr == MemoryUtil.NULL) {
			long p = MemoryUtil.nmemAlloc(96L);
			for (int plane = 0; plane < 6; plane++) {
				long off = p + (long) plane * 16L;
				MemoryUtil.memPutFloat(off, 0.0F);
				MemoryUtil.memPutFloat(off + 4L, 0.0F);
				MemoryUtil.memPutFloat(off + 8L, 0.0F);
				MemoryUtil.memPutFloat(off + 12L, 1.0F);
			}
			cullPassPlanesPtr = p;
		}
		if (cullPlanesPtr == MemoryUtil.NULL) {
			cullPlanesPtr = MemoryUtil.nmemAlloc(96L);
		}
		if (cullBoxesPtr == MemoryUtil.NULL || cullBoxesCap < count) {
			if (cullBoxesPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(cullBoxesPtr);
			}
			int cap = growCap(cullBoxesCap, count, 512);
			long stride = align16((long) cap * 4L);
			cullBoxesPtr = MemoryUtil.nmemAlloc(stride * 6L);
			cullBoxesCap = cap;
		}
		int words = (count + 31) >>> 5;
		if (cullMaskPtr == MemoryUtil.NULL || cullMaskWordsCap < words) {
			if (cullMaskPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(cullMaskPtr);
			}
			int cap = growCap(cullMaskWordsCap, words, 64);
			cullMaskPtr = MemoryUtil.nmemAlloc((long) cap * 4L);
			cullMaskWordsCap = cap;
		}
	}

	public static boolean isMaskBitVisible(final long maskPtr, final int index) {
		int word = MemoryUtil.memGetInt(maskPtr + ((long) (index >>> 5) * 4L));
		return ((word >>> (index & 31)) & 1) != 0;
	}

	public static boolean cullAabbsFrustumFog(
		final float[] planes24,
		final float camX, final float camY, final float camZ,
		final float sphRadSq, final float cylRadSq,
		final float[] minX, final float[] minY, final float[] minZ,
		final float[] maxX, final float[] maxY, final float[] maxZ,
		final int count,
		final int[] outVisibleMask
	) {
		if (!MemoryUtil.LINEAR || !ready() || count < MIN_BATCH_SIZE || outVisibleMask == null) {
			return false;
		}
		int words = (count + 31) >>> 5;
		if (minX.length < count || minY.length < count || minZ.length < count
			|| maxX.length < count || maxY.length < count || maxZ.length < count
			|| outVisibleMask.length < words) {
			return false;
		}
		ensureCullArena(count);
		long planesAddr;
		if (planes24 != null && planes24.length >= 24) {
			long pp = cullPlanesPtr;
			for (int i = 0; i < 24; i++) {
				MemoryUtil.memPutFloat(pp, planes24[i]);
				pp += 4L;
			}
			planesAddr = cullPlanesPtr;
		} else {
			planesAddr = cullPassPlanesPtr;
		}

		long stride = align16((long) cullBoxesCap * 4L);
		long minXPtr = cullBoxesPtr;
		long minYPtr = minXPtr + stride;
		long minZPtr = minYPtr + stride;
		long maxXPtr = minZPtr + stride;
		long maxYPtr = maxXPtr + stride;
		long maxZPtr = maxYPtr + stride;
		long off = 0L;
		for (int i = 0; i < count; i++, off += 4L) {
			MemoryUtil.memPutFloat(minXPtr + off, minX[i]);
			MemoryUtil.memPutFloat(minYPtr + off, minY[i]);
			MemoryUtil.memPutFloat(minZPtr + off, minZ[i]);
			MemoryUtil.memPutFloat(maxXPtr + off, maxX[i]);
			MemoryUtil.memPutFloat(maxYPtr + off, maxY[i]);
			MemoryUtil.memPutFloat(maxZPtr + off, maxZ[i]);
		}

		jsCullAabbFrustumFog(
			(int) planesAddr,
			camX, camY, camZ,
			sphRadSq, cylRadSq,
			(int) minXPtr, (int) minYPtr, (int) minZPtr,
			(int) maxXPtr, (int) maxYPtr, (int) maxZPtr,
			count, (int) cullMaskPtr
		);

		long mp = cullMaskPtr;
		for (int w = 0; w < words; w++, mp += 4L) {
			outVisibleMask[w] = MemoryUtil.memGetInt(mp);
		}
		return true;
	}

	public static boolean cullAabbsFrustumFogLinear(
		final long planes24Ptr,
		final float camX, final float camY, final float camZ,
		final float sphRadSq, final float cylRadSq,
		final long minXPtr, final long minYPtr, final long minZPtr,
		final long maxXPtr, final long maxYPtr, final long maxZPtr,
		final int count,
		final long outVisibleMaskPtr
	) {
		if (!MemoryUtil.LINEAR || !ready()
			|| planes24Ptr == MemoryUtil.NULL || outVisibleMaskPtr == MemoryUtil.NULL
			|| minXPtr == MemoryUtil.NULL || minYPtr == MemoryUtil.NULL || minZPtr == MemoryUtil.NULL
			|| maxXPtr == MemoryUtil.NULL || maxYPtr == MemoryUtil.NULL || maxZPtr == MemoryUtil.NULL) {
			return false;
		}
		if (count <= 0) {
			return true;
		}
		jsCullAabbFrustumFog(
			(int) planes24Ptr,
			camX, camY, camZ,
			sphRadSq, cylRadSq,
			(int) minXPtr, (int) minYPtr, (int) minZPtr,
			(int) maxXPtr, (int) maxYPtr, (int) maxZPtr,
			count, (int) outVisibleMaskPtr
		);
		return true;
	}

	private static void ensureSortScratch(final int quadCount) {
		if (sortScratchPtr == MemoryUtil.NULL || sortScratchCap < quadCount) {
			if (sortScratchPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(sortScratchPtr);
			}
			int cap = growCap(sortScratchCap, quadCount, 256);
			long distBytes = align16((long) cap * 4L);
			long orderBytes = align16((long) cap * 4L);
			sortScratchPtr = MemoryUtil.nmemAlloc(distBytes + orderBytes);
			sortScratchCap = cap;
		}
	}

	private static void ensureSortCentroids(final int quadCount) {
		if (sortCentroidsPtr == MemoryUtil.NULL || sortCentroidsCap < quadCount) {
			if (sortCentroidsPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(sortCentroidsPtr);
			}
			int cap = growCap(sortCentroidsCap, quadCount, 256);
			sortCentroidsPtr = MemoryUtil.nmemAlloc(align16((long) cap * 12L));
			sortCentroidsCap = cap;
		}
	}

	private static void trimSortArenasIfOversized(final int quadCount) {
		if (quadCount > SORT_SHRINK_THRESHOLD) {
			sortOversizeIdleCalls = 0;
			return;
		}
		if (sortCentroidsCap <= SORT_SHRINK_THRESHOLD && sortScratchCap <= SORT_SHRINK_THRESHOLD) {
			sortOversizeIdleCalls = 0;
			return;
		}
		if (++sortOversizeIdleCalls < SORT_SHRINK_COOLDOWN) {
			return;
		}
		sortOversizeIdleCalls = 0;
		if (sortCentroidsCap > SORT_SHRINK_THRESHOLD && sortCentroidsPtr != MemoryUtil.NULL) {
			MemoryUtil.nmemFree(sortCentroidsPtr);
			sortCentroidsPtr = MemoryUtil.NULL;
			sortCentroidsCap = 0;
		}
		if (sortScratchCap > SORT_SHRINK_THRESHOLD && sortScratchPtr != MemoryUtil.NULL) {
			MemoryUtil.nmemFree(sortScratchPtr);
			sortScratchPtr = MemoryUtil.NULL;
			sortScratchCap = 0;
		}
	}

	public static void releaseTransientArenas() {
		java.util.Arrays.fill(perlinPermKeys, null);
		perlinPermCount = 0;
		if (perlinOutPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(perlinOutPtr); perlinOutPtr = MemoryUtil.NULL; perlinOutCap = 0; }
		if (perlinShiftPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(perlinShiftPtr); perlinShiftPtr = MemoryUtil.NULL; perlinShiftCap = 0; }
		if (lz4SrcPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(lz4SrcPtr); lz4SrcPtr = MemoryUtil.NULL; lz4SrcCap = 0; }
		if (lz4DstPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(lz4DstPtr); lz4DstPtr = MemoryUtil.NULL; lz4DstCap = 0; }
		if (inflateSrcPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(inflateSrcPtr); inflateSrcPtr = MemoryUtil.NULL; inflateSrcCap = 0; }
		if (inflateDstPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(inflateDstPtr); inflateDstPtr = MemoryUtil.NULL; inflateDstCap = 0; }
		if (aquiferCellPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(aquiferCellPtr); aquiferCellPtr = MemoryUtil.NULL; aquiferCellCap = 0; }
		if (aquiferQueryPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(aquiferQueryPtr); aquiferQueryPtr = MemoryUtil.NULL; aquiferQueryCap = 0; }
		if (aquiferOutPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(aquiferOutPtr); aquiferOutPtr = MemoryUtil.NULL; aquiferOutCap = 0; }
		if (beardRigidsPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(beardRigidsPtr); beardRigidsPtr = MemoryUtil.NULL; beardRigidsCap = 0; }
		if (beardJunctionsPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(beardJunctionsPtr); beardJunctionsPtr = MemoryUtil.NULL; beardJunctionsCap = 0; }
		if (beardOutPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(beardOutPtr); beardOutPtr = MemoryUtil.NULL; beardOutCap = 0; }
		if (biomeArenaPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(biomeArenaPtr); biomeArenaPtr = MemoryUtil.NULL; biomeArenaCap = 0; }
		if (cullBoxesPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(cullBoxesPtr); cullBoxesPtr = MemoryUtil.NULL; cullBoxesCap = 0; }
		if (cullMaskPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(cullMaskPtr); cullMaskPtr = MemoryUtil.NULL; cullMaskWordsCap = 0; }
		if (sortScratchPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(sortScratchPtr); sortScratchPtr = MemoryUtil.NULL; sortScratchCap = 0; }
		if (sortCentroidsPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(sortCentroidsPtr); sortCentroidsPtr = MemoryUtil.NULL; sortCentroidsCap = 0; }
		sortOversizeIdleCalls = 0;
		if (mat4ArenaPtr != MemoryUtil.NULL) { MemoryUtil.nmemFree(mat4ArenaPtr); mat4ArenaPtr = MemoryUtil.NULL; mat4ArenaCap = 0; }
	}

	private static void packCentroids(final CompactVectorArray centroids, final int quadCount) {
		long cp = sortCentroidsPtr;
		for (int q = 0; q < quadCount; q++) {
			MemoryUtil.memPutFloat(cp, centroids.getX(q));
			MemoryUtil.memPutFloat(cp + 4L, centroids.getY(q));
			MemoryUtil.memPutFloat(cp + 8L, centroids.getZ(q));
			cp += 12L;
		}
	}

	public static int @Nullable [] sortTranslucentQuadsOrder(
		final ByteBuffer vertexBuffer,
		final int vertexCount,
		final VertexFormat format,
		final float camX, final float camY, final float camZ
	) {
		int quadCount = vertexCount >>> 2;
		if (quadCount < MIN_BATCH_SIZE || !MemoryUtil.LINEAR || !ready() || vertexBuffer == null || format == null) {
			return null;
		}
		if (format.getVertexSize() != 28) {
			return null;
		}
		VertexFormatElement posElem = format.getElement("Position");
		if (posElem == null || posElem.offset() != 0) {
			return null;
		}
		long vertsAddr = MemoryUtil.memLinearAddress(vertexBuffer);
		if (vertsAddr < 0L || vertexBuffer.remaining() < quadCount * 112) {
			return null;
		}
		ensureSortScratch(quadCount);
		long distBytes = align16((long) sortScratchCap * 4L);
		long distPtr = sortScratchPtr;
		long orderPtr = distPtr + distBytes;

		jsSortTranslucentQuads(
			(int) vertsAddr, quadCount,
			camX, camY, camZ,
			(int) distPtr, (int) orderPtr, 0
		);

		int[] order = new int[quadCount];
		long p = orderPtr;
		for (int i = 0; i < quadCount; i++) {
			order[i] = MemoryUtil.memGetInt(p);
			p += 4L;
		}
		trimSortArenasIfOversized(quadCount);
		return order;
	}

	public static int @Nullable [] sortCentroidsOrder(
		final CompactVectorArray centroids,
		final float camX, final float camY, final float camZ
	) {
		if (centroids == null) {
			return null;
		}
		int quadCount = centroids.size();
		if (quadCount < MIN_BATCH_SIZE || !MemoryUtil.LINEAR || !sortCentroidsReady()) {
			return null;
		}
		ensureSortScratch(quadCount);
		ensureSortCentroids(quadCount);
		packCentroids(centroids, quadCount);

		long distBytes = align16((long) sortScratchCap * 4L);
		long distPtr = sortScratchPtr;
		long orderPtr = distPtr + distBytes;

		jsSortCentroids(
			(int) sortCentroidsPtr, quadCount,
			camX, camY, camZ,
			(int) distPtr, (int) orderPtr, 0, 0
		);

		int[] order = new int[quadCount];
		long p = orderPtr;
		for (int i = 0; i < quadCount; i++) {
			order[i] = MemoryUtil.memGetInt(p);
			p += 4L;
		}
		trimSortArenasIfOversized(quadCount);
		return order;
	}

	public static ByteBufferBuilder.@Nullable Result buildSortedIndexBuffer(
		final MeshData.SortState state,
		final ByteBufferBuilder target,
		final float camX, final float camY, final float camZ
	) {
		if (state == null || target == null) {
			return null;
		}
		CompactVectorArray centroids = state.centroids();
		int quadCount = centroids.size();
		if (quadCount < MIN_BATCH_SIZE || !MemoryUtil.LINEAR || !sortCentroidsReady()) {
			return null;
		}
		ensureSortScratch(quadCount);
		ensureSortCentroids(quadCount);
		packCentroids(centroids, quadCount);

		long distBytes = align16((long) sortScratchCap * 4L);
		long distPtr = sortScratchPtr;
		long orderPtr = distPtr + distBytes;

		boolean isShort = state.indexType() != IndexType.INT;
		long outPtr = target.reserve(quadCount * 6 * (isShort ? 2 : 4));
		jsSortCentroids(
			(int) sortCentroidsPtr, quadCount,
			camX, camY, camZ,
			(int) distPtr, (int) orderPtr, (int) outPtr, isShort ? 1 : 0
		);
		ByteBufferBuilder.Result result = target.build();
		trimSortArenasIfOversized(quadCount);
		return result;
	}

	public static ByteBufferBuilder.@Nullable Result buildSortedIndexBufferIfDistance(
		final MeshData.SortState state,
		final ByteBufferBuilder target,
		final VertexSorting sorting
	) {
		if (sorting instanceof DistanceVertexSorting ds) {
			return buildSortedIndexBuffer(state, target, ds.camX, ds.camY, ds.camZ);
		}
		return null;
	}

	public static boolean sortTranslucentQuadsLinear(
		final long verts28BPtr,
		final int quadCount,
		final float camX, final float camY, final float camZ,
		final long outIndicesPtr
	) {
		if (!MemoryUtil.LINEAR || !ready() || verts28BPtr == MemoryUtil.NULL || outIndicesPtr == MemoryUtil.NULL) {
			return false;
		}
		if (quadCount <= 0) {
			return true;
		}
		ensureSortScratch(quadCount);
		long distBytes = align16((long) sortScratchCap * 4L);
		long distPtr = sortScratchPtr;
		long orderPtr = distPtr + distBytes;
		jsSortTranslucentQuads(
			(int) verts28BPtr, quadCount,
			camX, camY, camZ,
			(int) distPtr, (int) orderPtr, (int) outIndicesPtr
		);
		trimSortArenasIfOversized(quadCount);
		return true;
	}

	public static VertexSorting createDistanceSorting(final float camX, final float camY, final float camZ) {
		if (MemoryUtil.LINEAR && ready()) {
			return new DistanceVertexSorting(camX, camY, camZ);
		}
		return VertexSorting.byDistance(camX, camY, camZ);
	}

	public static final class DistanceVertexSorting implements VertexSorting {
		public final float camX;
		public final float camY;
		public final float camZ;

		public DistanceVertexSorting(final float camX, final float camY, final float camZ) {
			this.camX = camX;
			this.camY = camY;
			this.camZ = camZ;
		}

		@Override
		public int[] sort(final CompactVectorArray points) {
			int[] simd = sortCentroidsOrder(points, this.camX, this.camY, this.camZ);
			if (simd != null) {
				return simd;
			}
			return VertexSorting.byDistance(this.camX, this.camY, this.camZ).sort(points);
		}
	}

	public static boolean mat4MulBatch(final float[] a, final float[] b, final float[] out, final int count) {
		if (!MemoryUtil.LINEAR || !ready() || a == null || b == null || out == null || count < MIN_BATCH_SIZE) {
			return false;
		}
		int floats = count * 16;
		if (a.length < floats || b.length < floats || out.length < floats) {
			return false;
		}
		if (mat4ArenaPtr == MemoryUtil.NULL || mat4ArenaCap < count) {
			if (mat4ArenaPtr != MemoryUtil.NULL) {
				MemoryUtil.nmemFree(mat4ArenaPtr);
			}
			int cap = growCap(mat4ArenaCap, count, 64);
			long segBytes = align16((long) cap * 64L);
			mat4ArenaPtr = MemoryUtil.nmemAlloc(segBytes * 3L);
			mat4ArenaCap = cap;
		}
		long segBytes = align16((long) mat4ArenaCap * 64L);
		long aPtr = mat4ArenaPtr;
		long bPtr = aPtr + segBytes;
		long oPtr = bPtr + segBytes;
		long off = 0L;
		for (int i = 0; i < floats; i++, off += 4L) {
			MemoryUtil.memPutFloat(aPtr + off, a[i]);
			MemoryUtil.memPutFloat(bPtr + off, b[i]);
		}
		jsMat4MulBatch((int) aPtr, (int) bPtr, (int) oPtr, count);
		long op = oPtr;
		for (int i = 0; i < floats; i++, op += 4L) {
			out[i] = MemoryUtil.memGetFloat(op);
		}
		return true;
	}

	public static boolean mat4MulBatchLinear(final long aPtr, final long bPtr, final long outPtr, final int count) {
		if (!MemoryUtil.LINEAR || !ready()
			|| aPtr == MemoryUtil.NULL || bPtr == MemoryUtil.NULL || outPtr == MemoryUtil.NULL) {
			return false;
		}
		if (count <= 0) {
			return true;
		}
		jsMat4MulBatch((int) aPtr, (int) bPtr, (int) outPtr, count);
		return true;
	}

	@JSBody(script = "var G = typeof globalThis !== 'undefined' ? globalThis : self; var S = G && (G.__mcWebSimd || G.__twitSimd); if (S && typeof S.ensure === 'function' && S.ensure()) { G.__mcSimdEx = S.exports; return 1; } return 0;")
	private static native int ensureJs();

	@JSBody(params = {"ptr"}, script = "var G = typeof globalThis !== 'undefined' ? globalThis : self; var S = G && (G.__mcWebSimd || G.__twitSimd); if (S && typeof S.setScratch === 'function') { S.setScratch(ptr >>> 0); }")
	private static native void setScratchJs(int ptr);

	@JSBody(script = "if (typeof BigInt === 'function') { (typeof globalThis !== 'undefined' ? globalThis : self).__mcSimdBi32 = BigInt(32); return 1; } return 0;")
	private static native int hasBigIntJs();

	@JSBody(script = "var E = (typeof globalThis !== 'undefined' ? globalThis : self).__mcSimdEx; return (E && typeof E.simd_perlin_add_to_volume === 'function' && typeof E.simd_smeared_perlin_add_to_volume === 'function') ? 1 : 0;")
	private static native int hasPerlinJs();

	@JSBody(script = "var E = (typeof globalThis !== 'undefined' ? globalThis : self).__mcSimdEx; return (E && typeof E.simd_perlin_shifted_xz_volume === 'function') ? 1 : 0;")
	private static native int hasPerlinShiftedJs();

	@JSBody(script = "var E = (typeof globalThis !== 'undefined' ? globalThis : self).__mcSimdEx; return (E && typeof E.wasm_xxhash32 === 'function' && typeof E.wasm_lz4_compress_block === 'function' && typeof E.wasm_lz4_decompress_block === 'function') ? 1 : 0;")
	private static native int hasLz4Js();

	@JSBody(script = "var E = (typeof globalThis !== 'undefined' ? globalThis : self).__mcSimdEx; return (E && typeof E.simd_sort_centroids === 'function') ? 1 : 0;")
	private static native int hasSortCentroidsJs();

	@JSBody(script = "var E = (typeof globalThis !== 'undefined' ? globalThis : self).__mcSimdEx; return (E && typeof E.wasm_inflate === 'function') ? 1 : 0;")
	private static native int hasInflateJs();

	@JSBody(
		params = {"permPtr", "offsetX", "offsetY", "offsetZ", "minX", "minY", "minZ", "stepX", "stepY", "stepZ", "nx", "ny", "nz", "xzScale", "yScale", "amplitude", "outPtr", "accumulate"},
		script = "globalThis.__mcSimdEx.simd_perlin_add_to_volume(permPtr >>> 0, offsetX, offsetY, offsetZ, minX | 0, minY | 0, minZ | 0, stepX | 0, stepY | 0, stepZ | 0, nx | 0, ny | 0, nz | 0, xzScale, yScale, amplitude, outPtr >>> 0, accumulate | 0);"
	)
	private static native void jsPerlinAddToVolume(
		int permPtr,
		double offsetX, double offsetY, double offsetZ,
		int minX, int minY, int minZ,
		int stepX, int stepY, int stepZ,
		int nx, int ny, int nz,
		double xzScale, double yScale,
		float amplitude,
		int outPtr, int accumulate
	);

	@JSBody(
		params = {"permPtr", "offsetX", "offsetY", "offsetZ", "fudgeYScale", "minX", "minY", "minZ", "stepX", "stepY", "stepZ", "nx", "ny", "nz", "xzScale", "yScale", "amplitude", "outPtr", "accumulate"},
		script = "globalThis.__mcSimdEx.simd_smeared_perlin_add_to_volume(permPtr >>> 0, offsetX, offsetY, offsetZ, fudgeYScale, minX | 0, minY | 0, minZ | 0, stepX | 0, stepY | 0, stepZ | 0, nx | 0, ny | 0, nz | 0, xzScale, yScale, amplitude, outPtr >>> 0, accumulate | 0);"
	)
	private static native void jsSmearedPerlinAddToVolume(
		int permPtr,
		double offsetX, double offsetY, double offsetZ,
		double fudgeYScale,
		int minX, int minY, int minZ,
		int stepX, int stepY, int stepZ,
		int nx, int ny, int nz,
		double xzScale, double yScale,
		float amplitude,
		int outPtr, int accumulate
	);

	@JSBody(
		params = {"permPtr", "offsetX", "offsetY", "offsetZ", "minX", "minY", "minZ", "stepX", "stepY", "stepZ", "nx", "ny", "nz", "xzScale", "yScale", "freq", "amplitude", "shiftXPtr", "shiftZPtr", "outPtr", "accumulate"},
		script = "globalThis.__mcSimdEx.simd_perlin_shifted_xz_volume(permPtr >>> 0, offsetX, offsetY, offsetZ, minX | 0, minY | 0, minZ | 0, stepX | 0, stepY | 0, stepZ | 0, nx | 0, ny | 0, nz | 0, xzScale, yScale, freq, amplitude, shiftXPtr >>> 0, shiftZPtr >>> 0, outPtr >>> 0, accumulate | 0);"
	)
	private static native void jsPerlinShiftedXzVolume(
		int permPtr,
		double offsetX, double offsetY, double offsetZ,
		int minX, int minY, int minZ,
		int stepX, int stepY, int stepZ,
		int nx, int ny, int nz,
		double xzScale, double yScale, double freq,
		float amplitude,
		int shiftXPtr, int shiftZPtr,
		int outPtr, int accumulate
	);

	@JSBody(
		params = {"srcPtr", "len", "seed"},
		script = "return globalThis.__mcSimdEx.wasm_xxhash32(srcPtr >>> 0, len | 0, seed >>> 0) | 0;"
	)
	private static native int jsXxHash32(int srcPtr, int len, int seed);

	@JSBody(
		params = {"srcPtr", "srcLen", "dstPtr", "dstCap", "hashPtr"},
		script = "return globalThis.__mcSimdEx.wasm_lz4_compress_block(srcPtr >>> 0, srcLen | 0, dstPtr >>> 0, dstCap | 0, hashPtr >>> 0) | 0;"
	)
	private static native int jsLz4CompressBlock(int srcPtr, int srcLen, int dstPtr, int dstCap, int hashPtr);

	@JSBody(
		params = {"srcPtr", "srcLen", "dstPtr", "dstCap"},
		script = "return globalThis.__mcSimdEx.wasm_lz4_decompress_block(srcPtr >>> 0, srcLen | 0, dstPtr >>> 0, dstCap | 0) | 0;"
	)
	private static native int jsLz4DecompressBlock(int srcPtr, int srcLen, int dstPtr, int dstCap);

	@JSBody(
		params = {"srcPtr", "srcLen", "dstPtr", "dstCap", "mode", "scratchPtr"},
		script = "var G = globalThis, t0 = (typeof performance !== 'undefined' && performance.now) ? performance.now() : 0;"
			+ " var rc = G.__mcSimdEx.wasm_inflate(srcPtr >>> 0, srcLen | 0, dstPtr >>> 0, dstCap | 0, mode | 0, scratchPtr >>> 0) | 0;"
			+ " if (t0 > 0) { var dt = performance.now() - t0; G.__minecraftInflateMs = (G.__minecraftInflateMs || 0) + dt; G.__minecraftInflateMicros = (G.__minecraftInflateMicros || 0) + dt * 1000; }"
			+ " return rc;"
	)
	private static native int jsWasmInflateTimed(int srcPtr, int srcLen, int dstPtr, int dstCap, int mode, int scratchPtr);

	@JSBody(
		params = {"cellPtr", "cellCount", "queryPtr", "queryCount", "outIdxPtr", "outDistPtr"},
		script = "globalThis.__mcSimdEx.simd_aquifer_voronoi_batch(cellPtr >>> 0, cellCount | 0, queryPtr >>> 0, queryCount | 0, outIdxPtr >>> 0, outDistPtr >>> 0);"
	)
	private static native void jsAquiferVoronoiBatch(
		int cellPtr, int cellCount,
		int queryPtr, int queryCount,
		int outIdxPtr, int outDistPtr
	);

	@JSBody(
		params = {"rigidsPtr", "rigidCount", "junctionsPtr", "junctionCount", "kernelPtr", "minX", "minY", "minZ", "nx", "ny", "nz", "outPtr"},
		script = "globalThis.__mcSimdEx.simd_beardifier_volume(rigidsPtr >>> 0, rigidCount | 0, junctionsPtr >>> 0, junctionCount | 0, kernelPtr >>> 0, minX | 0, minY | 0, minZ | 0, nx | 0, ny | 0, nz | 0, outPtr >>> 0);"
	)
	private static native void jsBeardifierVolume(
		int rigidsPtr, int rigidCount,
		int junctionsPtr, int junctionCount,
		int kernelPtr,
		int minX, int minY, int minZ,
		int nx, int ny, int nz,
		int outPtr
	);

	@JSBody(
		params = {"seedLo", "seedHi", "coordsPtr", "count", "outQuartPtr"},
		script = "var G = globalThis, lo = seedLo | 0, hi = seedHi | 0;"
			+ " var seed = (G.__mcSimdSeedLo === lo && G.__mcSimdSeedHi === hi && G.__mcSimdSeedBi !== undefined)"
			+ " ? G.__mcSimdSeedBi"
			+ " : (G.__mcSimdSeedLo = lo, G.__mcSimdSeedHi = hi, G.__mcSimdSeedBi = (BigInt(hi) << G.__mcSimdBi32) | BigInt(lo >>> 0));"
			+ " G.__mcSimdEx.simd_biome_fiddle_batch(seed, coordsPtr >>> 0, count | 0, outQuartPtr >>> 0);"
	)
	private static native void jsBiomeFiddleBatch(
		int seedLo, int seedHi,
		int coordsPtr, int count, int outQuartPtr
	);

	@JSBody(
		params = {"planesPtr", "camX", "camY", "camZ", "sphRadSq", "cylRadSq", "minXPtr", "minYPtr", "minZPtr", "maxXPtr", "maxYPtr", "maxZPtr", "count", "outMaskPtr"},
		script = "globalThis.__mcSimdEx.simd_cull_aabb_frustum_fog(planesPtr >>> 0, camX, camY, camZ, sphRadSq, cylRadSq, minXPtr >>> 0, minYPtr >>> 0, minZPtr >>> 0, maxXPtr >>> 0, maxYPtr >>> 0, maxZPtr >>> 0, count | 0, outMaskPtr >>> 0);"
	)
	private static native void jsCullAabbFrustumFog(
		int planesPtr,
		float camX, float camY, float camZ,
		float sphRadSq, float cylRadSq,
		int minXPtr, int minYPtr, int minZPtr,
		int maxXPtr, int maxYPtr, int maxZPtr,
		int count, int outMaskPtr
	);

	@JSBody(
		params = {"vertsPtr", "quadCount", "camX", "camY", "camZ", "scratchDistPtr", "scratchOrderPtr", "outIndicesPtr"},
		script = "globalThis.__mcSimdEx.simd_sort_translucent_quads(vertsPtr >>> 0, quadCount | 0, camX, camY, camZ, scratchDistPtr >>> 0, scratchOrderPtr >>> 0, outIndicesPtr >>> 0);"
	)
	private static native void jsSortTranslucentQuads(
		int vertsPtr, int quadCount,
		float camX, float camY, float camZ,
		int scratchDistPtr, int scratchOrderPtr, int outIndicesPtr
	);

	@JSBody(
		params = {"centroidsPtr", "quadCount", "camX", "camY", "camZ", "scratchDistPtr", "scratchOrderPtr", "outIndicesPtr", "u16Mode"},
		script = "globalThis.__mcSimdEx.simd_sort_centroids(centroidsPtr >>> 0, quadCount | 0, camX, camY, camZ, scratchDistPtr >>> 0, scratchOrderPtr >>> 0, outIndicesPtr >>> 0, u16Mode | 0);"
	)
	private static native void jsSortCentroids(
		int centroidsPtr, int quadCount,
		float camX, float camY, float camZ,
		int scratchDistPtr, int scratchOrderPtr, int outIndicesPtr, int u16Mode
	);

	@JSBody(
		params = {"aPtr", "bPtr", "outPtr", "count"},
		script = "globalThis.__mcSimdEx.simd_mat4_mul_batch(aPtr >>> 0, bPtr >>> 0, outPtr >>> 0, count | 0);"
	)
	private static native void jsMat4MulBatch(int aPtr, int bPtr, int outPtr, int count);
}
