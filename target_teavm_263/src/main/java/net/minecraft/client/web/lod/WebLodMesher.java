package net.minecraft.client.web.lod;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.web.shaderpack.ShaderBlockIds;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Greedy-merged LOD region mesher (4x4 chunks = 64x64 blocks per region) producing exact
 * 28-byte {@code DefaultVertexFormat.BLOCK} vertex buffers for {@code RenderPipelines.SOLID_TERRAIN}
 * and {@code RenderPipelines.TRANSLUCENT_TERRAIN}.
 *
 * <p>Features:
 * <ul>
 *   <li>4 detail rings (Mip 0: 1x1, Mip 1: 2x2, Mip 2: 4x4, Mip 3: 8x8 blocks/cell)</li>
 *   <li>2D greedy rectangle merging on solid and water top surfaces</li>
 *   <li>Cross-region neighbor lookup + horizontally merged N/S/E/W cliff skirts</li>
 *   <li>Exact Minecraft directional shading (Top 1.0, N/S 0.8, E/W 0.6) + cliff-face tone shift</li>
 *   <li>Water depth seabed darkening + translucent depth-tinted water surface at {@code y + 0.88}</li>
 *   <li>Zero steady-state heap churn (reusable scratch grids &amp; vertex staging arrays)</li>
 * </ul>
 */
final class WebLodMesher {
	static final int REGION_SHIFT = 2; // 4x4 chunks per render region
	static final int REGION_CHUNKS = 1 << REGION_SHIFT; // 4
	static final int REGION_BLOCKS = REGION_CHUNKS << 4; // 64
	static final int MACRO_REGION_SHIFT = 4; // 16x16 chunks per far L4 macro-region
	static final int MACRO_REGION_CHUNKS = 1 << MACRO_REGION_SHIFT; // 16
	static final int MACRO_REGION_BLOCKS = MACRO_REGION_CHUNKS << 4; // 256
	static final int VERTEX_INTS = 7; // 28 bytes (DefaultVertexFormat.BLOCK)
	static final int VERTEX_BYTES = VERTEX_INTS * 4;
	static final int QUAD_BYTES = VERTEX_BYTES * 4; // 112 bytes/quad (exact 16B & 28B multiple)
	static final int OPAQUE_SLAB_QUADS_DESKTOP = 37_449; // ~4.0 MB (4,194,288 B)
	static final int OPAQUE_SLAB_QUADS_LOW_END = 18_724; // ~2.0 MB (2,097,088 B)
	static final int WATER_SLAB_QUADS_DESKTOP = 9_362;   // ~1.0 MB (1,048,544 B)
	static final int WATER_SLAB_QUADS_LOW_END = 4_681;   // ~512 KB (524,272 B)

	private static final short EMPTY_Y = WebLodChunkData.EMPTY_Y;
	private static final short VANILLA_SKIP_Y = (short) (WebLodChunkData.EMPTY_Y + 1);
	private static final short WATER_SKIP_Y = VANILLA_SKIP_Y;

	private static final int SHADE_TOP = 256;    // 1.00
	private static final int SHADE_NS = 205;     // 0.80
	private static final int SHADE_EW = 154;     // 0.60
	private static final int SHADE_BOTTOM = 128; // 0.50

	// ShaderBlockIds UV2.x bits 8..10 face normal tags (ONLY packed when ShaderBlockIds.active == true!)
	static final int SHADER_FACE_DOWN = 1 << 8;
	static final int SHADER_FACE_UP = 2 << 8;
	static final int SHADER_FACE_NORTH = 3 << 8;
	static final int SHADER_FACE_SOUTH = 4 << 8;
	static final int SHADER_FACE_WEST = 5 << 8;
	static final int SHADER_FACE_EAST = 6 << 8;

	private static final float WATER_SURFACE_OFFSET = 0.88F;
	private static final float BORDER_SINK_Y = 0.16F;
	static final int EDGE_SKIRT_DEPTH_DRY = 3;
	static final int VANILLA_BORDER_SKIRT_DEPTH_DRY = 8;
	static final int VANILLA_BORDER_SKIRT_DEPTH_WATER = 4;
	private static final int REGION_BOUNDS_SKIRT_PAD = 4;
	private static final int DEEP_SEABED_COALESCE_DEPTH = 6;
	private static final int DEEP_SEABED_RELAXED_COALESCE_DEPTH = 8;
	private static final int DEEP_OCEAN_WATER_4X4_MIN_DEPTH = 4;
	private static final BlockPos.MutableBlockPos SKIP_CHECK_POS = new BlockPos.MutableBlockPos();
	private static final Supplier<String> LABEL_LOD_SOLID = () -> "WebLOD Solid";
	private static final Supplier<String> LABEL_LOD_WATER = () -> "WebLOD Water";
	static final int ATLAS_RING_EXTRA_DESKTOP = 16;
	static final int ATLAS_RING_EXTRA_LOW_END = 8;
	static final int MAX_ATLAS_CLIFF_TILES_DESKTOP = 14;
	static final int MAX_ATLAS_CLIFF_TILES_LOW_END = 8;
	static final int MAX_ATLAS_CLIFF_TILES = MAX_ATLAS_CLIFF_TILES_DESKTOP;
	static final int CLIFF_TIER1_TILES_DESKTOP = 6;
	static final int CLIFF_TIER1_TILES_LOW_END = 4;
	static final int CLIFF_TIER2_TILES_DESKTOP = 8;
	static final int CLIFF_TIER2_TILES_LOW_END = 4;
	static final int CLIFF_TIER3_ASPECT_DESKTOP = 3;
	static final int CLIFF_TIER3_ASPECT_LOW_END = 4;
	static final float GRAIN_UV_SCALE = 16.0F / WebLodRenderer.GRAIN_TEX_SIZE; // 16 texels per Minecraft block

	// Reusable scratch grids for up to 64x64 + 1-cell border halo (= 66x66)
	private static final int MAX_DIM = REGION_BLOCKS; // 64
	private static final int MAX_PAD = MAX_DIM + 2;   // 66
	private static final int MAX_PAD_CELLS = MAX_PAD * MAX_PAD;
	private static final int MAX_CELLS = MAX_DIM * MAX_DIM;

	private final short[] padSolidY = new short[MAX_PAD_CELLS];
	private final short[] padWaterY = new short[MAX_PAD_CELLS];
	private final short[] padSolidBottomY = new short[MAX_PAD_CELLS];
	private final int[] padExtraSpanMeta = new int[MAX_PAD_CELLS]; // 0 = none, else (offset << 4) | count (1..5)
	private final byte[] padGapExposedMask = new byte[MAX_PAD_CELLS]; // bit g = gap below span g is exposed
	private int[] gapBfsQueue = new int[MAX_PAD_CELLS * 2]; // packed (pIdx << 3) | gapIdx
	private short[] regExtraTopY = new short[4096];
	private short[] regExtraBotY = new short[4096];
	private int[] regExtraCL = new int[4096];
	private byte[] regExtraMat = new byte[4096];
	private int regExtraSpanCount;
	private boolean regionHasOverhangs;
	private final int[] solidCL = new int[MAX_CELLS];
	private final int[] solidTopRgb = new int[MAX_CELLS];
	private final int[] solidMergeKey = new int[MAX_CELLS];
	private final byte[] solidMatGrid = new byte[MAX_CELLS];
	private final byte[] solidWaterDepth = new byte[MAX_CELLS];
	private final int[] waterCL = new int[MAX_CELLS];
	private final byte[] waterAlpha = new byte[MAX_CELLS];
	private final boolean[] borderCell = new boolean[MAX_CELLS];
	// Greedy tops sweep in row order. Only a rectangle's first column needs a marker:
	// a later row jumps straight to its exclusive end X. A clear run on this row is
	// also clear of earlier rectangles on all subsequent rows. Pack end Z and X
	// in two bytes (each at most MAX_DIM), and skip markers for single-row quads.
	private final int[] activeSpans = new int[MAX_DIM];

	// Reusable growable vertex staging arrays (int32 = 4 bytes; package-private for self-tests)
	int[] opaqueInts = new int[16384];
	int opaqueIntCount;
	int[] waterInts = new int[4096];
	int waterIntCount;
	private boolean activeShaderTagged;
	private int activeWaterBlockBits;
	private @Nullable ByteBuffer uploadScratch;
	private @Nullable IntBuffer uploadIntScratch;
	private @Nullable LodVertexArena opaqueArena;
	private @Nullable LodVertexArena waterArena;
	private final int[] arenaOutStartQuad = new int[1];

	LodVertexArena opaqueArena() {
		LodVertexArena a = this.opaqueArena;
		if (a == null) {
			boolean lowEnd = WebLodEngine.isLowEndDevice();
			a = new LodVertexArena(LABEL_LOD_SOLID, lowEnd ? OPAQUE_SLAB_QUADS_LOW_END : OPAQUE_SLAB_QUADS_DESKTOP);
			this.opaqueArena = a;
		}
		return a;
	}

	LodVertexArena waterArena() {
		LodVertexArena a = this.waterArena;
		if (a == null) {
			boolean lowEnd = WebLodEngine.isLowEndDevice();
			a = new LodVertexArena(LABEL_LOD_WATER, lowEnd ? WATER_SLAB_QUADS_LOW_END : WATER_SLAB_QUADS_DESKTOP);
			this.waterArena = a;
		}
		return a;
	}

	void closeArena() {
		if (this.opaqueArena != null) {
			this.opaqueArena.close();
			this.opaqueArena = null;
		}
		if (this.waterArena != null) {
			this.waterArena.close();
			this.waterArena = null;
		}
	}

	static long regionKey(final int cx, final int cz) {
		return ChunkPos.pack(cx >> REGION_SHIFT, cz >> REGION_SHIFT);
	}

	static long macroRegionKey(final int cx, final int cz) {
		return ChunkPos.pack(cx >> MACRO_REGION_SHIFT, cz >> MACRO_REGION_SHIFT);
	}

	static int desiredMipForDistance(final int chebyshevChunks, final int currentMip) {
		return desiredMipForDistance(chebyshevChunks, currentMip, false);
	}

	static int desiredMipForDistance(final int chebyshevChunks, final int currentMip, final boolean lowEnd) {
		// Hysteresis prevents mip thrashing when walking back and forth across a ring boundary.
		// Low-end / Chromebook profile keeps crisp 1x1 Mip 0 live Atlas hugging the vd=8 vanilla border
		// (r <= 9, hysteresis 11) and steps into 2x2 Mip 1 live Atlas at r > 9, slashing Mip 0 VBOs ~3x!
		if (lowEnd) {
			if (currentMip >= 0) {
				if (currentMip == 0 && chebyshevChunks <= 11) return 0;
				if (currentMip == 1 && chebyshevChunks >= 8 && chebyshevChunks <= 26) return 1;
				if (currentMip == 2 && chebyshevChunks >= 22 && chebyshevChunks <= 40) return 2;
				if (currentMip == 3 && chebyshevChunks >= 36 && chebyshevChunks <= 54) return 3;
				if (currentMip == 4 && chebyshevChunks >= 48) return 4;
			}
			if (chebyshevChunks <= 9) return 0;
			if (chebyshevChunks <= 24) return 1;
			if (chebyshevChunks <= 38) return 2;
			if (chebyshevChunks <= 52) return 3;
			return 4;
		}
		if (currentMip >= 0) {
			if (currentMip == 0 && chebyshevChunks <= 18) return 0;
			if (currentMip == 1 && chebyshevChunks >= 14 && chebyshevChunks <= 34) return 1;
			if (currentMip == 2 && chebyshevChunks >= 30 && chebyshevChunks <= 50) return 2;
			if (currentMip == 3 && chebyshevChunks >= 46 && chebyshevChunks <= 68) return 3;
			if (currentMip == 4 && chebyshevChunks >= 60) return 4;
		}
		if (chebyshevChunks <= 16) return 0;
		if (chebyshevChunks <= 32) return 1;
		if (chebyshevChunks <= 48) return 2;
		if (chebyshevChunks <= 64) return 3;
		return 4;
	}

	static boolean shouldUseAtlasTextures(
		final int distChunks,
		final int mip,
		final int vanillaRenderDist,
		final boolean lowEnd,
		final boolean currentlyAtlas
	) {
		if (mip > 1) {
			return false;
		}
		int maxDist = vanillaRenderDist + (lowEnd ? ATLAS_RING_EXTRA_LOW_END : ATLAS_RING_EXTRA_DESKTOP);
		return distChunks <= (currentlyAtlas ? (maxDist + 2) : maxDist);
	}

	static @Nullable ViewArea resolveViewArea() {
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc == null) {
				return null;
			}
			LevelRenderer lr = mc.levelRenderer;
			return lr != null ? lr.viewArea() : null;
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static boolean isSectionCompiledInViewArea(
		final ViewArea viewArea,
		final int wx,
		final int wy,
		final int wz
	) {
		SKIP_CHECK_POS.set(wx, wy, wz);
		SectionRenderDispatcher.RenderSection rs = viewArea.getRenderSectionAt(SKIP_CHECK_POS);
		if (rs == null) {
			return false;
		}
		BlockPos origin = rs.getRenderOrigin();
		// Guard against RotatingSectionStorage modulo-wrap aliasing an unrelated chunk
		if (origin.getX() != wx || origin.getY() != wy || origin.getZ() != wz) {
			return false;
		}
		return rs.getSectionMesh() != CompiledSectionMesh.UNCOMPILED;
	}

	static boolean isVanillaChunkCompiledAnySurface(
		final boolean topCompiled,
		final boolean belowCompiled,
		final boolean centerSurfaceCompiled
	) {
		return topCompiled || belowCompiled || centerSurfaceCompiled;
	}

