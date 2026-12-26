package net.minecraft.client.web.lod;

import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Compact multi-mip (16x16, 8x8, 4x4, 2x2, 1x1 L4) surface + water-depth column summary for one chunk.
 *
 * <p>Uses flat primitive arrays with optional water storage (null in dry chunks, Nether, End), and
 * supports ultra-compact L4-only storage ({@code solidY == null}, ~48 bytes/chunk) for distant
 * {@code 1x1} procedural chunks beyond 64 chunks so 256-chunk horizons fit easily in WasmGC memory.
 *
 * <p>Color + light packing: {@code ((skyLight & 0xF) << 28) | ((blockLight & 0xF) << 24) | (rgb & 0xFFFFFF)}.
 */
final class WebLodChunkData {
	static final short EMPTY_Y = Short.MIN_VALUE;
	static final int MAX_SPANS_PER_COL = 6; // Span 0 (top) + up to 5 extra lower spans
	static final int MAX_EXTRA_SPANS_PER_COL = MAX_SPANS_PER_COL - 1;
	private static final int GROUNDED_SWEEP_Y = -2048;

	/**
	 * Compact multi-span column sidecar for one mip level ({@code dim * dim} cells).
	 * Allocated ONLY on chunks with {@code hasOverhangs == true} (0 B overhead on normal terrain).
	 *
	 * <p>For each column {@code i}:
	 * <ul>
	 *   <li>If {@code solidBottomY[i] == EMPTY_Y}: Span 0 is grounded down to {@code worldMinY}
	 *       and {@code extraSpanMeta[i] == 0}.</li>
	 *   <li>Otherwise Span 0 covers {@code [solidBottomY[i] .. solidY[i]]} and any lower spans
	 *       ({@code count = extraSpanMeta[i] & 0xF}, {@code offset = extraSpanMeta[i] >>> 4}) are
	 *       stored strictly top-to-bottom in {@code extraTopY/BotY/CL/Mat}. Every non-last extra
	 *       span has finite {@code extraBotY != EMPTY_Y}; only the bottommost span may be grounded
	 *       ({@code extraBotY == EMPTY_Y}).</li>
	 * </ul>
	 */
	static final class MipSpans {
		final short[] solidBottomY;
		final int[] extraSpanMeta;
		short[] extraTopY;
		short[] extraBotY;
		int[] extraCL;
		@Nullable byte[] extraMat;
		int extraSpanCount;

		MipSpans(final int cells, final boolean withMat) {
			this.solidBottomY = new short[cells];
			Arrays.fill(this.solidBottomY, EMPTY_Y);
			this.extraSpanMeta = new int[cells];
			this.extraTopY = new short[16];
			this.extraBotY = new short[16];
			this.extraCL = new int[16];
			this.extraMat = withMat ? new byte[16] : null;
			this.extraSpanCount = 0;
		}

		void reset(final boolean withMat) {
			Arrays.fill(this.solidBottomY, EMPTY_Y);
			Arrays.fill(this.extraSpanMeta, 0);
			this.extraSpanCount = 0;
			if (withMat && this.extraMat == null) {
				this.extraMat = new byte[this.extraTopY.length];
			} else if (!withMat) {
				this.extraMat = null;
			}
		}

		void ensureExtraCap(final int need) {
			if (need <= this.extraTopY.length) {
				return;
			}
			int cap = Math.max(need, this.extraTopY.length << 1);
			this.extraTopY = Arrays.copyOf(this.extraTopY, cap);
			this.extraBotY = Arrays.copyOf(this.extraBotY, cap);
			this.extraCL = Arrays.copyOf(this.extraCL, cap);
			if (this.extraMat != null) {
				this.extraMat = Arrays.copyOf(this.extraMat, cap);
			}
		}

		int appendExtraSpan(final short topY, final short botY, final int cl, final byte mat) {
			int idx = this.extraSpanCount;
			ensureExtraCap(idx + 1);
			this.extraTopY[idx] = topY;
			this.extraBotY[idx] = botY;
			this.extraCL[idx] = cl;
			if (this.extraMat != null) {
				this.extraMat[idx] = mat;
			}
			this.extraSpanCount = idx + 1;
			return idx;
		}

		void setExtraSpanRange(final int colIdx, final int offset, final int count) {
			this.extraSpanMeta[colIdx] = count > 0 ? ((offset << 4) | (count & 0xF)) : 0;
		}

		static int metaOffset(final int meta) {
			return meta >>> 4;
		}

		static int metaCount(final int meta) {
			return meta & 0xF;
		}
	}

	// Reusable zero-allocation static scratch for Vertical Majority-Occupancy Interval Sweep
	// (single-threaded WasmGC client thread; max 4 cols * 6 spans * 2 endpoints = 48 <= 64 events)
	private static final int[] SWEEP_EVENTS = new int[64];
	private static final int[] SWEEP_OUT_BOT = new int[32];
	private static final int[] SWEEP_OUT_TOP = new int[32];
	private static final int[] SWEEP_SRC_TOP = new int[32];
	private static final int[] SWEEP_SRC_BOT = new int[32];
	private static final int[] SWEEP_SRC_CL = new int[32];
	private static final byte[] SWEEP_SRC_MAT = new byte[32];
	private static final byte[] SWEEP_SRC_COL = new byte[32];

	final int chunkX;
	final int chunkZ;

	// Mip 0: 16x16 (1x1 block cells), index = (lz << 4) | lx (null in compact L4-only far chunks)
	@Nullable short[] solidY;
	@Nullable int[] solidColorLight;
	@Nullable byte[] solidMat;
	@Nullable short[] waterY;
	@Nullable int[] waterColorLight;
	// Optional multi-span overhang/cave sidecars (null in chunks without overhangs -> 0 B overhead!)
	@Nullable MipSpans mip0Spans;

	// Mip 1: 8x8 (2x2 block cells), index = (mz << 3) | mx
	@Nullable short[] mip1SolidY;
	@Nullable int[] mip1SolidCL;
	@Nullable byte[] mip1SolidMat;
	@Nullable short[] mip1WaterY;
	@Nullable int[] mip1WaterCL;
	@Nullable MipSpans mip1Spans;

	// Mip 2: 4x4 (4x4 block cells), index = (mz << 2) | mx
	@Nullable short[] mip2SolidY;
	@Nullable int[] mip2SolidCL;
	@Nullable short[] mip2WaterY;
	@Nullable int[] mip2WaterCL;
	@Nullable MipSpans mip2Spans;

	// Mip 3: 2x2 (8x8 block cells), index = (mz << 1) | mx
	@Nullable short[] mip3SolidY;
	@Nullable int[] mip3SolidCL;
	@Nullable short[] mip3WaterY;
	@Nullable int[] mip3WaterCL;
	@Nullable MipSpans mip3Spans;

	// Mip 4 (L4): 1x1 (16x16 block cell per chunk, stored inline as scalars for 0 array overhead)
	short l4SolidY = EMPTY_Y;
	int l4SolidCL;
	byte l4SolidMat;
	short l4WaterY = EMPTY_Y;
	int l4WaterCL;
	short l4SolidBottomY = EMPTY_Y;
	short l4SubSolidY = EMPTY_Y;
	short l4SubSolidBottomY = EMPTY_Y;
	int l4SubSolidCL;

	// Optional ~64 B retained 3x3 bilinear source for CompactMip2/CompactMip1 chunks so zooming in
	// upgrades cleanly to full bilinear Mip 1/0 + Atlas materials instead of blocky MAT_NONE stairs.
	@Nullable short[] src3x3CornerY9;
	@Nullable int[] src3x3CellRgb4;
	@Nullable byte[] src3x3CellMat4;
	@Nullable short[] src3x3WaterY4;
	@Nullable int[] src3x3WaterRgb4;
	byte src3x3SkyLight;

	short minY = Short.MAX_VALUE;
	short maxY = Short.MIN_VALUE;
	boolean hasAnyData;
	boolean hasWater;
	boolean hasOverhangs;
	// Bitmask of lazily built mip levels: bit 0 = mip1 (8x8), bit 1 = mip2 (4x4), bit 2 = mip3 (2x2), bit 3 = mip4 (1x1 L4)
	byte builtMipMask;
	boolean isProcedural;
	byte proceduralGridN;
	boolean needsLightRecapture;
	boolean lightRecaptured;
	boolean dirtyForStorage;
	boolean dirtyModified;
	int lastAccessFrame;
	int capturedAtFrame;

	WebLodChunkData(final int chunkX, final int chunkZ) {
		this(chunkX, chunkZ, false);
	}

	WebLodChunkData(final int chunkX, final int chunkZ, final boolean compactL4Only) {
		this.chunkX = chunkX;
		this.chunkZ = chunkZ;
		if (!compactL4Only) {
			this.solidY = new short[256];
			this.solidColorLight = new int[256];
			this.solidMat = new byte[256];
			Arrays.fill(this.solidY, EMPTY_Y);
		}
	}

	boolean isCompactL4() {
		return this.solidY == null && this.mip1SolidY == null && this.mip2SolidY == null;
	}

	boolean isCompactMip1() {
		return this.solidY == null && this.mip1SolidY != null;
	}

	boolean isCompactMip2() {
		return this.solidY == null && this.mip1SolidY == null && this.mip2SolidY != null;
	}

	void ensureBaseArrays() {
		if (this.solidY == null) {
			this.solidY = new short[256];
			Arrays.fill(this.solidY, EMPTY_Y);
		}
		if (this.solidColorLight == null) {
			this.solidColorLight = new int[256];
		}
		if (this.solidMat == null) {
			this.solidMat = new byte[256];
		}
	}

	void clearSaved3x3Source() {
		this.src3x3CornerY9 = null;
		this.src3x3CellRgb4 = null;
		this.src3x3CellMat4 = null;
		this.src3x3WaterY4 = null;
		this.src3x3WaterRgb4 = null;
		this.src3x3SkyLight = 0;
	}

	private void save3x3Source(
		final short[] cornerY9,
		final int[] cellRgb4,
		final @Nullable byte[] cellMat4,
		final @Nullable short[] cellWaterY4,
		final @Nullable int[] cellWaterRgb4,
		final int skyLight,
		final boolean anyWater
	) {
		if (this.src3x3CornerY9 == null) {
			this.src3x3CornerY9 = new short[9];
		}
		System.arraycopy(cornerY9, 0, this.src3x3CornerY9, 0, 9);
		if (this.src3x3CellRgb4 == null) {
			this.src3x3CellRgb4 = new int[4];
		}
		System.arraycopy(cellRgb4, 0, this.src3x3CellRgb4, 0, 4);
		if (cellMat4 != null && cellMat4.length >= 4) {
			if (this.src3x3CellMat4 == null) {
				this.src3x3CellMat4 = new byte[4];
			}
			System.arraycopy(cellMat4, 0, this.src3x3CellMat4, 0, 4);
		} else {
			this.src3x3CellMat4 = null;
		}
		if (anyWater && cellWaterY4 != null && cellWaterRgb4 != null && cellWaterY4.length >= 4 && cellWaterRgb4.length >= 4) {
			if (this.src3x3WaterY4 == null) {
				this.src3x3WaterY4 = new short[4];
			}
			if (this.src3x3WaterRgb4 == null) {
				this.src3x3WaterRgb4 = new int[4];
			}
			System.arraycopy(cellWaterY4, 0, this.src3x3WaterY4, 0, 4);
			System.arraycopy(cellWaterRgb4, 0, this.src3x3WaterRgb4, 0, 4);
		} else {
			this.src3x3WaterY4 = null;
			this.src3x3WaterRgb4 = null;
		}
		this.src3x3SkyLight = (byte) (skyLight & 0xF);
	}

	/**
	 * Reclaims Mip 0..3 arrays on a procedural chunk that has drifted out to far L4 distance
	 * ({@code dist > 76}), reducing memory footprint from ~4.3 KB down to ~48 B inline scalars
	 * while preserving exact L4 heights, colors, water, and mega-overhang scalars.
	 */
	boolean compactToL4IfProcedural() {
		if (!this.isProcedural) {
			return false;
		}
		if (this.solidY == null
			&& this.mip1SolidY == null
			&& this.mip2SolidY == null
			&& this.mip3SolidY == null
			&& this.src3x3CornerY9 == null) {
			return false;
		}
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		if (this.l4SolidMat == WebLodMaterials.MAT_NONE) {
			if (this.solidMat != null) {
				this.l4SolidMat = this.solidMat[136];
			} else if (this.mip1SolidMat != null) {
				this.l4SolidMat = this.mip1SolidMat[36];
			} else if (this.src3x3CellMat4 != null) {
				this.l4SolidMat = this.src3x3CellMat4[0];
			}
		}
		final short keepL4Bot = this.l4SolidBottomY;
		final short keepL4SubY = this.l4SubSolidY;
		final short keepL4SubBot = this.l4SubSolidBottomY;
		final int keepL4SubCL = this.l4SubSolidCL;

		this.solidY = null;
		this.solidColorLight = null;
		this.solidMat = null;
		this.waterY = null;
		this.waterColorLight = null;
		this.mip0Spans = null;
		this.mip1SolidY = null;
		this.mip1SolidCL = null;
		this.mip1SolidMat = null;
		this.mip1WaterY = null;
		this.mip1WaterCL = null;
		this.mip1Spans = null;
		this.mip2SolidY = null;
		this.mip2SolidCL = null;
		this.mip2WaterY = null;
		this.mip2WaterCL = null;
		this.mip2Spans = null;
		this.mip3SolidY = null;
		this.mip3SolidCL = null;
		this.mip3WaterY = null;
		this.mip3WaterCL = null;
		this.mip3Spans = null;
		clearSaved3x3Source();

		this.l4SolidBottomY = keepL4Bot;
		this.l4SubSolidY = keepL4SubY;
		this.l4SubSolidBottomY = keepL4SubBot;
		this.l4SubSolidCL = keepL4SubCL;
		this.hasOverhangs = (keepL4Bot != EMPTY_Y);
		this.hasWater = (this.l4WaterY != EMPTY_Y);
		this.hasAnyData = (this.l4SolidY != EMPTY_Y) || this.hasWater;
		if (this.hasAnyData) {
			short lo = this.l4SolidY != EMPTY_Y ? this.l4SolidY : this.l4WaterY;
			short hi = lo;
			if (this.hasWater) {
				if (this.l4WaterY < lo) lo = this.l4WaterY;
				if (this.l4WaterY > hi) hi = this.l4WaterY;
			}
			if (keepL4Bot != EMPTY_Y && keepL4Bot < lo) lo = keepL4Bot;
			if (keepL4SubY != EMPTY_Y && keepL4SubY < lo) lo = keepL4SubY;
			if (keepL4SubBot != EMPTY_Y && keepL4SubBot < lo) lo = keepL4SubBot;
			this.minY = lo;
			this.maxY = hi;
		} else {
			this.minY = 0;
			this.maxY = 0;
		}
		this.builtMipMask = 8;
		this.proceduralGridN = 1;
		return true;
	}

	private boolean upgradeFromSaved3x3ToMip1(final boolean includeMat) {
		if (this.src3x3CornerY9 == null || this.src3x3CellRgb4 == null) {
			return false;
		}
		final short[] c9 = this.src3x3CornerY9;
		final int[] rgb4 = this.src3x3CellRgb4;
		final byte[] mat4 = this.src3x3CellMat4;
		final short[] wy4 = this.src3x3WaterY4;
		final int[] wrgb4 = this.src3x3WaterRgb4;
		final int sky = this.src3x3SkyLight & 0xF;
		return fillFromBilinear3x3CompactMip1(c9, rgb4, mat4, wy4, wrgb4, sky, includeMat);
	}

	private void materializeBaseFromL4() {
		if (this.solidY != null && this.solidColorLight != null && this.solidMat != null) {
			return;
		}
		// If compact 3x3 bilinear source was retained, reconstruct crisp 16x16 bilinear slopes + mats!
		if (this.src3x3CornerY9 != null && this.src3x3CellRgb4 != null) {
			final short[] c9 = this.src3x3CornerY9;
			final int[] rgb4 = this.src3x3CellRgb4;
			final byte[] mat4 = this.src3x3CellMat4;
			final short[] wy4 = this.src3x3WaterY4;
			final int[] wrgb4 = this.src3x3WaterRgb4;
			final int sky = this.src3x3SkyLight & 0xF;
			if (fillFromBilinear3x3(c9, rgb4, mat4, wy4, wrgb4, sky)) {
				return;
			}
		}
		this.solidY = new short[256];
		this.solidColorLight = new int[256];
		this.solidMat = new byte[256];
		if (this.mip1SolidY != null && this.mip1SolidCL != null) {
			// Expand compact 8x8 Mip 1 arrays into 16x16 base arrays if player walks within Mip 0 range
			final short[] srcSY = this.mip1SolidY;
			final int[] srcSCL = this.mip1SolidCL;
			final byte[] srcSMat = this.mip1SolidMat;
			final short[] srcWY = this.mip1WaterY;
			final int[] srcWCL = this.mip1WaterCL;
			final boolean copyWater = this.hasWater && srcWY != null && srcWCL != null;
			if (copyWater) {
				ensureWaterArrays();
			} else {
				this.waterY = null;
				this.waterColorLight = null;
			}
			for (int mz = 0; mz < 8; mz++) {
				int zStart = mz << 1;
				int mRow = mz << 3;
				for (int mx = 0; mx < 8; mx++) {
					int mIdx = mRow + mx;
					short sy = srcSY[mIdx];
					int scl = srcSCL[mIdx];
					byte smat = srcSMat != null ? srcSMat[mIdx] : WebLodMaterials.MAT_NONE;
					short wy = copyWater ? srcWY[mIdx] : EMPTY_Y;
					int wcl = copyWater ? srcWCL[mIdx] : 0;
					int xStart = mx << 1;
					int dRow0 = zStart << 4;
					int dRow1 = (zStart + 1) << 4;
					int i00 = dRow0 | xStart;
					int i10 = i00 + 1;
					int i01 = dRow1 | xStart;
					int i11 = i01 + 1;
					this.solidY[i00] = sy; this.solidY[i10] = sy; this.solidY[i01] = sy; this.solidY[i11] = sy;
					this.solidColorLight[i00] = scl; this.solidColorLight[i10] = scl;
					this.solidColorLight[i01] = scl; this.solidColorLight[i11] = scl;
					this.solidMat[i00] = smat; this.solidMat[i10] = smat; this.solidMat[i01] = smat; this.solidMat[i11] = smat;
					if (copyWater) {
						this.waterY[i00] = wy; this.waterY[i10] = wy; this.waterY[i01] = wy; this.waterY[i11] = wy;
						this.waterColorLight[i00] = wcl; this.waterColorLight[i10] = wcl;
						this.waterColorLight[i01] = wcl; this.waterColorLight[i11] = wcl;
					}
				}
			}
			return;
		}
		if (this.mip2SolidY != null && this.mip2SolidCL != null) {
			// Expand compact 4x4 Mip 2 arrays into 16x16 base arrays if player walks within Mip 0..1 range
			final short[] srcSY = this.mip2SolidY;
			final int[] srcSCL = this.mip2SolidCL;
			final short[] srcWY = this.mip2WaterY;
			final int[] srcWCL = this.mip2WaterCL;
			final boolean copyWater = this.hasWater && srcWY != null && srcWCL != null;
			if (copyWater) {
				ensureWaterArrays();
			} else {
				this.waterY = null;
				this.waterColorLight = null;
			}
			for (int mz = 0; mz < 4; mz++) {
				int zStart = mz << 2;
				int mRow = mz << 2;
				for (int mx = 0; mx < 4; mx++) {
					int mIdx = mRow + mx;
					short sy = srcSY[mIdx];
					int scl = srcSCL[mIdx];
					short wy = copyWater ? srcWY[mIdx] : EMPTY_Y;
					int wcl = copyWater ? srcWCL[mIdx] : 0;
					int xStart = mx << 2;
					for (int dz = 0; dz < 4; dz++) {
						int dRow = (zStart + dz) << 4;
						for (int dx = 0; dx < 4; dx++) {
							int dIdx = dRow | (xStart + dx);
							this.solidY[dIdx] = sy;
							this.solidColorLight[dIdx] = scl;
							this.solidMat[dIdx] = WebLodMaterials.MAT_NONE;
							if (copyWater) {
								this.waterY[dIdx] = wy;
								this.waterColorLight[dIdx] = wcl;
							}
						}
					}
				}
			}
			return;
		}
		Arrays.fill(this.solidY, this.l4SolidY);
		Arrays.fill(this.solidColorLight, this.l4SolidCL);
		Arrays.fill(this.solidMat, this.l4SolidMat);
		if (this.hasWater && this.l4WaterY != EMPTY_Y) {
			ensureWaterArrays();
			Arrays.fill(this.waterY, this.l4WaterY);
			Arrays.fill(this.waterColorLight, this.l4WaterCL);
		} else {
			this.waterY = null;
			this.waterColorLight = null;
		}
	}

	@Nullable byte[] solidMatForMip0() {
		return solidMatForMip(0);
	}

	@Nullable byte[] solidMatForMip(final int level) {
		if (level <= 0) {
			if (this.solidY == null) {
				materializeBaseFromL4();
			}
			return this.solidMat;
		}
		if (level == 1) {
			if (this.solidY == null && this.mip1SolidMat == null && this.src3x3CornerY9 != null && this.src3x3CellMat4 != null) {
				upgradeFromSaved3x3ToMip1(true);
			}
			ensureMipLevel(1);
			return this.mip1SolidMat;
		}
		return null;
	}

	static int packColorLight(final int rgb, final int blockLight, final int skyLight) {
		return ((skyLight & 0xF) << 28) | ((blockLight & 0xF) << 24) | (rgb & 0xFFFFFF);
	}

	static int unpackRgb(final int colorLight) {
		return colorLight & 0xFFFFFF;
	}

	static int unpackBlockLight(final int colorLight) {
		return (colorLight >>> 24) & 0xF;
	}

	static int unpackSkyLight(final int colorLight) {
		return (colorLight >>> 28) & 0xF;
	}

	void ensureWaterArrays() {
		if (this.waterY == null) {
			this.waterY = new short[256];
			Arrays.fill(this.waterY, EMPTY_Y);
		}
		if (this.waterColorLight == null) {
			this.waterColorLight = new int[256];
		}
	}

	void clearWaterArrays() {
		this.hasWater = false;
		this.waterY = null;
		this.waterColorLight = null;
		this.mip1WaterY = null;
		this.mip1WaterCL = null;
		this.mip2WaterY = null;
		this.mip2WaterCL = null;
		this.mip3WaterY = null;
		this.mip3WaterCL = null;
	}

	MipSpans ensureMip0Spans() {
		if (this.mip0Spans == null) {
			this.mip0Spans = new MipSpans(256, true);
		}
		return this.mip0Spans;
	}

	void clearOverhangArrays() {
		this.hasOverhangs = false;
		this.mip0Spans = null;
		this.mip1Spans = null;
		this.mip2Spans = null;
		this.mip3Spans = null;
		this.l4SolidBottomY = EMPTY_Y;
		this.l4SubSolidY = EMPTY_Y;
		this.l4SubSolidBottomY = EMPTY_Y;
		this.l4SubSolidCL = 0;
	}

	/**
	 * Populates this chunk from a coarse procedural grid ({@code gridN} in {@code {1, 2, 4, 8, 16}},
	 * row-major {@code gz * gridN + gx}) sampled off-thread by the server worker.
	 *
	 * <p>Upsamples each coarse cell as a constant {@code step x step} block into the 16x16 base grid
	 * so greedy meshing collapses each cell into a single quad with seamless borders against real
	 * 16x16 captures and zero temporary allocations.
	 */
	boolean fillFromCoarseGrid(
		final int gridN,
		final short[] srcSolidY,
		final int[] srcSolidRgb,
		final @Nullable short[] srcWaterY,
		final @Nullable int[] srcWaterRgb,
		final int skyLight
	) {
		return fillFromCoarseGrid(gridN, srcSolidY, srcSolidRgb, null, srcWaterY, srcWaterRgb, skyLight);
	}

	boolean fillFromCoarseGrid(
		final int gridN,
		final short[] srcSolidY,
		final int[] srcSolidRgb,
		final @Nullable byte[] srcSolidMat,
		final @Nullable short[] srcWaterY,
		final @Nullable int[] srcWaterRgb,
		final int skyLight
	) {
		if (gridN != 1 && gridN != 2 && gridN != 4 && gridN != 8 && gridN != 16) {
			return false;
		}
		final int count = gridN * gridN;
		if (srcSolidY == null || srcSolidRgb == null || srcSolidY.length < count || srcSolidRgb.length < count) {
			return false;
		}
		final boolean hasMat = srcSolidMat != null && srcSolidMat.length >= count;

		// Fast-path for gridN == 1 (1x1 L4 far horizon): store inline as scalars with ZERO 256-entry array allocation
		if (gridN == 1) {
			final int clampedSky = skyLight & 0xF;
			short sy = srcSolidY[0];
			final byte smat = (sy != EMPTY_Y && hasMat) ? srcSolidMat[0] : WebLodMaterials.MAT_NONE;
			final short wy = (srcWaterY != null && srcWaterRgb != null && srcWaterY.length >= 1 && srcWaterRgb.length >= 1)
				? srcWaterY[0]
				: EMPTY_Y;
			int l4Rgb = srcSolidRgb[0] & 0xFFFFFF;
			if (sy != EMPTY_Y && WebLodMaterials.isLeafMaterial(smat) && (wy == EMPTY_Y || sy > wy)) {
				final int ch = hashTreeCell(this.chunkX, this.chunkZ);
				if (smat == WebLodMaterials.MAT_SNOWY_LEAVES) {
					// Blend snowy conifer forest canopy with snowy ground (~40% snow) on far 16x16 L4 horizon
					l4Rgb = blendRgb256(varyLeafRgb(l4Rgb, ch), 0xEEF4F5, 104);
					sy = (short) (sy + 3 + (ch & 1));
				} else {
					final int groundRgb = forestGroundRgb(smat);
					final int dens = forestDensityThreshold16(smat);
					final int canopyWeight = Math.min(240, 48 + dens * 15);
					l4Rgb = blendRgb256(groundRgb, varyLeafRgb(l4Rgb, ch), canopyWeight);
					final int lift = l4ForestHeightBoost(smat, ch);
					if (lift > 0) {
						sy = (short) (sy + lift);
					}
				}
			}
			final int scl = sy != EMPTY_Y ? packColorLight(l4Rgb, 0, clampedSky) : 0;
			final int wcl = wy != EMPTY_Y ? packColorLight(srcWaterRgb[0] & 0xFFFFFF, 0, clampedSky) : 0;

			this.l4SolidY = sy;
			this.l4SolidCL = scl;
			this.l4SolidMat = smat;
			this.l4WaterY = wy;
			this.l4WaterCL = wcl;
			clearOverhangArrays();
			clearSaved3x3Source();
			this.solidY = null;
			this.solidColorLight = null;
			this.solidMat = null;
			this.waterY = null;
			this.waterColorLight = null;
			this.mip1SolidY = null;
			this.mip1SolidCL = null;
			this.mip1SolidMat = null;
			this.mip1WaterY = null;
			this.mip1WaterCL = null;
			this.mip2SolidY = null;
			this.mip2SolidCL = null;
			this.mip2WaterY = null;
			this.mip2WaterCL = null;
			this.mip3SolidY = null;
			this.mip3SolidCL = null;
			this.mip3WaterY = null;
			this.mip3WaterCL = null;

			this.hasWater = wy != EMPTY_Y;
			this.hasAnyData = sy != EMPTY_Y || this.hasWater;
			if (this.hasAnyData) {
				short lo = sy != EMPTY_Y ? sy : wy;
				short hi = lo;
				if (this.hasWater) {
					if (wy < lo) lo = wy;
					if (wy > hi) hi = wy;
				}
				this.minY = lo;
				this.maxY = hi;
			} else {
				this.minY = 0;
				this.maxY = 0;
			}
			this.builtMipMask = 8; // L4 scalar already populated
			this.isProcedural = true;
			this.proceduralGridN = 1;
			this.dirtyForStorage = false;
			this.capturedAtFrame = 0;
			this.needsLightRecapture = false;
			this.lightRecaptured = false;
			return this.hasAnyData;
		}

		ensureBaseArrays();
		clearOverhangArrays();
		clearSaved3x3Source();
		boolean anyWater = false;
		if (srcWaterY != null && srcWaterRgb != null && srcWaterY.length >= count && srcWaterRgb.length >= count) {
			for (int i = 0; i < count; i++) {
				if (srcWaterY[i] != EMPTY_Y) {
					anyWater = true;
					break;
				}
			}
		}

		final short[] dstSY = this.solidY;
		final int[] dstSCL = this.solidColorLight;
		final byte[] dstSMat = this.solidMat;
		short[] dstWY = null;
		int[] dstWCL = null;
		if (anyWater) {
			ensureWaterArrays();
			dstWY = this.waterY;
			dstWCL = this.waterColorLight;
		} else {
			clearWaterArrays();
		}

		final int step = 16 / gridN;
		final int clampedSky = skyLight & 0xF;
		for (int gz = 0; gz < gridN; gz++) {
			final int srcRow = gz * gridN;
			final int zStart = gz * step;
			final int zEnd = zStart + step;
			for (int gx = 0; gx < gridN; gx++) {
				final int sIdx = srcRow + gx;
				final short sy = srcSolidY[sIdx];
				final int scl = sy != EMPTY_Y ? packColorLight(srcSolidRgb[sIdx] & 0xFFFFFF, 0, clampedSky) : 0;
				final byte smat = (sy != EMPTY_Y && hasMat) ? srcSolidMat[sIdx] : WebLodMaterials.MAT_NONE;
				final short wy = anyWater ? srcWaterY[sIdx] : EMPTY_Y;
				final int wcl = (anyWater && wy != EMPTY_Y)
					? packColorLight(srcWaterRgb[sIdx] & 0xFFFFFF, 0, clampedSky)
					: 0;

				final int xStart = gx * step;
				final int xEnd = xStart + step;
				for (int lz = zStart; lz < zEnd; lz++) {
					final int dstRow = lz << 4;
					for (int lx = xStart; lx < xEnd; lx++) {
						final int dIdx = dstRow | lx;
						dstSY[dIdx] = sy;
						dstSCL[dIdx] = scl;
						dstSMat[dIdx] = smat;
						if (anyWater) {
							dstWY[dIdx] = wy;
							dstWCL[dIdx] = wcl;
						}
					}
				}
			}
		}

		recomputeBounds();
		this.isProcedural = true;
		this.proceduralGridN = (byte) gridN;
		this.dirtyForStorage = false;
		this.capturedAtFrame = 0;
		this.needsLightRecapture = false;
		this.lightRecaptured = false;
		return this.hasAnyData;
	}

	/**
	 * Populates this chunk's 16x16 base grid by bilinearly interpolating a 5x5 grid of chunk-corner
	 * heights ({@code lx, lz in {0, 4, 8, 12, 16}}, row-major {@code cz * 5 + cx}) paired with 4x4
	 * cell biome colors, materials, and optional water levels.
	 *
	 * <p>Uses exact symmetric cell-center weights ({@code wx1 = 2*dx + 1}, {@code wx0 = 8 - wx1},
	 * divisor 64) so neighboring chunks sharing boundary corners ({@code lx=16 == next lx=0})
	 * produce continuous 1-block stepped slopes across every chunk seam with zero 4x4 blocky
	 * towers, crisp 1-block diagonal shorelines, and bare stone on steep dry cliffs.
	 */
	static short sanitizeProceduralCellWaterY(
		final short rawWY,
		final int minC,
		final int maxC,
		final int validCount,
		final short minChunkWaterY
	) {
		if (rawWY == EMPTY_Y || rawWY > 62) {
			return EMPTY_Y;
		}
		if (validCount > 0 && rawWY <= minC) {
			return EMPTY_Y;
		}
		// Reject cliff-edge water slabs on sheer Amplified walls (24+ block vertical cliff where
		// only a shallow dip touches sea level while opposite corners tower >= 20 blocks above).
		if (validCount >= 2 && (maxC - minC) >= 24 && maxC >= rawWY + 20 && minC > rawWY - 3) {
			return EMPTY_Y;
		}
		// Guard against cliff-surface height mismatches (e.g. steep Amplified cliff > 16 blocks tall
		// where a single cell's water height jumps far above chunk sea level or matches the cliff top).
		if (validCount >= 2 && (maxC - minC) >= 16) {
			if (minChunkWaterY != EMPTY_Y && rawWY > minChunkWaterY + 8) {
				return minC < minChunkWaterY ? minChunkWaterY : EMPTY_Y;
			}
			if (minC <= 62 && rawWY > 64 && rawWY >= maxC - 6) {
				return minC < 62 ? (short) 62 : EMPTY_Y;
			}
		}
		return rawWY;
	}

	private static short findMinChunkWaterY(final @Nullable short[] arr, final int len) {
		if (arr == null || arr.length < len) {
			return EMPTY_Y;
		}
		short best = Short.MAX_VALUE;
		for (int i = 0; i < len; i++) {
			short w = arr[i];
			if (w != EMPTY_Y && w < best) {
				best = w;
			}
		}
		return best == Short.MAX_VALUE ? EMPTY_Y : best;
	}

	private static int blendRgb256(final int baseRgb, final int topRgb, final int topWeight256) {
		final int w = Math.max(0, Math.min(256, topWeight256));
		final int inv = 256 - w;
		final int r = ((((baseRgb >> 16) & 0xFF) * inv) + (((topRgb >> 16) & 0xFF) * w)) >> 8;
		final int g = ((((baseRgb >> 8) & 0xFF) * inv) + (((topRgb >> 8) & 0xFF) * w)) >> 8;
		final int b = (((baseRgb & 0xFF) * inv) + ((topRgb & 0xFF) * w)) >> 8;
		return (r << 16) | (g << 8) | b;
	}

	private static int hashTreeCell(final int cellX, final int cellZ) {
		int h = cellX * 374761393 + cellZ * 668265263;
		h = (h ^ (h >>> 13)) * 1274126177;
		return h ^ (h >>> 16);
	}

	private static int varyLeafRgb(final int leafRgb, final int hash) {
		// Subtle per-tree canopy luminance modulation (~93%..107%) for natural wooded depth
		final int scale = 238 + (((hash >>> 10) & 7) * 5);
		final int r = Math.min(255, (((leafRgb >> 16) & 0xFF) * scale) >> 8);
		final int g = Math.min(255, (((leafRgb >> 8) & 0xFF) * scale) >> 8);
		final int b = Math.min(255, ((leafRgb & 0xFF) * scale) >> 8);
		return (r << 16) | (g << 8) | b;
	}

	private static byte forestGroundMat(final byte leafMat) {
		if (leafMat == WebLodMaterials.MAT_SNOWY_LEAVES) {
			return WebLodMaterials.MAT_SNOW;
		}
		if (leafMat == WebLodMaterials.MAT_MANGROVE_LEAVES) {
			return WebLodMaterials.MAT_MUD;
		}
		return WebLodMaterials.MAT_GRASS;
	}

	private static int forestGroundRgb(final byte leafMat) {
		switch (leafMat) {
			case WebLodMaterials.MAT_SNOWY_LEAVES:
				return 0xEEF4F5;
			case WebLodMaterials.MAT_MANGROVE_LEAVES:
				return 0x3C383C;
			case WebLodMaterials.MAT_SPRUCE_LEAVES:
				return 0x6B9468;
			case WebLodMaterials.MAT_DARK_OAK_LEAVES:
				return 0x466B2C;
			case WebLodMaterials.MAT_JUNGLE_LEAVES:
				return 0x4CAD34;
			case WebLodMaterials.MAT_BIRCH_LEAVES:
				return 0x75A058;
			case WebLodMaterials.MAT_CHERRY_LEAVES:
				return 0x71A05E;
			case WebLodMaterials.MAT_PALE_OAK_LEAVES:
				return 0x646E64;
			case WebLodMaterials.MAT_ACACIA_LEAVES:
				return 0xA49D49;
			default:
				return 0x68A54D;
		}
	}

	private static int forestDensityThreshold16(final byte leafMat) {
		if (leafMat == WebLodMaterials.MAT_DARK_OAK_LEAVES) {
			return 13;
		}
		if (leafMat == WebLodMaterials.MAT_JUNGLE_LEAVES || leafMat == WebLodMaterials.MAT_PALE_OAK_LEAVES) {
			return 12;
		}
		if (leafMat == WebLodMaterials.MAT_SNOWY_LEAVES
			|| leafMat == WebLodMaterials.MAT_SPRUCE_LEAVES
			|| leafMat == WebLodMaterials.MAT_MANGROVE_LEAVES) {
			return 10;
		}
		if (leafMat == WebLodMaterials.MAT_CHERRY_LEAVES) {
			return 7;
		}
		if (leafMat == WebLodMaterials.MAT_ACACIA_LEAVES) {
			return 4;
		}
		return 9;
	}

	private static boolean shouldStampTreeCell(final int cellX, final int cellZ, final byte leafMat, final int cellHash) {
		final int base = forestDensityThreshold16(leafMat);
		final int clump = (hashTreeCell(cellX >> 2, cellZ >> 2) & 3) - 1; // -1..+2 organic grove/clearing bias
		final int eff = Math.max(2, Math.min(15, base + (base >= 8 ? clump : (clump >> 1))));
		return (cellHash & 15) < eff;
	}

	private static int l4ForestHeightBoost(final byte leafMat, final int chunkHash) {
		if (leafMat == WebLodMaterials.MAT_ACACIA_LEAVES) {
			return (chunkHash & 3) == 0 ? 1 : 0;
		}
		if (leafMat == WebLodMaterials.MAT_JUNGLE_LEAVES) {
			return 4 + (chunkHash & 1);
		}
		if (leafMat == WebLodMaterials.MAT_DARK_OAK_LEAVES
			|| leafMat == WebLodMaterials.MAT_SPRUCE_LEAVES
			|| leafMat == WebLodMaterials.MAT_PALE_OAK_LEAVES) {
			return 3 + (chunkHash & 1);
		}
		return 2 + (chunkHash & 1);
	}

	private static int mip2ForestBump(final byte leafMat, final int cellHash) {
		final int var = (cellHash >>> 6) & 1;
		if (leafMat == WebLodMaterials.MAT_JUNGLE_LEAVES) {
			return 5 + ((cellHash >>> 6) & 3);
		}
		if (leafMat == WebLodMaterials.MAT_SNOWY_LEAVES
			|| leafMat == WebLodMaterials.MAT_SPRUCE_LEAVES
			|| leafMat == WebLodMaterials.MAT_DARK_OAK_LEAVES
			|| leafMat == WebLodMaterials.MAT_PALE_OAK_LEAVES) {
			return 4 + var;
		}
		if (leafMat == WebLodMaterials.MAT_ACACIA_LEAVES) {
			return 2 + var;
		}
		return 3 + var;
	}