	private static boolean isVanillaChunkCompiled(
		final ClientLevel level,
		final @Nullable ViewArea viewArea,
		final int cx,
		final int cz,
		final LevelChunk chunk
	) {
		if (viewArea == null) {
			return true; // Headless unit-test fallback when Minecraft/ViewArea is absent
		}
		int topSecIdx = chunk.getHighestFilledSectionIndex();
		if (topSecIdx < 0) {
			return true;
		}
		int minSecY = level.getMinSectionY();
		int topSecY = minSecY + topSecIdx;
		int wx = cx << 4;
		int wz = cz << 4;
		// Check topSecY, topSecY - 1, and center WORLD_SURFACE section with OR (||):
		// In shallow coves/plains where topSecY - 1 is buried underground stone, SectionOcclusionGraph
		// keeps topSecY - 1 UNCOMPILED forever; OR skips LOD cleanly while preserving zero-moat on
		// truly uncompiled outer vanilla chunks (which have 0 compiled sections).
		if (isSectionCompiledInViewArea(viewArea, wx, topSecY << 4, wz)) {
			return true;
		}
		if (topSecY - 1 >= minSecY && isSectionCompiledInViewArea(viewArea, wx, (topSecY - 1) << 4, wz)) {
			return true;
		}
		try {
			int centerSurfSecY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, 8, 8) >> 4;
			if (centerSurfSecY >= minSecY && centerSurfSecY < topSecY - 1
				&& isSectionCompiledInViewArea(viewArea, wx, centerSurfSecY << 4, wz)) {
				return true;
			}
			// Fallback scan across remaining non-empty sections in [minSecY, topSecY - 2]:
			// prevents floating LOD geometry when a tall block/tree raises topSecY while only lower
			// terrain/cliff/cave sections are currently compiled in ViewArea.
			for (int secY = topSecY - 2; secY >= minSecY; secY--) {
				if (secY == centerSurfSecY) {
					continue;
				}
				int secIdx = secY - minSecY;
				if (secIdx >= 0 && secIdx < chunk.getSectionsCount() && !chunk.getSection(secIdx).hasOnlyAir()) {
					if (isSectionCompiledInViewArea(viewArea, wx, secY << 4, wz)) {
						return true;
					}
				}
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	/**
	 * Single-pass region AABB-culled computation of both the 16-bit vanilla solid skip mask (low 16 bits)
	 * and the 16-bit vanilla water skip mask (bits 16..31). Eliminates redundant {@code ViewArea},
	 * {@code getChunkNow}, and compiled-section lookups and rejects far regions in O(1).
	 */
	static long computeVanillaAndWaterSkipMasks(
		final int rx,
		final int rz,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final @Nullable ClientLevel level
	) {
		return computeVanillaAndWaterSkipMasks(rx, rz, camChunkX, camChunkZ, vanillaRenderDist, level, null, false);
	}

	static long computeVanillaAndWaterSkipMasks(
		final int rx,
		final int rz,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final @Nullable ClientLevel level,
		final @Nullable ViewArea preResolvedViewArea
	) {
		return computeVanillaAndWaterSkipMasks(rx, rz, camChunkX, camChunkZ, vanillaRenderDist, level, preResolvedViewArea, true);
	}

	private static long computeVanillaAndWaterSkipMasks(
		final int rx,
		final int rz,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final @Nullable ClientLevel level,
		final @Nullable ViewArea preResolvedViewArea,
		final boolean viewAreaResolved
	) {
		if (level == null) {
			return 0L;
		}
		final int waterRadius = Math.max(1, vanillaRenderDist);
		final int waterRadiusSq = waterRadius * waterRadius;
		final int baseCx = rx << REGION_SHIFT;
		final int baseCz = rz << REGION_SHIFT;
		// O(1) region AABB early-reject: skips 95%+ of regions outside vanilla render distance
		final int minDx = camChunkX < baseCx ? (baseCx - camChunkX)
			: (camChunkX > baseCx + REGION_CHUNKS - 1 ? (camChunkX - (baseCx + REGION_CHUNKS - 1)) : 0);
		final int minDz = camChunkZ < baseCz ? (baseCz - camChunkZ)
			: (camChunkZ > baseCz + REGION_CHUNKS - 1 ? (camChunkZ - (baseCz + REGION_CHUNKS - 1)) : 0);
		if (minDx * minDx + minDz * minDz > waterRadiusSq) {
			return 0L;
		}

		final ViewArea viewArea = viewAreaResolved ? preResolvedViewArea : resolveViewArea();
		final int skipRadius = Math.max(1, vanillaRenderDist - 1);
		final int skipRadiusSq = skipRadius * skipRadius;
		int vanillaMask = 0;
		int waterMask = 0;

		for (int lz = 0; lz < REGION_CHUNKS; lz++) {
			int cz = baseCz + lz;
			int dz = cz - camChunkZ;
			int dzSq = dz * dz;
			for (int lx = 0; lx < REGION_CHUNKS; lx++) {
				int cx = baseCx + lx;
				int dx = cx - camChunkX;
				int distSq = dx * dx + dzSq;
				if (distSq <= waterRadiusSq) {
					LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
					if (chunk != null && (chunk.isEmpty() || distSq <= 2 || isVanillaChunkCompiled(level, viewArea, cx, cz, chunk))) {
						int bit = 1 << ((lz << REGION_SHIFT) | lx);
						waterMask |= bit;
						if (distSq < skipRadiusSq || distSq <= 2) {
							vanillaMask |= bit;
						}
					}
				}
			}
		}
		return (((long) waterMask) << 16) | (vanillaMask & 0xFFFFL);
	}

	/**
	 * Computes the 16-bit mask of chunks inside region {@code (rx, rz)} that are solidly covered
	 * by compiled vanilla chunks and should be skipped by LOD meshing.
	 */
	static int computeVanillaSkipMask(
		final int rx,
		final int rz,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final @Nullable ClientLevel level
	) {
		return (int) (computeVanillaAndWaterSkipMasks(rx, rz, camChunkX, camChunkZ, vanillaRenderDist, level) & 0xFFFFL);
	}

	/**
	 * Computes the 16-bit mask of chunks inside region {@code (rx, rz)} whose LOD water should be
	 * skipped because compiled vanilla chunks already render translucent water there.
	 */
	static int computeWaterSkipMask(
		final int rx,
		final int rz,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final @Nullable ClientLevel level
	) {
		return (int) ((computeVanillaAndWaterSkipMasks(rx, rz, camChunkX, camChunkZ, vanillaRenderDist, level) >>> 16) & 0xFFFFL);
	}

	/**
	 * Builds greedy-merged opaque and translucent water meshes for region {@code region} and uploads
	 * them to native RenderPearl {@link GpuBuffer}s. Must be called when no {@code RenderPass} is open.
	 */
	void rebuildRegion(
		final LodRegionMesh region,
		final int mipLevel,
		final int vanillaSkipMask,
		final int waterSkipMask,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis
	) {
		rebuildRegion(region, mipLevel, vanillaSkipMask, waterSkipMask, camChunkX, camChunkZ,
			vanillaRenderDist, worldMinY, chunkCache, nowMillis, false, null);
	}

	void rebuildRegion(
		final LodRegionMesh region,
		final int mipLevel,
		final int vanillaSkipMask,
		final int waterSkipMask,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis,
		final boolean wantAtlasTextures,
		final WebLodMaterials.@Nullable AtlasUvCache atlasCache
	) {
		rebuildRegion(region, mipLevel, vanillaSkipMask, waterSkipMask, camChunkX, camChunkZ,
			vanillaRenderDist, worldMinY, chunkCache, nowMillis, wantAtlasTextures, atlasCache, false);
	}

	void rebuildRegion(
		final LodRegionMesh region,
		final int mipLevel,
		final int vanillaSkipMask,
		final int waterSkipMask,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis,
		final boolean wantAtlasTextures,
		final WebLodMaterials.@Nullable AtlasUvCache atlasCache,
		final boolean lowEnd
	) {
		final boolean shaderTagged = ShaderBlockIds.active;
		final int shaderBlockVer = ShaderBlockIds.version;
		final int waterBlockBits = shaderTagged ? ShaderBlockIds.waterBits() : 0;
		rebuildRegionInternal(region, mipLevel, vanillaSkipMask, waterSkipMask, camChunkX, camChunkZ,
			vanillaRenderDist, worldMinY, chunkCache, nowMillis, wantAtlasTextures, atlasCache, lowEnd,
			shaderTagged, shaderBlockVer, waterBlockBits);
	}

	/** Package-private overload allowing headless tests to verify UV2 shader face/water bit tagging. */
	void rebuildRegionForShaderTest(
		final LodRegionMesh region,
		final int mipLevel,
		final int vanillaSkipMask,
		final int waterSkipMask,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis,
		final boolean wantAtlasTextures,
		final WebLodMaterials.@Nullable AtlasUvCache atlasCache,
		final boolean lowEnd,
		final boolean shaderTagged,
		final int shaderBlockVer,
		final int waterBlockBits
	) {
		rebuildRegionInternal(region, mipLevel, vanillaSkipMask, waterSkipMask, camChunkX, camChunkZ,
			vanillaRenderDist, worldMinY, chunkCache, nowMillis, wantAtlasTextures, atlasCache, lowEnd,
			shaderTagged, shaderBlockVer, waterBlockBits);
	}

	/**
	 * Builds a greedy-merged L4 macro-region mesh ({@value #MACRO_REGION_CHUNKS}x{@value #MACRO_REGION_CHUNKS}
	 * chunks = {@value #MACRO_REGION_BLOCKS}x{@value #MACRO_REGION_BLOCKS} blocks) for far horizons
	 * (beyond 64 chunks out to 256+ chunks) using reusable 66x66 scratch grids with zero allocations.
	 */
	void rebuildMacroRegionL4(
		final LodRegionMesh macroRegion,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis
	) {
		rebuildMacroRegionL4(macroRegion, 0, 0, 0, null, null, worldMinY, chunkCache, nowMillis);
	}

	void rebuildMacroRegionL4(
		final LodRegionMesh macroRegion,
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final @Nullable ClientLevel level,
		final @Nullable ViewArea preResolvedViewArea,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis
	) {
		final boolean shaderTagged = ShaderBlockIds.active;
		final int shaderBlockVer = ShaderBlockIds.version;
		final int waterBlockBits = shaderTagged ? ShaderBlockIds.waterBits() : 0;
		rebuildMacroRegionL4Internal(macroRegion, camCx, camCz, vanillaRd, level, preResolvedViewArea,
			worldMinY, chunkCache, nowMillis, shaderTagged, shaderBlockVer, waterBlockBits);
	}

	/** Package-private overload allowing headless tests to verify Macro-L4 shader UV2 tagging. */
	void rebuildMacroRegionL4ForShaderTest(
		final LodRegionMesh macroRegion,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis,
		final boolean shaderTagged,
		final int shaderBlockVer,
		final int waterBlockBits
	) {
		rebuildMacroRegionL4Internal(macroRegion, 0, 0, 0, null, null,
			worldMinY, chunkCache, nowMillis, shaderTagged, shaderBlockVer, waterBlockBits);
	}

	private void rebuildMacroRegionL4Internal(
		final LodRegionMesh macroRegion,
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final @Nullable ClientLevel level,
		final @Nullable ViewArea preResolvedViewArea,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis,
		final boolean shaderTagged,
		final int shaderBlockVer,
		final int waterBlockBits
	) {
		final int rx = macroRegion.regionX;
		final int rz = macroRegion.regionZ;
		final int baseCx = rx << MACRO_REGION_SHIFT;
		final int baseCz = rz << MACRO_REGION_SHIFT;
		final int dim = MACRO_REGION_CHUNKS; // 16
		final int pad = dim + 2;             // 18
		final int cellSize = 16;

		// O(1) AABB check: only inspect vanilla skip masks if this 16x16 macro tile overlaps vanilla RD.
		final int waterRadius = Math.max(1, vanillaRd);
		final int waterRadiusSq = waterRadius * waterRadius;
		final int skipRadius = Math.max(1, vanillaRd - 1);
		final int skipRadiusSq = skipRadius * skipRadius;
		final boolean checkVanillaOverlap;
		if (level != null && vanillaRd > 0) {
			final int minDx = camCx < baseCx ? (baseCx - camCx)
				: (camCx > baseCx + dim - 1 ? (camCx - (baseCx + dim - 1)) : 0);
			final int minDz = camCz < baseCz ? (baseCz - camCz)
				: (camCz > baseCz + dim - 1 ? (camCz - (baseCz + dim - 1)) : 0);
			checkVanillaOverlap = (minDx * minDx + minDz * minDz) <= waterRadiusSq;
		} else {
			checkVanillaOverlap = false;
		}
		final ViewArea viewArea = checkVanillaOverlap
			? (preResolvedViewArea != null ? preResolvedViewArea : resolveViewArea())
			: null;

		macroRegion.builtMipLevel = 4;
		macroRegion.builtVanillaMask = 0;
		macroRegion.builtWaterMask = 0;
		macroRegion.builtTexturedAtlas = false;
		macroRegion.builtAtlasVersion = 0;
		macroRegion.builtShaderTagged = shaderTagged;
		macroRegion.builtShaderBlockVersion = shaderBlockVer;
		macroRegion.dirty = false;
		this.activeShaderTagged = shaderTagged;
		this.activeWaterBlockBits = shaderTagged ? waterBlockBits : 0;

		final int padCells = pad * pad;
		final int interiorCells = dim * dim;
		Arrays.fill(this.padSolidY, 0, padCells, EMPTY_Y);
		Arrays.fill(this.padWaterY, 0, padCells, EMPTY_Y);
		this.regionHasOverhangs = false;
		Arrays.fill(this.borderCell, 0, interiorCells, false);
		Arrays.fill(this.solidWaterDepth, 0, interiorCells, (byte) 0);

		int minY = Integer.MAX_VALUE;
		int maxY = Integer.MIN_VALUE;
		boolean anySolid = false;
		boolean anyWater = false;
		short minWaterY = Short.MAX_VALUE;
		short maxWaterY = Short.MIN_VALUE;
		boolean anyExposedDryCell = false;
		int maskedSolidCount = 0;
		int maskedWaterCount = 0;

		for (int gz = 0; gz < dim; gz++) {
			final int cz = baseCz + gz;
			final int dz = cz - camCz;
			final int dzSq = dz * dz;
			final int dstRow = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			for (int gx = 0; gx < dim; gx++) {
				final int cx = baseCx + gx;
				final int dIdx = dstRow + gx;
				final int pIdx = padRow + gx;
				boolean skipSolid = false;
				boolean skipWater = false;
				if (checkVanillaOverlap) {
					int dx = cx - camCx;
					int distSq = dx * dx + dzSq;
					if (distSq <= waterRadiusSq) {
						LevelChunk vChunk = level.getChunkSource().getChunkNow(cx, cz);
						if (vChunk != null && (vChunk.isEmpty() || distSq <= 2 || isVanillaChunkCompiled(level, viewArea, cx, cz, vChunk))) {
							skipWater = true;
							maskedWaterCount++;
							if (distSq < skipRadiusSq || distSq <= 2) {
								skipSolid = true;
								maskedSolidCount++;
							}
						}
					}
				}
				if (skipSolid) {
					this.padSolidY[pIdx] = VANILLA_SKIP_Y;
					this.padWaterY[pIdx] = WATER_SKIP_Y;
					continue;
				}
				final WebLodChunkData chunk = chunkCache.get(ChunkPos.pack(cx, cz));
				if (chunk == null || !chunk.hasAnyData) {
					continue;
				}
				final short sy = chunk.l4SolidY();
				final short wy = skipWater ? EMPTY_Y : chunk.l4WaterY();
				if (skipWater) {
					this.padWaterY[pIdx] = WATER_SKIP_Y;
				}
				final short l4Bot = (sy != EMPTY_Y && chunk.hasOverhangs) ? chunk.l4SolidBottomY() : EMPTY_Y;

				if (sy != EMPTY_Y) {
					anySolid = true;
					this.padSolidY[pIdx] = sy;
					int cl = chunk.l4SolidCL();
					this.solidCL[dIdx] = cl;
					int rgb = cl & 0xFFFFFF;
					int depth = (wy != EMPTY_Y && wy > sy) ? Math.min(24, wy - sy) : 0;
					this.solidWaterDepth[dIdx] = (byte) depth;
					if (depth > 0) {
						rgb = tintUnderwaterSeabed(rgb, depth);
					}
					rgb &= 0xF0F8F0;
					this.solidTopRgb[dIdx] = rgb;
					this.solidMergeKey[dIdx] = (cl & 0xFF000000) | rgb;
					if (sy < minY) minY = sy;
					if (sy > maxY) maxY = sy;
					if (l4Bot != EMPTY_Y) {
						ensureOverhangScratchCleared(dim, pad);
						minY = copyCellL4Overhang(pIdx, sy, l4Bot, chunk.l4SubSolidY(), chunk.l4SubSolidBottomY(), chunk.l4SubSolidCL(), true, minY);
					}
				}

				if (wy != EMPTY_Y) {
					final boolean underOverhang = (l4Bot != EMPTY_Y && wy < l4Bot);
					final short subTop = underOverhang ? findHighestSpanTopBelow(pIdx, wy) : EMPTY_Y;
					final boolean hasWaterGround = underOverhang ? (subTop > VANILLA_SKIP_Y) : (sy != EMPTY_Y);
					if (hasWaterGround) {
						anyWater = true;
						this.padWaterY[pIdx] = wy;
						if (wy < minWaterY) minWaterY = wy;
						if (wy > maxWaterY) maxWaterY = wy;
						int wcl = chunk.l4WaterCL();
						wcl = (wcl & 0xFF000000) | (wcl & 0xF0F8F0);
						this.waterCL[dIdx] = wcl;
						int depth = underOverhang
							? Math.min(20, wy - subTop)
							: ((wy > sy) ? Math.min(20, wy - sy) : 8);
						int alpha = Math.min(204, 152 + depth * 3) & 0xF0;
						this.waterAlpha[dIdx] = (byte) alpha;
						if (wy < minY) minY = wy;
						if (wy > maxY) maxY = wy;
					} else if (sy > VANILLA_SKIP_Y) {
						anyExposedDryCell = true;
					}
				} else if (sy > VANILLA_SKIP_Y) {
					anyExposedDryCell = true;
				}
			}
		}

		macroRegion.builtVanillaMask = maskedSolidCount;
		macroRegion.builtWaterMask = maskedWaterCount;

		if (!anySolid && !anyWater) {
			macroRegion.setEmpty();
			return;
		}

		populateHaloL4(baseCx, baseCz, dim, pad, chunkCache);
		if (this.regionHasOverhangs) {
			computeAndCollapseOverhangExposure(dim, pad, worldMinY);
		}

		final boolean needWaterSkirts = anyWater
			&& (this.regionHasOverhangs || anyExposedDryCell || minWaterY != maxWaterY || haloHasExposedWaterDrop(minWaterY, dim, pad));

		this.opaqueIntCount = 0;
		this.waterIntCount = 0;

		if (anySolid) {
			emitGreedySolidTops(dim, pad, cellSize, false);
			if (this.regionHasOverhangs) {
				emitMultiSpanSolidGeometry(dim, pad, cellSize, 4, worldMinY, false, false, null);
			} else {
				emitGreedySolidSkirts(dim, pad, cellSize, 4, worldMinY, false);
			}
		}
		if (anyWater) {
			emitGreedyWaterTops(dim, pad, cellSize);
			if (needWaterSkirts) {
				emitGreedyWaterSkirts(dim, pad, cellSize);
			}
		}

		int opaqueQuads = this.opaqueIntCount / (VERTEX_INTS * 4);
		int waterQuads = this.waterIntCount / (VERTEX_INTS * 4);

		macroRegion.minY = (float) Math.max(worldMinY, minY - REGION_BOUNDS_SKIRT_PAD);
		macroRegion.maxY = (float) (maxY + 2);
		macroRegion.upload(this, this.opaqueInts, this.opaqueIntCount, opaqueQuads,
			this.waterInts, this.waterIntCount, waterQuads, nowMillis);
	}

	private void rebuildRegionInternal(
		final LodRegionMesh region,
		final int mipLevel,
		final int vanillaSkipMask,
		final int waterSkipMask,
		final int camChunkX,
		final int camChunkZ,
		final int vanillaRenderDist,
		final int worldMinY,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache,
		final long nowMillis,
		final boolean wantAtlasTextures,
		final WebLodMaterials.@Nullable AtlasUvCache atlasCache,
		final boolean lowEnd,
		final boolean shaderTagged,
		final int shaderBlockVer,
		final int waterBlockBits
	) {
		final int rx = region.regionX;
		final int rz = region.regionZ;
		final int baseCx = rx << REGION_SHIFT;
		final int baseCz = rz << REGION_SHIFT;
		final int clampedMip = Math.max(0, Math.min(4, mipLevel));
		final boolean useAtlas = (clampedMip <= 1) && wantAtlasTextures && atlasCache != null && atlasCache.isReady();
		final int cellSize = 1 << clampedMip;        // 1, 2, 4, 8, 16 blocks
		final int cellsPerChunk = 16 >>> clampedMip; // 16, 8, 4, 2, 1
		final int dim = REGION_CHUNKS * cellsPerChunk; // 64, 32, 16, 8, 4
		final int pad = dim + 2;

		region.builtMipLevel = clampedMip;
		region.builtVanillaMask = vanillaSkipMask;
		region.builtWaterMask = waterSkipMask;
		region.builtTexturedAtlas = useAtlas;
		region.builtAtlasVersion = useAtlas ? atlasCache.atlasVersion : 0;
		region.builtShaderTagged = shaderTagged;
		region.builtShaderBlockVersion = shaderBlockVer;
		region.dirty = false;
		this.activeShaderTagged = shaderTagged;
		this.activeWaterBlockBits = shaderTagged ? waterBlockBits : 0;

		if (vanillaSkipMask == 0xFFFF) {
			region.setEmpty();
			return;
		}

		// Clear padded grids
		final int padCells = pad * pad;
		final int interiorCells = dim * dim;
		Arrays.fill(this.padSolidY, 0, padCells, EMPTY_Y);
		Arrays.fill(this.padWaterY, 0, padCells, EMPTY_Y);
		this.regionHasOverhangs = false;
		Arrays.fill(this.borderCell, 0, interiorCells, false);
		Arrays.fill(this.solidWaterDepth, 0, interiorCells, (byte) 0);
		if (useAtlas) {
			Arrays.fill(this.solidMatGrid, 0, interiorCells, WebLodMaterials.MAT_NONE);
		}

		int minY = Integer.MAX_VALUE;
		int maxY = Integer.MIN_VALUE;
		boolean anySolid = false;
		boolean anyWater = false;
		boolean anyBorderCell = false;
		short minWaterY = Short.MAX_VALUE;
		short maxWaterY = Short.MIN_VALUE;
		boolean anyExposedDryCell = false;

		final int overlapOuterSq = vanillaRenderDist * vanillaRenderDist;
		final int chunkShift = Integer.numberOfTrailingZeros(cellsPerChunk);

		// 1. Populate interior from the 4x4 chunks of this region
		for (int czOff = 0; czOff < REGION_CHUNKS; czOff++) {
			final int cz = baseCz + czOff;
			final int dz = cz - camChunkZ;
			final int dzSq = dz * dz;
			for (int cxOff = 0; cxOff < REGION_CHUNKS; cxOff++) {
				final int bit = 1 << ((czOff << REGION_SHIFT) | cxOff);
				final int cx = baseCx + cxOff;
				final int gxBase = cxOff << chunkShift;
				final int gzBase = czOff << chunkShift;

				if ((vanillaSkipMask & bit) != 0) {
					for (int lz = 0; lz < cellsPerChunk; lz++) {
						int padRow = (gzBase + lz + 1) * pad + gxBase + 1;
						for (int lx = 0; lx < cellsPerChunk; lx++) {
							this.padSolidY[padRow + lx] = VANILLA_SKIP_Y;
							this.padWaterY[padRow + lx] = WATER_SKIP_Y;
						}
					}
					continue;
				}

				WebLodChunkData chunk = chunkCache.get(ChunkPos.pack(cx, cz));
				if (chunk == null || !chunk.hasAnyData) {
					continue;
				}

				final int dx = cx - camChunkX;
				final boolean isOverlapBorder = (dx * dx + dzSq) <= overlapOuterSq;
				if (isOverlapBorder) {
					anyBorderCell = true;
				}
				final boolean skipChunkWater = (waterSkipMask & bit) != 0;

				if (clampedMip == 4) {
					// Zero-allocation L4 (1x1 per chunk) direct scalar path + L4 mega-overhang preservation
					final int dIdx = gzBase * dim + gxBase;
					final int pIdx = (gzBase + 1) * pad + gxBase + 1;
					final short sy = chunk.l4SolidY();
					final short wy = chunk.l4WaterY();
					final short l4Bot = (sy != EMPTY_Y && chunk.hasOverhangs) ? chunk.l4SolidBottomY() : EMPTY_Y;
					this.borderCell[dIdx] = isOverlapBorder;

					if (sy != EMPTY_Y) {
						anySolid = true;
						this.padSolidY[pIdx] = sy;
						int cl = chunk.l4SolidCL();
						this.solidCL[dIdx] = cl;
						int rgb = cl & 0xFFFFFF;
						int depth = (wy != EMPTY_Y && wy > sy) ? Math.min(24, wy - sy) : 0;
						this.solidWaterDepth[dIdx] = (byte) depth;
						if (depth > 0) {
							rgb = tintUnderwaterSeabed(rgb, depth);
						}
						// Slightly coarser 4-5-4 color quantization on ultra-distant L4 horizon boosts greedy merge
						rgb &= 0xF0F8F0;
						this.solidTopRgb[dIdx] = rgb;
						this.solidMergeKey[dIdx] = (cl & 0xFF000000) | rgb;
						if (sy < minY) minY = sy;
						if (sy > maxY) maxY = sy;
						if (l4Bot != EMPTY_Y) {
							ensureOverhangScratchCleared(dim, pad);
							minY = copyCellL4Overhang(pIdx, sy, l4Bot, chunk.l4SubSolidY(), chunk.l4SubSolidBottomY(), chunk.l4SubSolidCL(), true, minY);
						}
					}

					if (skipChunkWater) {
						if (wy != EMPTY_Y) {
							this.padWaterY[pIdx] = WATER_SKIP_Y;
						} else if (sy > VANILLA_SKIP_Y) {
							anyExposedDryCell = true;
						}
					} else if (wy != EMPTY_Y) {
						final boolean underOverhang = (l4Bot != EMPTY_Y && wy < l4Bot);
						final short subTop = underOverhang ? findHighestSpanTopBelow(pIdx, wy) : EMPTY_Y;
						final boolean hasWaterGround = underOverhang ? (subTop > VANILLA_SKIP_Y) : (sy != EMPTY_Y);
						if (hasWaterGround) {
							anyWater = true;
							this.padWaterY[pIdx] = wy;
							if (wy < minWaterY) minWaterY = wy;
							if (wy > maxWaterY) maxWaterY = wy;
							int wcl = chunk.l4WaterCL();
							wcl = (wcl & 0xFF000000) | (wcl & 0xF0F8F0);
							this.waterCL[dIdx] = wcl;
							int depth = underOverhang
								? Math.min(20, wy - subTop)
								: ((wy > sy) ? Math.min(20, wy - sy) : 8);
							int alpha = Math.min(204, 152 + depth * 3) & 0xF0;
							this.waterAlpha[dIdx] = (byte) alpha;
							if (wy < minY) minY = wy;
							if (wy > maxY) maxY = wy;
						} else if (sy > VANILLA_SKIP_Y) {
							anyExposedDryCell = true;
						}
					} else if (sy > VANILLA_SKIP_Y) {
						anyExposedDryCell = true;
					}
					continue;
				}

				final short[] cSolidY = chunk.solidYForMip(clampedMip);
				final int[] cSolidCL = chunk.solidColorLightForMip(clampedMip);
				final @Nullable byte[] cSolidMat = useAtlas ? chunk.solidMatForMip(clampedMip) : null;
				final short[] cWaterY = chunk.waterYForMip(clampedMip);
				final int[] cWaterCL = chunk.waterColorLightForMip(clampedMip);
				final WebLodChunkData.@Nullable MipSpans cSpans = chunk.spansForMip(clampedMip);
				final boolean chunkHasOH = cSpans != null && cSpans.solidBottomY != null && cSpans.extraSpanMeta != null;
				if (chunkHasOH) {
					ensureOverhangScratchCleared(dim, pad);
				}

				for (int lz = 0; lz < cellsPerChunk; lz++) {
					final int srcRow = lz << chunkShift;
					final int gz = gzBase + lz;
					final int dstRow = gz * dim + gxBase;
					final int padRow = (gz + 1) * pad + gxBase + 1;

					for (int lx = 0; lx < cellsPerChunk; lx++) {
						final int sIdx = srcRow + lx;
						final int dIdx = dstRow + lx;
						final int pIdx = padRow + lx;
						final short sy = cSolidY[sIdx];
						final short wy = cWaterY != null ? cWaterY[sIdx] : EMPTY_Y;
						final short sBot = (chunkHasOH && sy != EMPTY_Y) ? cSpans.solidBottomY[sIdx] : EMPTY_Y;

						this.borderCell[dIdx] = isOverlapBorder;

						if (sy != EMPTY_Y) {
							anySolid = true;
							this.padSolidY[pIdx] = sy;
							int cl = cSolidCL[sIdx];
							this.solidCL[dIdx] = cl;
							int rgb = cl & 0xFFFFFF;
							int depth = (wy != EMPTY_Y && wy > sy) ? Math.min(24, wy - sy) : 0;
							this.solidWaterDepth[dIdx] = (byte) depth;
							if (useAtlas) {
								this.solidMatGrid[dIdx] = cSolidMat != null ? cSolidMat[sIdx] : WebLodMaterials.MAT_NONE;
								this.solidTopRgb[dIdx] = rgb;
							} else {
								if (depth > 0) {
									// Darken underwater seabed proportionally to water depth
									rgb = tintUnderwaterSeabed(rgb, depth);
								}
								if (clampedMip >= 1) {
									// 5-6-5 color quantization on distant mip rings boosts 2D greedy merging 2x-4x
									rgb &= 0xF8FCF8;
								}
								this.solidTopRgb[dIdx] = rgb;
								this.solidMergeKey[dIdx] = (cl & 0xFF000000) | rgb;
							}
							if (sy < minY) minY = sy;
							if (sy > maxY) maxY = sy;
							if (sBot != EMPTY_Y) {
								minY = copyCellExtraSpansFromMipSpans(pIdx, sIdx, sy, sBot, cSpans, true, useAtlas, clampedMip, minY);
							}
						}

						if (skipChunkWater) {
							if (wy != EMPTY_Y) {
								// Mark water as vanilla-covered so adjacent outer ocean never emits a vertical border wall
								this.padWaterY[pIdx] = WATER_SKIP_Y;
							} else if (sy > VANILLA_SKIP_Y) {
								anyExposedDryCell = true;
							}
						} else if (wy != EMPTY_Y) {
							final boolean underOverhang = (sBot != EMPTY_Y && wy < sBot);
							final short subTop = underOverhang ? findHighestSpanTopBelow(pIdx, wy) : EMPTY_Y;
							final boolean hasWaterGround = underOverhang ? (subTop > VANILLA_SKIP_Y) : (sy != EMPTY_Y);
							if (hasWaterGround) {
								anyWater = true;
								this.padWaterY[pIdx] = wy;
								if (wy < minWaterY) minWaterY = wy;
								if (wy > maxWaterY) maxWaterY = wy;
								int wcl = cWaterCL[sIdx];
								if (clampedMip >= 1) {
									wcl = (wcl & 0xFF000000) | (wcl & 0xF8FCF8);
								}
								this.waterCL[dIdx] = wcl;
								int depth = underOverhang
									? Math.min(20, wy - subTop)
									: ((wy > sy) ? Math.min(20, wy - sy) : 8);
								int alpha = Math.min(204, 152 + depth * 3);
								if (clampedMip >= 1) {
									alpha &= 0xF0; // Bucket alpha on distant water for huge ocean quads
								}
								this.waterAlpha[dIdx] = (byte) alpha;
								if (wy < minY) minY = wy;
								if (wy > maxY) maxY = wy;
							} else if (sy > VANILLA_SKIP_Y) {
								anyExposedDryCell = true;
							}
						} else if (sy > VANILLA_SKIP_Y) {
							anyExposedDryCell = true;
						}
					}
				}
			}
		}

		if (!anySolid && !anyWater) {
			region.setEmpty();
			return;
		}

		// 2. Populate 1-cell border halo from neighboring chunks (including multi-span overhangs across Mip 0..4)
		populateHalo(baseCx, baseCz, clampedMip, cellsPerChunk, dim, pad, chunkCache);
		if (this.regionHasOverhangs) {
			computeAndCollapseOverhangExposure(dim, pad, worldMinY);
		}

		// Provably skip the 64x64x4 water-skirt scan on uniform flat open-ocean regions
		final boolean needWaterSkirts = anyWater
			&& (this.regionHasOverhangs || anyExposedDryCell || minWaterY != maxWaterY || haloHasExposedWaterDrop(minWaterY, dim, pad));

		// 3. Emit either live resource-pack Atlas quads (Mip 0 + Mip 1) or greedy-merged pixel-grain quads (Mip 2..4)
		this.opaqueIntCount = 0;
		this.waterIntCount = 0;

		if (useAtlas) {
			if (anySolid) {
				emitAtlasSolidTops(dim, pad, cellSize, atlasCache);
				if (this.regionHasOverhangs) {
					emitMultiSpanSolidGeometry(dim, pad, cellSize, clampedMip, worldMinY, lowEnd, true, atlasCache);
				} else {
					emitAtlasSolidSkirts(dim, pad, cellSize, clampedMip, worldMinY, lowEnd, atlasCache);
				}
			}
			if (anyWater) {
				emitAtlasWaterTops(dim, pad, cellSize, atlasCache);
				if (needWaterSkirts) {
					emitAtlasWaterSkirts(dim, pad, cellSize, atlasCache);
				}
			}
		} else {
			if (anySolid) {
				emitGreedySolidTops(dim, pad, cellSize, anyBorderCell);
				if (this.regionHasOverhangs) {
					emitMultiSpanSolidGeometry(dim, pad, cellSize, clampedMip, worldMinY, lowEnd, false, null);
				} else {
					emitGreedySolidSkirts(dim, pad, cellSize, clampedMip, worldMinY, anyBorderCell);
				}
			}
			if (anyWater) {
				emitGreedyWaterTops(dim, pad, cellSize);
				if (needWaterSkirts) {
					emitGreedyWaterSkirts(dim, pad, cellSize);
				}
			}
		}

		int opaqueQuads = this.opaqueIntCount / (VERTEX_INTS * 4);
		int waterQuads = this.waterIntCount / (VERTEX_INTS * 4);

		region.minY = (float) Math.max(worldMinY, minY - REGION_BOUNDS_SKIRT_PAD);
		region.maxY = (float) (maxY + 2);
		region.upload(this, this.opaqueInts, this.opaqueIntCount, opaqueQuads,
			this.waterInts, this.waterIntCount, waterQuads, nowMillis);
	}

	private void ensureExtraSpanCap(final int extraNeeded) {
		int need = this.regExtraSpanCount + extraNeeded;
		if (need > this.regExtraTopY.length) {
			int next = Math.max(need, this.regExtraTopY.length << 1);
			this.regExtraTopY = Arrays.copyOf(this.regExtraTopY, next);
			this.regExtraBotY = Arrays.copyOf(this.regExtraBotY, next);
			this.regExtraCL = Arrays.copyOf(this.regExtraCL, next);
			this.regExtraMat = Arrays.copyOf(this.regExtraMat, next);
		}
	}

	private void ensureOverhangScratchCleared(final int dim, final int pad) {
		if (this.regionHasOverhangs) {
			return;
		}
		this.regionHasOverhangs = true;
		final int padCells = pad * pad;
		Arrays.fill(this.padSolidBottomY, 0, padCells, EMPTY_Y);
		Arrays.fill(this.padExtraSpanMeta, 0, padCells, 0);
		this.regExtraSpanCount = 0;
	}

	private int copyCellExtraSpansFromMipSpans(
		final int pIdx,
		final int sIdx,
		final short sy,
		final short sBotRaw,
		final WebLodChunkData.MipSpans cSpans,
		final boolean copyVisuals,
		final boolean useAtlas,
		final int mip,
		int minY
	) {
		final short sBot = sBotRaw > sy ? sy : sBotRaw;
		this.padSolidBottomY[pIdx] = sBot;
		if (copyVisuals && sBot < minY) {
			minY = sBot;
		}
		final int meta = cSpans.extraSpanMeta[sIdx];
		if (meta == 0) {
			return minY;
		}
		final int srcOff = meta >>> 4;
		final int rawCnt = Math.min(meta & 0xF, WebLodChunkData.MAX_SPANS_PER_COL - 1);
		if (rawCnt <= 0) {
			return minY;
		}
		final short[] srcTop = cSpans.extraTopY;
		final short[] srcBot = cSpans.extraBotY;
		final int[] srcCL = cSpans.extraCL;
		final @Nullable byte[] srcMat = (copyVisuals && useAtlas) ? cSpans.extraMat : null;
		if (srcTop == null || srcBot == null || srcOff + rawCnt > srcTop.length || srcOff + rawCnt > srcBot.length) {
			return minY;
		}
		ensureExtraSpanCap(rawCnt);
		final int dstOff = this.regExtraSpanCount;
		int written = 0;
		int prevBot = sBot;
		for (int k = 0; k < rawCnt; k++) {
			final int si = srcOff + k;
			final short eTop = srcTop[si];
			if (eTop <= VANILLA_SKIP_Y || eTop >= prevBot) {
				continue;
			}
			short eBot = srcBot[si];
			if (eBot != EMPTY_Y && eBot > eTop) {
				eBot = eTop;
			}
			final int di = dstOff + written;
			this.regExtraTopY[di] = eTop;
			this.regExtraBotY[di] = eBot;
			if (copyVisuals) {
				int eCL = (srcCL != null && si < srcCL.length) ? srcCL[si] : 0;
				if (!useAtlas && mip >= 1) {
					int rgb = eCL & 0xFFFFFF;
					rgb &= (mip >= 4 ? 0xF0F8F0 : 0xF8FCF8);
					eCL = (eCL & 0xFF000000) | rgb;
				}
				this.regExtraCL[di] = eCL;
				this.regExtraMat[di] = (srcMat != null && si < srcMat.length) ? srcMat[si] : WebLodMaterials.MAT_NONE;
				if (eTop < minY) minY = eTop;
				if (eBot != EMPTY_Y && eBot < minY) minY = eBot;
			} else {
				this.regExtraCL[di] = 0;
				this.regExtraMat[di] = WebLodMaterials.MAT_NONE;
			}
			written++;
			if (eBot == EMPTY_Y) {
				break;
			}
			prevBot = eBot;
		}
		if (written > 0) {
			this.regExtraSpanCount = dstOff + written;
			this.padExtraSpanMeta[pIdx] = (dstOff << 4) | written;
		}
		return minY;
	}

	private int copyCellL4Overhang(
		final int pIdx,
		final short sy,
		final short l4BotRaw,
		final short l4SubY,
		final short l4SubBotRaw,
		final int l4SubCL,
		final boolean copyVisuals,
		int minY
	) {
		final short sBot = l4BotRaw > sy ? sy : l4BotRaw;
		this.padSolidBottomY[pIdx] = sBot;
		if (copyVisuals && sBot < minY) {
			minY = sBot;
		}
		if (l4SubY > VANILLA_SKIP_Y && l4SubY < sBot) {
			ensureExtraSpanCap(1);
			final int dstOff = this.regExtraSpanCount++;
			short subBot = l4SubBotRaw;
			if (subBot != EMPTY_Y && subBot > l4SubY) {
				subBot = l4SubY;
			}
			this.regExtraTopY[dstOff] = l4SubY;
			this.regExtraBotY[dstOff] = subBot;
			if (copyVisuals) {
				int rgb = (l4SubCL & 0xFFFFFF) & 0xF0F8F0;
				this.regExtraCL[dstOff] = (l4SubCL & 0xFF000000) | rgb;
				this.regExtraMat[dstOff] = WebLodMaterials.MAT_NONE;
				if (l4SubY < minY) minY = l4SubY;
				if (subBot != EMPTY_Y && subBot < minY) minY = subBot;
			} else {
				this.regExtraCL[dstOff] = 0;
				this.regExtraMat[dstOff] = WebLodMaterials.MAT_NONE;
			}
			this.padExtraSpanMeta[pIdx] = (dstOff << 4) | 1;
		}
		return minY;
	}

	private short findHighestSpanTopBelow(final int pIdx, final short wy) {
		final short sy = this.padSolidY[pIdx];
		if (sy > VANILLA_SKIP_Y && sy < wy) {
			return sy;
		}
		if (!this.regionHasOverhangs || this.padSolidBottomY[pIdx] == EMPTY_Y) {
			return EMPTY_Y;
		}
		final int meta = this.padExtraSpanMeta[pIdx];
		if (meta == 0) {
			return EMPTY_Y;
		}
		final int off = meta >>> 4;
		final int cnt = meta & 0xF;
		for (int k = 0; k < cnt; k++) {
			short eTop = this.regExtraTopY[off + k];
			if (eTop > VANILLA_SKIP_Y && eTop < wy) {
				return eTop;
			}
		}
		return EMPTY_Y;
	}

	private int cellGapCount(final int pIdx) {
		if (this.padSolidY[pIdx] <= VANILLA_SKIP_Y || this.padSolidBottomY[pIdx] == EMPTY_Y) {
			return 0;
		}
		final int meta = this.padExtraSpanMeta[pIdx];
		if (meta == 0) {
			return 1;
		}
		final int off = meta >>> 4;
		final int cnt = meta & 0xF;
		return (this.regExtraBotY[off + cnt - 1] == EMPTY_Y) ? cnt : (cnt + 1);
	}

	private int cellGapHi(final int pIdx, final int g) {
		if (g == 0) {
			return this.padSolidBottomY[pIdx];
		}
		final int off = this.padExtraSpanMeta[pIdx] >>> 4;
		return this.regExtraBotY[off + g - 1];
	}

	private int cellGapLo(final int pIdx, final int g, final int worldMinY) {
		final int meta = this.padExtraSpanMeta[pIdx];
		final int cnt = meta & 0xF;
		if (g < cnt) {
			final int off = meta >>> 4;
			return this.regExtraTopY[off + g] + 1;
		}
		return worldMinY;
	}

	private int pushGapBfs(final int qTail, final int pIdx, final int g) {
		if (qTail >= this.gapBfsQueue.length) {
			this.gapBfsQueue = Arrays.copyOf(this.gapBfsQueue, this.gapBfsQueue.length << 1);
		}
		this.gapBfsQueue[qTail] = (pIdx << 3) | (g & 7);
		return qTail + 1;
	}

	/**
	 * Runs per-gap vertical-overlap exposure BFS across all multi-span columns in the region and
	 * collapses every unexposed (completely sealed underground) gap in-place BEFORE geometry emission,
	 * guaranteeing 100% exposure consistency between tops, skirts, undersides, and neighbor walls.
	 */
	private void computeAndCollapseOverhangExposure(final int dim, final int pad, final int worldMinY) {
		final short[] pSY = this.padSolidY;
		final short[] pBot = this.padSolidBottomY;
		final byte[] expMask = this.padGapExposedMask;
		final int padCells = pad * pad;
		Arrays.fill(expMask, 0, padCells, (byte) 0);

		int qHead = 0;
		int qTail = 0;

		// 1. Seed all valid halo gaps as exposed so caves/arches crossing region borders stay open
		final int southRowBase = (dim + 1) * pad;
		for (int gx = 1; gx <= dim; gx++) {
			int nGaps = cellGapCount(gx);
			for (int g = 0; g < nGaps; g++) {
				if (cellGapLo(gx, g, worldMinY) < cellGapHi(gx, g)) {
					expMask[gx] |= (byte) (1 << g);
					qTail = pushGapBfs(qTail, gx, g);
				}
			}
			int sIdx = southRowBase + gx;
			int sGaps = cellGapCount(sIdx);
			for (int g = 0; g < sGaps; g++) {
				if (cellGapLo(sIdx, g, worldMinY) < cellGapHi(sIdx, g)) {
					expMask[sIdx] |= (byte) (1 << g);
					qTail = pushGapBfs(qTail, sIdx, g);
				}
			}
		}
		for (int gz = 1; gz <= dim; gz++) {
			int wIdx = gz * pad;
			int wGaps = cellGapCount(wIdx);
			for (int g = 0; g < wGaps; g++) {
				if (cellGapLo(wIdx, g, worldMinY) < cellGapHi(wIdx, g)) {
					expMask[wIdx] |= (byte) (1 << g);
					qTail = pushGapBfs(qTail, wIdx, g);
				}
			}
			int eIdx = wIdx + dim + 1;
			int eGaps = cellGapCount(eIdx);
			for (int g = 0; g < eGaps; g++) {
				if (cellGapLo(eIdx, g, worldMinY) < cellGapHi(eIdx, g)) {
					expMask[eIdx] |= (byte) (1 << g);
					qTail = pushGapBfs(qTail, eIdx, g);
				}
			}
		}

		// 2. Seed interior gaps exposed to sky, void, or lower cardinal neighbor air
		for (int gz = 0; gz < dim; gz++) {
			final int padRow = (gz + 1) * pad + 1;
			final int northRow = gz * pad + 1;
			final int southRow = (gz + 2) * pad + 1;
			for (int gx = 0; gx < dim; gx++) {
				final int pIdx = padRow + gx;
				if (pBot[pIdx] == EMPTY_Y || pSY[pIdx] <= VANILLA_SKIP_Y) {
					continue;
				}
				final int gCount = cellGapCount(pIdx);
				final int meta = this.padExtraSpanMeta[pIdx];
				final int off = meta >>> 4;
				final int cnt = meta & 0xF;
				final int nSy = pSY[northRow + gx];
				final int sSy = pSY[southRow + gx];
				final int wSy = pSY[pIdx - 1];
				final int eSy = pSY[pIdx + 1];
				for (int g = 0; g < gCount; g++) {
					final int gHi = cellGapHi(pIdx, g);
					final int gLo = cellGapLo(pIdx, g, worldMinY);
					if (gLo >= gHi) {
						continue;
					}
					boolean direct = (g >= cnt); // Floating span with no floor below (open to void/air)
					if (!direct) {
						int floorSky = (this.regExtraCL[off + g] >>> 28) & 0xF;
						if (floorSky > 0) {
							direct = true;
						}
					}
					if (!direct
						&& ((nSy != EMPTY_Y && nSy + 1 < gHi)
							|| (sSy != EMPTY_Y && sSy + 1 < gHi)
							|| (wSy != EMPTY_Y && wSy + 1 < gHi)
							|| (eSy != EMPTY_Y && eSy + 1 < gHi))) {
						direct = true;
					}
					if (direct) {
						expMask[pIdx] |= (byte) (1 << g);
						qTail = pushGapBfs(qTail, pIdx, g);
					}
				}
			}
		}

		// 3. Flood-fill exposure ONLY across vertically overlapping neighbor gaps
		while (qHead < qTail) {
			final int item = this.gapBfsQueue[qHead++];
			final int cur = item >>> 3;
			final int cg = item & 7;
			final int cLo = cellGapLo(cur, cg, worldMinY);
			final int cHi = cellGapHi(cur, cg);
			final int cx = cur % pad;
			final int cz = cur / pad;

			if (cz > 1) qTail = propagateGapExposure(cur - pad, cLo, cHi, worldMinY, qTail);
			if (cz < dim) qTail = propagateGapExposure(cur + pad, cLo, cHi, worldMinY, qTail);
			if (cx > 1) qTail = propagateGapExposure(cur - 1, cLo, cHi, worldMinY, qTail);
			if (cx < dim) qTail = propagateGapExposure(cur + 1, cLo, cHi, worldMinY, qTail);
		}

		// 4. Collapse all unexposed gaps in-place so every surviving span/gap is 100% exposed
		for (int gz = 0; gz < dim; gz++) {
			final int padRow = (gz + 1) * pad + 1;
			for (int gx = 0; gx < dim; gx++) {
				final int pIdx = padRow + gx;
				if (pBot[pIdx] == EMPTY_Y || pSY[pIdx] <= VANILLA_SKIP_Y) {
					continue;
				}
				final int mask = expMask[pIdx] & 0xFF;
				final int meta = this.padExtraSpanMeta[pIdx];
				final int off = meta >>> 4;
				final int cnt = meta & 0xF;
				int outExtra = 0;
				short curBot = pBot[pIdx];

				for (int k = 0; k < cnt; k++) {
					final int si = off + k;
					if ((mask & (1 << k)) != 0) {
						if (outExtra == 0) {
							pBot[pIdx] = curBot;
						} else {
							this.regExtraBotY[off + outExtra - 1] = curBot;
						}
						final int di = off + outExtra;
						if (di != si) {
							this.regExtraTopY[di] = this.regExtraTopY[si];
							this.regExtraCL[di] = this.regExtraCL[si];
							this.regExtraMat[di] = this.regExtraMat[si];
						}
						curBot = this.regExtraBotY[si];
						this.regExtraBotY[di] = curBot;
						outExtra++;
					} else {
						curBot = this.regExtraBotY[si];
					}
				}
				if (curBot != EMPTY_Y && (mask & (1 << cnt)) == 0) {
					curBot = EMPTY_Y;
				}
				if (outExtra == 0) {
					pBot[pIdx] = curBot;
					this.padExtraSpanMeta[pIdx] = 0;
				} else {
					this.regExtraBotY[off + outExtra - 1] = curBot;
					this.padExtraSpanMeta[pIdx] = (off << 4) | outExtra;
				}
			}
		}
	}

	private int propagateGapExposure(
		final int nbPIdx,
		final int cLo,
		final int cHi,
		final int worldMinY,
		int qTail
	) {
		if (this.padSolidBottomY[nbPIdx] == EMPTY_Y || this.padSolidY[nbPIdx] <= VANILLA_SKIP_Y) {
			return qTail;
		}
		final int nbGaps = cellGapCount(nbPIdx);
		byte mask = this.padGapExposedMask[nbPIdx];
		for (int ng = 0; ng < nbGaps; ng++) {
			final int bit = 1 << ng;
			if ((mask & bit) != 0) {
				continue;
			}
			final int nbLo = cellGapLo(nbPIdx, ng, worldMinY);
			final int nbHi = cellGapHi(nbPIdx, ng);
			if (nbLo < nbHi && Math.max(cLo, nbLo) < Math.min(cHi, nbHi)) {
				mask |= (byte) bit;
				this.padGapExposedMask[nbPIdx] = mask;
				qTail = pushGapBfs(qTail, nbPIdx, ng);
			}
		}
		return qTail;
	}

	private void populateHaloL4(
		final int baseCx,
		final int baseCz,
		final int dim,
		final int pad,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache
	) {
		for (int cxOff = 0; cxOff < dim; cxOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx + cxOff, baseCz - 1));
			if (nb != null && nb.hasAnyData) {
				int pIdx = 1 + cxOff;
				short sy = nb.l4SolidY();
				this.padSolidY[pIdx] = sy;
				short l4Bot = EMPTY_Y;
				if (sy != EMPTY_Y && nb.hasOverhangs) {
					l4Bot = nb.l4SolidBottomY();
					if (l4Bot != EMPTY_Y) {
						ensureOverhangScratchCleared(dim, pad);
						copyCellL4Overhang(pIdx, sy, l4Bot, nb.l4SubSolidY(), nb.l4SubSolidBottomY(), 0, false, 0);
					}
				}
				short wy = nb.l4WaterY();
				if (wy != EMPTY_Y && hasHaloWaterGround(pIdx, sy, l4Bot, wy)) this.padWaterY[pIdx] = wy;
			}
		}
		final int southRowBase = (dim + 1) * pad;
		for (int cxOff = 0; cxOff < dim; cxOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx + cxOff, baseCz + dim));
			if (nb != null && nb.hasAnyData) {
				int pIdx = southRowBase + 1 + cxOff;
				short sy = nb.l4SolidY();
				this.padSolidY[pIdx] = sy;
				short l4Bot = EMPTY_Y;
				if (sy != EMPTY_Y && nb.hasOverhangs) {
					l4Bot = nb.l4SolidBottomY();
					if (l4Bot != EMPTY_Y) {
						ensureOverhangScratchCleared(dim, pad);
						copyCellL4Overhang(pIdx, sy, l4Bot, nb.l4SubSolidY(), nb.l4SubSolidBottomY(), 0, false, 0);
					}
				}
				short wy = nb.l4WaterY();
				if (wy != EMPTY_Y && hasHaloWaterGround(pIdx, sy, l4Bot, wy)) this.padWaterY[pIdx] = wy;
			}
		}
		for (int czOff = 0; czOff < dim; czOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx - 1, baseCz + czOff));
			if (nb != null && nb.hasAnyData) {
				int pIdx = (czOff + 1) * pad;
				short sy = nb.l4SolidY();
				this.padSolidY[pIdx] = sy;
				short l4Bot = EMPTY_Y;
				if (sy != EMPTY_Y && nb.hasOverhangs) {
					l4Bot = nb.l4SolidBottomY();
					if (l4Bot != EMPTY_Y) {
						ensureOverhangScratchCleared(dim, pad);
						copyCellL4Overhang(pIdx, sy, l4Bot, nb.l4SubSolidY(), nb.l4SubSolidBottomY(), 0, false, 0);
					}
				}
				short wy = nb.l4WaterY();
				if (wy != EMPTY_Y && hasHaloWaterGround(pIdx, sy, l4Bot, wy)) this.padWaterY[pIdx] = wy;
			}
		}
		for (int czOff = 0; czOff < dim; czOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx + dim, baseCz + czOff));
			if (nb != null && nb.hasAnyData) {
				int pIdx = (czOff + 1) * pad + (dim + 1);
				short sy = nb.l4SolidY();
				this.padSolidY[pIdx] = sy;
				short l4Bot = EMPTY_Y;
				if (sy != EMPTY_Y && nb.hasOverhangs) {
					l4Bot = nb.l4SolidBottomY();
					if (l4Bot != EMPTY_Y) {
						ensureOverhangScratchCleared(dim, pad);
						copyCellL4Overhang(pIdx, sy, l4Bot, nb.l4SubSolidY(), nb.l4SubSolidBottomY(), 0, false, 0);
					}
				}
				short wy = nb.l4WaterY();
				if (wy != EMPTY_Y && hasHaloWaterGround(pIdx, sy, l4Bot, wy)) this.padWaterY[pIdx] = wy;
			}
		}
	}

	private boolean hasHaloWaterGround(final int pIdx, final short sy, final short sBot, final short wy) {
		if (sBot != EMPTY_Y && wy < sBot) {
			return findHighestSpanTopBelow(pIdx, wy) > VANILLA_SKIP_Y;
		}
		return sy != EMPTY_Y;
	}

	private void populateHalo(
		final int baseCx,
		final int baseCz,
		final int mip,
		final int cpc,
		final int dim,
		final int pad,
		final Long2ObjectOpenHashMap<WebLodChunkData> chunkCache
	) {
		if (mip == 4) {
			populateHaloL4(baseCx, baseCz, dim, pad, chunkCache);
			return;
		}

		final int shift = Integer.numberOfTrailingZeros(cpc);
		// North halo (gz = -1 => pad row 0, neighbor chunk cz = baseCz - 1, lz = cpc - 1)
		for (int cxOff = 0; cxOff < REGION_CHUNKS; cxOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx + cxOff, baseCz - 1));
			if (nb == null || !nb.hasAnyData) continue;
			short[] sy = nb.solidYForMip(mip);
			short[] wy = nb.waterYForMip(mip);
			WebLodChunkData.MipSpans spans = nb.spansForMip(mip);
			boolean hasOH = spans != null && spans.solidBottomY != null && spans.extraSpanMeta != null;
			if (hasOH) ensureOverhangScratchCleared(dim, pad);
			int srcOff = (cpc - 1) << shift;
			int dstOff = 1 + (cxOff << shift);
			for (int lx = 0; lx < cpc; lx++) {
				int sIdx = srcOff + lx;
				int pIdx = dstOff + lx;
				short hsy = sy[sIdx];
				this.padSolidY[pIdx] = hsy;
				short bot = EMPTY_Y;
				if (hasOH && hsy != EMPTY_Y) {
					bot = spans.solidBottomY[sIdx];
					if (bot != EMPTY_Y) {
						copyCellExtraSpansFromMipSpans(pIdx, sIdx, hsy, bot, spans, false, false, mip, 0);
					}
				}
				if (wy != null) {
					short hwy = wy[sIdx];
					if (hwy != EMPTY_Y && hasHaloWaterGround(pIdx, hsy, bot, hwy)) this.padWaterY[pIdx] = hwy;
				}
			}
		}
		// South halo (gz = dim => pad row dim + 1, neighbor chunk cz = baseCz + REGION_CHUNKS, lz = 0)
		final int southRowBase = (dim + 1) * pad;
		for (int cxOff = 0; cxOff < REGION_CHUNKS; cxOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx + cxOff, baseCz + REGION_CHUNKS));
			if (nb == null || !nb.hasAnyData) continue;
			short[] sy = nb.solidYForMip(mip);
			short[] wy = nb.waterYForMip(mip);
			WebLodChunkData.MipSpans spans = nb.spansForMip(mip);
			boolean hasOH = spans != null && spans.solidBottomY != null && spans.extraSpanMeta != null;
			if (hasOH) ensureOverhangScratchCleared(dim, pad);
			int dstOff = southRowBase + 1 + (cxOff << shift);
			for (int lx = 0; lx < cpc; lx++) {
				int pIdx = dstOff + lx;
				short hsy = sy[lx];
				this.padSolidY[pIdx] = hsy;
				short bot = EMPTY_Y;
				if (hasOH && hsy != EMPTY_Y) {
					bot = spans.solidBottomY[lx];
					if (bot != EMPTY_Y) {
						copyCellExtraSpansFromMipSpans(pIdx, lx, hsy, bot, spans, false, false, mip, 0);
					}
				}
				if (wy != null) {
					short hwy = wy[lx];
					if (hwy != EMPTY_Y && hasHaloWaterGround(pIdx, hsy, bot, hwy)) this.padWaterY[pIdx] = hwy;
				}
			}
		}
		// West halo (gx = -1 => pad col 0, neighbor chunk cx = baseCx - 1, lx = cpc - 1)
		for (int czOff = 0; czOff < REGION_CHUNKS; czOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx - 1, baseCz + czOff));
			if (nb == null || !nb.hasAnyData) continue;
			short[] sy = nb.solidYForMip(mip);
			short[] wy = nb.waterYForMip(mip);
			WebLodChunkData.MipSpans spans = nb.spansForMip(mip);
			boolean hasOH = spans != null && spans.solidBottomY != null && spans.extraSpanMeta != null;
			if (hasOH) ensureOverhangScratchCleared(dim, pad);
			int gzBase = czOff << shift;
			for (int lz = 0; lz < cpc; lz++) {
				int sIdx = (lz << shift) + (cpc - 1);
				int pIdx = (gzBase + lz + 1) * pad;
				short hsy = sy[sIdx];
				this.padSolidY[pIdx] = hsy;
				short bot = EMPTY_Y;
				if (hasOH && hsy != EMPTY_Y) {
					bot = spans.solidBottomY[sIdx];
					if (bot != EMPTY_Y) {
						copyCellExtraSpansFromMipSpans(pIdx, sIdx, hsy, bot, spans, false, false, mip, 0);
					}
				}
				if (wy != null) {
					short hwy = wy[sIdx];
					if (hwy != EMPTY_Y && hasHaloWaterGround(pIdx, hsy, bot, hwy)) this.padWaterY[pIdx] = hwy;
				}
			}
		}
		// East halo (gx = dim => pad col dim + 1, neighbor chunk cx = baseCx + REGION_CHUNKS, lx = 0)
		for (int czOff = 0; czOff < REGION_CHUNKS; czOff++) {
			WebLodChunkData nb = chunkCache.get(ChunkPos.pack(baseCx + REGION_CHUNKS, baseCz + czOff));
			if (nb == null || !nb.hasAnyData) continue;
			short[] sy = nb.solidYForMip(mip);
			short[] wy = nb.waterYForMip(mip);
			WebLodChunkData.MipSpans spans = nb.spansForMip(mip);
			boolean hasOH = spans != null && spans.solidBottomY != null && spans.extraSpanMeta != null;
			if (hasOH) ensureOverhangScratchCleared(dim, pad);
			int gzBase = czOff << shift;
			for (int lz = 0; lz < cpc; lz++) {
				int sIdx = lz << shift;
				int pIdx = (gzBase + lz + 1) * pad + (dim + 1);
				short hsy = sy[sIdx];
				this.padSolidY[pIdx] = hsy;
				short bot = EMPTY_Y;
				if (hasOH && hsy != EMPTY_Y) {
					bot = spans.solidBottomY[sIdx];
					if (bot != EMPTY_Y) {
						copyCellExtraSpansFromMipSpans(pIdx, sIdx, hsy, bot, spans, false, false, mip, 0);
					}
				}
				if (wy != null) {
					short hwy = wy[sIdx];
					if (hwy != EMPTY_Y && hasHaloWaterGround(pIdx, hsy, bot, hwy)) this.padWaterY[pIdx] = hwy;
				}
			}
		}
	}

	private boolean haloHasExposedWaterDrop(final short waterY, final int dim, final int pad) {
		final short[] pWY = this.padWaterY;
		final short[] pSY = this.padSolidY;
		final int southRowBase = (dim + 1) * pad;
		for (int gx = 1; gx <= dim; gx++) {
			if (waterExposedSide(waterY, pWY[gx], pSY[gx])) {
				return true;
			}
			int sIdx = southRowBase + gx;
			if (waterExposedSide(waterY, pWY[sIdx], pSY[sIdx])) {
				return true;
			}
		}
		for (int gz = 1; gz <= dim; gz++) {
			int wIdx = gz * pad;
			if (waterExposedSide(waterY, pWY[wIdx], pSY[wIdx])) {
				return true;
			}
			int eIdx = wIdx + dim + 1;
			if (waterExposedSide(waterY, pWY[eIdx], pSY[eIdx])) {
				return true;
			}
		}
		return false;
	}

	// ---- Near/Mid-Ring Live Resource-Pack Atlas Emitters (Mip 0 & Mip 1, AtlasIds.BLOCKS) ----

	private void emitAtlasSolidTops(
		final int dim,
		final int pad,
		final int cellSize,
		final WebLodMaterials.AtlasUvCache atlas
	) {
		final int[] topU0Bits = atlas.topU0Bits;
		final int[] topV0Bits = atlas.topV0Bits;
		final int[] topU1Bits = atlas.topU1Bits;
		final int[] topV1Bits = atlas.topV1Bits;

		// Process in 2x2 tiles: coalesce flat deep underwater ocean seabeds (depth >= 6) and gentle
		// 1-block undulating deep seabeds (depth >= 8, |dy| <= 1) 4:1 while preserving 100% 1x1
		// native Atlas resolution on all dry land, beaches, cliffs, shallows, and builds!
		for (int gz = 0; gz < dim; gz += 2) {
			final int row0 = gz * dim;
			final int row1 = row0 + dim;
			final int padRow0 = (gz + 1) * pad + 1;
			final int padRow1 = padRow0 + pad;
			final boolean hasZ1 = gz + 1 < dim;
			final int bz0 = Float.floatToRawIntBits((float) (gz * cellSize));
			final int bz1 = Float.floatToRawIntBits((float) ((gz + 1) * cellSize));
			final int bz2 = Float.floatToRawIntBits((float) ((gz + 2) * cellSize));
			for (int gx = 0; gx < dim; gx += 2) {
				final boolean hasX1 = gx + 1 < dim;
				if (hasX1 && hasZ1
					&& (!this.regionHasOverhangs
						|| (this.padSolidBottomY[padRow0 + gx] == EMPTY_Y
							&& this.padSolidBottomY[padRow0 + gx + 1] == EMPTY_Y
							&& this.padSolidBottomY[padRow1 + gx] == EMPTY_Y
							&& this.padSolidBottomY[padRow1 + gx + 1] == EMPTY_Y))) {
					final short sy00 = this.padSolidY[padRow0 + gx];
					final int i00 = row0 + gx;
					final int d00 = this.solidWaterDepth[i00] & 0xFF;
					if (sy00 > VANILLA_SKIP_Y && d00 >= DEEP_SEABED_COALESCE_DEPTH) {
						final short sy10 = this.padSolidY[padRow0 + gx + 1];
						final short sy01 = this.padSolidY[padRow1 + gx];
						final short sy11 = this.padSolidY[padRow1 + gx + 1];
						final boolean exactFlat = (sy10 == sy00 && sy01 == sy00 && sy11 == sy00);
						short emitSy = sy00;
						boolean heightOk = exactFlat;
						if (!heightOk && d00 >= DEEP_SEABED_RELAXED_COALESCE_DEPTH
							&& sy10 > VANILLA_SKIP_Y && sy01 > VANILLA_SKIP_Y && sy11 > VANILLA_SKIP_Y) {
							short minS = sy00;
							short maxS = sy00;
							if (sy10 < minS) minS = sy10; else if (sy10 > maxS) maxS = sy10;
							if (sy01 < minS) minS = sy01; else if (sy01 > maxS) maxS = sy01;
							if (sy11 < minS) minS = sy11; else if (sy11 > maxS) maxS = sy11;
							if (maxS - minS <= 1) {
								emitSy = maxS;
								heightOk = true;
							}
						}
						if (heightOk) {
							final int i10 = i00 + 1;
							final int i01 = row1 + gx;
							final int i11 = i01 + 1;
							final int d10 = this.solidWaterDepth[i10] & 0xFF;
							final int d01 = this.solidWaterDepth[i01] & 0xFF;
							final int d11 = this.solidWaterDepth[i11] & 0xFF;
							final int minReqD = exactFlat ? DEEP_SEABED_COALESCE_DEPTH : DEEP_SEABED_RELAXED_COALESCE_DEPTH;
							final byte mat = this.solidMatGrid[i00];
							final int cl = this.solidCL[i00];
							final boolean sink = this.borderCell[i00];
							if (d10 >= minReqD && d01 >= minReqD && d11 >= minReqD
								&& this.solidMatGrid[i10] == mat && this.solidMatGrid[i01] == mat && this.solidMatGrid[i11] == mat
								&& this.solidCL[i10] == cl && this.solidCL[i01] == cl && this.solidCL[i11] == cl
								&& this.borderCell[i10] == sink && this.borderCell[i01] == sink && this.borderCell[i11] == sink
								&& Math.abs(d10 - d00) <= 1 && Math.abs(d01 - d00) <= 1 && Math.abs(d11 - d00) <= 1) {
								if (!exactFlat) {
									// Snap 2x2 padSolidY to maxS before skirt emission -> 0 internal skirts & 0 cracks
									this.padSolidY[padRow0 + gx] = emitSy;
									this.padSolidY[padRow0 + gx + 1] = emitSy;
									this.padSolidY[padRow1 + gx] = emitSy;
									this.padSolidY[padRow1 + gx + 1] = emitSy;
								}
								final int m = WebLodMaterials.clampIndex(mat);
								int rgb = tintUnderwaterSeabed(WebLodMaterials.atlasTintFor(mat, this.solidTopRgb[i00]), d00);
								int by = Float.floatToRawIntBits((float) (emitSy + 1) - (sink ? BORDER_SINK_Y : 0.0F));
								int abgr = rgbToAbgrShaded(rgb, 255, SHADE_TOP);
								int light = packVertexLight(cl & 0xFF000000);
								emitTopQuadOpaqueBits(
									Float.floatToRawIntBits((float) (gx * cellSize)),
									Float.floatToRawIntBits((float) ((gx + 2) * cellSize)),
									by, bz0, bz2,
									topU0Bits[m], topV0Bits[m], topU1Bits[m], topV1Bits[m], abgr, light);
								continue;
							}
						}
					}
				}
				final int dzEnd = hasZ1 ? 2 : 1;
				final int dxEnd = hasX1 ? 2 : 1;
				for (int dz = 0; dz < dzEnd; dz++) {
					final int cz = gz + dz;
					final int cRow = cz * dim;
					final int cPadRow = (cz + 1) * pad + 1;
					final int bcz0 = dz == 0 ? bz0 : bz1;
					final int bcz1 = dz == 0 ? bz1 : bz2;
					for (int dx = 0; dx < dxEnd; dx++) {
						final int cx = gx + dx;
						final short sy = this.padSolidY[cPadRow + cx];
						if (sy <= VANILLA_SKIP_Y) {
							continue;
						}
						final int idx = cRow + cx;
						final byte mat = this.solidMatGrid[idx];
						final int m = WebLodMaterials.clampIndex(mat);
						int rgb = WebLodMaterials.atlasTintFor(mat, this.solidTopRgb[idx]);
						int depth = this.solidWaterDepth[idx] & 0xFF;
						if (depth > 0) {
							rgb = tintUnderwaterSeabed(rgb, depth);
						}
						int by = Float.floatToRawIntBits((float) (sy + 1) - (this.borderCell[idx] ? BORDER_SINK_Y : 0.0F));
						int abgr = rgbToAbgrShaded(rgb, 255, SHADE_TOP);
						int light = packVertexLight(this.solidCL[idx] & 0xFF000000);
						emitTopQuadOpaqueBits(
							Float.floatToRawIntBits((float) (cx * cellSize)),
							Float.floatToRawIntBits((float) ((cx + 1) * cellSize)),
							by, bcz0, bcz1,
							topU0Bits[m], topV0Bits[m], topU1Bits[m], topV1Bits[m], abgr, light);
					}
				}
			}
		}
	}

	private static int edgeSealDepth(final int mip, final int cellSize) {
		return (mip == 0) ? 2 : Math.min(6, cellSize << 1);
	}

	private void emitAtlasSolidSkirts(
		final int dim,
		final int pad,
		final int cellSize,
		final int mip,
		final int worldMinY,
		final boolean lowEnd,
		final WebLodMaterials.AtlasUvCache atlas
	) {
		final int edgeSeal = edgeSealDepth(mip, cellSize);
		for (int gz = 0; gz < dim; gz++) {
			final int row = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			final int northPadRow = gz * pad + 1;
			final int southPadRow = (gz + 2) * pad + 1;
			final boolean isNorthEdge = (gz == 0);
			final boolean isSouthEdge = (gz == dim - 1);
			final int bz0 = Float.floatToRawIntBits((float) (gz * cellSize));
			final int bz1 = Float.floatToRawIntBits((float) ((gz + 1) * cellSize));

			for (int gx = 0; gx < dim; gx++) {
				final short sy = this.padSolidY[padRow + gx];
				if (sy <= VANILLA_SKIP_Y) {
					continue;
				}
				final int idx = row + gx;
				final int top = sy + 1;
				final boolean sink = this.borderCell[idx];
				final int waterDepth = this.solidWaterDepth[idx] & 0xFF;
				final boolean underwater = waterDepth != 0;
				final float sinkOff = sink ? BORDER_SINK_Y : 0.0F;
				final byte mat = this.solidMatGrid[idx];
				final int rawRgb = this.solidTopRgb[idx];
				final int light = packVertexLight(this.solidCL[idx] & 0xFF000000);
				final int bx0 = Float.floatToRawIntBits((float) (gx * cellSize));
				final int bx1 = Float.floatToRawIntBits((float) ((gx + 1) * cellSize));
				final int pIdx = padRow + gx;

				emitAtlasGroundedDirSkirt(0, northPadRow + gx, sy, top, worldMinY,
					(isNorthEdge && !sink) ? edgeSeal : 0, underwater, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, light, waterDepth, lowEnd, atlas);
				emitAtlasGroundedDirSkirt(1, southPadRow + gx, sy, top, worldMinY,
					(isSouthEdge && !sink) ? edgeSeal : 0, underwater, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, light, waterDepth, lowEnd, atlas);
				emitAtlasGroundedDirSkirt(2, pIdx - 1, sy, top, worldMinY,
					(gx == 0 && !sink) ? edgeSeal : 0, underwater, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, light, waterDepth, lowEnd, atlas);
				emitAtlasGroundedDirSkirt(3, pIdx + 1, sy, top, worldMinY,
					(gx == dim - 1 && !sink) ? edgeSeal : 0, underwater, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, light, waterDepth, lowEnd, atlas);
			}
		}
	}

	private void emitAtlasGroundedDirSkirt(
		final int dir,
		final int nbPIdx,
		final short sy,
		final int top,
		final int worldMinY,
		final int sealDepth,
		final boolean underwater,
		final int bx0,
		final int bx1,
		final int bz0,
		final int bz1,
		final int cellSize,
		final float sinkOff,
		final byte mat,
		final int rawRgb,
		final int light,
		final int waterDepth,
		final boolean lowEnd,
		final WebLodMaterials.AtlasUvCache atlas
	) {
		final int bot = skirtBottom(sy, this.padSolidY[nbPIdx], worldMinY, sealDepth, underwater);
		if (bot >= top) {
			return;
		}
		emitAtlasFaceWithTrunkSplit(dir, bx0, bx1, bz0, bz1, bot, top, top, true, 0,
			cellSize, sinkOff, mat, rawRgb, light, waterDepth, lowEnd, atlas);
	}

	private void emitAtlasFaceWithTrunkSplit(
		final int dir,
		final int bx0,
		final int bx1,
		final int bz0,
		final int bz1,
		final int segBot,
		final int segTop,
		final int spanTopSurf,
		final boolean isGrounded,
		final int spanThickness,
		final int cellSize,
		final float sinkOff,
		final byte mat,
		final int rawRgb,
		final int light,
		final int waterDepth,
		final boolean lowEnd,
		final WebLodMaterials.AtlasUvCache atlas
	) {
		final byte trunkMat = WebLodMaterials.trunkMatForLeaf(mat);
		final int trunkSplitY = spanTopSurf - 3;
		if (trunkMat != mat && (isGrounded || spanThickness >= 9) && segBot < trunkSplitY) {
			if (segTop > trunkSplitY) {
				emitAtlasCliffFace(dir, bx0, bx1, bz0, bz1, trunkSplitY, segTop, cellSize, sinkOff,
					mat, rawRgb, light, waterDepth, lowEnd, segTop < spanTopSurf, atlas);
			}
			final int trunkTop = Math.min(segTop, trunkSplitY);
			final int maxTreeHeight = (mat == WebLodMaterials.MAT_JUNGLE_LEAVES
				|| mat == WebLodMaterials.MAT_SPRUCE_LEAVES
				|| mat == WebLodMaterials.MAT_SNOWY_LEAVES
				|| mat == WebLodMaterials.MAT_DARK_OAK_LEAVES) ? 24 : 10;
			final int trunkBotY = spanTopSurf - maxTreeHeight;
			if (segBot < trunkBotY) {
				if (trunkTop > trunkBotY) {
					emitAtlasCliffFace(dir, bx0, bx1, bz0, bz1, trunkBotY, trunkTop, cellSize, sinkOff,
						trunkMat, rawRgb, light, waterDepth, lowEnd, false, atlas);
				}
				emitAtlasCliffFace(dir, bx0, bx1, bz0, bz1, segBot, Math.min(trunkTop, trunkBotY), cellSize, sinkOff,
					WebLodMaterials.MAT_STONE, rawRgb, light, waterDepth, lowEnd, true, atlas);
			} else {
				emitAtlasCliffFace(dir, bx0, bx1, bz0, bz1, segBot, trunkTop, cellSize, sinkOff,
					trunkMat, rawRgb, light, waterDepth, lowEnd, false, atlas);
			}
			return;
		}
		emitAtlasCliffFace(dir, bx0, bx1, bz0, bz1, segBot, segTop, cellSize, sinkOff,
			mat, rawRgb, light, waterDepth, lowEnd, segTop < spanTopSurf, atlas);
	}

	private static int capPackedLightSky(final int packedLight, final int maxSky4) {
		int sky = (packedLight >>> 20) & 0xF;
		if (sky <= maxSky4) {
			return packedLight;
		}
		return (packedLight & 0xFF00FFFF) | ((maxSky4 << 4) << 16);
	}

	private static boolean isGrassOrLeafMaterial(final byte mat) {
		return mat == WebLodMaterials.MAT_GRASS
			|| mat == WebLodMaterials.MAT_MOSS;
	}

	/**
	 * Emits zero-stretch bounded-aspect stacked atlas cliff tiles on ANY cliff height (including
	 * 240+ block Amplified walls): first 6 (4 low-end) tiles at 1:1, next 8 (4 low-end) tiles at
	 * 2:1, and ALL remaining height at 3:1 (4:1 low-end) with proportional V-cropping on partial
	 * remainders so no vertical quad ever stretches into a barcode streak.
	 */
	private void emitAtlasCliffFace(
		final int dir,
		final int bx0,
		final int bx1,
		final int bz0,
		final int bz1,
		final int bottom,
		final int top,
		final int cellSize,
		final float sinkOff,
		final byte mat,
		final int rawRgb,
		final int light,
		final int waterDepth,
		final boolean lowEnd,
		final boolean forceDeepOnly,
		final WebLodMaterials.AtlasUvCache atlas
	) {
		final int m = WebLodMaterials.clampIndex(mat);
		final int shade = (dir < 2) ? SHADE_NS : SHADE_EW;
		final int drop = top - bottom;
		final int tier3Aspect = lowEnd ? CLIFF_TIER3_ASPECT_LOW_END : CLIFF_TIER3_ASPECT_DESKTOP;
		// Deep underwater seabed drops (depth >= 6): emit 1 single quad when within max aspect bound
		if (waterDepth >= DEEP_SEABED_COALESCE_DEPTH && drop <= cellSize * tier3Aspect) {
			final boolean useTop = !forceDeepOnly && (drop <= cellSize) && !((drop >= 3) && WebLodMaterials.usesStoneOnSteepCliff(mat));
			final int abgr = rgbToAbgrShaded(WebLodMaterials.atlasCliffTintFor(mat, rawRgb, !useTop), 255, shade);
			final int by0 = Float.floatToRawIntBits((float) bottom - sinkOff);
			final int by1 = Float.floatToRawIntBits((float) top - sinkOff);
			if (useTop) {
				final int bv1 = drop == cellSize
					? atlas.cliffTopV1Bits[m]
					: Float.floatToRawIntBits(atlas.cliffTopV0[m]
						+ (atlas.cliffTopV1[m] - atlas.cliffTopV0[m]) * ((float) drop / (float) cellSize));
				emitOpaqueSideByDirBits(dir, bx0, bx1, by0, by1, bz0, bz1,
					atlas.cliffTopU0Bits[m], atlas.cliffTopV0Bits[m], atlas.cliffTopU1Bits[m], bv1, abgr, light);
			} else {
				final int bv1 = drop < cellSize
					? Float.floatToRawIntBits(atlas.cliffDeepV0[m]
						+ (atlas.cliffDeepV1[m] - atlas.cliffDeepV0[m]) * ((float) drop / (float) cellSize))
					: atlas.cliffDeepV1Bits[m];
				emitOpaqueSideByDirBits(dir, bx0, bx1, by0, by1, bz0, bz1,
					atlas.cliffDeepU0Bits[m], atlas.cliffDeepV0Bits[m], atlas.cliffDeepU1Bits[m], bv1, abgr, light);
			}
			return;
		}
		if (!forceDeepOnly && drop == 1 && isGrassOrLeafMaterial(mat)) {
			final int grassAbgr = rgbToAbgrShaded(WebLodMaterials.atlasTintFor(mat, rawRgb), 255, shade);
			final int bv1 = cellSize == 1
				? atlas.topV1Bits[m]
				: Float.floatToRawIntBits(atlas.topV0[m]
					+ (atlas.topV1[m] - atlas.topV0[m]) * (1.0F / (float) cellSize));
			emitOpaqueSideByDirBits(dir, bx0, bx1,
				Float.floatToRawIntBits((float) bottom - sinkOff),
				Float.floatToRawIntBits((float) top - sinkOff),
				bz0, bz1,
				atlas.topU0Bits[m], atlas.topV0Bits[m], atlas.topU1Bits[m], bv1, grassAbgr, light);
			return;
		}
		final boolean steepStone = forceDeepOnly || ((drop >= 3) && WebLodMaterials.usesStoneOnSteepCliff(mat));
		int curTop = top;

		if (!steepStone) {
			final int tileH = Math.min(cellSize, curTop - bottom);
			final int nextBot = curTop - tileH;
			final int topAbgr = rgbToAbgrShaded(WebLodMaterials.atlasCliffTintFor(mat, rawRgb, false), 255, shade);
			final int bv1 = tileH == cellSize
				? atlas.cliffTopV1Bits[m]
				: Float.floatToRawIntBits(atlas.cliffTopV0[m]
					+ (atlas.cliffTopV1[m] - atlas.cliffTopV0[m]) * ((float) tileH / (float) cellSize));
			emitOpaqueSideByDirBits(dir, bx0, bx1,
				Float.floatToRawIntBits((float) nextBot - sinkOff),
				Float.floatToRawIntBits((float) curTop - sinkOff),
				bz0, bz1,
				atlas.cliffTopU0Bits[m], atlas.cliffTopV0Bits[m], atlas.cliffTopU1Bits[m], bv1, topAbgr, light);
			curTop = nextBot;
			if (curTop <= bottom) {
				return;
			}
		}

		final int deepAbgr = rgbToAbgrShaded(WebLodMaterials.atlasCliffTintFor(mat, rawRgb, true), 255, shade);
		final int bdu0 = atlas.cliffDeepU0Bits[m];
		final int bdv0 = atlas.cliffDeepV0Bits[m];
		final int bdu1 = atlas.cliffDeepU1Bits[m];
		final int bdv1 = atlas.cliffDeepV1Bits[m];
		final float dv0 = atlas.cliffDeepV0[m];
		final float dv1 = atlas.cliffDeepV1[m];

		final int tier1Limit = lowEnd ? CLIFF_TIER1_TILES_LOW_END : CLIFF_TIER1_TILES_DESKTOP;
		final int tier2Limit = lowEnd ? CLIFF_TIER2_TILES_LOW_END : CLIFF_TIER2_TILES_DESKTOP;

		// Tier 1: crisp 1:1 tiles (12 desktop / 6 low-end)
		int tiles = 0;
		while (curTop > bottom && tiles < tier1Limit) {
			final int tileH = Math.min(cellSize, curTop - bottom);
			final int nextBot = curTop - tileH;
			final int tileV1Bits = tileH == cellSize
				? bdv1
				: Float.floatToRawIntBits(dv0 + (dv1 - dv0) * ((float) tileH / (float) cellSize));
			emitOpaqueSideByDirBits(dir, bx0, bx1,
				Float.floatToRawIntBits((float) nextBot - sinkOff),
				Float.floatToRawIntBits((float) curTop - sinkOff),
				bz0, bz1,
				bdu0, bdv0, bdu1, tileV1Bits, deepAbgr, light);
			curTop = nextBot;
			tiles++;
		}

		// Tier 2: gentle 2:1 tiles (16 desktop / 8 low-end)
		final int tier2Step = cellSize << 1;
		int tier2Tiles = 0;
		while (curTop > bottom && tier2Tiles < tier2Limit) {
			final int tileH = Math.min(tier2Step, curTop - bottom);
			final int nextBot = curTop - tileH;
			final int tileV1Bits = tileH >= tier2Step
				? bdv1
				: Float.floatToRawIntBits(dv0 + (dv1 - dv0) * ((float) tileH / (float) tier2Step));
			emitOpaqueSideByDirBits(dir, bx0, bx1,
				Float.floatToRawIntBits((float) nextBot - sinkOff),
				Float.floatToRawIntBits((float) curTop - sinkOff),
				bz0, bz1,
				bdu0, bdv0, bdu1, tileV1Bits, deepAbgr, light);
			curTop = nextBot;
			tier2Tiles++;
		}

		// Tier 3 (uncapped): bounded 3:1 desktop / 4:1 low-end tiles for ALL remaining cliff height
		final int tier3Step = cellSize * tier3Aspect;
		while (curTop > bottom) {
			final int tileH = Math.min(tier3Step, curTop - bottom);
			final int nextBot = curTop - tileH;
			final int tileV1Bits = tileH >= tier3Step
				? bdv1
				: Float.floatToRawIntBits(dv0 + (dv1 - dv0) * ((float) tileH / (float) tier3Step));
			emitOpaqueSideByDirBits(dir, bx0, bx1,
				Float.floatToRawIntBits((float) nextBot - sinkOff),
				Float.floatToRawIntBits((float) curTop - sinkOff),
				bz0, bz1,
				bdu0, bdv0, bdu1, tileV1Bits, deepAbgr, light);
			curTop = nextBot;
		}
	}

	private void emitOpaqueSideByDirBits(
		final int dir,
		final int bx0,
		final int bx1,
		final int by0,
		final int by1,
		final int bz0,
		final int bz1,
		final int bu0,
		final int bv0,
		final int bu1,
		final int bv1,
		final int abgr,
		final int light
	) {
		switch (dir) {
			case 0:
				emitNorthQuadOpaqueBits(bx0, bx1, by0, by1, bz0, bu0, bv0, bu1, bv1, abgr, light);
				break;
			case 1:
				emitSouthQuadOpaqueBits(bx0, bx1, by0, by1, bz1, bu0, bv0, bu1, bv1, abgr, light);
				break;
			case 2:
				emitWestQuadOpaqueBits(bx0, by0, by1, bz0, bz1, bu0, bv0, bu1, bv1, abgr, light);
				break;
			default:
				emitEastQuadOpaqueBits(bx1, by0, by1, bz0, bz1, bu0, bv0, bu1, bv1, abgr, light);
				break;
		}
	}

	private void emitAtlasWaterTops(
		final int dim,
		final int pad,
		final int cellSize,
		final WebLodMaterials.AtlasUvCache atlas
	) {
		final int bu0 = atlas.waterU0Bits;
		final int bv0 = atlas.waterV0Bits;
		final int bu1 = atlas.waterU1Bits;
		final int bv1 = atlas.waterV1Bits;

		// On Mip 0 (cellSize == 1), coalesce 4x4 deep open-ocean tiles (depth >= 4) 16:1 and
		// 2x2 shallow/coastal uniform water tiles 4:1 while preserving 1-block crisp shorelines!
		if (cellSize == 1) {
			final short[] pWY = this.padWaterY;
			final short[] pSY = this.padSolidY;
			final int[] wCL = this.waterCL;
			final byte[] wDepth = this.solidWaterDepth;
			for (int gz = 0; gz < dim; gz += 4) {
				final boolean hasZ4 = gz + 3 < dim;
				final int bz0 = Float.floatToRawIntBits((float) gz);
				final int bz4 = Float.floatToRawIntBits((float) (gz + 4));
				for (int gx = 0; gx < dim; gx += 4) {
					if (hasZ4 && gx + 3 < dim) {
						final short wy00 = pWY[(gz + 1) * pad + 1 + gx];
						if (wy00 > WATER_SKIP_Y) {
							final int cl = wCL[gz * dim + gx];
							boolean allMatch = true;
							outer4:
							for (int dz = 0; dz < 4; dz++) {
								final int pr = (gz + dz + 1) * pad + 1 + gx;
								final int dr = (gz + dz) * dim + gx;
								for (int dx = 0; dx < 4; dx++) {
									if (pWY[pr + dx] != wy00 || wCL[dr + dx] != cl) {
										allMatch = false;
										break outer4;
									}
									if ((wDepth[dr + dx] & 0xFF) < DEEP_OCEAN_WATER_4X4_MIN_DEPTH && pSY[pr + dx] != EMPTY_Y) {
										allMatch = false;
										break outer4;
									}
								}
							}
							if (allMatch) {
								int tint = WebLodMaterials.atlasWaterTintFor(cl & 0xFFFFFF);
								int abgr = rgbToAbgrShaded(tint, 255, SHADE_TOP);
								int light = packVertexLight(cl & 0xFF000000);
								emitTopQuadWaterBits(
									Float.floatToRawIntBits((float) gx),
									Float.floatToRawIntBits((float) (gx + 4)),
									Float.floatToRawIntBits((float) wy00 + WATER_SURFACE_OFFSET),
									bz0, bz4, bu0, bv0, bu1, bv1, abgr, light);
								continue;
							}
						}
					}
					final int zLim = Math.min(dim, gz + 4);
					final int xLim = Math.min(dim, gx + 4);
					for (int sz = gz; sz < zLim; sz += 2) {
						for (int sx = gx; sx < xLim; sx += 2) {
							emitAtlasWater2x2Tile(sz, sx, dim, pad, cellSize, bu0, bv0, bu1, bv1);
						}
					}
				}
			}
			return;
		}

		// Mip 1 (cellSize == 2): 2x2 coalesce already spans 4x4 blocks on open ocean
		for (int gz = 0; gz < dim; gz += 2) {
			for (int gx = 0; gx < dim; gx += 2) {
				emitAtlasWater2x2Tile(gz, gx, dim, pad, cellSize, bu0, bv0, bu1, bv1);
			}
		}
	}

	private void emitAtlasWater2x2Tile(
		final int gz,
		final int gx,
		final int dim,
		final int pad,
		final int cellSize,
		final int bu0,
		final int bv0,
		final int bu1,
		final int bv1
	) {
		final int row0 = gz * dim;
		final int row1 = row0 + dim;
		final int padRow0 = (gz + 1) * pad + 1;
		final int padRow1 = padRow0 + pad;
		final boolean hasZ1 = gz + 1 < dim;
		final boolean hasX1 = gx + 1 < dim;
		if (hasX1 && hasZ1) {
			final short wy00 = this.padWaterY[padRow0 + gx];
			if (wy00 > WATER_SKIP_Y
				&& this.padWaterY[padRow0 + gx + 1] == wy00
				&& this.padWaterY[padRow1 + gx] == wy00
				&& this.padWaterY[padRow1 + gx + 1] == wy00) {
				final int i00 = row0 + gx;
				final int cl = this.waterCL[i00];
				if (this.waterCL[i00 + 1] == cl
					&& this.waterCL[row1 + gx] == cl
					&& this.waterCL[row1 + gx + 1] == cl) {
					int tint = WebLodMaterials.atlasWaterTintFor(cl & 0xFFFFFF);
					int abgr = rgbToAbgrShaded(tint, 255, SHADE_TOP);
					int light = packVertexLight(cl & 0xFF000000);
					emitTopQuadWaterBits(
						Float.floatToRawIntBits((float) (gx * cellSize)),
						Float.floatToRawIntBits((float) ((gx + 2) * cellSize)),
						Float.floatToRawIntBits((float) wy00 + WATER_SURFACE_OFFSET),
						Float.floatToRawIntBits((float) (gz * cellSize)),
						Float.floatToRawIntBits((float) ((gz + 2) * cellSize)),
						bu0, bv0, bu1, bv1, abgr, light);
					return;
				}
			}
		}
		final int dzEnd = hasZ1 ? 2 : 1;
		final int dxEnd = hasX1 ? 2 : 1;
		for (int dz = 0; dz < dzEnd; dz++) {
			final int cz = gz + dz;
			final int cRow = cz * dim;
			final int cPadRow = (cz + 1) * pad + 1;
			final int bcz0 = Float.floatToRawIntBits((float) (cz * cellSize));
			final int bcz1 = Float.floatToRawIntBits((float) ((cz + 1) * cellSize));
			for (int dx = 0; dx < dxEnd; dx++) {
				final int cx = gx + dx;
				final short wy = this.padWaterY[cPadRow + cx];
				if (wy <= WATER_SKIP_Y) {
					continue;
				}
				final int idx = cRow + cx;
				final int cl = this.waterCL[idx];
				// water_still carries native translucency alpha, so vertex alpha stays 255 (exact vanilla match)
				int tint = WebLodMaterials.atlasWaterTintFor(cl & 0xFFFFFF);
				int abgr = rgbToAbgrShaded(tint, 255, SHADE_TOP);
				int light = packVertexLight(cl & 0xFF000000);
				emitTopQuadWaterBits(
					Float.floatToRawIntBits((float) (cx * cellSize)),
					Float.floatToRawIntBits((float) ((cx + 1) * cellSize)),
					Float.floatToRawIntBits((float) wy + WATER_SURFACE_OFFSET),
					bcz0, bcz1, bu0, bv0, bu1, bv1, abgr, light);
			}
		}
	}

	private void emitAtlasWaterSkirts(
		final int dim,
		final int pad,
		final int cellSize,
		final WebLodMaterials.AtlasUvCache atlas
	) {
		final int bu0 = atlas.waterU0Bits;
		final int bv0 = atlas.waterV0Bits;
		final int bu1 = atlas.waterU1Bits;
		final int bv1 = atlas.waterV1Bits;

		for (int gz = 0; gz < dim; gz++) {
			final int row = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			final int northPad = gz * pad + 1;
			final int southPad = (gz + 2) * pad + 1;
			final int bz0 = Float.floatToRawIntBits((float) (gz * cellSize));
			final int bz1 = Float.floatToRawIntBits((float) ((gz + 1) * cellSize));
			for (int gx = 0; gx < dim; gx++) {
				final int pIdx = padRow + gx;
				final short wy = this.padWaterY[pIdx];
				if (wy <= WATER_SKIP_Y) {
					continue;
				}
				final int floorY = findWaterSkirtFloorY(pIdx, wy);
				final float yTop = (float) wy + WATER_SURFACE_OFFSET;
				final float yBot = (float) floorY;
				if (yTop <= yBot + 0.05F) {
					continue;
				}
				final int idx = row + gx;
				final int cl = this.waterCL[idx];
				final int tint = WebLodMaterials.atlasWaterTintFor(cl & 0xFFFFFF);
				final int light = packVertexLight(cl & 0xFF000000);
				final int bx0 = Float.floatToRawIntBits((float) (gx * cellSize));
				final int bx1 = Float.floatToRawIntBits((float) ((gx + 1) * cellSize));
				final int by0 = Float.floatToRawIntBits(yBot);
				final int by1 = Float.floatToRawIntBits(yTop);

				if (isWaterSideExposed(wy, northPad + gx)) {
					emitNorthQuadWaterBits(bx0, bx1, by0, by1, bz0, bu0, bv0, bu1, bv1, rgbToAbgrShaded(tint, 255, SHADE_NS), light);
				}
				if (isWaterSideExposed(wy, southPad + gx)) {
					emitSouthQuadWaterBits(bx0, bx1, by0, by1, bz1, bu0, bv0, bu1, bv1, rgbToAbgrShaded(tint, 255, SHADE_NS), light);
				}
				if (isWaterSideExposed(wy, pIdx - 1)) {
					emitWestQuadWaterBits(bx0, by0, by1, bz0, bz1, bu0, bv0, bu1, bv1, rgbToAbgrShaded(tint, 255, SHADE_EW), light);
				}
				if (isWaterSideExposed(wy, pIdx + 1)) {
					emitEastQuadWaterBits(bx1, by0, by1, bz0, bz1, bu0, bv0, bu1, bv1, rgbToAbgrShaded(tint, 255, SHADE_EW), light);
				}
			}
		}
	}

	// ---- Mid/Far Greedy-Merged Emitters (Tileable 64x64 Minecraft Pixel-Grain Sampler0) ----

	private void emitGreedySolidTops(final int dim, final int pad, final int cellSize, final boolean anyBorderCell) {
		final int[] spans = this.activeSpans;
		final short[] pSY = this.padSolidY;
		final int[] mKey = this.solidMergeKey;
		final boolean[] bCell = this.borderCell;
		Arrays.fill(spans, 0, dim, 0);

		for (int gz = 0; gz < dim; gz++) {
			final int row = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			for (int gx = 0; gx < dim;) {
				final int span = spans[gx];
				if ((span >>> 8) > gz) {
					gx = span & 255;
					continue;
				}
				final int idx = row + gx;
				final short sy = pSY[padRow + gx];
				if (sy <= VANILLA_SKIP_Y) {
					gx++;
					continue;
				}
				final int key = mKey[idx];
				final boolean sink = anyBorderCell && bCell[idx];

				// Expand along +X (single-int key compares light + rgb in 1 load!)
				int w = 1;
				if (!anyBorderCell) {
					while (gx + w < dim) {
						int nIdx = idx + w;
						if ((spans[gx + w] >>> 8) > gz || pSY[padRow + gx + w] != sy || mKey[nIdx] != key) {
							break;
						}
						w++;
					}
				} else {
					while (gx + w < dim) {
						int nIdx = idx + w;
						if ((spans[gx + w] >>> 8) > gz || pSY[padRow + gx + w] != sy || mKey[nIdx] != key || bCell[nIdx] != sink) {
							break;
						}
						w++;
					}
				}

				// Expand along +Z
				int h = 1;
				if (!anyBorderCell) {
					outerZFast:
					while (gz + h < dim) {
						int nextRow = (gz + h) * dim + gx;
						int nextPadRow = (gz + h + 1) * pad + 1 + gx;
						for (int k = 0; k < w; k++) {
							int nIdx = nextRow + k;
							if (pSY[nextPadRow + k] != sy || mKey[nIdx] != key) {
								break outerZFast;
							}
						}
						h++;
					}
				} else {
					outerZBorder:
					while (gz + h < dim) {
						int nextRow = (gz + h) * dim + gx;
						int nextPadRow = (gz + h + 1) * pad + 1 + gx;
						for (int k = 0; k < w; k++) {
							int nIdx = nextRow + k;
							if (pSY[nextPadRow + k] != sy || mKey[nIdx] != key || bCell[nIdx] != sink) {
								break outerZBorder;
							}
						}
						h++;
					}
				}

				if (h > 1) {
					spans[gx] = ((gz + h) << 8) | (gx + w);
				}

				float x0 = (float) (gx * cellSize);
				float x1 = (float) ((gx + w) * cellSize);
				float z0 = (float) (gz * cellSize);
				float z1 = (float) ((gz + h) * cellSize);
				float y = (float) (sy + 1) - (sink ? BORDER_SINK_Y : 0.0F);
				int abgr = rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(key & 0xFFFFFF), 255, SHADE_TOP);
				int light = packVertexLight(key & 0xFF000000);
				emitTopQuadOpaque(x0, x1, y, z0, z1,
					x0 * GRAIN_UV_SCALE, z0 * GRAIN_UV_SCALE, x1 * GRAIN_UV_SCALE, z1 * GRAIN_UV_SCALE,
					abgr, light);
				gx += w;
			}
		}
	}

	private void emitGreedySolidSkirts(
		final int dim,
		final int pad,
		final int cellSize,
		final int mip,
		final int worldMinY,
		final boolean anyBorderCell
	) {
		final int edgeSeal = edgeSealDepth(mip, cellSize);
		final short[] pSY = this.padSolidY;
		final int[] topRgbArr = this.solidTopRgb;
		final int[] sCL = this.solidCL;
		final byte[] wDepth = this.solidWaterDepth;
		final boolean[] bCell = this.borderCell;

		// NORTH (-Z) and SOUTH (+Z) skirts: scan along X per Z row
		for (int gz = 0; gz < dim; gz++) {
			final int row = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			final int northPadRow = gz * pad + 1;
			final int southPadRow = (gz + 2) * pad + 1;
			final boolean isNorthEdge = (gz == 0);
			final boolean isSouthEdge = (gz == dim - 1);

			// NORTH (-Z)
			int gx = 0;
			while (gx < dim) {
				int idx = row + gx;
				short sy = pSY[padRow + gx];
				if (sy <= VANILLA_SKIP_Y) {
					gx++;
					continue;
				}
				boolean sink = anyBorderCell && bCell[idx];
				int sealN = (isNorthEdge && !sink) ? edgeSeal : 0;
				int bottom = skirtBottom(sy, pSY[northPadRow + gx], worldMinY, sealN, wDepth[idx] != 0);
				if (bottom >= sy + 1) {
					gx++;
					continue;
				}
				int top = sy + 1;
				int baseTopRgb = topRgbArr[idx];
				int drop = top - bottom;
				int rgb = cliffColor(baseTopRgb, drop, top);
				int lightBits = sCL[idx] & 0xFF000000;
				int w = 1;
				while (gx + w < dim) {
					int nIdx = row + gx + w;
					short nSy = pSY[padRow + gx + w];
					if (nSy != sy || (anyBorderCell && bCell[nIdx] != sink)) break;
					int nBot = skirtBottom(nSy, pSY[northPadRow + gx + w], worldMinY, sealN, wDepth[nIdx] != 0);
					if (nBot != bottom) break;
					if ((sCL[nIdx] & 0xFF000000) != lightBits) break;
					int nTopRgb = topRgbArr[nIdx];
					if (nTopRgb != baseTopRgb && cliffColor(nTopRgb, drop, top) != rgb) break;
					w++;
				}
				float x0 = (float) (gx * cellSize);
				float x1 = (float) ((gx + w) * cellSize);
				float z = (float) (gz * cellSize);
				float y1 = (float) top - (sink ? BORDER_SINK_Y : 0.0F);
				float y0 = (float) bottom - (sink ? BORDER_SINK_Y : 0.0F);
				emitNorthQuadOpaque(x0, x1, y0, y1, z,
					x0 * GRAIN_UV_SCALE, y1 * GRAIN_UV_SCALE, x1 * GRAIN_UV_SCALE, y0 * GRAIN_UV_SCALE,
					rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(rgb), 255, SHADE_NS), packVertexLight(lightBits));
				gx += w;
			}

			// SOUTH (+Z)
			gx = 0;
			while (gx < dim) {
				int idx = row + gx;
				short sy = pSY[padRow + gx];
				if (sy <= VANILLA_SKIP_Y) {
					gx++;
					continue;
				}
				boolean sink = anyBorderCell && bCell[idx];
				int sealS = (isSouthEdge && !sink) ? edgeSeal : 0;
				int bottom = skirtBottom(sy, pSY[southPadRow + gx], worldMinY, sealS, wDepth[idx] != 0);
				if (bottom >= sy + 1) {
					gx++;
					continue;
				}
				int top = sy + 1;
				int baseTopRgb = topRgbArr[idx];
				int drop = top - bottom;
				int rgb = cliffColor(baseTopRgb, drop, top);
				int lightBits = sCL[idx] & 0xFF000000;
				int w = 1;
				while (gx + w < dim) {
					int nIdx = row + gx + w;
					short nSy = pSY[padRow + gx + w];
					if (nSy != sy || (anyBorderCell && bCell[nIdx] != sink)) break;
					int nBot = skirtBottom(nSy, pSY[southPadRow + gx + w], worldMinY, sealS, wDepth[nIdx] != 0);
					if (nBot != bottom) break;
					if ((sCL[nIdx] & 0xFF000000) != lightBits) break;
					int nTopRgb = topRgbArr[nIdx];
					if (nTopRgb != baseTopRgb && cliffColor(nTopRgb, drop, top) != rgb) break;
					w++;
				}
				float x0 = (float) (gx * cellSize);
				float x1 = (float) ((gx + w) * cellSize);
				float z = (float) ((gz + 1) * cellSize);
				float y1 = (float) top - (sink ? BORDER_SINK_Y : 0.0F);
				float y0 = (float) bottom - (sink ? BORDER_SINK_Y : 0.0F);
				emitSouthQuadOpaque(x0, x1, y0, y1, z,
					x0 * GRAIN_UV_SCALE, y1 * GRAIN_UV_SCALE, x1 * GRAIN_UV_SCALE, y0 * GRAIN_UV_SCALE,
					rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(rgb), 255, SHADE_NS), packVertexLight(lightBits));
				gx += w;
			}
		}

		// WEST (-X) and EAST (+X) skirts: scan along Z per X column
		for (int gx = 0; gx < dim; gx++) {
			final boolean isWestEdge = (gx == 0);
			final boolean isEastEdge = (gx == dim - 1);

			// WEST (-X)
			int gz = 0;
			while (gz < dim) {
				int idx = gz * dim + gx;
				int pIdx = (gz + 1) * pad + gx + 1;
				short sy = pSY[pIdx];
				if (sy <= VANILLA_SKIP_Y) {
					gz++;
					continue;
				}
				boolean sink = anyBorderCell && bCell[idx];
				int sealW = (isWestEdge && !sink) ? edgeSeal : 0;
				int bottom = skirtBottom(sy, pSY[pIdx - 1], worldMinY, sealW, wDepth[idx] != 0);
				if (bottom >= sy + 1) {
					gz++;
					continue;
				}
				int top = sy + 1;
				int baseTopRgb = topRgbArr[idx];
				int drop = top - bottom;
				int rgb = cliffColor(baseTopRgb, drop, top);
				int lightBits = sCL[idx] & 0xFF000000;
				int h = 1;
				while (gz + h < dim) {
					int nIdx = (gz + h) * dim + gx;
					int npIdx = (gz + h + 1) * pad + gx + 1;
					short nSy = pSY[npIdx];
					if (nSy != sy || (anyBorderCell && bCell[nIdx] != sink)) break;
					int nBot = skirtBottom(nSy, pSY[npIdx - 1], worldMinY, sealW, wDepth[nIdx] != 0);
					if (nBot != bottom) break;
					if ((sCL[nIdx] & 0xFF000000) != lightBits) break;
					int nTopRgb = topRgbArr[nIdx];
					if (nTopRgb != baseTopRgb && cliffColor(nTopRgb, drop, top) != rgb) break;
					h++;
				}
				float x = (float) (gx * cellSize);
				float z0 = (float) (gz * cellSize);
				float z1 = (float) ((gz + h) * cellSize);
				float y1 = (float) top - (sink ? BORDER_SINK_Y : 0.0F);
				float y0 = (float) bottom - (sink ? BORDER_SINK_Y : 0.0F);
				emitWestQuadOpaque(x, y0, y1, z0, z1,
					z0 * GRAIN_UV_SCALE, y1 * GRAIN_UV_SCALE, z1 * GRAIN_UV_SCALE, y0 * GRAIN_UV_SCALE,
					rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(rgb), 255, SHADE_EW), packVertexLight(lightBits));
				gz += h;
			}

			// EAST (+X)
			gz = 0;
			while (gz < dim) {
				int idx = gz * dim + gx;
				int pIdx = (gz + 1) * pad + gx + 1;
				short sy = pSY[pIdx];
				if (sy <= VANILLA_SKIP_Y) {
					gz++;
					continue;
				}
				boolean sink = anyBorderCell && bCell[idx];
				int sealE = (isEastEdge && !sink) ? edgeSeal : 0;
				int bottom = skirtBottom(sy, pSY[pIdx + 1], worldMinY, sealE, wDepth[idx] != 0);
				if (bottom >= sy + 1) {
					gz++;
					continue;
				}
				int top = sy + 1;
				int baseTopRgb = topRgbArr[idx];
				int drop = top - bottom;
				int rgb = cliffColor(baseTopRgb, drop, top);
				int lightBits = sCL[idx] & 0xFF000000;
				int h = 1;
				while (gz + h < dim) {
					int nIdx = (gz + h) * dim + gx;
					int npIdx = (gz + h + 1) * pad + gx + 1;
					short nSy = pSY[npIdx];
					if (nSy != sy || (anyBorderCell && bCell[nIdx] != sink)) break;
					int nBot = skirtBottom(nSy, pSY[npIdx + 1], worldMinY, sealE, wDepth[nIdx] != 0);
					if (nBot != bottom) break;
					if ((sCL[nIdx] & 0xFF000000) != lightBits) break;
					int nTopRgb = topRgbArr[nIdx];
					if (nTopRgb != baseTopRgb && cliffColor(nTopRgb, drop, top) != rgb) break;
					h++;
				}
				float x = (float) ((gx + 1) * cellSize);
				float z0 = (float) (gz * cellSize);
				float z1 = (float) ((gz + h) * cellSize);
				float y1 = (float) top - (sink ? BORDER_SINK_Y : 0.0F);
				float y0 = (float) bottom - (sink ? BORDER_SINK_Y : 0.0F);
				emitEastQuadOpaque(x, y0, y1, z0, z1,
					z0 * GRAIN_UV_SCALE, y1 * GRAIN_UV_SCALE, z1 * GRAIN_UV_SCALE, y0 * GRAIN_UV_SCALE,
					rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(rgb), 255, SHADE_EW), packVertexLight(lightBits));
				gz += h;
			}
		}
	}

	/**
	 * Unified multi-span solid geometry emitter for regions containing exposed overhangs, stacked
	 * Amplified arches, cave mouths, floating islands, or 3D trees (Mip 0..4, Atlas &amp; Grain).
	 *
	 * <p>Emits every Span 0 side skirt, Span 0 underside, and all extra lower spans (top, exact
	 * interval-subtracted cardinal sides {@code mySpan \ union(neighborSpans)}, and underside) with
	 * zero special-case cave-wall hacks, zero hanging curtains, and zero vertical slits.
	 */
	private void emitMultiSpanSolidGeometry(
		final int dim,
		final int pad,
		final int cellSize,
		final int mip,
		final int worldMinY,
		final boolean lowEnd,
		final boolean useAtlas,
		final WebLodMaterials.@Nullable AtlasUvCache atlas
	) {
		final int edgeSeal = edgeSealDepth(mip, cellSize);
		final short[] pSY = this.padSolidY;
		final short[] pBot = this.padSolidBottomY;
		final int[] pMeta = this.padExtraSpanMeta;
		final short[] pWY = this.padWaterY;
		final int[] topU0Bits = useAtlas ? atlas.topU0Bits : null;
		final int[] topV0Bits = useAtlas ? atlas.topV0Bits : null;
		final int[] topU1Bits = useAtlas ? atlas.topU1Bits : null;
		final int[] topV1Bits = useAtlas ? atlas.topV1Bits : null;

		for (int gz = 0; gz < dim; gz++) {
			final int row = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			final int northPadRow = gz * pad + 1;
			final int southPadRow = (gz + 2) * pad + 1;
			final boolean isNorthEdge = (gz == 0);
			final boolean isSouthEdge = (gz == dim - 1);
			final float fz0 = (float) (gz * cellSize);
			final float fz1 = (float) ((gz + 1) * cellSize);
			final int bz0 = Float.floatToRawIntBits(fz0);
			final int bz1 = Float.floatToRawIntBits(fz1);

			for (int gx = 0; gx < dim; gx++) {
				final int pIdx = padRow + gx;
				final short sy = pSY[pIdx];
				if (sy <= VANILLA_SKIP_Y) {
					continue;
				}
				final int idx = row + gx;
				final boolean sink = this.borderCell[idx];
				final float sinkOff = sink ? BORDER_SINK_Y : 0.0F;
				final float fx0 = (float) (gx * cellSize);
				final float fx1 = (float) ((gx + 1) * cellSize);
				final int bx0 = Float.floatToRawIntBits(fx0);
				final int bx1 = Float.floatToRawIntBits(fx1);

				final int nP = northPadRow + gx;
				final int sP = southPadRow + gx;
				final int wP = pIdx - 1;
				final int eP = pIdx + 1;
				final int sealN = (isNorthEdge && !sink) ? edgeSeal : 0;
				final int sealS = (isSouthEdge && !sink) ? edgeSeal : 0;
				final int sealW = (gx == 0 && !sink) ? edgeSeal : 0;
				final int sealE = (gx == dim - 1 && !sink) ? edgeSeal : 0;

				final short s0Bot = pBot[pIdx];
				final int s0CL = this.solidCL[idx];
				final int s0Light = packVertexLight(s0CL & 0xFF000000);
				final int s0RawRgb = this.solidTopRgb[idx];
				final byte s0Mat = useAtlas ? this.solidMatGrid[idx] : WebLodMaterials.MAT_NONE;
				final int s0WaterDepth = this.solidWaterDepth[idx] & 0xFF;

				// 1. Span 0 exact interval-subtracted cardinal side walls
				emitSpanSidesAgainstNeighbor(0, nP, 0, sy, s0Bot, worldMinY, sealN, s0WaterDepth,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, s0Mat, s0RawRgb, s0Light, lowEnd, useAtlas, atlas);
				emitSpanSidesAgainstNeighbor(1, sP, 0, sy, s0Bot, worldMinY, sealS, s0WaterDepth,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, s0Mat, s0RawRgb, s0Light, lowEnd, useAtlas, atlas);
				emitSpanSidesAgainstNeighbor(2, wP, 0, sy, s0Bot, worldMinY, sealW, s0WaterDepth,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, s0Mat, s0RawRgb, s0Light, lowEnd, useAtlas, atlas);
				emitSpanSidesAgainstNeighbor(3, eP, 0, sy, s0Bot, worldMinY, sealE, s0WaterDepth,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, s0Mat, s0RawRgb, s0Light, lowEnd, useAtlas, atlas);

				if (s0Bot == EMPTY_Y) {
					continue;
				}

				final int meta = pMeta[pIdx];
				final int off = meta >>> 4;
				final int cnt = meta & 0xF;

				// 2. Span 0 underside ceiling quad (-Y)
				final int s0UnderLight = (cnt > 0)
					? packVertexLight(this.regExtraCL[off] & 0xFF000000)
					: capPackedLightSky(s0Light, 10);
				emitSpanUndersideQuad(s0Bot, sinkOff, fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1,
					s0Mat, s0RawRgb, s0UnderLight, useAtlas, atlas);

				if (cnt <= 0) {
					continue;
				}

				// 3. Lower spans 1..cnt (top + exact interval-subtracted cardinal sides + finite undersides)
				final short wy = pWY[pIdx];
				int prevBot = s0Bot;
				for (int k = 0; k < cnt; k++) {
					final int ei = off + k;
					final short eTop = this.regExtraTopY[ei];
					final short eBot = this.regExtraBotY[ei];
					final int eCL = this.regExtraCL[ei];
					final int eLight = packVertexLight(eCL & 0xFF000000);
					final int eRawRgb = eCL & 0xFFFFFF;
					final byte eMat = useAtlas ? this.regExtraMat[ei] : WebLodMaterials.MAT_NONE;
					final int eWaterDepth = (wy > WATER_SKIP_Y && wy > eTop && wy < prevBot)
						? Math.min(24, wy - eTop)
						: 0;
					final int eRgb = (!useAtlas && eWaterDepth > 0) ? tintUnderwaterSeabed(eRawRgb, eWaterDepth) : eRawRgb;

					// 3a. Top quad (+Y)
					final int byTop = Float.floatToRawIntBits((float) (eTop + 1) - sinkOff);
					if (useAtlas) {
						final int sm = WebLodMaterials.clampIndex(eMat);
						int topTint = WebLodMaterials.atlasTintFor(eMat, eRawRgb);
						if (eWaterDepth > 0) {
							topTint = tintUnderwaterSeabed(topTint, eWaterDepth);
						}
						final int topAbgr = rgbToAbgrShaded(topTint, 255, SHADE_TOP);
						emitTopQuadOpaqueBits(bx0, bx1, byTop, bz0, bz1,
							topU0Bits[sm], topV0Bits[sm], topU1Bits[sm], topV1Bits[sm], topAbgr, eLight);
					} else {
						final int topAbgr = rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(eRgb), 255, SHADE_TOP);
						emitTopQuadOpaqueBits(bx0, bx1, byTop, bz0, bz1,
							Float.floatToRawIntBits(fx0 * GRAIN_UV_SCALE), Float.floatToRawIntBits(fz0 * GRAIN_UV_SCALE),
							Float.floatToRawIntBits(fx1 * GRAIN_UV_SCALE), Float.floatToRawIntBits(fz1 * GRAIN_UV_SCALE),
							topAbgr, eLight);
					}

					// 3b. Exact interval-subtracted cardinal side walls (seal grounded bottom floor edges too)
					final int spanIdx = k + 1;
					final boolean groundedExtra = (eBot == EMPTY_Y);
					emitSpanSidesAgainstNeighbor(0, nP, spanIdx, eTop, eBot, worldMinY, groundedExtra ? sealN : 0, eWaterDepth,
						fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, eMat, eRgb, eLight, lowEnd, useAtlas, atlas);
					emitSpanSidesAgainstNeighbor(1, sP, spanIdx, eTop, eBot, worldMinY, groundedExtra ? sealS : 0, eWaterDepth,
						fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, eMat, eRgb, eLight, lowEnd, useAtlas, atlas);
					emitSpanSidesAgainstNeighbor(2, wP, spanIdx, eTop, eBot, worldMinY, groundedExtra ? sealW : 0, eWaterDepth,
						fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, eMat, eRgb, eLight, lowEnd, useAtlas, atlas);
					emitSpanSidesAgainstNeighbor(3, eP, spanIdx, eTop, eBot, worldMinY, groundedExtra ? sealE : 0, eWaterDepth,
						fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, eMat, eRgb, eLight, lowEnd, useAtlas, atlas);

					// 3c. Underside ceiling quad (-Y) for finite lower spans (e.g. middle Amplified arches!)
					if (eBot != EMPTY_Y) {
						final int eUnderLight = (k + 1 < cnt)
							? packVertexLight(this.regExtraCL[ei + 1] & 0xFF000000)
							: capPackedLightSky(eLight, 10);
						emitSpanUndersideQuad(eBot, sinkOff, fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1,
							eMat, eRgb, eUnderLight, useAtlas, atlas);
						prevBot = eBot;
					} else {
						break;
					}
				}
			}
		}
	}

	private void emitSpanUndersideQuad(
		final short spanBot,
		final float sinkOff,
		final float fx0,
		final float fx1,
		final float fz0,
		final float fz1,
		final int bx0,
		final int bx1,
		final int bz0,
		final int bz1,
		final byte mat,
		final int rawRgb,
		final int underLight,
		final boolean useAtlas,
		final WebLodMaterials.@Nullable AtlasUvCache atlas
	) {
		final int byUnder = Float.floatToRawIntBits((float) spanBot - sinkOff);
		if (useAtlas) {
			final int m = WebLodMaterials.clampIndex(mat);
			final int underAbgr = rgbToAbgrShaded(WebLodMaterials.atlasCliffTintFor(mat, rawRgb, true), 255, SHADE_BOTTOM);
			emitBottomQuadOpaqueBits(bx0, bx1, byUnder, bz0, bz1,
				atlas.cliffDeepU0Bits[m], atlas.cliffDeepV0Bits[m], atlas.cliffDeepU1Bits[m], atlas.cliffDeepV1Bits[m],
				underAbgr, underLight);
		} else {
			final int underRgb = cliffColor(rawRgb, 4, spanBot);
			final int underAbgr = rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(underRgb), 255, SHADE_BOTTOM);
			emitBottomQuadOpaqueBits(bx0, bx1, byUnder, bz0, bz1,
				Float.floatToRawIntBits(fx0 * GRAIN_UV_SCALE), Float.floatToRawIntBits(fz0 * GRAIN_UV_SCALE),
				Float.floatToRawIntBits(fx1 * GRAIN_UV_SCALE), Float.floatToRawIntBits(fz1 * GRAIN_UV_SCALE),
				underAbgr, underLight);
		}
	}

	/**
	 * Computes exact vertical interval set-difference {@code [segLo, spanTop+1) \ union(neighborSpans)}
	 * in O(K) with zero allocations and emits every exposed side sub-segment.
	 */
	private void emitSpanSidesAgainstNeighbor(
		final int dir,
		final int nbPIdx,
		final int spanIdx,
		final short spanTop,
		final short spanBot,
		final int worldMinY,
		final int sealDepth,
		final int waterDepth,
		final float fx0,
		final float fx1,
		final float fz0,
		final float fz1,
		final int bx0,
		final int bx1,
		final int bz0,
		final int bz1,
		final int cellSize,
		final float sinkOff,
		final byte mat,
		final int rawRgb,
		final int spanLight,
		final boolean lowEnd,
		final boolean useAtlas,
		final WebLodMaterials.@Nullable AtlasUvCache atlas
	) {
		final int myHi = spanTop + 1;
		final boolean isGrounded = (spanBot == EMPTY_Y);
		final int spanThickness = isGrounded ? 0 : (spanTop - spanBot + 1);
		final short nbSy = this.padSolidY[nbPIdx];
		final short nbBot0 = (nbSy > VANILLA_SKIP_Y) ? this.padSolidBottomY[nbPIdx] : EMPTY_Y;

		final int segLo;
		boolean skipNbGrounded = false;

		if (!isGrounded) {
			segLo = spanBot;
		} else if (nbSy == EMPTY_Y) {
			final boolean deepSeabed = (waterDepth >= DEEP_SEABED_COALESCE_DEPTH && spanTop < 62);
			segLo = deepSeabed ? myHi : Math.max(worldMinY, myHi - EDGE_SKIRT_DEPTH_DRY);
			if (segLo < myHi) {
				emitExposedSideSegment(dir, spanIdx, spanTop, isGrounded, spanThickness, EMPTY_Y, segLo, myHi,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
			}
			return;
		} else if (nbSy == VANILLA_SKIP_Y) {
			int depth = (waterDepth != 0) ? VANILLA_BORDER_SKIRT_DEPTH_WATER : VANILLA_BORDER_SKIRT_DEPTH_DRY;
			segLo = Math.max(worldMinY, myHi - depth);
			if (segLo < myHi) {
				emitExposedSideSegment(dir, spanIdx, spanTop, isGrounded, spanThickness, EMPTY_Y, segLo, myHi,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
			}
			return;
		} else if (nbBot0 == EMPTY_Y) {
			// Fast path: both spans are grounded 1-span columns
			int bot = nbSy + 1;
			if (sealDepth > 0 && nbSy <= spanTop) {
				bot = Math.max(worldMinY, Math.min(bot, myHi) - sealDepth);
			}
			if (bot < myHi) {
				emitExposedSideSegment(dir, spanIdx, spanTop, true, 0, EMPTY_Y, bot, myHi,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
			}
			return;
		} else {
			final int nbMeta = this.padExtraSpanMeta[nbPIdx];
			final int nbOff = nbMeta >>> 4;
			final int nbCnt = nbMeta & 0xF;
			if (nbCnt > 0 && this.regExtraBotY[nbOff + nbCnt - 1] == EMPTY_Y) {
				short nbGroundTop = this.regExtraTopY[nbOff + nbCnt - 1];
				int bot = nbGroundTop + 1;
				if (sealDepth > 0 && nbGroundTop <= spanTop) {
					bot = Math.max(worldMinY, Math.min(bot, myHi) - sealDepth);
					skipNbGrounded = true;
				}
				segLo = bot;
			} else {
				// Neighbor has only finite floating spans (no grounded floor below): always emit solid wall without void curtain
				short nbLowestBot = (nbCnt > 0) ? this.regExtraBotY[nbOff + nbCnt - 1] : nbBot0;
				segLo = Math.max(worldMinY, Math.min(nbLowestBot, myHi - EDGE_SKIRT_DEPTH_DRY));
			}
		}

		if (segLo >= myHi) {
			return;
		}
		if (nbSy <= VANILLA_SKIP_Y) {
			emitExposedSideSegment(dir, spanIdx, spanTop, isGrounded, spanThickness, EMPTY_Y, segLo, myHi,
				fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
			return;
		}

		// Top-to-bottom subtraction of neighbor's disjoint solid spans from [segLo, myHi)
		int curHi = myHi;
		final int nbHi0 = nbSy + 1;
		final int nbLo0 = (nbBot0 == EMPTY_Y) ? Integer.MIN_VALUE : nbBot0;
		if (!(skipNbGrounded && nbBot0 == EMPTY_Y) && nbLo0 < curHi) {
			if (nbHi0 <= segLo) {
				emitExposedSideSegment(dir, spanIdx, spanTop, isGrounded, spanThickness, nbBot0, segLo, curHi,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
				return;
			}
			if (nbHi0 < curHi) {
				emitExposedSideSegment(dir, spanIdx, spanTop, isGrounded, spanThickness, nbBot0, Math.max(segLo, nbHi0), curHi,
					fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
			}
			if (nbLo0 < curHi) {
				curHi = nbLo0;
			}
		}

		if (nbBot0 != EMPTY_Y && curHi > segLo) {
			final int nbMeta = this.padExtraSpanMeta[nbPIdx];
			final int nbOff = nbMeta >>> 4;
			final int nbCnt = nbMeta & 0xF;
			for (int ni = 0; ni < nbCnt && curHi > segLo; ni++) {
				final short nBot = this.regExtraBotY[nbOff + ni];
				if (skipNbGrounded && nBot == EMPTY_Y) {
					break;
				}
				final int nbHi = this.regExtraTopY[nbOff + ni] + 1;
				final int nbLo = (nBot == EMPTY_Y) ? Integer.MIN_VALUE : nBot;
				if (nbLo >= curHi) {
					continue;
				}
				if (nbHi <= segLo) {
					break;
				}
				if (nbHi < curHi) {
					emitExposedSideSegment(dir, spanIdx, spanTop, isGrounded, spanThickness, nbBot0, Math.max(segLo, nbHi), curHi,
						fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
				}
				if (nbLo < curHi) {
					curHi = nbLo;
				}
			}
		}

		if (curHi > segLo) {
			emitExposedSideSegment(dir, spanIdx, spanTop, isGrounded, spanThickness, nbBot0, segLo, curHi,
				fx0, fx1, fz0, fz1, bx0, bx1, bz0, bz1, cellSize, sinkOff, mat, rawRgb, spanLight, waterDepth, lowEnd, useAtlas, atlas);
		}
	}

	private void emitExposedSideSegment(
		final int dir,
		final int spanIdx,
		final short spanTop,
		final boolean isGrounded,
		final int spanThickness,
		final short nbBot0,
		final int subBot,
		final int subTop,
		final float fx0,
		final float fx1,
		final float fz0,
		final float fz1,
		final int bx0,
		final int bx1,
		final int bz0,
		final int bz1,
		final int cellSize,
		final float sinkOff,
		final byte mat,
		final int rawRgb,
		final int spanLight,
		final int waterDepth,
		final boolean lowEnd,
		final boolean useAtlas,
		final WebLodMaterials.@Nullable AtlasUvCache atlas
	) {
		if (subBot >= subTop) {
			return;
		}
		final int spanTopSurf = spanTop + 1;
		int segLight = spanLight;
		if (spanIdx == 0 && isGrounded && nbBot0 != EMPTY_Y && subTop <= nbBot0) {
			segLight = capPackedLightSky(spanLight, 7);
		}
		if (useAtlas) {
			emitAtlasFaceWithTrunkSplit(dir, bx0, bx1, bz0, bz1, subBot, subTop, spanTopSurf, isGrounded, spanThickness,
				cellSize, sinkOff, mat, rawRgb, segLight, waterDepth, lowEnd, atlas);
			return;
		}
		final int shade = (dir < 2) ? SHADE_NS : SHADE_EW;
		final int rgb = cliffColor(rawRgb, spanTopSurf - subBot, spanTopSurf);
		final int abgr = rgbToAbgrShaded(WebLodMaterials.grainSolidTintFor(rgb), 255, shade);
		final float fy0 = (float) subBot - sinkOff;
		final float fy1 = (float) subTop - sinkOff;
		if (dir == 0) {
			emitNorthQuadOpaque(fx0, fx1, fy0, fy1, fz0,
				fx0 * GRAIN_UV_SCALE, fy1 * GRAIN_UV_SCALE, fx1 * GRAIN_UV_SCALE, fy0 * GRAIN_UV_SCALE, abgr, segLight);
		} else if (dir == 1) {
			emitSouthQuadOpaque(fx0, fx1, fy0, fy1, fz1,
				fx0 * GRAIN_UV_SCALE, fy1 * GRAIN_UV_SCALE, fx1 * GRAIN_UV_SCALE, fy0 * GRAIN_UV_SCALE, abgr, segLight);
		} else if (dir == 2) {
			emitWestQuadOpaque(fx0, fy0, fy1, fz0, fz1,
				fz0 * GRAIN_UV_SCALE, fy1 * GRAIN_UV_SCALE, fz1 * GRAIN_UV_SCALE, fy0 * GRAIN_UV_SCALE, abgr, segLight);
		} else {
			emitEastQuadOpaque(fx1, fy0, fy1, fz0, fz1,
				fz0 * GRAIN_UV_SCALE, fy1 * GRAIN_UV_SCALE, fz1 * GRAIN_UV_SCALE, fy0 * GRAIN_UV_SCALE, abgr, segLight);
		}
	}

	private void emitGreedyWaterTops(final int dim, final int pad, final int cellSize) {
		final int[] spans = this.activeSpans;
		Arrays.fill(spans, 0, dim, 0);

		for (int gz = 0; gz < dim; gz++) {
			final int row = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			for (int gx = 0; gx < dim;) {
				final int span = spans[gx];
				if ((span >>> 8) > gz) {
					gx = span & 255;
					continue;
				}
				final int idx = row + gx;
				final short wy = this.padWaterY[padRow + gx];
				if (wy <= WATER_SKIP_Y) {
					gx++;
					continue;
				}
				final int cl = this.waterCL[idx];
				final byte alpha = this.waterAlpha[idx];

				int w = 1;
				while (gx + w < dim) {
					int nIdx = idx + w;
					if ((spans[gx + w] >>> 8) > gz
						|| this.padWaterY[padRow + gx + w] != wy
						|| this.waterCL[nIdx] != cl
						|| this.waterAlpha[nIdx] != alpha) {
						break;
					}
					w++;
				}

				int h = 1;
				outerZ:
				while (gz + h < dim) {
					int nextRow = (gz + h) * dim;
					int nextPadRow = (gz + h + 1) * pad + 1;
					for (int k = 0; k < w; k++) {
						int nIdx = nextRow + gx + k;
						if (this.padWaterY[nextPadRow + gx + k] != wy
							|| this.waterCL[nIdx] != cl
							|| this.waterAlpha[nIdx] != alpha) {
							break outerZ;
						}
					}
					h++;
				}

				if (h > 1) {
					spans[gx] = ((gz + h) << 8) | (gx + w);
				}

				float x0 = (float) (gx * cellSize);
				float x1 = (float) ((gx + w) * cellSize);
				float z0 = (float) (gz * cellSize);
				float z1 = (float) ((gz + h) * cellSize);
				float y = (float) wy + WATER_SURFACE_OFFSET;
				int grainRgb = WebLodMaterials.grainWaterTintFor(cl & 0xFFFFFF);
				int abgr = rgbToAbgrShaded(grainRgb, alpha & 0xFF, SHADE_TOP);
				int light = packVertexLight(cl & 0xFF000000);
				emitTopQuadWater(x0, x1, y, z0, z1,
					x0 * GRAIN_UV_SCALE, z0 * GRAIN_UV_SCALE, x1 * GRAIN_UV_SCALE, z1 * GRAIN_UV_SCALE,
					abgr, light);
				gx += w;
			}
		}
	}

	private void emitGreedyWaterSkirts(final int dim, final int pad, final int cellSize) {
		// Emit water side skirts only where water cascades over lower terrain or meets an empty boundary
		for (int gz = 0; gz < dim; gz++) {
			final int row = gz * dim;
			final int padRow = (gz + 1) * pad + 1;
			final int northPad = gz * pad + 1;
			final int southPad = (gz + 2) * pad + 1;
			for (int gx = 0; gx < dim; gx++) {
				int idx = row + gx;
				int pIdx = padRow + gx;
				short wy = this.padWaterY[pIdx];
				if (wy <= WATER_SKIP_Y) continue;
				int floorY = findWaterSkirtFloorY(pIdx, wy);
				float yTop = (float) wy + WATER_SURFACE_OFFSET;
				float yBot = (float) floorY;
				if (yTop <= yBot + 0.05F) continue;

				int cl = this.waterCL[idx];
				int grainRgb = WebLodMaterials.grainWaterTintFor(cl & 0xFFFFFF);
				int a = this.waterAlpha[idx] & 0xFF;
				int light = packVertexLight(cl & 0xFF000000);
				float x0 = (float) (gx * cellSize);
				float x1 = (float) ((gx + 1) * cellSize);
				float z0 = (float) (gz * cellSize);
				float z1 = (float) ((gz + 1) * cellSize);

				// Check N, S, W, E neighbors for open water drops (waterfalls/aqueducts/cave rivers)
				if (isWaterSideExposed(wy, northPad + gx)) {
					emitNorthQuadWater(x0, x1, yBot, yTop, z0,
						x0 * GRAIN_UV_SCALE, yTop * GRAIN_UV_SCALE, x1 * GRAIN_UV_SCALE, yBot * GRAIN_UV_SCALE,
						rgbToAbgrShaded(grainRgb, a, SHADE_NS), light);
				}
				if (isWaterSideExposed(wy, southPad + gx)) {
					emitSouthQuadWater(x0, x1, yBot, yTop, z1,
						x0 * GRAIN_UV_SCALE, yTop * GRAIN_UV_SCALE, x1 * GRAIN_UV_SCALE, yBot * GRAIN_UV_SCALE,
						rgbToAbgrShaded(grainRgb, a, SHADE_NS), light);
				}
				if (isWaterSideExposed(wy, pIdx - 1)) {
					emitWestQuadWater(x0, yBot, yTop, z0, z1,
						z0 * GRAIN_UV_SCALE, yTop * GRAIN_UV_SCALE, z1 * GRAIN_UV_SCALE, yBot * GRAIN_UV_SCALE,
						rgbToAbgrShaded(grainRgb, a, SHADE_EW), light);
				}
				if (isWaterSideExposed(wy, pIdx + 1)) {
					emitEastQuadWater(x1, yBot, yTop, z0, z1,
						z0 * GRAIN_UV_SCALE, yTop * GRAIN_UV_SCALE, z1 * GRAIN_UV_SCALE, yBot * GRAIN_UV_SCALE,
						rgbToAbgrShaded(grainRgb, a, SHADE_EW), light);
				}
			}
		}
	}

	private int findWaterSkirtFloorY(final int pIdx, final short wy) {
		final short sy = this.padSolidY[pIdx];
		if (!this.regionHasOverhangs || this.padSolidBottomY[pIdx] == EMPTY_Y) {
			return sy > VANILLA_SKIP_Y ? (sy + 1) : (wy - 4);
		}
		if (sy > VANILLA_SKIP_Y) {
			if (wy > sy) {
				return sy + 1;
			}
			if (wy >= this.padSolidBottomY[pIdx]) {
				return wy + 1;
			}
		}
		final int meta = this.padExtraSpanMeta[pIdx];
		if (meta != 0) {
			final int off = meta >>> 4;
			final int cnt = meta & 0xF;
			for (int k = 0; k < cnt; k++) {
				final short eTop = this.regExtraTopY[off + k];
				if (eTop > VANILLA_SKIP_Y) {
					if (wy > eTop) {
						return eTop + 1;
					}
					final short eBot = this.regExtraBotY[off + k];
					if (eBot == EMPTY_Y || wy >= eBot) {
						return wy + 1;
					}
				}
			}
		}
		return wy - 4;
	}

	private boolean isWaterSideExposed(final short wy, final int nbPIdx) {
		final short nbWaterY = this.padWaterY[nbPIdx];
		final short nbSolidY = this.padSolidY[nbPIdx];
		if (!this.regionHasOverhangs || this.padSolidBottomY[nbPIdx] == EMPTY_Y) {
			return waterExposedSide(wy, nbWaterY, nbSolidY);
		}
		if (nbWaterY == WATER_SKIP_Y || (nbWaterY != EMPTY_Y && nbWaterY >= wy)) {
			return false;
		}
		if (nbSolidY <= VANILLA_SKIP_Y) {
			return false;
		}
		final short nbBot0 = this.padSolidBottomY[nbPIdx];
		if (wy <= nbSolidY && wy >= nbBot0) {
			return false;
		}
		if (wy > nbSolidY) {
			return true;
		}
		final int meta = this.padExtraSpanMeta[nbPIdx];
		if (meta == 0) {
			return true;
		}
		final int off = meta >>> 4;
		final int cnt = meta & 0xF;
		for (int k = 0; k < cnt; k++) {
			final short eTop = this.regExtraTopY[off + k];
			if (eTop <= VANILLA_SKIP_Y) {
				continue;
			}
			if (wy > eTop) {
				return true;
			}
			final short eBot = this.regExtraBotY[off + k];
			if (eBot == EMPTY_Y || wy >= eBot) {
				return false;
			}
		}
		return true;
	}

	private static boolean waterExposedSide(final short wy, final short nbWaterY, final short nbSolidY) {
		if (nbWaterY == WATER_SKIP_Y) {
			return false;
		}
		if (nbWaterY != EMPTY_Y && nbWaterY >= wy) {
			return false;
		}
		if (nbSolidY > VANILLA_SKIP_Y && nbSolidY >= wy) {
			return false;
		}
		// Only emit side face if neighbor actually has terrain lower than this water (waterfall)
		return nbSolidY > VANILLA_SKIP_Y && nbSolidY < wy;
	}

	static int skirtBottom(
		final short sy,
		final short nbSy,
		final int worldMinY,
		final boolean sealMipEdge,
		final boolean isUnderwater
	) {
		return skirtBottom(sy, nbSy, worldMinY, sealMipEdge ? 2 : 0, isUnderwater);
	}

	static int skirtBottom(
		final short sy,
		final short nbSy,
		final int worldMinY,
		final int sealDepth,
		final boolean isUnderwater
	) {
		if (nbSy == EMPTY_Y) {
			// Underwater seabeds never dangle void curtains below the ocean floor; dry frontier
			// terrain gets a crisp 3-block lip instead of a 16-block floating concrete wall.
			return isUnderwater ? (sy + 1) : Math.max(worldMinY, sy + 1 - EDGE_SKIRT_DEPTH_DRY);
		}
		if (nbSy == VANILLA_SKIP_Y) {
			int depth = isUnderwater ? VANILLA_BORDER_SKIRT_DEPTH_WATER : VANILLA_BORDER_SKIRT_DEPTH_DRY;
			return Math.max(worldMinY, sy + 1 - depth);
		}
		int bot = nbSy + 1;
		if (sealDepth > 0 && nbSy <= sy) {
			// Buried skirt on outer region edges seals inter-mip height step seams
			bot = Math.max(worldMinY, Math.min(bot, sy + 1) - sealDepth);
		}
		return bot;
	}

	private static int tintUnderwaterSeabed(final int rgb, final int depth) {
		int r = (rgb >> 16) & 0xFF;
		int g = (rgb >> 8) & 0xFF;
		int b = rgb & 0xFF;
		int keep = Math.max(96, 240 - depth * 7);
		r = (r * keep) >> 8;
		g = ((g * Math.min(255, keep + 10)) >> 8);
		b = Math.min(255, ((b * Math.min(255, keep + 28)) >> 8) + 8);
		return (r << 16) | (g << 8) | b;
	}

	static int cliffColor(final int topRgb, final int dropHeight) {
		return cliffColor(topRgb, dropHeight, 140);
	}

	static int cliffColor(final int topRgb, final int dropHeight, final int topY) {
		if (dropHeight <= 1) {
			return topRgb;
		}
		int r = (topRgb >> 16) & 0xFF;
		int g = (topRgb >> 8) & 0xFF;
		int b = topRgb & 0xFF;
		// Preserve conifer & deciduous tree canopies (including L4 snow-blended snowy taiga crowns
		// and oak/birch/dark-oak/jungle/mangrove/acacia crowns) so 3D trees on Mip 1..L4 hills
		// keep directionally-shaded foliage sides instead of turning into grey stone pillars.
		boolean isDarkConifer = (g >= r + 14) && (g >= b + 14) && (g <= 185) && (Math.abs(r - b) <= 10);
		if (isDarkConifer) {
			return topRgb;
		}
		if (dropHeight <= 7) {
			boolean isLeafGreen = (g >= r + 14) && (g >= b + 20) && (g <= 144) && (r <= 104);
			boolean isLeafOlive = (g >= b + 25) && (g <= 132) && (r <= 138) && (b <= 72) && (Math.abs(r - g) <= 18);
			if (isLeafGreen || isLeafOlive) {
				return topRgb;
			}
		}
		// Steep cliff below lush green grass OR yellow-olive savanna/swamp grass:
		// expose crisp Minecraft stone grey on drops >= 3 (earth dirt on gentle drop == 2),
		// while preserving bright desert sand, End stone, red sand, and badlands terracotta.
		boolean isGreenGrass = (g >= r + 6) && (g >= b + 8);
		boolean isSavannaGrass = (g >= b + 35) && (r <= 196) && (b <= 115) && (r - g <= 20) && (g - r <= 20);
		if (isGreenGrass || isSavannaGrass) {
			return dropHeight >= 3 ? 0x7F8286 : 0x886346;
		}
		// Steep alpine rock face beneath high-altitude snow-capped mountain peaks ONLY (topY >= 120),
		// so sea-level snow-capped Frozen Ocean icebergs (Y = 63..105) stay crisp white snow!
		if (topY >= 120 && dropHeight >= 4 && r >= 220 && g >= 225 && b >= 225) {
			return 0x82868B;
		}
		return topRgb;
	}

	private static int rgbToAbgrShaded(final int rgb, final int alpha, final int shade256) {
		int r = (((rgb >> 16) & 0xFF) * shade256) >> 8;
		int g = (((rgb >> 8) & 0xFF) * shade256) >> 8;
		int b = ((rgb & 0xFF) * shade256) >> 8;
		return ((alpha & 0xFF) << 24) | ((b & 0xFF) << 16) | ((g & 0xFF) << 8) | (r & 0xFF);
	}

	private static int packVertexLight(final int colorLightHighByte) {
		int block = (colorLightHighByte >>> 24) & 0xF;
		int sky = (colorLightHighByte >>> 28) & 0xF;
		return ((sky << 4) << 16) | (block << 4);
	}

	private void ensureOpaqueCap(final int extraInts) {
		int need = this.opaqueIntCount + extraInts;
		if (need > this.opaqueInts.length) {
			this.opaqueInts = Arrays.copyOf(this.opaqueInts, Math.max(need, this.opaqueInts.length << 1));
		}
	}

	private void ensureWaterCap(final int extraInts) {
		int need = this.waterIntCount + extraInts;
		if (need > this.waterInts.length) {
			this.waterInts = Arrays.copyOf(this.waterInts, Math.max(need, this.waterInts.length << 1));
		}
	}

	// ---- CCW Quad emitters matching DefaultVertexFormat.BLOCK (Position, Color, UV0, UV2) ----
	// Explicit (u0,v0)->(u0,v1)->(u1,v1)->(u1,v0) spans support both live AtlasIds.BLOCKS sprites and
	// world-scale repeating pixel-grain UVs with strictly non-zero dpdx/dpdy in sampleNearest/RGSS.
	// When ShaderBlockIds.active == true, UV2 high bytes carry exact 3-bit face normals + water mc_Entity;
	// when false, high bytes remain strictly 0 (pure vanilla lightmap coords).

	private void emitTopQuadOpaque(
		final float x0, final float x1, final float y, final float z0, final float z1,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitTopQuadOpaqueBits(
			Float.floatToRawIntBits(x0), Float.floatToRawIntBits(x1), Float.floatToRawIntBits(y),
			Float.floatToRawIntBits(z0), Float.floatToRawIntBits(z1),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitTopQuadOpaqueBits(
		final int bx0, final int bx1, final int by, final int bz0, final int bz1,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureOpaqueCap(28);
		int[] b = this.opaqueInts;
		int p = this.opaqueIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_UP) : light;
		// v0: (x0, y, z0)
		b[p] = bx0; b[p + 1] = by; b[p + 2] = bz0; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		// v1: (x0, y, z1)
		b[p + 7] = bx0; b[p + 8] = by; b[p + 9] = bz1; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		// v2: (x1, y, z1)
		b[p + 14] = bx1; b[p + 15] = by; b[p + 16] = bz1; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		// v3: (x1, y, z0)
		b[p + 21] = bx1; b[p + 22] = by; b[p + 23] = bz0; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.opaqueIntCount = p + 28;
	}

	private void emitBottomQuadOpaqueBits(
		final int bx0, final int bx1, final int by, final int bz0, final int bz1,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureOpaqueCap(28);
		int[] b = this.opaqueInts;
		int p = this.opaqueIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_DOWN) : light;
		// CCW facing -Y (visible from below looking up into caves/overhangs): (x0,z0)->(x1,z0)->(x1,z1)->(x0,z1)
		b[p] = bx0; b[p + 1] = by; b[p + 2] = bz0; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx1; b[p + 8] = by; b[p + 9] = bz0; b[p + 10] = abgr; b[p + 11] = bu1; b[p + 12] = bv0; b[p + 13] = vLight;
		b[p + 14] = bx1; b[p + 15] = by; b[p + 16] = bz1; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx0; b[p + 22] = by; b[p + 23] = bz1; b[p + 24] = abgr; b[p + 25] = bu0; b[p + 26] = bv1; b[p + 27] = vLight;
		this.opaqueIntCount = p + 28;
	}

	private void emitNorthQuadOpaque(
		final float x0, final float x1, final float y0, final float y1, final float z,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitNorthQuadOpaqueBits(
			Float.floatToRawIntBits(x0), Float.floatToRawIntBits(x1),
			Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1), Float.floatToRawIntBits(z),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitNorthQuadOpaqueBits(
		final int bx0, final int bx1, final int by0, final int by1, final int bz,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureOpaqueCap(28);
		int[] b = this.opaqueInts;
		int p = this.opaqueIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_NORTH) : light;
		// CCW facing -Z: (x1,y1,z) -> (x1,y0,z) -> (x0,y0,z) -> (x0,y1,z)
		b[p] = bx1; b[p + 1] = by1; b[p + 2] = bz; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx1; b[p + 8] = by0; b[p + 9] = bz; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx0; b[p + 15] = by0; b[p + 16] = bz; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx0; b[p + 22] = by1; b[p + 23] = bz; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.opaqueIntCount = p + 28;
	}

	private void emitSouthQuadOpaque(
		final float x0, final float x1, final float y0, final float y1, final float z,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitSouthQuadOpaqueBits(
			Float.floatToRawIntBits(x0), Float.floatToRawIntBits(x1),
			Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1), Float.floatToRawIntBits(z),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitSouthQuadOpaqueBits(
		final int bx0, final int bx1, final int by0, final int by1, final int bz,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureOpaqueCap(28);
		int[] b = this.opaqueInts;
		int p = this.opaqueIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_SOUTH) : light;
		// CCW facing +Z: (x0,y1,z) -> (x0,y0,z) -> (x1,y0,z) -> (x1,y1,z)
		b[p] = bx0; b[p + 1] = by1; b[p + 2] = bz; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx0; b[p + 8] = by0; b[p + 9] = bz; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx1; b[p + 15] = by0; b[p + 16] = bz; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx1; b[p + 22] = by1; b[p + 23] = bz; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.opaqueIntCount = p + 28;
	}

	private void emitWestQuadOpaque(
		final float x, final float y0, final float y1, final float z0, final float z1,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitWestQuadOpaqueBits(
			Float.floatToRawIntBits(x), Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1),
			Float.floatToRawIntBits(z0), Float.floatToRawIntBits(z1),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitWestQuadOpaqueBits(
		final int bx, final int by0, final int by1, final int bz0, final int bz1,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureOpaqueCap(28);
		int[] b = this.opaqueInts;
		int p = this.opaqueIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_WEST) : light;
		// CCW facing -X: (x,y1,z0) -> (x,y0,z0) -> (x,y0,z1) -> (x,y1,z1)
		b[p] = bx; b[p + 1] = by1; b[p + 2] = bz0; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx; b[p + 8] = by0; b[p + 9] = bz0; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx; b[p + 15] = by0; b[p + 16] = bz1; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx; b[p + 22] = by1; b[p + 23] = bz1; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.opaqueIntCount = p + 28;
	}

	private void emitEastQuadOpaque(
		final float x, final float y0, final float y1, final float z0, final float z1,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitEastQuadOpaqueBits(
			Float.floatToRawIntBits(x), Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1),
			Float.floatToRawIntBits(z0), Float.floatToRawIntBits(z1),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitEastQuadOpaqueBits(
		final int bx, final int by0, final int by1, final int bz0, final int bz1,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureOpaqueCap(28);
		int[] b = this.opaqueInts;
		int p = this.opaqueIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_EAST) : light;
		// CCW facing +X: (x,y1,z1) -> (x,y0,z1) -> (x,y0,z0) -> (x,y1,z0)
		b[p] = bx; b[p + 1] = by1; b[p + 2] = bz1; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx; b[p + 8] = by0; b[p + 9] = bz1; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx; b[p + 15] = by0; b[p + 16] = bz0; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx; b[p + 22] = by1; b[p + 23] = bz0; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.opaqueIntCount = p + 28;
	}

	private void emitTopQuadWater(
		final float x0, final float x1, final float y, final float z0, final float z1,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitTopQuadWaterBits(
			Float.floatToRawIntBits(x0), Float.floatToRawIntBits(x1), Float.floatToRawIntBits(y),
			Float.floatToRawIntBits(z0), Float.floatToRawIntBits(z1),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitTopQuadWaterBits(
		final int bx0, final int bx1, final int by, final int bz0, final int bz1,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureWaterCap(28);
		int[] b = this.waterInts;
		int p = this.waterIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_UP | this.activeWaterBlockBits) : light;
		b[p] = bx0; b[p + 1] = by; b[p + 2] = bz0; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx0; b[p + 8] = by; b[p + 9] = bz1; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx1; b[p + 15] = by; b[p + 16] = bz1; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx1; b[p + 22] = by; b[p + 23] = bz0; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.waterIntCount = p + 28;
	}

	private void emitNorthQuadWater(
		final float x0, final float x1, final float y0, final float y1, final float z,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitNorthQuadWaterBits(
			Float.floatToRawIntBits(x0), Float.floatToRawIntBits(x1),
			Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1), Float.floatToRawIntBits(z),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitNorthQuadWaterBits(
		final int bx0, final int bx1, final int by0, final int by1, final int bz,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureWaterCap(28);
		int[] b = this.waterInts;
		int p = this.waterIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_NORTH | this.activeWaterBlockBits) : light;
		b[p] = bx1; b[p + 1] = by1; b[p + 2] = bz; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx1; b[p + 8] = by0; b[p + 9] = bz; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx0; b[p + 15] = by0; b[p + 16] = bz; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx0; b[p + 22] = by1; b[p + 23] = bz; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.waterIntCount = p + 28;
	}

	private void emitSouthQuadWater(
		final float x0, final float x1, final float y0, final float y1, final float z,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitSouthQuadWaterBits(
			Float.floatToRawIntBits(x0), Float.floatToRawIntBits(x1),
			Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1), Float.floatToRawIntBits(z),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitSouthQuadWaterBits(
		final int bx0, final int bx1, final int by0, final int by1, final int bz,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureWaterCap(28);
		int[] b = this.waterInts;
		int p = this.waterIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_SOUTH | this.activeWaterBlockBits) : light;
		b[p] = bx0; b[p + 1] = by1; b[p + 2] = bz; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx0; b[p + 8] = by0; b[p + 9] = bz; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx1; b[p + 15] = by0; b[p + 16] = bz; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx1; b[p + 22] = by1; b[p + 23] = bz; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.waterIntCount = p + 28;
	}

	private void emitWestQuadWater(
		final float x, final float y0, final float y1, final float z0, final float z1,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitWestQuadWaterBits(
			Float.floatToRawIntBits(x), Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1),
			Float.floatToRawIntBits(z0), Float.floatToRawIntBits(z1),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitWestQuadWaterBits(
		final int bx, final int by0, final int by1, final int bz0, final int bz1,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureWaterCap(28);
		int[] b = this.waterInts;
		int p = this.waterIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_WEST | this.activeWaterBlockBits) : light;
		b[p] = bx; b[p + 1] = by1; b[p + 2] = bz0; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx; b[p + 8] = by0; b[p + 9] = bz0; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx; b[p + 15] = by0; b[p + 16] = bz1; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx; b[p + 22] = by1; b[p + 23] = bz1; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.waterIntCount = p + 28;
	}

	private void emitEastQuadWater(
		final float x, final float y0, final float y1, final float z0, final float z1,
		final float u0, final float v0, final float u1, final float v1,
		final int abgr, final int light
	) {
		emitEastQuadWaterBits(
			Float.floatToRawIntBits(x), Float.floatToRawIntBits(y0), Float.floatToRawIntBits(y1),
			Float.floatToRawIntBits(z0), Float.floatToRawIntBits(z1),
			Float.floatToRawIntBits(u0), Float.floatToRawIntBits(v0),
			Float.floatToRawIntBits(u1), Float.floatToRawIntBits(v1),
			abgr, light);
	}

	private void emitEastQuadWaterBits(
		final int bx, final int by0, final int by1, final int bz0, final int bz1,
		final int bu0, final int bv0, final int bu1, final int bv1,
		final int abgr, final int light
	) {
		ensureWaterCap(28);
		int[] b = this.waterInts;
		int p = this.waterIntCount;
		int vLight = this.activeShaderTagged ? (light | SHADER_FACE_EAST | this.activeWaterBlockBits) : light;
		b[p] = bx; b[p + 1] = by1; b[p + 2] = bz1; b[p + 3] = abgr; b[p + 4] = bu0; b[p + 5] = bv0; b[p + 6] = vLight;
		b[p + 7] = bx; b[p + 8] = by0; b[p + 9] = bz1; b[p + 10] = abgr; b[p + 11] = bu0; b[p + 12] = bv1; b[p + 13] = vLight;
		b[p + 14] = bx; b[p + 15] = by0; b[p + 16] = bz0; b[p + 17] = abgr; b[p + 18] = bu1; b[p + 19] = bv1; b[p + 20] = vLight;
		b[p + 21] = bx; b[p + 22] = by1; b[p + 23] = bz0; b[p + 24] = abgr; b[p + 25] = bu1; b[p + 26] = bv0; b[p + 27] = vLight;
		this.waterIntCount = p + 28;
	}

	ByteBuffer packIntsToScratch(final int[] ints, final int intCount) {
		int byteLen = intCount * 4;
		ByteBuffer buf = this.uploadScratch;
		IntBuffer intBuf = this.uploadIntScratch;
		if (buf == null || intBuf == null || buf.capacity() < byteLen) {
			int cap = Math.max(byteLen, 65536);
			buf = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
			intBuf = buf.asIntBuffer();
			this.uploadScratch = buf;
			this.uploadIntScratch = intBuf;
		}
		intBuf.clear();
		intBuf.put(ints, 0, intCount);
		buf.position(0).limit(byteLen);
		return buf;
	}

	/**
	 * Compact slab-allocated GPU vertex arena for LOD regions.
	 *
	 * <p>Allocates in quad units ({@value #QUAD_BYTES} bytes = 4 vertices * 28 bytes), guaranteeing
	 * exact 28-byte vertex alignment ({@code baseVertex = quadOffset * 4}) and 16-byte WebGPU
	 * copy/buffer alignment with zero padding waste. Sharing a single {@link GpuBuffer} slab across
	 * hundreds of regions allows {@link WebLodRenderer} to issue 1 {@code drawIndexedIndirect} call
	 * per slab instead of 500–2000 individual draw calls per frame.
	 */
	static final class LodVertexArena implements AutoCloseable {
		private static int nextSlabId = 1;

		static final class Slab {
			final LodVertexArena arena;
			final int slabId;
			final GpuBuffer buffer;
			final GpuBufferSlice fullSlice;
			final int capacityQuads;
			final boolean dedicated;
			int liveAllocCount;
			int liveQuads;
			private int[] freeStart;
			private int[] freeLen;
			private int freeCount;
			private boolean closed;

			Slab(final LodVertexArena arena, final GpuBuffer buffer, final int capacityQuads, final boolean dedicated) {
				this.arena = arena;
				this.slabId = nextSlabId++;
				this.buffer = buffer;
				this.capacityQuads = capacityQuads;
				this.fullSlice = buffer.slice(0L, (long) capacityQuads * QUAD_BYTES);
				this.dedicated = dedicated;
				this.freeStart = new int[16];
				this.freeLen = new int[16];
				this.freeStart[0] = 0;
				this.freeLen[0] = capacityQuads;
				this.freeCount = 1;
			}

			boolean isClosed() {
				return this.closed || this.buffer.isClosed();
			}

			int tryAlloc(final int quads) {
				if (this.closed || quads <= 0 || this.freeCount == 0) {
					return -1;
				}
				int bestIdx = -1;
				int bestLen = Integer.MAX_VALUE;
				for (int i = 0, n = this.freeCount; i < n; i++) {
					int len = this.freeLen[i];
					if (len >= quads && len < bestLen) {
						bestLen = len;
						bestIdx = i;
						if (len == quads) {
							break;
						}
					}
				}
				if (bestIdx < 0) {
					return -1;
				}
				int start = this.freeStart[bestIdx];
				if (bestLen == quads) {
					int tail = this.freeCount - 1 - bestIdx;
					if (tail > 0) {
						System.arraycopy(this.freeStart, bestIdx + 1, this.freeStart, bestIdx, tail);
						System.arraycopy(this.freeLen, bestIdx + 1, this.freeLen, bestIdx, tail);
					}
					this.freeCount--;
				} else {
					this.freeStart[bestIdx] = start + quads;
					this.freeLen[bestIdx] = bestLen - quads;
				}
				this.liveAllocCount++;
				this.liveQuads += quads;
				return start;
			}

			void free(final int startQuad, final int quads) {
				if (this.closed || quads <= 0) {
					return;
				}
				this.liveAllocCount = Math.max(0, this.liveAllocCount - 1);
				this.liveQuads = Math.max(0, this.liveQuads - quads);
				int endQuad = startQuad + quads;
				// Binary search insertion point in sorted freeStart[0..freeCount-1]
				int lo = 0;
				int hi = this.freeCount;
				while (lo < hi) {
					int mid = (lo + hi) >>> 1;
					if (this.freeStart[mid] < startQuad) {
						lo = mid + 1;
					} else {
						hi = mid;
					}
				}
				boolean mergeLeft = lo > 0 && (this.freeStart[lo - 1] + this.freeLen[lo - 1] == startQuad);
				boolean mergeRight = lo < this.freeCount && (endQuad == this.freeStart[lo]);
				if (mergeLeft && mergeRight) {
					this.freeLen[lo - 1] += quads + this.freeLen[lo];
					int tail = this.freeCount - 1 - lo;
					if (tail > 0) {
						System.arraycopy(this.freeStart, lo + 1, this.freeStart, lo, tail);
						System.arraycopy(this.freeLen, lo + 1, this.freeLen, lo, tail);
					}
					this.freeCount--;
				} else if (mergeLeft) {
					this.freeLen[lo - 1] += quads;
				} else if (mergeRight) {
					this.freeStart[lo] = startQuad;
					this.freeLen[lo] += quads;
				} else {
					if (this.freeCount >= this.freeStart.length) {
						int nextCap = this.freeStart.length << 1;
						this.freeStart = Arrays.copyOf(this.freeStart, nextCap);
						this.freeLen = Arrays.copyOf(this.freeLen, nextCap);
					}
					int tail = this.freeCount - lo;
					if (tail > 0) {
						System.arraycopy(this.freeStart, lo, this.freeStart, lo + 1, tail);
						System.arraycopy(this.freeLen, lo, this.freeLen, lo + 1, tail);
					}
					this.freeStart[lo] = startQuad;
					this.freeLen[lo] = quads;
					this.freeCount++;
				}
				if (this.liveAllocCount == 0) {
					this.arena.onSlabEmpty(this);
				}
			}

			void closeBuffer() {
				if (!this.closed) {
					this.closed = true;
					this.freeCount = 0;
					this.liveAllocCount = 0;
					this.liveQuads = 0;
					try {
						if (!this.buffer.isClosed()) {
							this.buffer.close();
						}
					} catch (Throwable ignored) {
					}
				}
			}
		}

		private final Supplier<String> label;
		final int defaultSlabQuads;
		private final java.util.ArrayList<Slab> slabs = new java.util.ArrayList<>(4);

		LodVertexArena(final Supplier<String> label, final int defaultSlabQuads) {
			this.label = label;
			this.defaultSlabQuads = Math.max(256, defaultSlabQuads);
		}

		Slab alloc(final GpuDevice device, final int needQuads, final int[] outStartQuad) {
			// Prune any slabs whose underlying GPU buffer was closed externally (e.g. context loss)
			for (int i = this.slabs.size() - 1; i >= 0; i--) {
				Slab s = this.slabs.get(i);
				if (s.isClosed()) {
					s.closeBuffer();
					this.slabs.remove(i);
				}
			}
			if (needQuads <= this.defaultSlabQuads) {
				for (int i = 0, n = this.slabs.size(); i < n; i++) {
					Slab s = this.slabs.get(i);
					if (s.dedicated) {
						continue;
					}
					int start = s.tryAlloc(needQuads);
					if (start >= 0) {
						outStartQuad[0] = start;
						return s;
					}
				}
			}
			boolean dedicated = needQuads > this.defaultSlabQuads;
			int capQuads = dedicated ? needQuads : this.defaultSlabQuads;
			long capBytes = (long) capQuads * QUAD_BYTES;
			GpuBuffer buf = device.createBuffer(this.label, GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, capBytes);
			Slab slab = new Slab(this, buf, capQuads, dedicated);
			this.slabs.add(slab);
			outStartQuad[0] = slab.tryAlloc(needQuads);
			return slab;
		}

		void onSlabEmpty(final Slab slab) {
			// Keep at most 1 warm standard slab per arena to avoid GPU buffer churn during rebuilds;
			// immediately destroy oversized dedicated slabs and excess empty slabs.
			if (slab.dedicated || this.slabs.size() > 1) {
				this.slabs.remove(slab);
				slab.closeBuffer();
			}
		}

		int slabCount() {
			return this.slabs.size();
		}

		long allocatedBytes() {
			long total = 0L;
			for (int i = 0, n = this.slabs.size(); i < n; i++) {
				total += (long) this.slabs.get(i).capacityQuads * QUAD_BYTES;
			}
			return total;
		}

		@Override
		public void close() {
			for (int i = 0, n = this.slabs.size(); i < n; i++) {
				this.slabs.get(i).closeBuffer();
			}
			this.slabs.clear();
		}
	}

	/**
	 * Cached GPU mesh for one 4x4 chunk LOD region or 16x16 chunk L4 macro-region. Holds separate
	 * opaque solid and translucent water vertex sub-allocations inside shared {@link LodVertexArena}
	 * slabs uploaded once per rebuild (zero per-frame uploads).
	 */
	static final class LodRegionMesh implements AutoCloseable {
		final int regionX;
		final int regionZ;
		final int regionChunks;
		final int regionBlocks;
		final boolean isMacroL4;
		final int originX;
		final int originZ;

		float minY;
		float maxY;
		int builtMipLevel = -1;
		int builtVanillaMask = -1;
		int builtWaterMask = -1;
		boolean builtTexturedAtlas;
		int builtAtlasVersion;
		boolean builtShaderTagged;
		int builtShaderBlockVersion;
		boolean dirty = true;
		long firstBuildMillis;
		int lastBuiltFrame;
		int dirtySinceFrame;

		LodVertexArena.@Nullable Slab opaqueSlab;
		int opaqueQuadOffset;
		int opaqueQuadCap;
		int opaqueBaseVertex;
		@Nullable GpuBuffer opaqueBuffer;
		@Nullable GpuBufferSlice opaqueSlice;
		int opaqueQuads;
		int opaqueIndexCount;

		LodVertexArena.@Nullable Slab waterSlab;
		int waterQuadOffset;
		int waterQuadCap;
		int waterBaseVertex;
		@Nullable GpuBuffer waterBuffer;
		@Nullable GpuBufferSlice waterSlice;
		int waterQuads;
		int waterIndexCount;

		// Per-frame sort/visibility/UBO scratch & O(1) dense list membership indices
		float camDistSq;
		int frameUboSlot = -1;
		int nonEmptyListIdx = -1;
		int dirtyListIdx = -1;

		LodRegionMesh(final int regionX, final int regionZ) {
			this(regionX, regionZ, false);
		}

		LodRegionMesh(final int regionX, final int regionZ, final boolean macroL4) {
			this.regionX = regionX;
			this.regionZ = regionZ;
			this.isMacroL4 = macroL4;
			this.regionChunks = macroL4 ? MACRO_REGION_CHUNKS : REGION_CHUNKS;
			this.regionBlocks = macroL4 ? MACRO_REGION_BLOCKS : REGION_BLOCKS;
			this.originX = regionX * this.regionBlocks;
			this.originZ = regionZ * this.regionBlocks;
		}

		boolean hasGeometry() {
			return this.opaqueIndexCount > 0 || this.waterIndexCount > 0;
		}

		void setEmpty() {
			releaseBuffers();
			this.opaqueQuads = 0;
			this.opaqueIndexCount = 0;
			this.waterQuads = 0;
			this.waterIndexCount = 0;
		}

		void upload(
			final WebLodMesher mesher,
			final int[] oInts,
			final int oCount,
			final int oQuads,
			final int[] wInts,
			final int wCount,
			final int wQuads,
			final long nowMillis
		) {
			GpuDevice device = RenderSystem.tryGetDevice();
			if (device == null) {
				setEmpty();
				return;
			}

			com.mojang.renderpearl.api.device.DeviceInfo devInfo = device.getDeviceInfo();
			boolean useArena = devInfo != null
				&& devInfo.limits().maxDrawIndirectDrawCount() > 0
				&& devInfo.features().nonZeroFirstInstance()
				&& !devInfo.hintsAndWorkarounds().multiDrawIndirectHasKnownIssues();

			CommandEncoder encoder = null;

			if (oQuads > 0 && oCount > 0) {
				ByteBuffer data = mesher.packIntsToScratch(oInts, oCount);
				int byteLen = oCount * 4;
				if (useArena) {
					LodVertexArena.Slab existingSlab = this.opaqueSlab;
					if (existingSlab != null && !existingSlab.isClosed()
						&& oQuads <= this.opaqueQuadCap
						&& (this.opaqueQuadCap <= 64 || oQuads >= (this.opaqueQuadCap >>> 2))) {
						long byteOff = (long) this.opaqueQuadOffset * QUAD_BYTES;
						GpuBufferSlice slice = (this.opaqueSlice != null && this.opaqueSlice.offset() == byteOff && this.opaqueSlice.length() == byteLen)
							? this.opaqueSlice
							: existingSlab.buffer.slice(byteOff, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.opaqueSlice = slice;
					} else {
						releaseOpaqueBuffer();
						LodVertexArena arena = mesher.opaqueArena();
						int allocQuads = oQuads <= arena.defaultSlabQuads
							? Math.min(arena.defaultSlabQuads, oQuads + Math.min(256, oQuads >>> 2))
							: oQuads;
						LodVertexArena.Slab slab = arena.alloc(device, allocQuads, mesher.arenaOutStartQuad);
						int startQuad = mesher.arenaOutStartQuad[0];
						long byteOff = (long) startQuad * QUAD_BYTES;
						GpuBufferSlice slice = slab.buffer.slice(byteOff, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.opaqueSlab = slab;
						this.opaqueQuadOffset = startQuad;
						this.opaqueQuadCap = allocQuads;
						this.opaqueBaseVertex = startQuad * 4;
						this.opaqueBuffer = slab.buffer;
						this.opaqueSlice = slice;
					}
				} else {
					GpuBuffer existing = this.opaqueSlab == null ? this.opaqueBuffer : null;
					if (existing != null && !existing.isClosed()
						&& byteLen <= existing.size()
						&& (existing.size() <= 4096L || byteLen >= (existing.size() >>> 2))) {
						GpuBufferSlice slice = (this.opaqueSlice != null && this.opaqueSlice.length() == byteLen)
							? this.opaqueSlice
							: existing.slice(0L, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.opaqueSlice = slice;
					} else {
						releaseOpaqueBuffer();
						long capBytes = Math.max(4096L, (((long) byteLen + ((long) byteLen >>> 1)) + 3L) & ~3L);
						GpuBuffer buf = device.createBuffer(LABEL_LOD_SOLID, GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, capBytes);
						GpuBufferSlice slice = buf.slice(0L, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.opaqueBaseVertex = 0;
						this.opaqueBuffer = buf;
						this.opaqueSlice = slice;
					}
				}
				this.opaqueQuads = oQuads;
				this.opaqueIndexCount = oQuads * 6;
			} else {
				releaseOpaqueBuffer();
				this.opaqueQuads = 0;
				this.opaqueIndexCount = 0;
			}

			if (wQuads > 0 && wCount > 0) {
				ByteBuffer data = mesher.packIntsToScratch(wInts, wCount);
				int byteLen = wCount * 4;
				if (useArena) {
					LodVertexArena.Slab existingSlab = this.waterSlab;
					if (existingSlab != null && !existingSlab.isClosed()
						&& wQuads <= this.waterQuadCap
						&& (this.waterQuadCap <= 64 || wQuads >= (this.waterQuadCap >>> 2))) {
						long byteOff = (long) this.waterQuadOffset * QUAD_BYTES;
						GpuBufferSlice slice = (this.waterSlice != null && this.waterSlice.offset() == byteOff && this.waterSlice.length() == byteLen)
							? this.waterSlice
							: existingSlab.buffer.slice(byteOff, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.waterSlice = slice;
					} else {
						releaseWaterBuffer();
						LodVertexArena arena = mesher.waterArena();
						int allocQuads = wQuads <= arena.defaultSlabQuads
							? Math.min(arena.defaultSlabQuads, wQuads + Math.min(128, wQuads >>> 2))
							: wQuads;
						LodVertexArena.Slab slab = arena.alloc(device, allocQuads, mesher.arenaOutStartQuad);
						int startQuad = mesher.arenaOutStartQuad[0];
						long byteOff = (long) startQuad * QUAD_BYTES;
						GpuBufferSlice slice = slab.buffer.slice(byteOff, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.waterSlab = slab;
						this.waterQuadOffset = startQuad;
						this.waterQuadCap = allocQuads;
						this.waterBaseVertex = startQuad * 4;
						this.waterBuffer = slab.buffer;
						this.waterSlice = slice;
					}
				} else {
					GpuBuffer existing = this.waterSlab == null ? this.waterBuffer : null;
					if (existing != null && !existing.isClosed()
						&& byteLen <= existing.size()
						&& (existing.size() <= 4096L || byteLen >= (existing.size() >>> 2))) {
						GpuBufferSlice slice = (this.waterSlice != null && this.waterSlice.length() == byteLen)
							? this.waterSlice
							: existing.slice(0L, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.waterSlice = slice;
					} else {
						releaseWaterBuffer();
						long capBytes = Math.max(4096L, (((long) byteLen + ((long) byteLen >>> 1)) + 3L) & ~3L);
						GpuBuffer buf = device.createBuffer(LABEL_LOD_WATER, GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, capBytes);
						GpuBufferSlice slice = buf.slice(0L, byteLen);
						if (encoder == null) {
							encoder = device.createCommandEncoder();
						}
						encoder.writeToBuffer(slice, data);
						this.waterBaseVertex = 0;
						this.waterBuffer = buf;
						this.waterSlice = slice;
					}
				}
				this.waterQuads = wQuads;
				this.waterIndexCount = wQuads * 6;
			} else {
				releaseWaterBuffer();
				this.waterQuads = 0;
				this.waterIndexCount = 0;
			}

			if (this.firstBuildMillis == 0L && (this.opaqueIndexCount > 0 || this.waterIndexCount > 0)) {
				this.firstBuildMillis = nowMillis;
			}
		}

		private void releaseOpaqueBuffer() {
			if (this.opaqueSlab != null) {
				this.opaqueSlab.free(this.opaqueQuadOffset, this.opaqueQuadCap);
				this.opaqueSlab = null;
				this.opaqueQuadOffset = 0;
				this.opaqueQuadCap = 0;
				this.opaqueBaseVertex = 0;
				this.opaqueBuffer = null;
				this.opaqueSlice = null;
			} else if (this.opaqueBuffer != null) {
				try {
					this.opaqueBuffer.close();
				} catch (Throwable ignored) {
				}
				this.opaqueBuffer = null;
				this.opaqueSlice = null;
			}
		}

		private void releaseWaterBuffer() {
			if (this.waterSlab != null) {
				this.waterSlab.free(this.waterQuadOffset, this.waterQuadCap);
				this.waterSlab = null;
				this.waterQuadOffset = 0;
				this.waterQuadCap = 0;
				this.waterBaseVertex = 0;
				this.waterBuffer = null;
				this.waterSlice = null;
			} else if (this.waterBuffer != null) {
				try {
					this.waterBuffer.close();
				} catch (Throwable ignored) {
				}
				this.waterBuffer = null;
				this.waterSlice = null;
			}
		}

		private void releaseBuffers() {
			releaseOpaqueBuffer();
			releaseWaterBuffer();
		}

		@Override
		public void close() {
			releaseBuffers();
			this.opaqueQuads = 0;
			this.opaqueIndexCount = 0;
			this.waterQuads = 0;
			this.waterIndexCount = 0;
			this.lastBuiltFrame = 0;
			this.dirtySinceFrame = 0;
		}
	}
}