	/**
	 * Deterministically stamps a lightweight 3D tree strictly inside one 4x4 cell ({@code gx, gz in 0..3})
	 * at Mip 0 using {@link MipSpans} so biome-shaped tree crowns overhang shaded snow/grass/mud ground
	 * with grounded wood-bark trunks and zero chunk-seam clipping.
	 */
	private void stampProceduralTree4x4Mip0(
		final int gx,
		final int gz,
		final byte leafMat,
		final int leafRgb,
		final byte groundMat,
		final int groundRgb,
		final int clampedSky,
		final boolean anyWater
	) {
		final int cellX = (this.chunkX << 2) + gx;
		final int cellZ = (this.chunkZ << 2) + gz;
		final int h = hashTreeCell(cellX, cellZ);
		if (!shouldStampTreeCell(cellX, cellZ, leafMat, h)) {
			return;
		}
		final int xBase = gx << 2;
		final int zBase = gz << 2;
		final int tx = 1 + ((h >>> 4) & 1);
		final int tz = 1 + ((h >>> 5) & 1);
		final int cIdx = ((zBase + tz) << 4) | (xBase + tx);
		final short[] dstSY = this.solidY;
		final short[] dstWY = this.waterY;
		final short baseY = dstSY[cIdx];
		if (baseY == EMPTY_Y || (anyWater && dstWY != null && dstWY[cIdx] != EMPTY_Y)) {
			return;
		}

		final int[] dstSCL = this.solidColorLight;
		final byte[] dstSMat = this.solidMat;
		final int variedRgb = (leafMat == WebLodMaterials.MAT_CHERRY_LEAVES) ? leafRgb : varyLeafRgb(leafRgb, h);
		final int leafCL = packColorLight(variedRgb, 0, clampedSky);
		final int shadedGroundCL = packColorLight(groundRgb, 0, Math.max(4, clampedSky - 5));
		final boolean conifer = (leafMat == WebLodMaterials.MAT_SNOWY_LEAVES
			|| leafMat == WebLodMaterials.MAT_SPRUCE_LEAVES);

		final int tipH;
		final int cardH;
		final int diagH;
		final int crownBotOff;
		if (conifer) {
			tipH = 6 + ((h >>> 6) & 3);
			cardH = tipH - 2;
			diagH = Math.max(3, tipH - 4);
			crownBotOff = 2;
		} else if (leafMat == WebLodMaterials.MAT_ACACIA_LEAVES) {
			// Flat-topped savanna acacia umbrella
			tipH = 5 + ((h >>> 6) & 1);
			cardH = tipH;
			diagH = tipH;
			crownBotOff = tipH - 1;
		} else if (leafMat == WebLodMaterials.MAT_JUNGLE_LEAVES) {
			tipH = 8 + ((h >>> 6) & 3);
			cardH = tipH - 1;
			diagH = tipH - 2;
			crownBotOff = tipH - 3;
		} else if (leafMat == WebLodMaterials.MAT_DARK_OAK_LEAVES
			|| leafMat == WebLodMaterials.MAT_PALE_OAK_LEAVES
			|| leafMat == WebLodMaterials.MAT_CHERRY_LEAVES) {
			tipH = (leafMat == WebLodMaterials.MAT_CHERRY_LEAVES ? 5 : 6) + ((h >>> 6) & 1) * 2;
			cardH = tipH;
			diagH = tipH - 1;
			crownBotOff = 3;
		} else {
			tipH = (leafMat == WebLodMaterials.MAT_BIRCH_LEAVES ? 6 : 5) + ((h >>> 6) & 1) * 2;
			cardH = tipH - 1;
			diagH = Math.max(4, tipH - 2);
			crownBotOff = Math.max(3, tipH - 3);
		}

		final MipSpans spans = ensureMip0Spans();
		spans.ensureExtraCap(spans.extraSpanCount + 8);

		// Center trunk + crown tip (grounded -> WebLodMesher renders wood bark trunk below leaves)
		dstSY[cIdx] = (short) (baseY + tipH);
		dstSCL[cIdx] = leafCL;
		dstSMat[cIdx] = leafMat;
		spans.solidBottomY[cIdx] = EMPTY_Y;
		spans.extraSpanMeta[cIdx] = 0;

		final short crownBot = (short) (baseY + crownBotOff);
		for (int dz = -1; dz <= 1; dz++) {
			final int lz = zBase + tz + dz;
			final int row = lz << 4;
			for (int dx = -1; dx <= 1; dx++) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				final int nIdx = row | (xBase + tx + dx);
				final short gY = dstSY[nIdx];
				if (gY == EMPTY_Y || (anyWater && dstWY != null && dstWY[nIdx] != EMPTY_Y)) {
					continue;
				}
				if (Math.abs(gY - baseY) > 2) {
					continue;
				}
				final boolean cardinal = (dx == 0 || dz == 0);
				final short topY = (short) (baseY + (cardinal ? cardH : diagH));
				if (topY <= gY + 1) {
					continue;
				}
				dstSY[nIdx] = topY;
				dstSCL[nIdx] = leafCL;
				dstSMat[nIdx] = leafMat;
				if (crownBot >= gY + 2 && topY >= crownBot) {
					spans.solidBottomY[nIdx] = crownBot;
					int off = spans.appendExtraSpan(gY, EMPTY_Y, shadedGroundCL, groundMat);
					spans.setExtraSpanRange(nIdx, off, 1);
				} else {
					spans.solidBottomY[nIdx] = EMPTY_Y;
					spans.extraSpanMeta[nIdx] = 0;
				}
			}
		}
	}

	/**
	 * Deterministically stamps compact 2x2 tree crowns inside one 4x4 cell ({@code gx, gz in 0..3})
	 * on Mip 1 (8x8 grid) using the exact same cell hash as Mip 0 and ZERO overhang array allocations.
	 */
	private void stampProceduralTree4x4Mip1(
		final int gx,
		final int gz,
		final byte leafMat,
		final int leafRgb,
		final int clampedSky,
		final boolean anyWater
	) {
		final int cellX = (this.chunkX << 2) + gx;
		final int cellZ = (this.chunkZ << 2) + gz;
		final int h = hashTreeCell(cellX, cellZ);
		if (!shouldStampTreeCell(cellX, cellZ, leafMat, h)) {
			return;
		}
		final short[] dstSY = this.mip1SolidY;
		final int[] dstSCL = this.mip1SolidCL;
		final byte[] dstSMat = this.mip1SolidMat;
		final short[] dstWY = this.mip1WaterY;
		if (dstSY == null || dstSCL == null) {
			return;
		}
		final int mxBase = gx << 1;
		final int mzBase = gz << 1;
		final int pick = (h >>> 4) & 3;
		final int sx = pick & 1;
		final int sz = (pick >>> 1) & 1;
		final int dIdx = ((mzBase + sz) << 3) | (mxBase + sx);
		final short gY = dstSY[dIdx];
		if (gY == EMPTY_Y || (anyWater && dstWY != null && dstWY[dIdx] != EMPTY_Y)) {
			return;
		}
		final boolean tall = (leafMat == WebLodMaterials.MAT_SNOWY_LEAVES
			|| leafMat == WebLodMaterials.MAT_SPRUCE_LEAVES
			|| leafMat == WebLodMaterials.MAT_JUNGLE_LEAVES
			|| leafMat == WebLodMaterials.MAT_DARK_OAK_LEAVES
			|| leafMat == WebLodMaterials.MAT_PALE_OAK_LEAVES);
		final int addH = (leafMat == WebLodMaterials.MAT_JUNGLE_LEAVES ? 6 : (tall ? 4 : 3)) + ((h >>> 6) & 3);
		final int variedRgb = (leafMat == WebLodMaterials.MAT_CHERRY_LEAVES) ? leafRgb : varyLeafRgb(leafRgb, h);
		final int leafCL = packColorLight(variedRgb, 0, clampedSky);
		dstSY[dIdx] = (short) (gY + addH);
		dstSCL[dIdx] = leafCL;
		if (dstSMat != null) {
			dstSMat[dIdx] = leafMat;
		}
		// Broad/dense forests add a lower secondary crown shoulder on an adjacent 2x2 sub-cell
		if ((tall || leafMat == WebLodMaterials.MAT_CHERRY_LEAVES || leafMat == WebLodMaterials.MAT_OAK_LEAVES)
			&& ((h >>> 8) & 1) == 0) {
			final int sx2 = sx ^ 1;
			final int dIdx2 = ((mzBase + sz) << 3) | (mxBase + sx2);
			final short gY2 = dstSY[dIdx2];
			if (gY2 != EMPTY_Y && Math.abs(gY2 - gY) <= 2 && (!anyWater || dstWY == null || dstWY[dIdx2] == EMPTY_Y)) {
				dstSY[dIdx2] = (short) (gY2 + 2 + ((h >>> 9) & 1));
				dstSCL[dIdx2] = leafCL;
				if (dstSMat != null) {
					dstSMat[dIdx2] = leafMat;
				}
			}
		}
	}

	boolean fillFromBilinear5x5(
		final short[] cornerY25,
		final int[] cellRgb16,
		final @Nullable byte[] cellMat16,
		final @Nullable short[] cellWaterY16,
		final @Nullable int[] cellWaterRgb16,
		final int skyLight
	) {
		if (cornerY25 == null || cornerY25.length < 25 || cellRgb16 == null || cellRgb16.length < 16) {
			return false;
		}
		final boolean hasMat = cellMat16 != null && cellMat16.length >= 16;
		final short minChunkWaterY = (cellWaterY16 != null && cellWaterRgb16 != null
			&& cellWaterY16.length >= 16 && cellWaterRgb16.length >= 16)
			? findMinChunkWaterY(cellWaterY16, 16)
			: EMPTY_Y;
		final boolean anyWater = minChunkWaterY != EMPTY_Y;

		ensureBaseArrays();
		clearOverhangArrays();
		clearSaved3x3Source();
		final short[] dstSY = this.solidY;
		final int[] dstSCL = this.solidColorLight;
		final byte[] dstSMat = this.solidMat;
		short[] dstWY = null;
		int[] dstWCL = null;
		if (anyWater) {
			ensureWaterArrays();
			dstWY = this.waterY;
			dstWCL = this.waterColorLight;
		} else {
			clearWaterArrays();
		}

		final int clampedSky = skyLight & 0xF;
		for (int gz = 0; gz < 4; gz++) {
			final int cRow0 = gz * 5;
			final int cRow1 = cRow0 + 5;
			final int sRow = gz << 2;
			final int zBase = gz << 2;
			for (int gx = 0; gx < 4; gx++) {
				final int sIdx = sRow + gx;
				final int xBase = gx << 2;

				final short h00 = cornerY25[cRow0 + gx];
				final short h10 = cornerY25[cRow0 + gx + 1];
				final short h01 = cornerY25[cRow1 + gx];
				final short h11 = cornerY25[cRow1 + gx + 1];

				final boolean allValid = (h00 != EMPTY_Y) && (h10 != EMPTY_Y) && (h01 != EMPTY_Y) && (h11 != EMPTY_Y);
				int validCount = 0;
				int minC = Integer.MAX_VALUE;
				int maxC = Integer.MIN_VALUE;
				if (h00 != EMPTY_Y) { validCount++; if (h00 < minC) minC = h00; if (h00 > maxC) maxC = h00; }
				if (h10 != EMPTY_Y) { validCount++; if (h10 < minC) minC = h10; if (h10 > maxC) maxC = h10; }
				if (h01 != EMPTY_Y) { validCount++; if (h01 < minC) minC = h01; if (h01 > maxC) maxC = h01; }
				if (h11 != EMPTY_Y) { validCount++; if (h11 < minC) minC = h11; if (h11 > maxC) maxC = h11; }

				final int cellSpan = validCount >= 2 ? (maxC - minC) : 0;
				final int baseRgb = cellRgb16[sIdx] & 0xFFFFFF;
				final byte baseMat = hasMat ? cellMat16[sIdx] : WebLodMaterials.MAT_NONE;
				final boolean isForestCell = WebLodMaterials.isLeafMaterial(baseMat);
				final boolean steepDryStone = (cellSpan >= 6)
					&& (baseMat != WebLodMaterials.MAT_NONE)
					&& (WebLodMaterials.usesStoneOnSteepCliff(baseMat)
						|| (isForestCell && baseMat != WebLodMaterials.MAT_SNOWY_LEAVES));

				final short cellWY = anyWater
					? sanitizeProceduralCellWaterY(cellWaterY16[sIdx], minC, maxC, validCount, minChunkWaterY)
					: EMPTY_Y;
				final int cellWCL = (anyWater && cellWY != EMPTY_Y)
					? packColorLight(cellWaterRgb16[sIdx] & 0xFFFFFF, 0, clampedSky)
					: 0;

				// Localized shoreline continuity: if a dry cell shares a submerged corner with an
				// immediately adjacent water cell in the same chunk, inherit that neighbor's water level
				// ONLY for columns whose interpolated ground dips below that sea level.
				short edgeWaterY = EMPTY_Y;
				int edgeWaterCL = 0;
				if (anyWater && cellWY == EMPTY_Y && validCount > 0) {
					if (gx > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx - 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h01 != EMPTY_Y && h01 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx - 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gx < 3) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx + 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h10 != EMPTY_Y && h10 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx + 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx - 4], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h10 != EMPTY_Y && h10 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx - 4] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz < 3) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx + 4], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h01 != EMPTY_Y && h01 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx + 4] & 0xFFFFFF, 0, clampedSky);
						}
					}
				}

				final int dryRgb = steepDryStone
					? 0x7F8286
					: (isForestCell ? forestGroundRgb(baseMat) : baseRgb);
				final byte dryMat = steepDryStone ? WebLodMaterials.MAT_STONE : (isForestCell ? forestGroundMat(baseMat) : baseMat);
				final int dryCL = packColorLight(dryRgb, 0, clampedSky);
				final int wetCL = packColorLight(baseRgb, 0, clampedSky);

				for (int dz = 0; dz < 4; dz++) {
					final int wz1 = (dz << 1) + 1;
					final int wz0 = 8 - wz1;
					final int dstRow = (zBase + dz) << 4;
					for (int dx = 0; dx < 4; dx++) {
						final int wx1 = (dx << 1) + 1;
						final int wx0 = 8 - wx1;
						final int dIdx = dstRow | (xBase + dx);

						final short interpY;
						if (allValid) {
							final int sum = h00 * (wx0 * wz0)
								+ h10 * (wx1 * wz0)
								+ h01 * (wx0 * wz1)
								+ h11 * (wx1 * wz1);
							interpY = (short) ((sum + 32) >> 6);
						} else if (validCount == 0) {
							interpY = EMPTY_Y;
						} else {
							int validW = 0;
							int wSum = 0;
							if (h00 != EMPTY_Y) { int w = wx0 * wz0; validW += w; wSum += h00 * w; }
							if (h10 != EMPTY_Y) { int w = wx1 * wz0; validW += w; wSum += h10 * w; }
							if (h01 != EMPTY_Y) { int w = wx0 * wz1; validW += w; wSum += h01 * w; }
							if (h11 != EMPTY_Y) { int w = wx1 * wz1; validW += w; wSum += h11 * w; }
							if (validW >= 32) {
								final int half = validW >> 1;
								final int rounded = wSum >= 0 ? ((wSum + half) / validW) : -((-wSum + half) / validW);
								interpY = (short) rounded;
							} else {
								interpY = EMPTY_Y;
							}
						}

						short colWY = EMPTY_Y;
						int colWCL = 0;
						if (anyWater) {
							if (cellWY != EMPTY_Y) {
								if (interpY != EMPTY_Y && interpY < cellWY) {
									colWY = cellWY;
									colWCL = cellWCL;
								}
							} else if (edgeWaterY != EMPTY_Y && interpY != EMPTY_Y && interpY < edgeWaterY) {
								colWY = edgeWaterY;
								colWCL = edgeWaterCL;
							}
							dstWY[dIdx] = colWY;
							dstWCL[dIdx] = colWCL;
						}

						dstSY[dIdx] = interpY;
						if (interpY == EMPTY_Y) {
							dstSCL[dIdx] = 0;
							dstSMat[dIdx] = WebLodMaterials.MAT_NONE;
						} else if (colWY != EMPTY_Y) {
							dstSCL[dIdx] = wetCL;
							dstSMat[dIdx] = isForestCell ? dryMat : baseMat;
						} else {
							dstSCL[dIdx] = dryCL;
							dstSMat[dIdx] = dryMat;
						}
					}
				}
				if (isForestCell && !steepDryStone && cellSpan <= 4) {
					stampProceduralTree4x4Mip0(gx, gz, baseMat, baseRgb, dryMat, dryRgb, clampedSky, anyWater);
				}
			}
		}

		recomputeBounds();
		this.isProcedural = true;
		this.proceduralGridN = 5;
		this.dirtyForStorage = false;
		this.capturedAtFrame = 0;
		this.needsLightRecapture = false;
		this.lightRecaptured = false;
		return this.hasAnyData;
	}

	/**
	 * Populates this chunk's 16x16 base grid by bilinearly interpolating a 3x3 grid of shared
	 * chunk-corner/edge heights ({@code lx, lz in {0, 8, 16}}, row-major {@code cz * 3 + cx})
	 * paired with 2x2 cell biome colors, materials, and optional water levels.
	 *
	 * <p>Eliminates flat 8x8 monolith towers across mid-distance rings ({@code r = detailRing+1..64})
	 * while matching adjacent {@code 5x5} bilinear chunks bit-exact at shared corners {@code {0, 8, 16}}.
	 * Tagged with {@code proceduralGridN = 3} so {@code 1 < 2 < 3 < 4 < 5 < real} precedence holds.
	 */
	boolean fillFromBilinear3x3(
		final short[] cornerY9,
		final int[] cellRgb4,
		final @Nullable byte[] cellMat4,
		final @Nullable short[] cellWaterY4,
		final @Nullable int[] cellWaterRgb4,
		final int skyLight
	) {
		if (cornerY9 == null || cornerY9.length < 9 || cellRgb4 == null || cellRgb4.length < 4) {
			return false;
		}
		final boolean hasMat = cellMat4 != null && cellMat4.length >= 4;
		final short minChunkWaterY = (cellWaterY4 != null && cellWaterRgb4 != null
			&& cellWaterY4.length >= 4 && cellWaterRgb4.length >= 4)
			? findMinChunkWaterY(cellWaterY4, 4)
			: EMPTY_Y;
		final boolean anyWater = minChunkWaterY != EMPTY_Y;

		ensureBaseArrays();
		clearOverhangArrays();
		clearSaved3x3Source();
		final short[] dstSY = this.solidY;
		final int[] dstSCL = this.solidColorLight;
		final byte[] dstSMat = this.solidMat;
		short[] dstWY = null;
		int[] dstWCL = null;
		if (anyWater) {
			ensureWaterArrays();
			dstWY = this.waterY;
			dstWCL = this.waterColorLight;
		} else {
			clearWaterArrays();
		}

		final int clampedSky = skyLight & 0xF;
		for (int gz = 0; gz < 2; gz++) {
			final int cRow0 = gz * 3;
			final int cRow1 = cRow0 + 3;
			final int sRow = gz << 1;
			final int zBase = gz << 3;
			for (int gx = 0; gx < 2; gx++) {
				final int sIdx = sRow + gx;
				final int xBase = gx << 3;

				final short h00 = cornerY9[cRow0 + gx];
				final short h10 = cornerY9[cRow0 + gx + 1];
				final short h01 = cornerY9[cRow1 + gx];
				final short h11 = cornerY9[cRow1 + gx + 1];

				final boolean allValid = (h00 != EMPTY_Y) && (h10 != EMPTY_Y) && (h01 != EMPTY_Y) && (h11 != EMPTY_Y);
				int validCount = 0;
				int minC = Integer.MAX_VALUE;
				int maxC = Integer.MIN_VALUE;
				if (h00 != EMPTY_Y) { validCount++; if (h00 < minC) minC = h00; if (h00 > maxC) maxC = h00; }
				if (h10 != EMPTY_Y) { validCount++; if (h10 < minC) minC = h10; if (h10 > maxC) maxC = h10; }
				if (h01 != EMPTY_Y) { validCount++; if (h01 < minC) minC = h01; if (h01 > maxC) maxC = h01; }
				if (h11 != EMPTY_Y) { validCount++; if (h11 < minC) minC = h11; if (h11 > maxC) maxC = h11; }

				final int cellSpan = validCount >= 2 ? (maxC - minC) : 0;
				final int baseRgb = cellRgb4[sIdx] & 0xFFFFFF;
				final byte baseMat = hasMat ? cellMat4[sIdx] : WebLodMaterials.MAT_NONE;
				final boolean isForestCell = WebLodMaterials.isLeafMaterial(baseMat);
				// Scaled for 8x8 cell width (slope >= ~1.38 blocks/block) so rolling hills stay green
				final boolean steepDryStone = (cellSpan >= 11)
					&& (baseMat != WebLodMaterials.MAT_NONE)
					&& (WebLodMaterials.usesStoneOnSteepCliff(baseMat)
						|| (isForestCell && baseMat != WebLodMaterials.MAT_SNOWY_LEAVES));

				final short cellWY = anyWater
					? sanitizeProceduralCellWaterY(cellWaterY4[sIdx], minC, maxC, validCount, minChunkWaterY)
					: EMPTY_Y;
				final int cellWCL = (anyWater && cellWY != EMPTY_Y)
					? packColorLight(cellWaterRgb4[sIdx] & 0xFFFFFF, 0, clampedSky)
					: 0;

				short edgeWaterY = EMPTY_Y;
				int edgeWaterCL = 0;
				if (anyWater && cellWY == EMPTY_Y && validCount > 0) {
					if (gx > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx - 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h01 != EMPTY_Y && h01 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx - 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gx < 1) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx + 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h10 != EMPTY_Y && h10 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx + 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx - 2], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h10 != EMPTY_Y && h10 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx - 2] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz < 1) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx + 2], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h01 != EMPTY_Y && h01 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx + 2] & 0xFFFFFF, 0, clampedSky);
						}
					}
				}

				final int dryRgb = steepDryStone
					? 0x7F8286
					: (isForestCell ? forestGroundRgb(baseMat) : baseRgb);
				final byte dryMat = steepDryStone ? WebLodMaterials.MAT_STONE : (isForestCell ? forestGroundMat(baseMat) : baseMat);
				final int dryCL = packColorLight(dryRgb, 0, clampedSky);
				final int wetCL = packColorLight(baseRgb, 0, clampedSky);

				for (int dz = 0; dz < 8; dz++) {
					final int wz1 = (dz << 1) + 1;
					final int wz0 = 16 - wz1;
					final int dstRow = (zBase + dz) << 4;
					for (int dx = 0; dx < 8; dx++) {
						final int wx1 = (dx << 1) + 1;
						final int wx0 = 16 - wx1;
						final int dIdx = dstRow | (xBase + dx);

						final short interpY;
						if (allValid) {
							final int sum = h00 * (wx0 * wz0)
								+ h10 * (wx1 * wz0)
								+ h01 * (wx0 * wz1)
								+ h11 * (wx1 * wz1);
							interpY = (short) ((sum + 128) >> 8);
						} else if (validCount == 0) {
							interpY = EMPTY_Y;
						} else {
							int validW = 0;
							int wSum = 0;
							if (h00 != EMPTY_Y) { int w = wx0 * wz0; validW += w; wSum += h00 * w; }
							if (h10 != EMPTY_Y) { int w = wx1 * wz0; validW += w; wSum += h10 * w; }
							if (h01 != EMPTY_Y) { int w = wx0 * wz1; validW += w; wSum += h01 * w; }
							if (h11 != EMPTY_Y) { int w = wx1 * wz1; validW += w; wSum += h11 * w; }
							if (validW >= 128) {
								final int half = validW >> 1;
								final int rounded = wSum >= 0 ? ((wSum + half) / validW) : -((-wSum + half) / validW);
								interpY = (short) rounded;
							} else {
								interpY = EMPTY_Y;
							}
						}

						short colWY = EMPTY_Y;
						int colWCL = 0;
						if (anyWater) {
							if (cellWY != EMPTY_Y) {
								if (interpY != EMPTY_Y && interpY < cellWY) {
									colWY = cellWY;
									colWCL = cellWCL;
								}
							} else if (edgeWaterY != EMPTY_Y && interpY != EMPTY_Y && interpY < edgeWaterY) {
								colWY = edgeWaterY;
								colWCL = edgeWaterCL;
							}
							dstWY[dIdx] = colWY;
							dstWCL[dIdx] = colWCL;
						}

						dstSY[dIdx] = interpY;
						if (interpY == EMPTY_Y) {
							dstSCL[dIdx] = 0;
							dstSMat[dIdx] = WebLodMaterials.MAT_NONE;
						} else if (colWY != EMPTY_Y) {
							dstSCL[dIdx] = wetCL;
							dstSMat[dIdx] = isForestCell ? dryMat : baseMat;
						} else {
							dstSCL[dIdx] = dryCL;
							dstSMat[dIdx] = dryMat;
						}
					}
				}
				if (isForestCell && !steepDryStone && cellSpan <= 8) {
					final int cgx0 = gx << 1;
					final int cgz0 = gz << 1;
					stampProceduralTree4x4Mip0(cgx0, cgz0, baseMat, baseRgb, dryMat, dryRgb, clampedSky, anyWater);
					stampProceduralTree4x4Mip0(cgx0 + 1, cgz0, baseMat, baseRgb, dryMat, dryRgb, clampedSky, anyWater);
					stampProceduralTree4x4Mip0(cgx0, cgz0 + 1, baseMat, baseRgb, dryMat, dryRgb, clampedSky, anyWater);
					stampProceduralTree4x4Mip0(cgx0 + 1, cgz0 + 1, baseMat, baseRgb, dryMat, dryRgb, clampedSky, anyWater);
				}
			}
		}

		recomputeBounds();
		this.isProcedural = true;
		this.proceduralGridN = 3;
		this.dirtyForStorage = false;
		this.capturedAtFrame = 0;
		this.needsLightRecapture = false;
		this.lightRecaptured = false;
		return this.hasAnyData;
	}

	/**
	 * Ultra-compact Mip-2-only variant of {@link #fillFromBilinear3x3} for far mid-ring chunks
	 * ({@code r >= 34} desktop / {@code r >= 26} low-end) rendered strictly at Mip 2 ({@code 4x4})
	 * or Mip 3 ({@code 8x8}). Evaluates the 16 Mip 2 cell centers directly from {@code cornerY9}
	 * with ZERO 256-entry base or 64-entry Mip 1 array allocations (~18x less WasmGC heap and
	 * ~16x faster ingestion on 4 GB Chromebooks).
	 */
	boolean fillFromBilinear3x3CompactMip2(
		final short[] cornerY9,
		final int[] cellRgb4,
		final @Nullable byte[] cellMat4,
		final @Nullable short[] cellWaterY4,
		final @Nullable int[] cellWaterRgb4,
		final int skyLight
	) {
		if (cornerY9 == null || cornerY9.length < 9 || cellRgb4 == null || cellRgb4.length < 4) {
			return false;
		}
		final boolean hasMat = cellMat4 != null && cellMat4.length >= 4;
		final short minChunkWaterY = (cellWaterY4 != null && cellWaterRgb4 != null
			&& cellWaterY4.length >= 4 && cellWaterRgb4.length >= 4)
			? findMinChunkWaterY(cellWaterY4, 4)
			: EMPTY_Y;
		final boolean anyWater = minChunkWaterY != EMPTY_Y;

		// Drop 256-entry base & 64-entry Mip 1 arrays completely (~180 B/chunk instead of ~4.3 KB)
		// Retain compact ~64 B 3x3 source so zooming in reconstructs crisp Mip 1/0 slopes + Atlas mats
		save3x3Source(cornerY9, cellRgb4, cellMat4, cellWaterY4, cellWaterRgb4, skyLight, anyWater);
		this.solidY = null;
		this.solidColorLight = null;
		this.solidMat = null;
		this.waterY = null;
		this.waterColorLight = null;
		this.mip1SolidY = null;
		this.mip1SolidCL = null;
		this.mip1SolidMat = null;
		this.mip1WaterY = null;
		this.mip1WaterCL = null;
		this.mip3SolidY = null;
		this.mip3SolidCL = null;
		this.mip3WaterY = null;
		this.mip3WaterCL = null;

		if (this.mip2SolidY == null) {
			this.mip2SolidY = new short[16];
			this.mip2SolidCL = new int[16];
		}
		short[] dstWY = null;
		int[] dstWCL = null;
		if (anyWater) {
			if (this.mip2WaterY == null) {
				this.mip2WaterY = new short[16];
				this.mip2WaterCL = new int[16];
			}
			dstWY = this.mip2WaterY;
			dstWCL = this.mip2WaterCL;
		} else {
			this.mip2WaterY = null;
			this.mip2WaterCL = null;
		}

		final short[] dstSY = this.mip2SolidY;
		final int[] dstSCL = this.mip2SolidCL;
		final int clampedSky = skyLight & 0xF;

		for (int gz = 0; gz < 2; gz++) {
			final int cRow0 = gz * 3;
			final int cRow1 = cRow0 + 3;
			final int sRow = gz << 1;
			final int mzBase = gz << 1;
			for (int gx = 0; gx < 2; gx++) {
				final int sIdx = sRow + gx;
				final int mxBase = gx << 1;

				final short h00 = cornerY9[cRow0 + gx];
				final short h10 = cornerY9[cRow0 + gx + 1];
				final short h01 = cornerY9[cRow1 + gx];
				final short h11 = cornerY9[cRow1 + gx + 1];

				final boolean allValid = (h00 != EMPTY_Y) && (h10 != EMPTY_Y) && (h01 != EMPTY_Y) && (h11 != EMPTY_Y);
				int validCount = 0;
				int minC = Integer.MAX_VALUE;
				int maxC = Integer.MIN_VALUE;
				if (h00 != EMPTY_Y) { validCount++; if (h00 < minC) minC = h00; if (h00 > maxC) maxC = h00; }
				if (h10 != EMPTY_Y) { validCount++; if (h10 < minC) minC = h10; if (h10 > maxC) maxC = h10; }
				if (h01 != EMPTY_Y) { validCount++; if (h01 < minC) minC = h01; if (h01 > maxC) maxC = h01; }
				if (h11 != EMPTY_Y) { validCount++; if (h11 < minC) minC = h11; if (h11 > maxC) maxC = h11; }

				final int cellSpan = validCount >= 2 ? (maxC - minC) : 0;
				final int baseRgb = cellRgb4[sIdx] & 0xFFFFFF;
				final byte baseMat = hasMat ? cellMat4[sIdx] : WebLodMaterials.MAT_NONE;
				final boolean isForestCell = WebLodMaterials.isLeafMaterial(baseMat);
				final boolean steepDryStone = (cellSpan >= 11)
					&& (baseMat != WebLodMaterials.MAT_NONE)
					&& (WebLodMaterials.usesStoneOnSteepCliff(baseMat)
						|| (isForestCell && baseMat != WebLodMaterials.MAT_SNOWY_LEAVES));

				final short cellWY = anyWater
					? sanitizeProceduralCellWaterY(cellWaterY4[sIdx], minC, maxC, validCount, minChunkWaterY)
					: EMPTY_Y;
				final int cellWCL = (anyWater && cellWY != EMPTY_Y)
					? packColorLight(cellWaterRgb4[sIdx] & 0xFFFFFF, 0, clampedSky)
					: 0;

				short edgeWaterY = EMPTY_Y;
				int edgeWaterCL = 0;
				if (anyWater && cellWY == EMPTY_Y && validCount > 0) {
					if (gx > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx - 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h01 != EMPTY_Y && h01 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx - 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gx < 1) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx + 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h10 != EMPTY_Y && h10 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx + 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx - 2], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h10 != EMPTY_Y && h10 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx - 2] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz < 1) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx + 2], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h01 != EMPTY_Y && h01 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx + 2] & 0xFFFFFF, 0, clampedSky);
						}
					}
				}

				final int dryRgb = steepDryStone
					? 0x7F8286
					: (isForestCell ? forestGroundRgb(baseMat) : baseRgb);
				final int dryCL = packColorLight(dryRgb, 0, clampedSky);
				final int wetCL = packColorLight(baseRgb, 0, clampedSky);

				// Evaluate the 2x2 Mip 2 sub-cells inside this 8x8 quadrant (centers at 1/4 and 3/4, divisor 16)
				for (int sz = 0; sz < 2; sz++) {
					final int wz1 = sz == 0 ? 1 : 3;
					final int wz0 = 4 - wz1;
					final int mz = mzBase + sz;
					final int dstRow = mz << 2;
					for (int sx = 0; sx < 2; sx++) {
						final int wx1 = sx == 0 ? 1 : 3;
						final int wx0 = 4 - wx1;
						final int mx = mxBase + sx;
						final int dIdx = dstRow | mx;

						final short interpY;
						if (allValid) {
							final int sum = h00 * (wx0 * wz0)
								+ h10 * (wx1 * wz0)
								+ h01 * (wx0 * wz1)
								+ h11 * (wx1 * wz1);
							interpY = (short) ((sum + 8) >> 4);
						} else if (validCount == 0) {
							interpY = EMPTY_Y;
						} else {
							int validW = 0;
							int wSum = 0;
							if (h00 != EMPTY_Y) { int w = wx0 * wz0; validW += w; wSum += h00 * w; }
							if (h10 != EMPTY_Y) { int w = wx1 * wz0; validW += w; wSum += h10 * w; }
							if (h01 != EMPTY_Y) { int w = wx0 * wz1; validW += w; wSum += h01 * w; }
							if (h11 != EMPTY_Y) { int w = wx1 * wz1; validW += w; wSum += h11 * w; }
							if (validW >= 8) {
								final int half = validW >> 1;
								final int rounded = wSum >= 0 ? ((wSum + half) / validW) : -((-wSum + half) / validW);
								interpY = (short) rounded;
							} else {
								interpY = EMPTY_Y;
							}
						}

						short colWY = EMPTY_Y;
						int colWCL = 0;
						if (anyWater) {
							if (cellWY != EMPTY_Y) {
								if (interpY != EMPTY_Y && interpY < cellWY) {
									colWY = cellWY;
									colWCL = cellWCL;
								}
							} else if (edgeWaterY != EMPTY_Y && interpY != EMPTY_Y && interpY < edgeWaterY) {
								colWY = edgeWaterY;
								colWCL = edgeWaterCL;
							}
							dstWY[dIdx] = colWY;
							dstWCL[dIdx] = colWCL;
						}

						if (interpY == EMPTY_Y) {
							dstSY[dIdx] = EMPTY_Y;
							dstSCL[dIdx] = 0;
						} else if (colWY != EMPTY_Y) {
							dstSY[dIdx] = interpY;
							dstSCL[dIdx] = wetCL;
						} else if (isForestCell && !steepDryStone && cellSpan <= 8) {
							final int tCellX = (this.chunkX << 2) + mx;
							final int tCellZ = (this.chunkZ << 2) + mz;
							final int th = hashTreeCell(tCellX, tCellZ);
							if (shouldStampTreeCell(tCellX, tCellZ, baseMat, th)) {
								int canopyRgb = (baseMat == WebLodMaterials.MAT_CHERRY_LEAVES)
									? baseRgb
									: varyLeafRgb(baseRgb, th);
								if (baseMat == WebLodMaterials.MAT_SNOWY_LEAVES) {
									canopyRgb = blendRgb256(canopyRgb, 0xEEF4F5, 76);
								}
								dstSY[dIdx] = (short) (interpY + mip2ForestBump(baseMat, th));
								dstSCL[dIdx] = packColorLight(canopyRgb, 0, clampedSky);
							} else {
								dstSY[dIdx] = interpY;
								dstSCL[dIdx] = dryCL;
							}
						} else {
							dstSY[dIdx] = interpY;
							dstSCL[dIdx] = dryCL;
						}
					}
				}
			}
		}

		recomputeBounds();
		this.isProcedural = true;
		this.proceduralGridN = 3;
		this.dirtyForStorage = false;
		this.capturedAtFrame = 0;
		this.needsLightRecapture = false;
		this.lightRecaptured = false;
		return this.hasAnyData;
	}

	/**
	 * Compact Mip-1-only variant of {@link #fillFromBilinear5x5} for mid-ring procedural chunks
	 * ({@code r >= 13} low-end / {@code r >= 20} desktop) rendered strictly at Mip 1 ({@code 8x8})
	 * or coarser. Evaluates the 64 Mip 1 cell centers directly from {@code cornerY25} with ZERO
	 * 256-entry base array allocations (~5x-6x less WasmGC heap and ~4x faster ingestion), and
	 * omits {@code mip1SolidMat[64]} outside the live Atlas ring.
	 */
	boolean fillFromBilinear5x5CompactMip1(
		final short[] cornerY25,
		final int[] cellRgb16,
		final @Nullable byte[] cellMat16,
		final @Nullable short[] cellWaterY16,
		final @Nullable int[] cellWaterRgb16,
		final int skyLight,
		final boolean includeMat
	) {
		if (cornerY25 == null || cornerY25.length < 25 || cellRgb16 == null || cellRgb16.length < 16) {
			return false;
		}
		final boolean hasMat = cellMat16 != null && cellMat16.length >= 16;
		final boolean storeMat = includeMat && hasMat;
		final short minChunkWaterY = (cellWaterY16 != null && cellWaterRgb16 != null
			&& cellWaterY16.length >= 16 && cellWaterRgb16.length >= 16)
			? findMinChunkWaterY(cellWaterY16, 16)
			: EMPTY_Y;
		final boolean anyWater = minChunkWaterY != EMPTY_Y;

		// Drop 256-entry base arrays and coarser mips (~700B/chunk instead of ~4.3KB)
		clearSaved3x3Source();
		this.solidY = null;
		this.solidColorLight = null;
		this.solidMat = null;
		this.waterY = null;
		this.waterColorLight = null;
		this.mip2SolidY = null;
		this.mip2SolidCL = null;
		this.mip2WaterY = null;
		this.mip2WaterCL = null;
		this.mip3SolidY = null;
		this.mip3SolidCL = null;
		this.mip3WaterY = null;
		this.mip3WaterCL = null;

		if (this.mip1SolidY == null) {
			this.mip1SolidY = new short[64];
			this.mip1SolidCL = new int[64];
		}
		byte[] dstSMat = null;
		if (storeMat) {
			if (this.mip1SolidMat == null) {
				this.mip1SolidMat = new byte[64];
			}
			dstSMat = this.mip1SolidMat;
		} else {
			this.mip1SolidMat = null;
		}
		short[] dstWY = null;
		int[] dstWCL = null;
		if (anyWater) {
			if (this.mip1WaterY == null) {
				this.mip1WaterY = new short[64];
				this.mip1WaterCL = new int[64];
			}
			dstWY = this.mip1WaterY;
			dstWCL = this.mip1WaterCL;
		} else {
			this.mip1WaterY = null;
			this.mip1WaterCL = null;
		}

		final short[] dstSY = this.mip1SolidY;
		final int[] dstSCL = this.mip1SolidCL;
		final int clampedSky = skyLight & 0xF;

		for (int gz = 0; gz < 4; gz++) {
			final int cRow0 = gz * 5;
			final int cRow1 = cRow0 + 5;
			final int sRow = gz << 2;
			final int mzBase = gz << 1;
			for (int gx = 0; gx < 4; gx++) {
				final int sIdx = sRow + gx;
				final int mxBase = gx << 1;

				final short h00 = cornerY25[cRow0 + gx];
				final short h10 = cornerY25[cRow0 + gx + 1];
				final short h01 = cornerY25[cRow1 + gx];
				final short h11 = cornerY25[cRow1 + gx + 1];

				final boolean allValid = (h00 != EMPTY_Y) && (h10 != EMPTY_Y) && (h01 != EMPTY_Y) && (h11 != EMPTY_Y);
				int validCount = 0;
				int minC = Integer.MAX_VALUE;
				int maxC = Integer.MIN_VALUE;
				if (h00 != EMPTY_Y) { validCount++; if (h00 < minC) minC = h00; if (h00 > maxC) maxC = h00; }
				if (h10 != EMPTY_Y) { validCount++; if (h10 < minC) minC = h10; if (h10 > maxC) maxC = h10; }
				if (h01 != EMPTY_Y) { validCount++; if (h01 < minC) minC = h01; if (h01 > maxC) maxC = h01; }
				if (h11 != EMPTY_Y) { validCount++; if (h11 < minC) minC = h11; if (h11 > maxC) maxC = h11; }

				final int cellSpan = validCount >= 2 ? (maxC - minC) : 0;
				final int baseRgb = cellRgb16[sIdx] & 0xFFFFFF;
				final byte baseMat = hasMat ? cellMat16[sIdx] : WebLodMaterials.MAT_NONE;
				final boolean isForestCell = WebLodMaterials.isLeafMaterial(baseMat);
				final boolean steepDryStone = (cellSpan >= 6)
					&& (baseMat != WebLodMaterials.MAT_NONE)
					&& (WebLodMaterials.usesStoneOnSteepCliff(baseMat)
						|| (isForestCell && baseMat != WebLodMaterials.MAT_SNOWY_LEAVES));

				final short cellWY = anyWater
					? sanitizeProceduralCellWaterY(cellWaterY16[sIdx], minC, maxC, validCount, minChunkWaterY)
					: EMPTY_Y;
				final int cellWCL = (anyWater && cellWY != EMPTY_Y)
					? packColorLight(cellWaterRgb16[sIdx] & 0xFFFFFF, 0, clampedSky)
					: 0;

				short edgeWaterY = EMPTY_Y;
				int edgeWaterCL = 0;
				if (anyWater && cellWY == EMPTY_Y && validCount > 0) {
					if (gx > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx - 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h01 != EMPTY_Y && h01 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx - 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gx < 3) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx + 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h10 != EMPTY_Y && h10 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx + 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx - 4], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h10 != EMPTY_Y && h10 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx - 4] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz < 3) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY16[sIdx + 4], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h01 != EMPTY_Y && h01 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb16[sIdx + 4] & 0xFFFFFF, 0, clampedSky);
						}
					}
				}

				final int dryRgb = steepDryStone
					? 0x7F8286
					: (isForestCell ? forestGroundRgb(baseMat) : baseRgb);
				final byte dryMat = steepDryStone ? WebLodMaterials.MAT_STONE : (isForestCell ? forestGroundMat(baseMat) : baseMat);
				final int dryCL = packColorLight(dryRgb, 0, clampedSky);
				final int wetCL = packColorLight(baseRgb, 0, clampedSky);

				// Evaluate the 2x2 Mip 1 sub-cells inside this 4x4 cell (centers at 1/4 and 3/4, divisor 16)
				for (int sz = 0; sz < 2; sz++) {
					final int wz1 = sz == 0 ? 1 : 3;
					final int wz0 = 4 - wz1;
					final int dstRow = (mzBase + sz) << 3;
					for (int sx = 0; sx < 2; sx++) {
						final int wx1 = sx == 0 ? 1 : 3;
						final int wx0 = 4 - wx1;
						final int dIdx = dstRow | (mxBase + sx);

						final short interpY;
						if (allValid) {
							final int sum = h00 * (wx0 * wz0)
								+ h10 * (wx1 * wz0)
								+ h01 * (wx0 * wz1)
								+ h11 * (wx1 * wz1);
							interpY = (short) ((sum + 8) >> 4);
						} else if (validCount == 0) {
							interpY = EMPTY_Y;
						} else {
							int validW = 0;
							int wSum = 0;
							if (h00 != EMPTY_Y) { int w = wx0 * wz0; validW += w; wSum += h00 * w; }
							if (h10 != EMPTY_Y) { int w = wx1 * wz0; validW += w; wSum += h10 * w; }
							if (h01 != EMPTY_Y) { int w = wx0 * wz1; validW += w; wSum += h01 * w; }
							if (h11 != EMPTY_Y) { int w = wx1 * wz1; validW += w; wSum += h11 * w; }
							if (validW >= 8) {
								final int half = validW >> 1;
								final int rounded = wSum >= 0 ? ((wSum + half) / validW) : -((-wSum + half) / validW);
								interpY = (short) rounded;
							} else {
								interpY = EMPTY_Y;
							}
						}

						short colWY = EMPTY_Y;
						int colWCL = 0;
						if (anyWater) {
							if (cellWY != EMPTY_Y) {
								if (interpY != EMPTY_Y && interpY < cellWY) {
									colWY = cellWY;
									colWCL = cellWCL;
								}
							} else if (edgeWaterY != EMPTY_Y && interpY != EMPTY_Y && interpY < edgeWaterY) {
								colWY = edgeWaterY;
								colWCL = edgeWaterCL;
							}
							dstWY[dIdx] = colWY;
							dstWCL[dIdx] = colWCL;
						}

						dstSY[dIdx] = interpY;
						if (interpY == EMPTY_Y) {
							dstSCL[dIdx] = 0;
							if (dstSMat != null) dstSMat[dIdx] = WebLodMaterials.MAT_NONE;
						} else if (colWY != EMPTY_Y) {
							dstSCL[dIdx] = wetCL;
							if (dstSMat != null) dstSMat[dIdx] = isForestCell ? dryMat : baseMat;
						} else {
							dstSCL[dIdx] = dryCL;
							if (dstSMat != null) dstSMat[dIdx] = dryMat;
						}
					}
				}
				if (isForestCell && !steepDryStone && cellSpan <= 4) {
					stampProceduralTree4x4Mip1(gx, gz, baseMat, baseRgb, clampedSky, anyWater);
				}
			}
		}

		recomputeBounds();
		this.isProcedural = true;
		this.proceduralGridN = 5;
		this.dirtyForStorage = false;
		this.capturedAtFrame = 0;
		this.needsLightRecapture = false;
		this.lightRecaptured = false;
		return this.hasAnyData;
	}

	/**
	 * Compact Mip-1-only variant of {@link #fillFromBilinear3x3} for mid-ring procedural chunks
	 * ({@code r = 13..25} low-end / {@code r = 20..33} desktop) rendered strictly at Mip 1 ({@code 8x8}).
	 * Evaluates the 64 Mip 1 cell centers directly from {@code cornerY9} with ZERO 256-entry base
	 * allocations and omits {@code mip1SolidMat[64]} outside the live Atlas ring.
	 */
	boolean fillFromBilinear3x3CompactMip1(
		final short[] cornerY9,
		final int[] cellRgb4,
		final @Nullable byte[] cellMat4,
		final @Nullable short[] cellWaterY4,
		final @Nullable int[] cellWaterRgb4,
		final int skyLight,
		final boolean includeMat
	) {
		if (cornerY9 == null || cornerY9.length < 9 || cellRgb4 == null || cellRgb4.length < 4) {
			return false;
		}
		final boolean hasMat = cellMat4 != null && cellMat4.length >= 4;
		final boolean storeMat = includeMat && hasMat;
		final short minChunkWaterY = (cellWaterY4 != null && cellWaterRgb4 != null
			&& cellWaterY4.length >= 4 && cellWaterRgb4.length >= 4)
			? findMinChunkWaterY(cellWaterY4, 4)
			: EMPTY_Y;
		final boolean anyWater = minChunkWaterY != EMPTY_Y;

		// Retain compact ~64 B 3x3 source so zooming in to Mip 0 (or adding Atlas mats) upgrades cleanly
		save3x3Source(cornerY9, cellRgb4, cellMat4, cellWaterY4, cellWaterRgb4, skyLight, anyWater);
		this.solidY = null;
		this.solidColorLight = null;
		this.solidMat = null;
		this.waterY = null;
		this.waterColorLight = null;
		this.mip2SolidY = null;
		this.mip2SolidCL = null;
		this.mip2WaterY = null;
		this.mip2WaterCL = null;
		this.mip3SolidY = null;
		this.mip3SolidCL = null;
		this.mip3WaterY = null;
		this.mip3WaterCL = null;

		if (this.mip1SolidY == null) {
			this.mip1SolidY = new short[64];
			this.mip1SolidCL = new int[64];
		}
		byte[] dstSMat = null;
		if (storeMat) {
			if (this.mip1SolidMat == null) {
				this.mip1SolidMat = new byte[64];
			}
			dstSMat = this.mip1SolidMat;
		} else {
			this.mip1SolidMat = null;
		}
		short[] dstWY = null;
		int[] dstWCL = null;
		if (anyWater) {
			if (this.mip1WaterY == null) {
				this.mip1WaterY = new short[64];
				this.mip1WaterCL = new int[64];
			}
			dstWY = this.mip1WaterY;
			dstWCL = this.mip1WaterCL;
		} else {
			this.mip1WaterY = null;
			this.mip1WaterCL = null;
		}

		final short[] dstSY = this.mip1SolidY;
		final int[] dstSCL = this.mip1SolidCL;
		final int clampedSky = skyLight & 0xF;

		for (int gz = 0; gz < 2; gz++) {
			final int cRow0 = gz * 3;
			final int cRow1 = cRow0 + 3;
			final int sRow = gz << 1;
			final int mzBase = gz << 2;
			for (int gx = 0; gx < 2; gx++) {
				final int sIdx = sRow + gx;
				final int mxBase = gx << 2;

				final short h00 = cornerY9[cRow0 + gx];
				final short h10 = cornerY9[cRow0 + gx + 1];
				final short h01 = cornerY9[cRow1 + gx];
				final short h11 = cornerY9[cRow1 + gx + 1];

				final boolean allValid = (h00 != EMPTY_Y) && (h10 != EMPTY_Y) && (h01 != EMPTY_Y) && (h11 != EMPTY_Y);
				int validCount = 0;
				int minC = Integer.MAX_VALUE;
				int maxC = Integer.MIN_VALUE;
				if (h00 != EMPTY_Y) { validCount++; if (h00 < minC) minC = h00; if (h00 > maxC) maxC = h00; }
				if (h10 != EMPTY_Y) { validCount++; if (h10 < minC) minC = h10; if (h10 > maxC) maxC = h10; }
				if (h01 != EMPTY_Y) { validCount++; if (h01 < minC) minC = h01; if (h01 > maxC) maxC = h01; }
				if (h11 != EMPTY_Y) { validCount++; if (h11 < minC) minC = h11; if (h11 > maxC) maxC = h11; }

				final int cellSpan = validCount >= 2 ? (maxC - minC) : 0;
				final int baseRgb = cellRgb4[sIdx] & 0xFFFFFF;
				final byte baseMat = hasMat ? cellMat4[sIdx] : WebLodMaterials.MAT_NONE;
				final boolean isForestCell = WebLodMaterials.isLeafMaterial(baseMat);
				final boolean steepDryStone = (cellSpan >= 11)
					&& (baseMat != WebLodMaterials.MAT_NONE)
					&& (WebLodMaterials.usesStoneOnSteepCliff(baseMat)
						|| (isForestCell && baseMat != WebLodMaterials.MAT_SNOWY_LEAVES));

				final short cellWY = anyWater
					? sanitizeProceduralCellWaterY(cellWaterY4[sIdx], minC, maxC, validCount, minChunkWaterY)
					: EMPTY_Y;
				final int cellWCL = (anyWater && cellWY != EMPTY_Y)
					? packColorLight(cellWaterRgb4[sIdx] & 0xFFFFFF, 0, clampedSky)
					: 0;

				short edgeWaterY = EMPTY_Y;
				int edgeWaterCL = 0;
				if (anyWater && cellWY == EMPTY_Y && validCount > 0) {
					if (gx > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx - 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h01 != EMPTY_Y && h01 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx - 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gx < 1) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx + 1], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h10 != EMPTY_Y && h10 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx + 1] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz > 0) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx - 2], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h00 != EMPTY_Y && h00 < nwy) || (h10 != EMPTY_Y && h10 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx - 2] & 0xFFFFFF, 0, clampedSky);
						}
					}
					if (edgeWaterY == EMPTY_Y && gz < 1) {
						short nwy = sanitizeProceduralCellWaterY(cellWaterY4[sIdx + 2], minC, maxC, validCount, minChunkWaterY);
						if (nwy != EMPTY_Y && ((h01 != EMPTY_Y && h01 < nwy) || (h11 != EMPTY_Y && h11 < nwy))) {
							edgeWaterY = nwy;
							edgeWaterCL = packColorLight(cellWaterRgb4[sIdx + 2] & 0xFFFFFF, 0, clampedSky);
						}
					}
				}

				final int dryRgb = steepDryStone
					? 0x7F8286
					: (isForestCell ? forestGroundRgb(baseMat) : baseRgb);
				final byte dryMat = steepDryStone ? WebLodMaterials.MAT_STONE : (isForestCell ? forestGroundMat(baseMat) : baseMat);
				final int dryCL = packColorLight(dryRgb, 0, clampedSky);
				final int wetCL = packColorLight(baseRgb, 0, clampedSky);

				// Evaluate the 4x4 Mip 1 sub-cells inside this 8x8 quadrant (centers at 1/8..7/8, divisor 64)
				for (int sz = 0; sz < 4; sz++) {
					final int wz1 = (sz << 1) + 1;
					final int wz0 = 8 - wz1;
					final int dstRow = (mzBase + sz) << 3;
					for (int sx = 0; sx < 4; sx++) {
						final int wx1 = (sx << 1) + 1;
						final int wx0 = 8 - wx1;
						final int dIdx = dstRow | (mxBase + sx);

						final short interpY;
						if (allValid) {
							final int sum = h00 * (wx0 * wz0)
								+ h10 * (wx1 * wz0)
								+ h01 * (wx0 * wz1)
								+ h11 * (wx1 * wz1);
							interpY = (short) ((sum + 32) >> 6);
						} else if (validCount == 0) {
							interpY = EMPTY_Y;
						} else {
							int validW = 0;
							int wSum = 0;
							if (h00 != EMPTY_Y) { int w = wx0 * wz0; validW += w; wSum += h00 * w; }
							if (h10 != EMPTY_Y) { int w = wx1 * wz0; validW += w; wSum += h10 * w; }
							if (h01 != EMPTY_Y) { int w = wx0 * wz1; validW += w; wSum += h01 * w; }
							if (h11 != EMPTY_Y) { int w = wx1 * wz1; validW += w; wSum += h11 * w; }
							if (validW >= 32) {
								final int half = validW >> 1;
								final int rounded = wSum >= 0 ? ((wSum + half) / validW) : -((-wSum + half) / validW);
								interpY = (short) rounded;
							} else {
								interpY = EMPTY_Y;
							}
						}

						short colWY = EMPTY_Y;
						int colWCL = 0;
						if (anyWater) {
							if (cellWY != EMPTY_Y) {
								if (interpY != EMPTY_Y && interpY < cellWY) {
									colWY = cellWY;
									colWCL = cellWCL;
								}
							} else if (edgeWaterY != EMPTY_Y && interpY != EMPTY_Y && interpY < edgeWaterY) {
								colWY = edgeWaterY;
								colWCL = edgeWaterCL;
							}
							dstWY[dIdx] = colWY;
							dstWCL[dIdx] = colWCL;
						}

						dstSY[dIdx] = interpY;
						if (interpY == EMPTY_Y) {
							dstSCL[dIdx] = 0;
							if (dstSMat != null) dstSMat[dIdx] = WebLodMaterials.MAT_NONE;
						} else if (colWY != EMPTY_Y) {
							dstSCL[dIdx] = wetCL;
							if (dstSMat != null) dstSMat[dIdx] = isForestCell ? dryMat : baseMat;
						} else {
							dstSCL[dIdx] = dryCL;
							if (dstSMat != null) dstSMat[dIdx] = dryMat;
						}
					}
				}
				if (isForestCell && !steepDryStone && cellSpan <= 8) {
					final int cgx0 = gx << 1;
					final int cgz0 = gz << 1;
					stampProceduralTree4x4Mip1(cgx0, cgz0, baseMat, baseRgb, clampedSky, anyWater);
					stampProceduralTree4x4Mip1(cgx0 + 1, cgz0, baseMat, baseRgb, clampedSky, anyWater);
					stampProceduralTree4x4Mip1(cgx0, cgz0 + 1, baseMat, baseRgb, clampedSky, anyWater);
					stampProceduralTree4x4Mip1(cgx0 + 1, cgz0 + 1, baseMat, baseRgb, clampedSky, anyWater);
				}
			}
		}

		recomputeBounds();
		this.isProcedural = true;
		this.proceduralGridN = 3;
		this.dirtyForStorage = false;
		this.capturedAtFrame = 0;
		this.needsLightRecapture = false;
		this.lightRecaptured = false;
		return this.hasAnyData;
	}

	void recomputeBounds() {
		if (this.solidY == null) {
			if (this.mip1SolidY != null) {
				clearOverhangArrays();
				short lo = Short.MAX_VALUE;
				short hi = Short.MIN_VALUE;
				boolean any = false;
				boolean water = false;
				short[] sy = this.mip1SolidY;
				short[] wy = this.mip1WaterY;
				for (int i = 0; i < 64; i++) {
					short s = sy[i];
					if (s != EMPTY_Y) {
						any = true;
						if (s < lo) lo = s;
						if (s > hi) hi = s;
					}
					if (wy != null) {
						short w = wy[i];
						if (w != EMPTY_Y) {
							any = true;
							water = true;
							if (w < lo) lo = w;
							if (w > hi) hi = w;
						}
					}
				}
				this.hasAnyData = any;
				this.hasWater = water;
				if (!water) {
					this.mip1WaterY = null;
					this.mip1WaterCL = null;
					this.mip2WaterY = null;
					this.mip2WaterCL = null;
					this.mip3WaterY = null;
					this.mip3WaterCL = null;
				}
				if (any) {
					this.minY = lo;
					this.maxY = hi;
				} else {
					this.minY = 0;
					this.maxY = 0;
				}
				this.l4SolidMat = WebLodMaterials.MAT_NONE;
				this.builtMipMask = 1; // Mip 1 already populated
				return;
			}
			if (this.mip2SolidY != null) {
				clearOverhangArrays();
				short lo = Short.MAX_VALUE;
				short hi = Short.MIN_VALUE;
				boolean any = false;
				boolean water = false;
				short[] sy = this.mip2SolidY;
				short[] wy = this.mip2WaterY;
				for (int i = 0; i < 16; i++) {
					short s = sy[i];
					if (s != EMPTY_Y) {
						any = true;
						if (s < lo) lo = s;
						if (s > hi) hi = s;
					}
					if (wy != null) {
						short w = wy[i];
						if (w != EMPTY_Y) {
							any = true;
							water = true;
							if (w < lo) lo = w;
							if (w > hi) hi = w;
						}
					}
				}
				this.hasAnyData = any;
				this.hasWater = water;
				if (!water) {
					this.mip2WaterY = null;
					this.mip2WaterCL = null;
					this.mip3WaterY = null;
					this.mip3WaterCL = null;
				}
				if (any) {
					this.minY = lo;
					this.maxY = hi;
				} else {
					this.minY = 0;
					this.maxY = 0;
				}
				this.l4SolidMat = WebLodMaterials.MAT_NONE;
				this.builtMipMask = 2; // Mip 2 already populated
				return;
			}
			this.hasWater = this.l4WaterY != EMPTY_Y;
			this.hasOverhangs = this.l4SolidBottomY != EMPTY_Y;
			this.hasAnyData = this.l4SolidY != EMPTY_Y || this.hasWater;
			if (this.hasAnyData) {
				short lo = this.l4SolidY != EMPTY_Y ? this.l4SolidY : this.l4WaterY;
				short hi = lo;
				if (this.hasWater) {
					if (this.l4WaterY < lo) lo = this.l4WaterY;
					if (this.l4WaterY > hi) hi = this.l4WaterY;
				}
				if (this.l4SolidBottomY != EMPTY_Y && this.l4SolidBottomY < lo) {
					lo = this.l4SolidBottomY;
				}
				if (this.l4SubSolidY != EMPTY_Y && this.l4SubSolidY < lo) {
					lo = this.l4SubSolidY;
				}
				if (this.l4SubSolidBottomY != EMPTY_Y && this.l4SubSolidBottomY < lo) {
					lo = this.l4SubSolidBottomY;
				}
				this.minY = lo;
				this.maxY = hi;
			} else {
				this.minY = 0;
				this.maxY = 0;
			}
			this.builtMipMask = 8;
			return;
		}
		short lo = Short.MAX_VALUE;
		short hi = Short.MIN_VALUE;
		boolean any = false;
		boolean water = false;
		boolean overhang = false;
		short[] sy = this.solidY;
		short[] wy = this.waterY;
		MipSpans spans = this.mip0Spans;
		short[] sBot = spans != null ? spans.solidBottomY : null;
		int[] sMeta = spans != null ? spans.extraSpanMeta : null;
		short[] eTop = spans != null ? spans.extraTopY : null;
		short[] eBot = spans != null ? spans.extraBotY : null;
		for (int i = 0; i < 256; i++) {
			short s = sy[i];
			if (s != EMPTY_Y) {
				any = true;
				if (s < lo) {
					lo = s;
				}
				if (s > hi) {
					hi = s;
				}
			}
			if (wy != null) {
				short w = wy[i];
				if (w != EMPTY_Y) {
					any = true;
					water = true;
					if (w < lo) {
						lo = w;
					}
					if (w > hi) {
						hi = w;
					}
				}
			}
			if (sBot != null) {
				short b = sBot[i];
				if (b != EMPTY_Y) {
					overhang = true;
					if (b < lo) {
						lo = b;
					}
					int meta = sMeta[i];
					int cnt = MipSpans.metaCount(meta);
					if (cnt > 0) {
						int off = MipSpans.metaOffset(meta);
						for (int k = 0; k < cnt; k++) {
							short et = eTop[off + k];
							short eb = eBot[off + k];
							if (et != EMPTY_Y && et < lo) {
								lo = et;
							}
							if (eb != EMPTY_Y && eb < lo) {
								lo = eb;
							}
						}
					}
				}
			}
		}
		this.hasAnyData = any;
		this.hasWater = water;
		this.hasOverhangs = overhang;
		if (!overhang) {
			clearOverhangArrays();
		} else {
			this.mip1Spans = null;
			this.mip2Spans = null;
			this.mip3Spans = null;
			this.l4SolidBottomY = EMPTY_Y;
			this.l4SubSolidY = EMPTY_Y;
			this.l4SubSolidBottomY = EMPTY_Y;
			this.l4SubSolidCL = 0;
		}
		this.l4SolidMat = WebLodMaterials.MAT_NONE;
		if (!water) {
			this.waterY = null;
			this.waterColorLight = null;
			this.mip1WaterY = null;
			this.mip1WaterCL = null;
			this.mip2WaterY = null;
			this.mip2WaterCL = null;
			this.mip3WaterY = null;
			this.mip3WaterCL = null;
		}
		if (any) {
			this.minY = lo;
			this.maxY = hi;
		} else {
			this.minY = 0;
			this.maxY = 0;
		}
		this.builtMipMask = 0;
	}

	void ensureMipLevel(final int level) {
		if (level <= 0) {
			return;
		}
		if (level >= 4 && (this.builtMipMask & 8) != 0) {
			return;
		}
		// Compact far chunks (solidY == null): serve compact Mip-1-only, Mip-2-only, and L4-only
		// without ever allocating 256-entry base arrays unless player walks into Mip 0 range!
		if (this.solidY == null) {
			if (this.mip1SolidY != null) {
				if (level == 1) {
					return;
				}
				final boolean wantMip1Water = this.hasWater && this.mip1WaterY != null && this.mip1WaterCL != null;
				if ((this.builtMipMask & 2) == 0) {
					if (this.mip2SolidY == null) {
						this.mip2SolidY = new short[16];
						this.mip2SolidCL = new int[16];
					}
					if (wantMip1Water) {
						if (this.mip2WaterY == null) {
							this.mip2WaterY = new short[16];
							this.mip2WaterCL = new int[16];
						}
					} else {
						this.mip2WaterY = null;
						this.mip2WaterCL = null;
					}
					downsample2x2(8, this.mip1SolidY, this.mip1SolidCL, null, this.mip1WaterY, this.mip1WaterCL,
						this.mip2SolidY, this.mip2SolidCL, null, this.mip2WaterY, this.mip2WaterCL);
					this.builtMipMask |= 2;
				}
				if (level == 2) {
					return;
				}
				if ((this.builtMipMask & 4) == 0) {
					if (this.mip3SolidY == null) {
						this.mip3SolidY = new short[4];
						this.mip3SolidCL = new int[4];
					}
					if (wantMip1Water && this.mip2WaterY != null && this.mip2WaterCL != null) {
						if (this.mip3WaterY == null) {
							this.mip3WaterY = new short[4];
							this.mip3WaterCL = new int[4];
						}
					} else {
						this.mip3WaterY = null;
						this.mip3WaterCL = null;
					}
					downsample2x2(4, this.mip2SolidY, this.mip2SolidCL, null, this.mip2WaterY, this.mip2WaterCL,
						this.mip3SolidY, this.mip3SolidCL, null, this.mip3WaterY, this.mip3WaterCL);
					this.builtMipMask |= 4;
				}
				if (level == 3) {
					return;
				}
				if ((this.builtMipMask & 8) == 0) {
					downsampleMip3ToL4();
					this.builtMipMask |= 8;
				}
				return;
			}
			if (this.mip2SolidY != null) {
				if (level == 2) {
					return;
				}
				if (level >= 3) {
					final boolean wantMip2Water = this.hasWater && this.mip2WaterY != null && this.mip2WaterCL != null;
					if ((this.builtMipMask & 4) == 0) {
						if (this.mip3SolidY == null) {
							this.mip3SolidY = new short[4];
							this.mip3SolidCL = new int[4];
						}
						if (wantMip2Water) {
							if (this.mip3WaterY == null) {
								this.mip3WaterY = new short[4];
								this.mip3WaterCL = new int[4];
							}
						} else {
							this.mip3WaterY = null;
							this.mip3WaterCL = null;
						}
						downsample2x2(4, this.mip2SolidY, this.mip2SolidCL, null, this.mip2WaterY, this.mip2WaterCL,
							this.mip3SolidY, this.mip3SolidCL, null, this.mip3WaterY, this.mip3WaterCL);
						this.builtMipMask |= 4;
					}
					if (level == 3) {
						return;
					}
					if ((this.builtMipMask & 8) == 0) {
						downsampleMip3ToL4();
						this.builtMipMask |= 8;
					}
					return;
				}
				// Player zoomed into Mip 1 range of compact Mip 2 chunk: upgrade cleanly from saved 3x3 corners!
				if (upgradeFromSaved3x3ToMip1(true)) {
					return;
				}
				materializeBaseFromL4();
			} else {
				if (level >= 4) {
					return;
				}
				if (level == 3) {
					if ((this.builtMipMask & 4) == 0) {
						if (this.mip3SolidY == null) {
							this.mip3SolidY = new short[4];
							this.mip3SolidCL = new int[4];
						}
						Arrays.fill(this.mip3SolidY, this.l4SolidY);
						Arrays.fill(this.mip3SolidCL, this.l4SolidCL);
						if (this.hasWater && this.l4WaterY != EMPTY_Y) {
							if (this.mip3WaterY == null) {
								this.mip3WaterY = new short[4];
								this.mip3WaterCL = new int[4];
							}
							Arrays.fill(this.mip3WaterY, this.l4WaterY);
							Arrays.fill(this.mip3WaterCL, this.l4WaterCL);
						} else {
							this.mip3WaterY = null;
							this.mip3WaterCL = null;
						}
						this.builtMipMask |= 4;
					}
					return;
				}
				// Player moved within mip 1..2 range of a compact L4 chunk before upgrade arrived -> materialize base arrays
				materializeBaseFromL4();
			}
		}

		final boolean wantWater = this.hasWater && this.waterY != null && this.waterColorLight != null;

		if ((this.builtMipMask & 1) == 0) {
			if (this.mip1SolidY == null) {
				this.mip1SolidY = new short[64];
				this.mip1SolidCL = new int[64];
			}
			if (this.mip1SolidMat == null) {
				this.mip1SolidMat = new byte[64];
			}
			if (wantWater) {
				if (this.mip1WaterY == null) {
					this.mip1WaterY = new short[64];
					this.mip1WaterCL = new int[64];
				}
			} else {
				this.mip1WaterY = null;
				this.mip1WaterCL = null;
			}
			if (this.hasOverhangs && this.mip0Spans != null) {
				this.mip1Spans = downsampleMultiSpan2x2(
					16,
					this.solidY, this.solidColorLight, this.solidMat, this.waterY, this.waterColorLight, this.mip0Spans,
					this.mip1SolidY, this.mip1SolidCL, this.mip1SolidMat, this.mip1WaterY, this.mip1WaterCL,
					this.mip1Spans, true, 2, MAX_SPANS_PER_COL, 1, 2
				);
			} else {
				this.mip1Spans = null;
				downsample2x2(16, this.solidY, this.solidColorLight, this.solidMat, this.waterY, this.waterColorLight,
					this.mip1SolidY, this.mip1SolidCL, this.mip1SolidMat, this.mip1WaterY, this.mip1WaterCL);
			}
			this.builtMipMask |= 1;
		}
		if (level == 1) {
			return;
		}

		if ((this.builtMipMask & 2) == 0) {
			if (this.mip2SolidY == null) {
				this.mip2SolidY = new short[16];
				this.mip2SolidCL = new int[16];
			}
			if (wantWater) {
				if (this.mip2WaterY == null) {
					this.mip2WaterY = new short[16];
					this.mip2WaterCL = new int[16];
				}
			} else {
				this.mip2WaterY = null;
				this.mip2WaterCL = null;
			}
			if (this.mip1Spans != null) {
				this.mip2Spans = downsampleMultiSpan2x2(
					8,
					this.mip1SolidY, this.mip1SolidCL, null, this.mip1WaterY, this.mip1WaterCL, this.mip1Spans,
					this.mip2SolidY, this.mip2SolidCL, null, this.mip2WaterY, this.mip2WaterCL,
					this.mip2Spans, false, 3, 4, 2, 2
				);
			} else {
				this.mip2Spans = null;
				downsample2x2(8, this.mip1SolidY, this.mip1SolidCL, null, this.mip1WaterY, this.mip1WaterCL,
					this.mip2SolidY, this.mip2SolidCL, null, this.mip2WaterY, this.mip2WaterCL);
			}
			this.builtMipMask |= 2;
		}
		if (level == 2) {
			return;
		}

		if ((this.builtMipMask & 4) == 0) {
			if (this.mip3SolidY == null) {
				this.mip3SolidY = new short[4];
				this.mip3SolidCL = new int[4];
			}
			if (wantWater) {
				if (this.mip3WaterY == null) {
					this.mip3WaterY = new short[4];
					this.mip3WaterCL = new int[4];
				}
			} else {
				this.mip3WaterY = null;
				this.mip3WaterCL = null;
			}
			if (this.mip2Spans != null) {
				this.mip3Spans = downsampleMultiSpan2x2(
					4,
					this.mip2SolidY, this.mip2SolidCL, null, this.mip2WaterY, this.mip2WaterCL, this.mip2Spans,
					this.mip3SolidY, this.mip3SolidCL, null, this.mip3WaterY, this.mip3WaterCL,
					this.mip3Spans, false, 6, 3, 2, 3
				);
			} else {
				this.mip3Spans = null;
				downsample2x2(4, this.mip2SolidY, this.mip2SolidCL, null, this.mip2WaterY, this.mip2WaterCL,
					this.mip3SolidY, this.mip3SolidCL, null, this.mip3WaterY, this.mip3WaterCL);
			}
			this.builtMipMask |= 4;
		}
		if (level == 3) {
			return;
		}

		if ((this.builtMipMask & 8) == 0) {
			downsampleMip3ToL4();
			this.builtMipMask |= 8;
		}
	}

	short l4SolidY() {
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4SolidY;
	}

	int l4SolidCL() {
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4SolidCL;
	}

	short l4WaterY() {
		if (!this.hasWater) {
			return EMPTY_Y;
		}
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4WaterY;
	}

	int l4WaterCL() {
		if (!this.hasWater) {
			return 0;
		}
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4WaterCL;
	}

	short l4SolidBottomY() {
		if (!this.hasOverhangs) {
			return EMPTY_Y;
		}
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4SolidBottomY;
	}

	short l4SubSolidY() {
		if (!this.hasOverhangs) {
			return EMPTY_Y;
		}
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4SubSolidY;
	}

	short l4SubSolidBottomY() {
		if (!this.hasOverhangs) {
			return EMPTY_Y;
		}
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4SubSolidBottomY;
	}

	int l4SubSolidCL() {
		if (!this.hasOverhangs) {
			return 0;
		}
		if ((this.builtMipMask & 8) == 0) {
			ensureMipLevel(4);
		}
		return this.l4SubSolidCL;
	}

	@Nullable MipSpans spansForMip(final int level) {
		if (!this.hasOverhangs || level >= 4) {
			return null;
		}
		if (level <= 0) {
			return this.mip0Spans;
		}
		ensureMipLevel(level);
		switch (level) {
			case 1:
				return this.mip1Spans;
			case 2:
				return this.mip2Spans;
			default:
				return this.mip3Spans;
		}
	}

	private byte deriveL4SolidMat(final short targetY) {
		if (targetY == EMPTY_Y) {
			return WebLodMaterials.MAT_NONE;
		}
		if (this.solidMat != null && this.solidY != null) {
			// 4 interior quadrants matching median height (zero allocs)
			return pickMedianMaterial(
				targetY,
				this.solidY[68], this.solidMat[68],
				this.solidY[76], this.solidMat[76],
				this.solidY[196], this.solidMat[196],
				this.solidY[204], this.solidMat[204]
			);
		}
		if (this.mip1SolidMat != null && this.mip1SolidY != null) {
			return pickMedianMaterial(
				targetY,
				this.mip1SolidY[18], this.mip1SolidMat[18],
				this.mip1SolidY[21], this.mip1SolidMat[21],
				this.mip1SolidY[42], this.mip1SolidMat[42],
				this.mip1SolidY[45], this.mip1SolidMat[45]
			);
		}
		if (this.src3x3CellMat4 != null) {
			byte m0 = this.src3x3CellMat4[0];
			byte m1 = this.src3x3CellMat4[1];
			byte m2 = this.src3x3CellMat4[2];
			byte m3 = this.src3x3CellMat4[3];
			if (m0 != WebLodMaterials.MAT_NONE && (m0 == m1 || m0 == m2 || m0 == m3)) return m0;
			if (m1 != WebLodMaterials.MAT_NONE && (m1 == m2 || m1 == m3)) return m1;
			if (m2 != WebLodMaterials.MAT_NONE && m2 == m3) return m2;
			if (m0 != WebLodMaterials.MAT_NONE) return m0;
			if (m1 != WebLodMaterials.MAT_NONE) return m1;
			if (m2 != WebLodMaterials.MAT_NONE) return m2;
			return m3;
		}
		return WebLodMaterials.MAT_NONE;
	}

	private void downsampleMip3ToL4() {
		final short[] srcSY = this.mip3SolidY;
		final int[] srcSCL = this.mip3SolidCL;
		final short[] srcWY = this.mip3WaterY;
		final int[] srcWCL = this.mip3WaterCL;
		final MipSpans srcSp = this.mip3Spans;

		if (srcSp != null
			&& (srcSp.solidBottomY[0] != EMPTY_Y || srcSp.solidBottomY[1] != EMPTY_Y
				|| srcSp.solidBottomY[2] != EMPTY_Y || srcSp.solidBottomY[3] != EMPTY_Y)) {
			final int nOut = runMultiSpanSweep4(
				srcSY, srcSCL, null, srcSp,
				0, 1, 2, 3,
				10, 2, 3, 3
			);
			if (nOut <= 0) {
				this.l4SolidY = EMPTY_Y;
				this.l4SolidCL = 0;
				this.l4SolidMat = WebLodMaterials.MAT_NONE;
				this.l4SolidBottomY = EMPTY_Y;
				this.l4SubSolidY = EMPTY_Y;
				this.l4SubSolidBottomY = EMPTY_Y;
				this.l4SubSolidCL = 0;
			} else {
				final int topIdx = nOut - 1;
				final int topBot = SWEEP_OUT_BOT[topIdx];
				final int topTop = SWEEP_OUT_TOP[topIdx];
				this.l4SolidY = (short) topTop;
				this.l4SolidCL = pickSpanColorLight(topBot, topTop);
				this.l4SolidMat = deriveL4SolidMat(this.l4SolidY);
				this.l4SolidBottomY = topBot <= GROUNDED_SWEEP_Y ? EMPTY_Y : (short) topBot;
				if (nOut >= 2) {
					final int subBot = SWEEP_OUT_BOT[0];
					final int subTop = SWEEP_OUT_TOP[0];
					this.l4SubSolidY = (short) subTop;
					this.l4SubSolidBottomY = subBot <= GROUNDED_SWEEP_Y ? EMPTY_Y : (short) subBot;
					this.l4SubSolidCL = pickSpanColorLight(subBot, subTop);
				} else {
					this.l4SubSolidY = EMPTY_Y;
					this.l4SubSolidBottomY = EMPTY_Y;
					this.l4SubSolidCL = 0;
				}
			}
			if (srcWY != null && srcWCL != null) {
				final long wRaw = merge4WaterLowerMedianRaw(
					srcWY[0], srcWCL[0],
					srcWY[1], srcWCL[1],
					srcWY[2], srcWCL[2],
					srcWY[3], srcWCL[3]
				);
				final short wy = (short) (wRaw >>> 32);
				if (wy != EMPTY_Y && !isWaterBuriedInIntervals(wy, nOut)
					&& !isUnsupportedHighWater(wy, findHighestIntervalTopBelow(wy, nOut))) {
					this.l4WaterY = wy;
					this.l4WaterCL = (int) wRaw;
				} else {
					this.l4WaterY = EMPTY_Y;
					this.l4WaterCL = 0;
				}
			} else {
				this.l4WaterY = EMPTY_Y;
				this.l4WaterCL = 0;
			}
			return;
		}

		this.l4SolidBottomY = EMPTY_Y;
		this.l4SubSolidY = EMPTY_Y;
		this.l4SubSolidBottomY = EMPTY_Y;
		this.l4SubSolidCL = 0;
		// srcDim == 2 => srcCellSize == 8 => sheer-cliff bimodal threshold = 32 (>4:1 slope)
		final long packed = merge4SolidMedian(
			srcSY[0], srcSCL[0],
			srcSY[1], srcSCL[1],
			srcSY[2], srcSCL[2],
			srcSY[3], srcSCL[3],
			32
		);
		this.l4SolidY = (short) (packed >>> 32);
		this.l4SolidCL = (int) packed;
		this.l4SolidMat = deriveL4SolidMat(this.l4SolidY);

		if (srcWY != null && srcWCL != null) {
			final long wPacked = merge4WaterLowerMedian(
				srcWY[0], srcWCL[0],
				srcWY[1], srcWCL[1],
				srcWY[2], srcWCL[2],
				srcWY[3], srcWCL[3],
				this.l4SolidY
			);
			this.l4WaterY = (short) (wPacked >>> 32);
			this.l4WaterCL = (int) wPacked;
		} else {
			this.l4WaterY = EMPTY_Y;
			this.l4WaterCL = 0;
		}
	}

	short[] solidYForMip(final int level) {
		if (level <= 0) {
			if (this.solidY == null) {
				materializeBaseFromL4();
			}
			return this.solidY;
		}
		if (level >= 4) {
			return new short[]{l4SolidY()};
		}
		ensureMipLevel(level);
		switch (level) {
			case 1:
				return this.mip1SolidY;
			case 2:
				return this.mip2SolidY;
			default:
				return this.mip3SolidY;
		}
	}

	int[] solidColorLightForMip(final int level) {
		if (level <= 0) {
			if (this.solidColorLight == null) {
				materializeBaseFromL4();
			}
			return this.solidColorLight;
		}
		if (level >= 4) {
			return new int[]{l4SolidCL()};
		}
		ensureMipLevel(level);
		switch (level) {
			case 1:
				return this.mip1SolidCL;
			case 2:
				return this.mip2SolidCL;
			default:
				return this.mip3SolidCL;
		}
	}

	@Nullable short[] waterYForMip(final int level) {
		if (!this.hasWater) {
			return null;
		}
		if (level <= 0) {
			if (this.waterY == null) {
				materializeBaseFromL4();
			}
			return this.waterY;
		}
		if (level >= 4) {
			short wy = l4WaterY();
			return wy != EMPTY_Y ? new short[]{wy} : null;
		}
		ensureMipLevel(level);
		switch (level) {
			case 1:
				return this.mip1WaterY;
			case 2:
				return this.mip2WaterY;
			default:
				return this.mip3WaterY;
		}
	}

	@Nullable int[] waterColorLightForMip(final int level) {
		if (!this.hasWater) {
			return null;
		}
		if (level <= 0) {
			if (this.waterColorLight == null) {
				materializeBaseFromL4();
			}
			return this.waterColorLight;
		}
		if (level >= 4) {
			return l4WaterY() != EMPTY_Y ? new int[]{l4WaterCL()} : null;
		}
		ensureMipLevel(level);
		switch (level) {
			case 1:
				return this.mip1WaterCL;
			case 2:
				return this.mip2WaterCL;
			default:
				return this.mip3WaterCL;
		}
	}

	// ---- Vertical Majority-Occupancy Multi-Span Interval Sweep (Mip 0 -> 1 -> 2 -> 3 -> L4) ----

	private static int sweepSrcCount;

	private static void collectColSpansForSweep(
		final int colSlot,
		final int idx,
		final short[] srcSY,
		final int[] srcSCL,
		final @Nullable byte[] srcSMat,
		final MipSpans srcSp,
		final int[] evCountOut
	) {
		final short top0 = srcSY[idx];
		if (top0 == EMPTY_Y) {
			return;
		}
		int evN = evCountOut[0];
		int sN = sweepSrcCount;
		final short bot0 = srcSp.solidBottomY[idx];
		final int b0 = (bot0 == EMPTY_Y) ? GROUNDED_SWEEP_Y : Math.min(top0, bot0);
		SWEEP_EVENTS[evN++] = ((b0 + 4096) << 1) | 1;
		SWEEP_EVENTS[evN++] = ((top0 + 4097) << 1);
		if (sN < SWEEP_SRC_TOP.length) {
			SWEEP_SRC_TOP[sN] = top0;
			SWEEP_SRC_BOT[sN] = b0;
			SWEEP_SRC_CL[sN] = srcSCL[idx];
			SWEEP_SRC_MAT[sN] = srcSMat != null ? srcSMat[idx] : WebLodMaterials.MAT_NONE;
			SWEEP_SRC_COL[sN] = (byte) colSlot;
			sN++;
		}
		if (bot0 != EMPTY_Y) {
			final int meta = srcSp.extraSpanMeta[idx];
			final int cnt = MipSpans.metaCount(meta);
			if (cnt > 0) {
				final int off = MipSpans.metaOffset(meta);
				final short[] eTop = srcSp.extraTopY;
				final short[] eBot = srcSp.extraBotY;
				final int[] eCL = srcSp.extraCL;
				final byte[] eMat = srcSp.extraMat;
				for (int k = 0; k < cnt; k++) {
					final int ei = off + k;
					final short et = eTop[ei];
					if (et == EMPTY_Y) {
						continue;
					}
					final short ebRaw = eBot[ei];
					final int eb = (ebRaw == EMPTY_Y) ? GROUNDED_SWEEP_Y : Math.min(et, ebRaw);
					if (evN + 2 <= SWEEP_EVENTS.length) {
						SWEEP_EVENTS[evN++] = ((eb + 4096) << 1) | 1;
						SWEEP_EVENTS[evN++] = ((et + 4097) << 1);
					}
					if (sN < SWEEP_SRC_TOP.length) {
						SWEEP_SRC_TOP[sN] = et;
						SWEEP_SRC_BOT[sN] = eb;
						SWEEP_SRC_CL[sN] = eCL[ei];
						SWEEP_SRC_MAT[sN] = eMat != null ? eMat[ei] : WebLodMaterials.MAT_NONE;
						SWEEP_SRC_COL[sN] = (byte) colSlot;
						sN++;
					}
				}
			}
		}
		evCountOut[0] = evN;
		sweepSrcCount = sN;
	}

	private static final int[] SWEEP_EV_COUNT_SCRATCH = new int[1];

	private static int executeOccupancySweep(final int evCount, final int quorum) {
		int active = 0;
		int curStart = 0;
		boolean open = false;
		int nOut = 0;
		int ei = 0;
		while (ei < evCount) {
			final int yKey = SWEEP_EVENTS[ei] >>> 1;
			int delta = 0;
			while (ei < evCount && (SWEEP_EVENTS[ei] >>> 1) == yKey) {
				delta += ((SWEEP_EVENTS[ei] & 1) != 0) ? 1 : -1;
				ei++;
			}
			final int yVal = yKey - 4096;
			active += delta;
			if (!open && active >= quorum) {
				open = true;
				curStart = yVal;
			} else if (open && active < quorum) {
				open = false;
				if (nOut < SWEEP_OUT_BOT.length) {
					SWEEP_OUT_BOT[nOut] = curStart;
					SWEEP_OUT_TOP[nOut] = yVal - 1;
					nOut++;
				}
			}
		}
		return nOut;
	}

	/**
	 * Runs the Vertical Majority-Occupancy Interval Sweep across 4 child columns ({@code i0..i3}),
	 * writing maximal intervals ascending into {@code SWEEP_OUT_BOT/TOP[0..nOut-1]}.
	 *
	 * @return number of output spans ({@code 0..maxSpans})
	 */
	private static int runMultiSpanSweep4(
		final short[] srcSY,
		final int[] srcSCL,
		final @Nullable byte[] srcSMat,
		final MipSpans srcSp,
		final int i0,
		final int i1,
		final int i2,
		final int i3,
		final int minGap,
		final int maxSpans,
		final int minDetachedThick,
		final int detachedQuorum
	) {
		int validCols = 0;
		if (srcSY[i0] != EMPTY_Y) validCols++;
		if (srcSY[i1] != EMPTY_Y) validCols++;
		if (srcSY[i2] != EMPTY_Y) validCols++;
		if (srcSY[i3] != EMPTY_Y) validCols++;
		if (validCols == 0) {
			sweepSrcCount = 0;
			return 0;
		}

		SWEEP_EV_COUNT_SCRATCH[0] = 0;
		sweepSrcCount = 0;
		collectColSpansForSweep(0, i0, srcSY, srcSCL, srcSMat, srcSp, SWEEP_EV_COUNT_SCRATCH);
		collectColSpansForSweep(1, i1, srcSY, srcSCL, srcSMat, srcSp, SWEEP_EV_COUNT_SCRATCH);
		collectColSpansForSweep(2, i2, srcSY, srcSCL, srcSMat, srcSp, SWEEP_EV_COUNT_SCRATCH);
		collectColSpansForSweep(3, i3, srcSY, srcSCL, srcSMat, srcSp, SWEEP_EV_COUNT_SCRATCH);
		final int evCount = SWEEP_EV_COUNT_SCRATCH[0];
		if (evCount < 2) {
			return 0;
		}

		// Insertion sort SWEEP_EVENTS[0..evCount-1] (typically 6-16 ints -> nanoseconds, 0 allocs)
		for (int i = 1; i < evCount; i++) {
			final int key = SWEEP_EVENTS[i];
			int j = i - 1;
			while (j >= 0 && SWEEP_EVENTS[j] > key) {
				SWEEP_EVENTS[j + 1] = SWEEP_EVENTS[j];
				j--;
			}
			SWEEP_EVENTS[j + 1] = key;
		}

		// Never fall back to quorum=1 when >= 2 child columns exist: prevents isolated single-column
		// floating fragments from inflating into wide floating boxes across Mip 2..L4.
		final int baseQuorum = validCols >= 2 ? 2 : 1;
		int nOut = executeOccupancySweep(evCount, baseQuorum);
		if (nOut <= 0) {
			return 0;
		}

		// Phase 1: Coalesce ONLY narrow sub-resolution gaps (< minGap), smallest gap first.
		while (nOut > 1) {
			int minIdx = 0;
			int minVal = SWEEP_OUT_BOT[1] - SWEEP_OUT_TOP[0] - 1;
			for (int k = 1; k < nOut - 1; k++) {
				int g = SWEEP_OUT_BOT[k + 1] - SWEEP_OUT_TOP[k] - 1;
				if (g < minVal) {
					minVal = g;
					minIdx = k;
				}
			}
			if (minVal >= minGap) {
				break;
			}
			SWEEP_OUT_TOP[minIdx] = SWEEP_OUT_TOP[minIdx + 1];
			for (int k = minIdx + 1; k < nOut - 1; k++) {
				SWEEP_OUT_BOT[k] = SWEEP_OUT_BOT[k + 1];
				SWEEP_OUT_TOP[k] = SWEEP_OUT_TOP[k + 1];
			}
			nOut--;
		}

		// Phase 1.5: Drop sub-resolution thin detached wafers & weakly-supported floating spans at Mip 2..L4
		// while preserving every grounded floor and every thick majority-supported arch/island.
		if (minDetachedThick > 1 || detachedQuorum > baseQuorum) {
			final int reqCols = (validCols >= detachedQuorum) ? detachedQuorum : baseQuorum;
			int write = 0;
			for (int k = 0; k < nOut; k++) {
				final int oBot = SWEEP_OUT_BOT[k];
				final int oTop = SWEEP_OUT_TOP[k];
				if (oBot > GROUNDED_SWEEP_Y) {
					if ((oTop - oBot + 1) < minDetachedThick) {
						continue;
					}
					if (reqCols > baseQuorum) {
						int colMask = 0;
						for (int s = 0; s < sweepSrcCount; s++) {
							if (SWEEP_SRC_TOP[s] >= oBot && SWEEP_SRC_BOT[s] <= oTop) {
								colMask |= (1 << (SWEEP_SRC_COL[s] & 3));
							}
						}
						if (Integer.bitCount(colMask) < reqCols) {
							continue;
						}
					}
				}
				SWEEP_OUT_BOT[write] = oBot;
				SWEEP_OUT_TOP[write] = oTop;
				write++;
			}
			nOut = write;
			if (nOut <= 1) {
				return nOut;
			}
		}

		// Phase 2: If all remaining gaps are genuine wide openings (>= minGap) and we exceed maxSpans,
		// drop the thinnest interior span (preserving top skyline [nOut-1] and valley floor [0])
		// instead of sealing a wide arch opening or burying rivers under arches!
		while (nOut > maxSpans && nOut >= 3) {
			int dropIdx = 1;
			int minThick = SWEEP_OUT_TOP[1] - SWEEP_OUT_BOT[1];
			for (int k = 2; k < nOut - 1; k++) {
				int thick = SWEEP_OUT_TOP[k] - SWEEP_OUT_BOT[k];
				if (thick < minThick) {
					minThick = thick;
					dropIdx = k;
				}
			}
			for (int k = dropIdx; k < nOut - 1; k++) {
				SWEEP_OUT_BOT[k] = SWEEP_OUT_BOT[k + 1];
				SWEEP_OUT_TOP[k] = SWEEP_OUT_TOP[k + 1];
			}
			nOut--;
		}
		return nOut;
	}

	private static int pickSpanColorLight(final int oBot, final int oTop) {
		final int sN = sweepSrcCount;
		int minDist = Integer.MAX_VALUE;
		for (int s = 0; s < sN; s++) {
			if (SWEEP_SRC_TOP[s] >= oBot && SWEEP_SRC_BOT[s] <= oTop) {
				int d = Math.abs(SWEEP_SRC_TOP[s] - oTop);
				if (d < minDist) {
					minDist = d;
				}
			}
		}
		boolean requireOverlap = (minDist != Integer.MAX_VALUE);
		if (!requireOverlap) {
			for (int s = 0; s < sN; s++) {
				int d = Math.abs(SWEEP_SRC_TOP[s] - oTop);
				if (d < minDist) {
					minDist = d;
				}
			}
		}
		final int tol = minDist + 2;
		int rSum = 0, gSum = 0, bSum = 0, cnt = 0, maxBlk = 0, maxSky = 0;
		for (int s = 0; s < sN; s++) {
			if (requireOverlap && (SWEEP_SRC_TOP[s] < oBot || SWEEP_SRC_BOT[s] > oTop)) {
				continue;
			}
			if (Math.abs(SWEEP_SRC_TOP[s] - oTop) <= tol) {
				int cl = SWEEP_SRC_CL[s];
				rSum += (cl >> 16) & 0xFF;
				gSum += (cl >> 8) & 0xFF;
				bSum += cl & 0xFF;
				int bl = (cl >>> 24) & 0xF;
				int sl = (cl >>> 28) & 0xF;
				if (bl > maxBlk) maxBlk = bl;
				if (sl > maxSky) maxSky = sl;
				cnt++;
			}
		}
		if (cnt == 0) {
			return sN > 0 ? SWEEP_SRC_CL[0] : 0;
		}
		return packColorLight(((rSum / cnt) << 16) | ((gSum / cnt) << 8) | (bSum / cnt), maxBlk, maxSky);
	}

	private static byte pickSpanMaterial(final int oBot, final int oTop) {
		final int sN = sweepSrcCount;
		int minDist = Integer.MAX_VALUE;
		for (int s = 0; s < sN; s++) {
			if (SWEEP_SRC_TOP[s] >= oBot && SWEEP_SRC_BOT[s] <= oTop) {
				int d = Math.abs(SWEEP_SRC_TOP[s] - oTop);
				if (d < minDist) {
					minDist = d;
				}
			}
		}
		boolean requireOverlap = (minDist != Integer.MAX_VALUE);
		if (!requireOverlap) {
			for (int s = 0; s < sN; s++) {
				int d = Math.abs(SWEEP_SRC_TOP[s] - oTop);
				if (d < minDist) {
					minDist = d;
				}
			}
		}
		final int tol = minDist + 1;
		int bestScore = Integer.MIN_VALUE;
		byte bestMat = WebLodMaterials.MAT_NONE;
		for (int s = 0; s < sN; s++) {
			if (requireOverlap && (SWEEP_SRC_TOP[s] < oBot || SWEEP_SRC_BOT[s] > oTop)) {
				continue;
			}
			int d = Math.abs(SWEEP_SRC_TOP[s] - oTop);
			if (d > tol) {
				continue;
			}
			byte m = SWEEP_SRC_MAT[s];
			int votes = 1;
			if (m != WebLodMaterials.MAT_NONE) {
				for (int t = 0; t < sN; t++) {
					if (t == s) continue;
					if (requireOverlap && (SWEEP_SRC_TOP[t] < oBot || SWEEP_SRC_BOT[t] > oTop)) continue;
					if (Math.abs(SWEEP_SRC_TOP[t] - oTop) <= tol && SWEEP_SRC_MAT[t] == m) {
						votes++;
					}
				}
			}
			int score = (votes << 10) + (m != WebLodMaterials.MAT_NONE ? 256 : 0) - d;
			if (score > bestScore) {
				bestScore = score;
				bestMat = m;
			}
		}
		return bestMat;
	}

	private static boolean isWaterBuriedInIntervals(final short wy, final int nOut) {
		for (int k = 0; k < nOut; k++) {
			final int b = SWEEP_OUT_BOT[k];
			final int t = SWEEP_OUT_TOP[k];
			if (b <= GROUNDED_SWEEP_Y) {
				if (wy <= t) {
					return true;
				}
			} else if (wy >= b && wy <= t) {
				return true;
			}
		}
		return false;
	}

	private static short findHighestIntervalTopBelow(final short wy, final int nOut) {
		short best = EMPTY_Y;
		for (int k = 0; k < nOut; k++) {
			final int t = SWEEP_OUT_TOP[k];
			if (t < wy && t > best) {
				best = (short) t;
			}
		}
		return best;
	}

	private static boolean isUnsupportedHighWater(final short wy, final short supportTop) {
		return wy > 66 && (supportTop == EMPTY_Y || (wy - supportTop) > 12);
	}

	private static @Nullable MipSpans downsampleMultiSpan2x2(
		final int srcDim,
		final short[] srcSY,
		final int[] srcSCL,
		final @Nullable byte[] srcSMat,
		final @Nullable short[] srcWY,
		final @Nullable int[] srcWCL,
		final MipSpans srcSp,
		final short[] dstSY,
		final int[] dstSCL,
		final @Nullable byte[] dstSMat,
		final @Nullable short[] dstWY,
		final @Nullable int[] dstWCL,
		final @Nullable MipSpans reusableDstSpans,
		final boolean withMat,
		final int minGap,
		final int maxSpans,
		final int minDetachedThick,
		final int detachedQuorum
	) {
		final int dstDim = srcDim >>> 1;
		final int bimodalThresh = Math.max(4, (16 / srcDim) << 2); // >4:1 sheer cliff threshold scaled by cell size
		final int dstCells = dstDim * dstDim;
		final boolean doMat = srcSMat != null && dstSMat != null;
		final boolean doWater = srcWY != null && srcWCL != null && dstWY != null && dstWCL != null;
		final short[] srcBot = srcSp.solidBottomY;

		MipSpans dstSp = reusableDstSpans;
		if (dstSp != null && dstSp.solidBottomY.length == dstCells) {
			dstSp.reset(withMat);
		} else {
			dstSp = new MipSpans(dstCells, withMat);
		}
		boolean anyOutOverhang = false;

		for (int dz = 0; dz < dstDim; dz++) {
			final int sz0 = (dz << 1) * srcDim;
			final int sz1 = sz0 + srcDim;
			final int dstRow = dz * dstDim;
			for (int dx = 0; dx < dstDim; dx++) {
				final int sx0 = dx << 1;
				final int i0 = sz0 + sx0;
				final int i1 = i0 + 1;
				final int i2 = sz1 + sx0;
				final int i3 = i2 + 1;
				final int dstIdx = dstRow + dx;

				// Fast path when all 4 child columns are grounded single-spans
				if (srcBot[i0] == EMPTY_Y && srcBot[i1] == EMPTY_Y && srcBot[i2] == EMPTY_Y && srcBot[i3] == EMPTY_Y) {
					final long packed = merge4SolidMedian(
						srcSY[i0], srcSCL[i0],
						srcSY[i1], srcSCL[i1],
						srcSY[i2], srcSCL[i2],
						srcSY[i3], srcSCL[i3],
						bimodalThresh
					);
					final short outY = (short) (packed >>> 32);
					dstSY[dstIdx] = outY;
					dstSCL[dstIdx] = (int) packed;
					if (doMat) {
						dstSMat[dstIdx] = outY == EMPTY_Y
							? WebLodMaterials.MAT_NONE
							: pickMedianMaterial(
								outY,
								srcSY[i0], srcSMat[i0],
								srcSY[i1], srcSMat[i1],
								srcSY[i2], srcSMat[i2],
								srcSY[i3], srcSMat[i3]
							);
					}
					if (doWater) {
						final short w0 = srcWY[i0];
						final short w1 = srcWY[i1];
						final short w2 = srcWY[i2];
						final short w3 = srcWY[i3];
						if (w0 == EMPTY_Y && w1 == EMPTY_Y && w2 == EMPTY_Y && w3 == EMPTY_Y) {
							dstWY[dstIdx] = EMPTY_Y;
							dstWCL[dstIdx] = 0;
						} else {
							final long wPacked = merge4WaterLowerMedian(
								w0, srcWCL[i0],
								w1, srcWCL[i1],
								w2, srcWCL[i2],
								w3, srcWCL[i3],
								outY
							);
							dstWY[dstIdx] = (short) (wPacked >>> 32);
							dstWCL[dstIdx] = (int) wPacked;
						}
					}
					continue;
				}

				final int nOut = runMultiSpanSweep4(srcSY, srcSCL, srcSMat, srcSp, i0, i1, i2, i3, minGap, maxSpans, minDetachedThick, detachedQuorum);
				if (nOut <= 0) {
					dstSY[dstIdx] = EMPTY_Y;
					dstSCL[dstIdx] = 0;
					if (doMat) {
						dstSMat[dstIdx] = WebLodMaterials.MAT_NONE;
					}
				} else {
					final int topIdx = nOut - 1;
					final int topBot = SWEEP_OUT_BOT[topIdx];
					final int topTop = SWEEP_OUT_TOP[topIdx];
					dstSY[dstIdx] = (short) topTop;
					dstSCL[dstIdx] = pickSpanColorLight(topBot, topTop);
					if (doMat) {
						dstSMat[dstIdx] = pickSpanMaterial(topBot, topTop);
					}
					if (topBot > GROUNDED_SWEEP_Y) {
						anyOutOverhang = true;
						dstSp.solidBottomY[dstIdx] = (short) topBot;
						if (nOut > 1) {
							final int startOff = dstSp.extraSpanCount;
							for (int k = nOut - 2; k >= 0; k--) {
								final int oBot = SWEEP_OUT_BOT[k];
								final int oTop = SWEEP_OUT_TOP[k];
								final short botShort = oBot <= GROUNDED_SWEEP_Y ? EMPTY_Y : (short) oBot;
								final int cl = pickSpanColorLight(oBot, oTop);
								final byte mat = withMat ? pickSpanMaterial(oBot, oTop) : WebLodMaterials.MAT_NONE;
								dstSp.appendExtraSpan((short) oTop, botShort, cl, mat);
							}
							dstSp.setExtraSpanRange(dstIdx, startOff, nOut - 1);
						}
					}
				}

				if (doWater) {
					final short w0 = srcWY[i0];
					final short w1 = srcWY[i1];
					final short w2 = srcWY[i2];
					final short w3 = srcWY[i3];
					if (w0 == EMPTY_Y && w1 == EMPTY_Y && w2 == EMPTY_Y && w3 == EMPTY_Y) {
						dstWY[dstIdx] = EMPTY_Y;
						dstWCL[dstIdx] = 0;
					} else {
						final long wRaw = merge4WaterLowerMedianRaw(
							w0, srcWCL[i0],
							w1, srcWCL[i1],
							w2, srcWCL[i2],
							w3, srcWCL[i3]
						);
						final short wy = (short) (wRaw >>> 32);
						if (wy != EMPTY_Y && !isWaterBuriedInIntervals(wy, nOut)
							&& !isUnsupportedHighWater(wy, findHighestIntervalTopBelow(wy, nOut))) {
							dstWY[dstIdx] = wy;
							dstWCL[dstIdx] = (int) wRaw;
						} else {
							dstWY[dstIdx] = EMPTY_Y;
							dstWCL[dstIdx] = 0;
						}
					}
				}
			}
		}

		return anyOutOverhang ? dstSp : null;
	}

	/**
	 * Spike-immune zero-allocation 2x2 solid cell merger.
	 *
	 * <p>Uses a primitive sorting network to compute the median height of valid sub-cells and averages
	 * color/light strictly from sub-cells close to the median height, preventing isolated 1-column
	 * pillars or spikes from bloating into wide towers across Mip 1..4 while preventing bimodal cliff
	 * edges ({@code |high - low| > 4}) from synthesizing phantom mid-air slabs.
	 *
	 * @return packed {@code ((long) outY << 32) | (outCL & 0xFFFFFFFFL)}
	 */
	static long merge4SolidMedian(
		final short s0, final int c0,
		final short s1, final int c1,
		final short s2, final int c2,
		final short s3, final int c3
	) {
		return merge4SolidMedian(s0, c0, s1, c1, s2, c2, s3, c3, 4);
	}

	static long merge4SolidMedian(
		final short s0, final int c0,
		final short s1, final int c1,
		final short s2, final int c2,
		final short s3, final int c3,
		final int bimodalThresh
	) {
		int vy0 = 0, vc0 = 0;
		int vy1 = 0, vc1 = 0;
		int vy2 = 0, vc2 = 0;
		int vy3 = 0, vc3 = 0;
		int n = 0;

		if (s0 != EMPTY_Y) { vy0 = s0; vc0 = c0; n = 1; }
		if (s1 != EMPTY_Y) {
			if (n == 0) { vy0 = s1; vc0 = c1; } else { vy1 = s1; vc1 = c1; }
			n++;
		}
		if (s2 != EMPTY_Y) {
			if (n == 0) { vy0 = s2; vc0 = c2; }
			else if (n == 1) { vy1 = s2; vc1 = c2; }
			else { vy2 = s2; vc2 = c2; }
			n++;
		}
		if (s3 != EMPTY_Y) {
			if (n == 0) { vy0 = s3; vc0 = c3; }
			else if (n == 1) { vy1 = s3; vc1 = c3; }
			else if (n == 2) { vy2 = s3; vc2 = c3; }
			else { vy3 = s3; vc3 = c3; }
			n++;
		}

		if (n == 0) {
			return ((long) EMPTY_Y) << 32;
		}
		if (n == 1) {
			return (((long) (short) vy0) << 32) | (vc0 & 0xFFFFFFFFL);
		}
		if (n == 2) {
			if (Math.abs(vy1 - vy0) > bimodalThresh) {
				// Bimodal sheer cliff split: snap to lower cell instead of phantom mid-air average
				if (vy0 <= vy1) {
					return (((long) (short) vy0) << 32) | (vc0 & 0xFFFFFFFFL);
				}
				return (((long) (short) vy1) << 32) | (vc1 & 0xFFFFFFFFL);
			}
			int outY = (vy0 + vy1) >> 1;
			int r = (((vc0 >> 16) & 0xFF) + ((vc1 >> 16) & 0xFF)) >> 1;
			int g = (((vc0 >> 8) & 0xFF) + ((vc1 >> 8) & 0xFF)) >> 1;
			int b = ((vc0 & 0xFF) + (vc1 & 0xFF)) >> 1;
			int blk = Math.max((vc0 >>> 24) & 0xF, (vc1 >>> 24) & 0xF);
			int sky = Math.max((vc0 >>> 28) & 0xF, (vc1 >>> 28) & 0xF);
			int cl = packColorLight((r << 16) | (g << 8) | b, blk, sky);
			return (((long) (short) outY) << 32) | (cl & 0xFFFFFFFFL);
		}

		int outY;
		int colorTol;
		if (n == 3) {
			if (vy0 > vy1) { int ty = vy0; vy0 = vy1; vy1 = ty; int tc = vc0; vc0 = vc1; vc1 = tc; }
			if (vy1 > vy2) { int ty = vy1; vy1 = vy2; vy2 = ty; int tc = vc1; vc1 = vc2; vc2 = tc; }
			if (vy0 > vy1) { int ty = vy0; vy0 = vy1; vy1 = ty; int tc = vc0; vc0 = vc1; vc1 = tc; }
			outY = vy1;
			colorTol = 2;
		} else {
			if (vy0 > vy1) { int ty = vy0; vy0 = vy1; vy1 = ty; int tc = vc0; vc0 = vc1; vc1 = tc; }
			if (vy2 > vy3) { int ty = vy2; vy2 = vy3; vy3 = ty; int tc = vc2; vc2 = vc3; vc3 = tc; }
			if (vy0 > vy2) { int ty = vy0; vy0 = vy2; vy2 = ty; int tc = vc0; vc0 = vc2; vc2 = tc; }
			if (vy1 > vy3) { int ty = vy1; vy1 = vy3; vy3 = ty; int tc = vc1; vc1 = vc3; vc3 = tc; }
			if (vy1 > vy2) { int ty = vy1; vy1 = vy2; vy2 = ty; int tc = vc1; vc1 = vc2; vc2 = tc; }
			if (vy2 - vy1 > bimodalThresh) {
				// Bimodal sheer cliff edge: pick lower-median instead of phantom mid-air (vy1 + vy2) / 2
				outY = vy1;
				colorTol = 2;
			} else {
				outY = (vy1 + vy2) >> 1;
				colorTol = Math.max(2, (vy2 - vy1 + 1) >> 1);
			}
		}

		int rSum = 0;
		int gSum = 0;
		int bSum = 0;
		int cCount = 0;
		int maxSky = 0;
		int maxBlock = 0;

		if (Math.abs(vy0 - outY) <= colorTol) {
			rSum += (vc0 >> 16) & 0xFF;
			gSum += (vc0 >> 8) & 0xFF;
			bSum += vc0 & 0xFF;
			int bl = (vc0 >>> 24) & 0xF;
			int sl = (vc0 >>> 28) & 0xF;
			if (bl > maxBlock) maxBlock = bl;
			if (sl > maxSky) maxSky = sl;
			cCount++;
		}
		if (Math.abs(vy1 - outY) <= colorTol) {
			rSum += (vc1 >> 16) & 0xFF;
			gSum += (vc1 >> 8) & 0xFF;
			bSum += vc1 & 0xFF;
			int bl = (vc1 >>> 24) & 0xF;
			int sl = (vc1 >>> 28) & 0xF;
			if (bl > maxBlock) maxBlock = bl;
			if (sl > maxSky) maxSky = sl;
			cCount++;
		}
		if (Math.abs(vy2 - outY) <= colorTol) {
			rSum += (vc2 >> 16) & 0xFF;
			gSum += (vc2 >> 8) & 0xFF;
			bSum += vc2 & 0xFF;
			int bl = (vc2 >>> 24) & 0xF;
			int sl = (vc2 >>> 28) & 0xF;
			if (bl > maxBlock) maxBlock = bl;
			if (sl > maxSky) maxSky = sl;
			cCount++;
		}
		if (n == 4 && Math.abs(vy3 - outY) <= colorTol) {
			rSum += (vc3 >> 16) & 0xFF;
			gSum += (vc3 >> 8) & 0xFF;
			bSum += vc3 & 0xFF;
			int bl = (vc3 >>> 24) & 0xF;
			int sl = (vc3 >>> 28) & 0xF;
			if (bl > maxBlock) maxBlock = bl;
			if (sl > maxSky) maxSky = sl;
			cCount++;
		}

		int avgRgb = cCount > 0
			? (((rSum / cCount) << 16) | ((gSum / cCount) << 8) | (bSum / cCount))
			: (vc1 & 0xFFFFFF);
		int outCL = packColorLight(avgRgb, maxBlock, maxSky);
		return (((long) (short) outY) << 32) | (outCL & 0xFFFFFFFFL);
	}

	private static byte pickMedianMaterial(
		final short outY,
		final short y0, final byte m0,
		final short y1, final byte m1,
		final short y2, final byte m2,
		final short y3, final byte m3
	) {
		final int d0 = y0 != EMPTY_Y ? Math.abs(y0 - outY) : 100000;
		final int d1 = y1 != EMPTY_Y ? Math.abs(y1 - outY) : 100000;
		final int d2 = y2 != EMPTY_Y ? Math.abs(y2 - outY) : 100000;
		final int d3 = y3 != EMPTY_Y ? Math.abs(y3 - outY) : 100000;
		int minD = d0;
		if (d1 < minD) minD = d1;
		if (d2 < minD) minD = d2;
		if (d3 < minD) minD = d3;
		if (minD >= 100000) {
			return WebLodMaterials.MAT_NONE;
		}
		final int tol = minD + 1;

		int bestScore = Integer.MIN_VALUE;
		byte bestMat = WebLodMaterials.MAT_NONE;
		if (d0 <= tol) {
			int votes = 1;
			if (m0 != WebLodMaterials.MAT_NONE) {
				if (d1 <= tol && m1 == m0) votes++;
				if (d2 <= tol && m2 == m0) votes++;
				if (d3 <= tol && m3 == m0) votes++;
			}
			int score = (votes << 10) + (m0 != WebLodMaterials.MAT_NONE ? 256 : 0) - d0;
			if (score > bestScore) { bestScore = score; bestMat = m0; }
		}
		if (d1 <= tol) {
			int votes = 1;
			if (m1 != WebLodMaterials.MAT_NONE) {
				if (d0 <= tol && m0 == m1) votes++;
				if (d2 <= tol && m2 == m1) votes++;
				if (d3 <= tol && m3 == m1) votes++;
			}
			int score = (votes << 10) + (m1 != WebLodMaterials.MAT_NONE ? 256 : 0) - d1;
			if (score > bestScore) { bestScore = score; bestMat = m1; }
		}
		if (d2 <= tol) {
			int votes = 1;
			if (m2 != WebLodMaterials.MAT_NONE) {
				if (d0 <= tol && m0 == m2) votes++;
				if (d1 <= tol && m1 == m2) votes++;
				if (d3 <= tol && m3 == m2) votes++;
			}
			int score = (votes << 10) + (m2 != WebLodMaterials.MAT_NONE ? 256 : 0) - d2;
			if (score > bestScore) { bestScore = score; bestMat = m2; }
		}
		if (d3 <= tol) {
			int votes = 1;
			if (m3 != WebLodMaterials.MAT_NONE) {
				if (d0 <= tol && m0 == m3) votes++;
				if (d1 <= tol && m1 == m3) votes++;
				if (d2 <= tol && m2 == m3) votes++;
			}
			int score = (votes << 10) + (m3 != WebLodMaterials.MAT_NONE ? 256 : 0) - d3;
			if (score > bestScore) { bestScore = score; bestMat = m3; }
		}
		return bestMat;
	}

	/**
	 * Computes lower-median water surface across 4 child cells without solid-burial filtering so
	 * multi-span callers can preserve open rivers/oceans underneath mountain arches.
	 */
	private static long merge4WaterLowerMedianRaw(
		final short w0, final int c0,
		final short w1, final int c1,
		final short w2, final int c2,
		final short w3, final int c3
	) {
		int vy0 = 0, vc0 = 0;
		int vy1 = 0, vc1 = 0;
		int vy2 = 0, vc2 = 0;
		int vy3 = 0, vc3 = 0;
		int n = 0;

		if (w0 != EMPTY_Y) { vy0 = w0; vc0 = c0; n = 1; }
		if (w1 != EMPTY_Y) {
			if (n == 0) { vy0 = w1; vc0 = c1; } else { vy1 = w1; vc1 = c1; }
			n++;
		}
		if (w2 != EMPTY_Y) {
			if (n == 0) { vy0 = w2; vc0 = c2; }
			else if (n == 1) { vy1 = w2; vc1 = c2; }
			else { vy2 = w2; vc2 = c2; }
			n++;
		}
		if (w3 != EMPTY_Y) {
			if (n == 0) { vy0 = w3; vc0 = c3; }
			else if (n == 1) { vy1 = w3; vc1 = c3; }
			else if (n == 2) { vy2 = w3; vc2 = c3; }
			else { vy3 = w3; vc3 = c3; }
			n++;
		}

		// Drop isolated 1-cell springs/waterfalls so they never bloat across Mip 1..4
		if (n < 2) {
			return ((long) EMPTY_Y) << 32;
		}

		int outWY;
		if (n == 2) {
			if (vy0 > vy1) { int ty = vy0; vy0 = vy1; vy1 = ty; int tc = vc0; vc0 = vc1; vc1 = tc; }
			outWY = (vy1 - vy0 <= 2) ? ((vy0 + vy1) >> 1) : vy0;
		} else if (n == 3) {
			if (vy0 > vy1) { int ty = vy0; vy0 = vy1; vy1 = ty; int tc = vc0; vc0 = vc1; vc1 = tc; }
			if (vy1 > vy2) { int ty = vy1; vy1 = vy2; vy2 = ty; int tc = vc1; vc1 = vc2; vc2 = tc; }
			if (vy0 > vy1) { int ty = vy0; vy0 = vy1; vy1 = ty; int tc = vc0; vc0 = vc1; vc1 = tc; }
			outWY = vy1;
		} else {
			if (vy0 > vy1) { int ty = vy0; vy0 = vy1; vy1 = ty; int tc = vc0; vc0 = vc1; vc1 = tc; }
			if (vy2 > vy3) { int ty = vy2; vy2 = vy3; vy3 = ty; int tc = vc2; vc2 = vc3; vc3 = tc; }
			if (vy0 > vy2) { int ty = vy0; vy0 = vy2; vy2 = ty; int tc = vc0; vc0 = vc2; vc2 = tc; }
			if (vy1 > vy3) { int ty = vy1; vy1 = vy3; vy3 = ty; int tc = vc1; vc1 = vc3; vc3 = tc; }
			if (vy1 > vy2) { int ty = vy1; vy1 = vy2; vy2 = ty; int tc = vc1; vc1 = vc2; vc2 = tc; }
			outWY = (vy2 - vy1 <= 2) ? ((vy1 + vy2) >> 1) : vy1;
		}

		int wr = 0, wg = 0, wb = 0, wCount = 0, wSky = 0, wBlk = 0;
		if (Math.abs(vy0 - outWY) <= 2) {
			wr += (vc0 >> 16) & 0xFF; wg += (vc0 >> 8) & 0xFF; wb += vc0 & 0xFF;
			int bl = (vc0 >>> 24) & 0xF; int sl = (vc0 >>> 28) & 0xF;
			if (bl > wBlk) wBlk = bl; if (sl > wSky) wSky = sl;
			wCount++;
		}
		if (Math.abs(vy1 - outWY) <= 2) {
			wr += (vc1 >> 16) & 0xFF; wg += (vc1 >> 8) & 0xFF; wb += vc1 & 0xFF;
			int bl = (vc1 >>> 24) & 0xF; int sl = (vc1 >>> 28) & 0xF;
			if (bl > wBlk) wBlk = bl; if (sl > wSky) wSky = sl;
			wCount++;
		}
		if (n >= 3 && Math.abs(vy2 - outWY) <= 2) {
			wr += (vc2 >> 16) & 0xFF; wg += (vc2 >> 8) & 0xFF; wb += vc2 & 0xFF;
			int bl = (vc2 >>> 24) & 0xF; int sl = (vc2 >>> 28) & 0xF;
			if (bl > wBlk) wBlk = bl; if (sl > wSky) wSky = sl;
			wCount++;
		}
		if (n == 4 && Math.abs(vy3 - outWY) <= 2) {
			wr += (vc3 >> 16) & 0xFF; wg += (vc3 >> 8) & 0xFF; wb += vc3 & 0xFF;
			int bl = (vc3 >>> 24) & 0xF; int sl = (vc3 >>> 28) & 0xF;
			if (bl > wBlk) wBlk = bl; if (sl > wSky) wSky = sl;
			wCount++;
		}
		int avgWRgb = wCount > 0
			? (((wr / wCount) << 16) | ((wg / wCount) << 8) | (wb / wCount))
			: (vc0 & 0xFFFFFF);
		int outCL = packColorLight(avgWRgb, wBlk, wSky);
		return (((long) (short) outWY) << 32) | (outCL & 0xFFFFFFFFL);
	}

	/**
	 * Spike-immune zero-allocation 2x2 water merger for Mip 1..4 downsampling.
	 *
	 * <p>Requires at least 2 valid water sub-cells ({@code n >= 2}), picks the lower-median water
	 * surface (never {@code wMaxY}), and drops water whenever {@code outWY <= mergedSolid}. This
	 * preserves oceans, rivers, and lakes at exact sea/river level while completely preventing
	 * isolated 1-block mountain cliff springs or waterfalls from bloating into wide water towers.
	 *
	 * @return packed {@code ((long) outWY << 32) | (outWCL & 0xFFFFFFFFL)}
	 */
	static long merge4WaterLowerMedian(
		final short w0, final int c0,
		final short w1, final int c1,
		final short w2, final int c2,
		final short w3, final int c3,
		final short mergedSolid
	) {
		final long raw = merge4WaterLowerMedianRaw(w0, c0, w1, c1, w2, c2, w3, c3);
		final short outWY = (short) (raw >>> 32);
		if (outWY == EMPTY_Y
			|| (mergedSolid != EMPTY_Y && outWY <= mergedSolid)
			|| isUnsupportedHighWater(outWY, mergedSolid)) {
			return ((long) EMPTY_Y) << 32;
		}
		return raw;
	}

	/**
	 * Downsamples an {@code srcDim x srcDim} grid into {@code (srcDim/2) x (srcDim/2)} with zero
	 * allocations using spike-immune median height and median-band color/material averaging.
	 */
	private static void downsample2x2(
		final int srcDim,
		final short[] srcSY,
		final int[] srcSCL,
		final @Nullable byte[] srcSMat,
		final @Nullable short[] srcWY,
		final @Nullable int[] srcWCL,
		final short[] dstSY,
		final int[] dstSCL,
		final @Nullable byte[] dstSMat,
		final @Nullable short[] dstWY,
		final @Nullable int[] dstWCL
	) {
		final int dstDim = srcDim >>> 1;
		final int bimodalThresh = Math.max(4, (16 / srcDim) << 2);
		final boolean doMat = srcSMat != null && dstSMat != null;
		final boolean doWater = srcWY != null && srcWCL != null && dstWY != null && dstWCL != null;

		for (int dz = 0; dz < dstDim; dz++) {
			final int sz0 = (dz << 1) * srcDim;
			final int sz1 = sz0 + srcDim;
			final int dstRow = dz * dstDim;
			for (int dx = 0; dx < dstDim; dx++) {
				final int sx0 = dx << 1;
				final int i0 = sz0 + sx0;
				final int i1 = i0 + 1;
				final int i2 = sz1 + sx0;
				final int i3 = i2 + 1;

				final int dstIdx = dstRow + dx;
				final long packed = merge4SolidMedian(
					srcSY[i0], srcSCL[i0],
					srcSY[i1], srcSCL[i1],
					srcSY[i2], srcSCL[i2],
					srcSY[i3], srcSCL[i3],
					bimodalThresh
				);
				final short outY = (short) (packed >>> 32);
				dstSY[dstIdx] = outY;
				dstSCL[dstIdx] = (int) packed;

				if (doMat) {
					dstSMat[dstIdx] = outY == EMPTY_Y
						? WebLodMaterials.MAT_NONE
						: pickMedianMaterial(
							outY,
							srcSY[i0], srcSMat[i0],
							srcSY[i1], srcSMat[i1],
							srcSY[i2], srcSMat[i2],
							srcSY[i3], srcSMat[i3]
						);
				}

				if (doWater) {
					final short w0 = srcWY[i0];
					final short w1 = srcWY[i1];
					final short w2 = srcWY[i2];
					final short w3 = srcWY[i3];
					if (w0 == EMPTY_Y && w1 == EMPTY_Y && w2 == EMPTY_Y && w3 == EMPTY_Y) {
						dstWY[dstIdx] = EMPTY_Y;
						dstWCL[dstIdx] = 0;
					} else {
						final long wPacked = merge4WaterLowerMedian(
							w0, srcWCL[i0],
							w1, srcWCL[i1],
							w2, srcWCL[i2],
							w3, srcWCL[i3],
							outY
						);
						dstWY[dstIdx] = (short) (wPacked >>> 32);
						dstWCL[dstIdx] = (int) wPacked;
					}
				}
			}
		}
	}
}
