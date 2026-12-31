package net.minecraft.client.web.lod;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.RenderSystem.AutoStorageIndexBuffer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice.MappedView;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.BlockRenderPipelineVariant;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.web.WebSimdKernels;
import net.minecraft.client.web.shaderpack.ShaderPacks;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Native 3D World Renderer for Webcraft's Distant-Horizons-style LOD engine.
 *
 * <p>Uses existing pre-baked {@link RenderPipelines#SOLID_TERRAIN} and
 * {@link RenderPipelines#TRANSLUCENT_TERRAIN} (and their {@code *_MULTIDRAW} instanced variants
 * when MultiDrawIndirect is supported) on BOTH WebGPU and WebGL2 with:
 * <ul>
 *   <li>Slab-allocated {@link WebLodMesher.LodVertexArena} buffers batched into 1
 *       {@code drawIndexedIndirect} call per arena slab on WebGPU (with RenderBundle caching)</li>
 *   <li>Live Minecraft lightmap on {@code Sampler2} (automatic day/night/torch/weather lighting)</li>
 *   <li>Integer {@code ChunkSection.ChunkPosition} world offsets (zero far-coordinate jitter)</li>
 *   <li>A dedicated LOD {@code Fog} UBO fading smoothly to horizon sky at 60%-100% LOD distance
 *       while preserving short underwater/lava/blindness fog</li>
 *   <li>Hardware Reversed-Z depth testing sharing {@code mainRenderTarget}'s live depth buffer</li>
 * </ul>
 */
final class WebLodRenderer implements AutoCloseable {
	static final int GRAIN_TEX_SIZE = 64;
	static final int GRAIN_MIP_LEVELS = 7; // 64, 32, 16, 8, 4, 2, 1
	private static final int INITIAL_SECTION_SLOTS_DESKTOP = 256;
	private static final int INITIAL_SECTION_SLOTS_LOW_END = 64;
	static final int MAX_VISIBLE_REGIONS_DESKTOP = 2048;
	static final int MAX_VISIBLE_REGIONS_DESKTOP_FAR = 4096;
	static final int MAX_VISIBLE_REGIONS_LOW_END = 512;
	static final int MAX_VISIBLE_REGIONS_LOW_END_FAR = 2048;
	private static final float FADE_IN_MILLIS = 280.0F;
	private static final float FRUSTUM_BOB_MARGIN = 2.0F;
	private static final float FRUSTUM_NEAR_W = 0.05F;
	private static final int INSTANCE_STRIDE_BYTES = 16; // ivec3 origin + float vis (slot 1 instanced terrain)
	private static final int INDIRECT_CMD_BYTES = 20;    // 5 uint32/int32 words per drawIndexedIndirect
	private static final int UBO_USAGE = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE;
	private static final int INSTANCE_VB_USAGE = GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE;
	private static final int INDIRECT_CMD_USAGE = GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_MAP_WRITE;
	private static final int MAX_RING_SLICE_CACHE = 4;
	private static final Supplier<String> DEBUG_GROUP_TERRAIN = () -> "WebLOD Terrain";
	private static final Supplier<String> DEBUG_GROUP_WATER = () -> "WebLOD Water";
	private static final Supplier<String> DEBUG_GROUP_STANDALONE = () -> "WebLOD Standalone";
	private static final Supplier<String> LABEL_FOG_UBO = () -> "WebLOD Fog UBO";
	private static final Supplier<String> LABEL_TERRAIN_UBO = () -> "WebLOD Terrain UBO";
	private static final Supplier<String> LABEL_ATLAS_TERRAIN_UBO = () -> "WebLOD Atlas Terrain UBO";
	private static final Supplier<String> LABEL_CHUNK_SECTIONS = () -> "WebLOD ChunkSections";
	private static final Supplier<String> LABEL_INSTANCE_VB = () -> "WebLOD Instances";
	private static final Supplier<String> LABEL_INDIRECT_CMDS = () -> "WebLOD Indirect Commands";

	private static @Nullable RenderPipeline solidBlockPipeline;
	private static @Nullable RenderPipeline translucentBlockPipeline;

	private static RenderPipeline getSolidBlockPipeline() {
		if (solidBlockPipeline == null) {
			solidBlockPipeline = RenderPipelines.block(
				new RenderPipelines.BlockParameters(BlockRenderPipelineVariant.SOLID, null));
		}
		return solidBlockPipeline;
	}

	private static RenderPipeline getTranslucentBlockPipeline() {
		if (translucentBlockPipeline == null) {
			translucentBlockPipeline = RenderPipelines.block(
				new RenderPipelines.BlockParameters(BlockRenderPipelineVariant.TRANSLUCENT, null));
		}
		return translucentBlockPipeline;
	}

	private boolean gpuInitialized;
	private @Nullable GpuTexture grainTexture;
	private @Nullable GpuTextureView grainTextureView;
	private @Nullable GpuSampler grainSampler;
	private @Nullable MappableRingBuffer fogRing;
	private @Nullable MappableRingBuffer terrainUniformRing;
	private @Nullable MappableRingBuffer atlasTerrainUniformRing;
	private @Nullable MappableRingBuffer sectionRing;
	private @Nullable MappableRingBuffer instanceRing;
	private @Nullable MappableRingBuffer indirectCmdRing;
	private int sectionStrideBytes = 256;
	private int sectionCapacity = 0;
	private int instanceCapacity = 0;
	private int indirectCmdCapacity = 0;
	private @Nullable ProjectionMatrixBuffer fallbackProjBuffer;

	// Pre-cached GpuBufferSlice tables per ring buffer (eliminates 24k-60k slice() allocs/sec at 60 FPS)
	private final @Nullable GpuBuffer[] cachedSectionBufs = new GpuBuffer[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBufferSlice[][] cachedSectionSlices = new GpuBufferSlice[MAX_RING_SLICE_CACHE][];
	private final @Nullable GpuBuffer[] cachedInstanceBufs = new GpuBuffer[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBufferSlice[] cachedInstanceSlices = new GpuBufferSlice[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBuffer[] cachedFogBufs = new GpuBuffer[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBufferSlice[] cachedFogSlices = new GpuBufferSlice[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBuffer[] cachedTerrainBufs = new GpuBuffer[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBufferSlice[] cachedTerrainSlices = new GpuBufferSlice[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBuffer[] cachedAtlasTerrainBufs = new GpuBuffer[MAX_RING_SLICE_CACHE];
	private final @Nullable GpuBufferSlice[] cachedAtlasTerrainSlices = new GpuBufferSlice[MAX_RING_SLICE_CACHE];

	// Dirty-check bit caches so unchanged Fog/TerrainUniform/Instance/Indirect buffers reuse current ring slice
	private boolean fogCacheValid;
	private final int[] lastFogBits = new int[10];
	private @Nullable GpuBufferSlice cachedLastFogSlice;
	private boolean grainTerrainCacheValid;
	private final int[] lastGrainTerrainBits = new int[16];
	private @Nullable GpuBufferSlice cachedLastGrainTerrainSlice;
	private boolean atlasTerrainCacheValid;
	private final int[] lastAtlasTerrainBits = new int[16];
	private int lastAtlasTerrainW;
	private int lastAtlasTerrainH;
	private @Nullable GpuBufferSlice cachedLastAtlasTerrainSlice;
	private final float[] matScratch16 = new float[16];
	private final float[] fogUploadScratch10 = new float[10];

	// Static-frame reuse caches for slot-1 instance VB and MultiDrawIndirect commands (enables WebGPU RenderBundle hits)
	private int[] stagedInstInts = new int[512];
	private int[] cachedInstInts = new int[512];
	private int cachedInstIntCount;
	private boolean cachedInstValid;
	private @Nullable GpuBufferSlice cachedLastInstanceSlice;

	private int[] stagedCmdInts = new int[1024];
	private int[] cachedCmdInts = new int[1024];
	private int cachedCmdIntCount;
	private boolean cachedIndirectValid;
	private @Nullable GpuBuffer cachedLastIndirectBuf;

	// Flat zero-allocation slab batch table for MultiDrawIndirect (shared across all 4 draw buckets)
	private WebLodMesher.LodVertexArena.Slab[] slabBatchSlabs = new WebLodMesher.LodVertexArena.Slab[32];
	private int[] slabBatchStartDraw = new int[32];
	private int[] slabBatchDrawCount = new int[32];
	private int[] slabBatchQuadCount = new int[32];
	private int slabBatchTotal;
	private int atlasOpaqueBatchStart;
	private int atlasOpaqueBatchCount;
	private int grainOpaqueBatchStart;
	private int grainOpaqueBatchCount;
	private int grainWaterBatchStart;
	private int grainWaterBatchCount;
	private int atlasWaterBatchStart;
	private int atlasWaterBatchCount;

	// Scratch arrays for O(N) slab grouping inside opaque buckets
	private WebLodMesher.LodVertexArena.Slab[] tmpSlabs = new WebLodMesher.LodVertexArena.Slab[16];
	private int[] tmpSlabCounts = new int[16];
	private int[] tmpSlabQuads = new int[16];
	private int[] tmpSlabCursors = new int[16];
	private int[] tmpRegionSlabIdx = new int[256];

	// Reusable per-frame culling & draw batch state (zero allocations per frame)
	private final Matrix4f scratchViewProj = new Matrix4f();
	private final Matrix4f scratchLodProj = new Matrix4f();
	private final Matrix4f scratchDepthProj = new Matrix4f();
	// 5 Z-independent clip planes (Left, Right, Bottom, Top, Forward/Near W) x (a, b, c, d)
	private final float[] frustumPlanes = new float[20];
	private final float[] fogParamsScratch = new float[6];
	// Contiguous linear-memory scratch for 4-wide WASM-SIMD128 frustum culling of LOD regions
	private long simdCullPtr = MemoryUtil.NULL;
	private int simdCullCap;
	private WebLodMesher.LodRegionMesh[] simdCandRegs = new WebLodMesher.LodRegionMesh[256];

	WebLodMesher.LodRegionMesh[] visibleAtlasOpaque = new WebLodMesher.LodRegionMesh[128];
	int[] visibleAtlasOpaqueSlots = new int[128];
	int visibleAtlasOpaqueCount;

	WebLodMesher.LodRegionMesh[] visibleGrainOpaque = new WebLodMesher.LodRegionMesh[256];
	int[] visibleGrainOpaqueSlots = new int[256];
	int visibleGrainOpaqueCount;

	WebLodMesher.LodRegionMesh[] visibleAtlasWater = new WebLodMesher.LodRegionMesh[64];
	int[] visibleAtlasWaterSlots = new int[64];
	int visibleAtlasWaterCount;

	WebLodMesher.LodRegionMesh[] visibleGrainWater = new WebLodMesher.LodRegionMesh[256];
	int[] visibleGrainWaterSlots = new int[256];
	int visibleGrainWaterCount;

	private @Nullable GpuBufferSlice preparedFogSlice;
	private @Nullable GpuBufferSlice preparedTerrainSlice;
	private @Nullable GpuBufferSlice preparedAtlasTerrainSlice;
	private @Nullable GpuTextureView preparedAtlasView;
	private @Nullable GpuSampler preparedAtlasSampler;
	private @Nullable GpuBufferSlice preparedFallbackProjSlice;
	private @Nullable GpuBuffer preparedSectionBuffer;
	private @Nullable GpuBufferSlice[] preparedSectionSlices;
	private @Nullable GpuBufferSlice preparedInstanceSlice;
	private @Nullable GpuBuffer preparedIndirectCmdBuffer;
	private int preparedMaxIndexCount;
	private int preparedMaxIndirectDraws = 65536;
	private boolean preparedShaderActive;
	private boolean preparedInstancedTerrain;
	private boolean preparedUseIndirect;
	private boolean opaqueReady;
	private boolean waterReady;
	private boolean frameReady;

	// Telemetry for stats HUD / EaglerMods.lod.getStats()
	int lastRegionsDrawn;
	int lastAtlasRegionsDrawn;
	int lastOpaqueQuadsDrawn;
	int lastWaterQuadsDrawn;
	boolean lastSkippedByShaders;
	@Nullable String lastDrawError;

	static int alignUp(final int size, final int align) {
		int safeAlign = Math.max(1, align);
		return ((size + safeAlign - 1) / safeAlign) * safeAlign;
	}

	/**
	 * Generates a deterministic, seamlessly tileable {@value #GRAIN_TEX_SIZE}x{@value #GRAIN_TEX_SIZE}
	 * RGBA8 Minecraft pixel-grain texture (4x4 blocks of 16x16 texels) with crisp Minecraft-authentic
	 * rock/grass luminance contrast ({@code [176..255]}, mean ~226/255) so mid/far LOD mountains read
	 * with genuine pixelated texture instead of flat solid stripes.
	 */
	static byte[] generatePixelGrainMip0() {
		final int n = GRAIN_TEX_SIZE;
		byte[] rgba = new byte[n * n * 4];
		for (int y = 0; y < n; y++) {
			int by = y & 15;
			for (int x = 0; x < n; x++) {
				int bx = x & 15;
				int h1 = grainHash(x, y) & 0xFF;
				int h2 = grainHash((x >> 1) + 73, (y >> 1) + 199) & 0xFF;
				int h3 = grainHash((x >> 2) + 151, (y >> 2) + 311) & 0xFF;
				// Layered 1-texel Minecraft pixel grain + 2-texel pebble clusters + 4-texel rock tone variation
				int luma = 198 + ((h1 * 34) >> 8) + ((h2 * 18) >> 8) + ((h3 * 12) >> 8);
				if ((h1 & 7) == 0) {
					luma -= 24; // Crisp dark Minecraft stone/soil pixel fleck (~12.5%)
				} else if ((h1 & 15) == 15) {
					luma += 16; // Bright mineral highlight pixel
				}
				// Subtle 16-texel block boundary seam so block grid stays readable at mid-distance
				if (bx == 0 || by == 0) {
					luma -= 8;
				} else if (bx == 15 || by == 15) {
					luma += 6;
				}
				if (luma < 176) luma = 176;
				if (luma > 255) luma = 255;
				int off = (y * n + x) * 4;
				byte b = (byte) luma;
				rgba[off] = b;
				rgba[off + 1] = b;
				rgba[off + 2] = b;
				rgba[off + 3] = (byte) 0xFF;
			}
		}
		return rgba;
	}

	/** 2x2 box-filter downsampler with optional contrast preservation on early mips (1..2). */
	static byte[] downsampleGrainMip(final byte[] prevRgba, final int prevSize) {
		return downsampleGrainMip(prevRgba, prevSize, 3);
	}

	static byte[] downsampleGrainMip(final byte[] prevRgba, final int prevSize, final int mipLevel) {
		int nextSize = Math.max(1, prevSize >>> 1);
		byte[] next = new byte[nextSize * nextSize * 4];
		int pixels = nextSize * nextSize;
		int sum = 0;
		for (int y = 0; y < nextSize; y++) {
			int sy0 = (y << 1) * prevSize;
			int sy1 = ((y << 1) + 1) * prevSize;
			for (int x = 0; x < nextSize; x++) {
				int sx = x << 1;
				int l0 = prevRgba[(sy0 + sx) * 4] & 0xFF;
				int l1 = prevRgba[(sy0 + sx + 1) * 4] & 0xFF;
				int l2 = prevRgba[(sy1 + sx) * 4] & 0xFF;
				int l3 = prevRgba[(sy1 + sx + 1) * 4] & 0xFF;
				int avg = (l0 + l1 + l2 + l3 + 2) >>> 2;
				sum += avg;
				int off = (y * nextSize + x) * 4;
				byte b = (byte) avg;
				next[off] = b;
				next[off + 1] = b;
				next[off + 2] = b;
				next[off + 3] = (byte) 0xFF;
			}
		}
		// Preserve crisp mid-range pixel texture contrast on mips 1..2 before smoothly fading at far horizon mips 3..6
		if (mipLevel <= 2 && pixels > 1) {
			int mean = sum / pixels;
			int boost256 = (mipLevel == 1) ? 356 : 320; // ~1.39x / ~1.25x deviation boost
			for (int i = 0; i < pixels; i++) {
				int off = i * 4;
				int v = next[off] & 0xFF;
				int boosted = mean + (((v - mean) * boost256) >> 8);
				if (boosted < 176) boosted = 176;
				if (boosted > 255) boosted = 255;
				byte b = (byte) boosted;
				next[off] = b;
				next[off + 1] = b;
				next[off + 2] = b;
			}
		}
		return next;
	}

	private static int grainHash(final int x, final int y) {
		int h = (x & 63) * 374761393 + (y & 63) * 668265263;
		h = (h ^ (h >>> 13)) * 1274126177;
		return h ^ (h >>> 16);
	}

	private void ensureGpuResources(final GpuDevice device, final boolean lowEnd) {
		if (this.gpuInitialized) {
			return;
		}
		this.gpuInitialized = true;

		int align = Math.max(16, device.getDeviceInfo().limits().minUniformOffsetAlignment());
		this.sectionStrideBytes = alignUp(DynamicGpuData.TRANSFORM_UBO_SIZE, align);

		// 64x64 mipmapped tileable Minecraft pixel-grain RGBA8 texture for mid/far greedy-merged quads
		GpuTexture tex = device.createTexture(
			"WebLOD PixelGrain",
			GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
			GpuFormat.RGBA8_UNORM,
			GRAIN_TEX_SIZE,
			GRAIN_TEX_SIZE,
			1,
			GRAIN_MIP_LEVELS
		);
		byte[] mipBytes = generatePixelGrainMip0();
		int mipSize = GRAIN_TEX_SIZE;
		var encoder = device.createCommandEncoder();
		for (int mip = 0; mip < GRAIN_MIP_LEVELS; mip++) {
			ByteBuffer buf = ByteBuffer.allocateDirect(mipBytes.length);
			buf.put(mipBytes).flip();
			encoder.writeToTexture(tex, buf, mip, 0, 0, 0, mipSize, mipSize);
			if (mip + 1 < GRAIN_MIP_LEVELS) {
				mipBytes = downsampleGrainMip(mipBytes, mipSize, mip + 1);
				mipSize = Math.max(1, mipSize >>> 1);
			}
		}
		this.grainTexture = tex;
		this.grainTextureView = device.createTextureView(tex, 0, GRAIN_MIP_LEVELS);
		this.grainSampler = device.createSampler(
			AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.LINEAR, FilterMode.NEAREST, 1, OptionalDouble.empty()
		);

		this.fogRing = new MappableRingBuffer(LABEL_FOG_UBO, UBO_USAGE, FogRenderer.FOG_UBO_SIZE);
		this.terrainUniformRing = new MappableRingBuffer(LABEL_TERRAIN_UBO, UBO_USAGE, DynamicGpuData.TERRAIN_TRANSFORM_UBO_SIZE);
		this.atlasTerrainUniformRing = new MappableRingBuffer(LABEL_ATLAS_TERRAIN_UBO, UBO_USAGE, DynamicGpuData.TERRAIN_TRANSFORM_UBO_SIZE);
		int initialSlots = lowEnd ? INITIAL_SECTION_SLOTS_LOW_END : INITIAL_SECTION_SLOTS_DESKTOP;
		int maxVisible = lowEnd ? MAX_VISIBLE_REGIONS_LOW_END : MAX_VISIBLE_REGIONS_DESKTOP;
		ensureSectionRingCapacity(initialSlots, initialSlots, maxVisible);
	}

	private void ensureSectionRingCapacity(final int neededSlots, final int initialSlots, final int maxVisible) {
		int capLimit = Math.max(maxVisible, neededSlots);
		int clamped = Math.min(capLimit, Math.max(initialSlots, neededSlots));
		if (this.sectionRing != null && this.sectionCapacity >= clamped) {
			return;
		}
		int newCap = Math.max(clamped, this.sectionCapacity == 0 ? initialSlots : this.sectionCapacity * 2);
		newCap = Math.min(capLimit, newCap);
		if (this.sectionRing != null) {
			this.sectionRing.close();
		}
		Arrays.fill(this.cachedSectionBufs, null);
		Arrays.fill(this.cachedSectionSlices, null);
		this.preparedSectionSlices = null;
		this.sectionRing = new MappableRingBuffer(LABEL_CHUNK_SECTIONS, UBO_USAGE, newCap * this.sectionStrideBytes);
		this.sectionCapacity = newCap;
	}

	private void ensureInstanceRingCapacity(final int neededSlots, final int initialSlots, final int maxVisible) {
		int capLimit = Math.max(maxVisible, neededSlots);
		int clamped = Math.min(capLimit, Math.max(initialSlots, neededSlots));
		if (this.instanceRing != null && this.instanceCapacity >= clamped) {
			return;
		}
		int newCap = Math.max(clamped, this.instanceCapacity == 0 ? initialSlots : this.instanceCapacity * 2);
		newCap = Math.min(capLimit, newCap);
		if (this.instanceRing != null) {
			this.instanceRing.close();
		}
		Arrays.fill(this.cachedInstanceBufs, null);
		Arrays.fill(this.cachedInstanceSlices, null);
		this.preparedInstanceSlice = null;
		this.cachedInstValid = false;
		this.cachedLastInstanceSlice = null;
		this.instanceRing = new MappableRingBuffer(LABEL_INSTANCE_VB, INSTANCE_VB_USAGE, newCap * INSTANCE_STRIDE_BYTES);
		this.instanceCapacity = newCap;
	}

	private void ensureIndirectCmdRingCapacity(final int neededDraws, final int initialSlots) {
		int want = Math.max(initialSlots, neededDraws);
		if (this.indirectCmdRing != null && this.indirectCmdCapacity >= want) {
			return;
		}
		int newCap = Math.max(want, this.indirectCmdCapacity == 0 ? Math.max(256, initialSlots) : this.indirectCmdCapacity * 2);
		if (this.indirectCmdRing != null) {
			this.indirectCmdRing.close();
		}
		this.preparedIndirectCmdBuffer = null;
		this.cachedIndirectValid = false;
		this.cachedLastIndirectBuf = null;
		this.indirectCmdRing = new MappableRingBuffer(LABEL_INDIRECT_CMDS, INDIRECT_CMD_USAGE, newCap * INDIRECT_CMD_BYTES);
		this.indirectCmdCapacity = newCap;
	}

	static boolean matchesAndUpdateFloatBits(final int[] cache, final boolean cacheValid, final float[] values, final int count) {
		boolean match = cacheValid;
		for (int i = 0; i < count; i++) {
			int bits = Float.floatToRawIntBits(values[i]);
			if (match && cache[i] != bits) {
				match = false;
			}
			cache[i] = bits;
		}
		return match;
	}

	private GpuBufferSlice[] getOrCreateSectionSlices(final GpuBuffer secBuf, final int capacity) {
		for (int i = 0; i < MAX_RING_SLICE_CACHE; i++) {
			if (this.cachedSectionBufs[i] == secBuf) {
				GpuBufferSlice[] existing = this.cachedSectionSlices[i];
				if (existing != null && existing.length >= capacity) {
					return existing;
				}
				GpuBufferSlice[] grown = buildSectionSlices(secBuf, capacity);
				this.cachedSectionSlices[i] = grown;
				return grown;
			}
		}
		GpuBufferSlice[] created = buildSectionSlices(secBuf, capacity);
		int targetSlot = 0;
		for (int i = 0; i < MAX_RING_SLICE_CACHE; i++) {
			if (this.cachedSectionBufs[i] == null || this.cachedSectionBufs[i].isClosed()) {
				targetSlot = i;
				break;
			}
		}
		this.cachedSectionBufs[targetSlot] = secBuf;
		this.cachedSectionSlices[targetSlot] = created;
		return created;
	}

	private GpuBufferSlice[] buildSectionSlices(final GpuBuffer secBuf, final int capacity) {
		GpuBufferSlice[] slices = new GpuBufferSlice[capacity];
		final int stride = this.sectionStrideBytes;
		final int uboSize = DynamicGpuData.TRANSFORM_UBO_SIZE;
		for (int s = 0; s < capacity; s++) {
			slices[s] = secBuf.slice((long) s * stride, uboSize);
		}
		return slices;
	}

	private static GpuBufferSlice getOrCreateSingleSlice(
		final @Nullable GpuBuffer[] bufs,
		final @Nullable GpuBufferSlice[] slices,
		final GpuBuffer buf,
		final long length
	) {
		for (int i = 0; i < MAX_RING_SLICE_CACHE; i++) {
			if (bufs[i] == buf && slices[i] != null) {
				return slices[i];
			}
		}
		GpuBufferSlice created = buf.slice(0L, length);
		int targetSlot = 0;
		for (int i = 0; i < MAX_RING_SLICE_CACHE; i++) {
			if (bufs[i] == null || bufs[i].isClosed()) {
				targetSlot = i;
				break;
			}
		}
		bufs[targetSlot] = buf;
		slices[targetSlot] = created;
		return created;
	}

	/**
	 * Direct zero-allocation Std140 writer for {@code ChunkSection} ({@code ivec3} + {@code float}),
	 * bit-exact identical to {@code Std140Builder.intoBuffer(bb).putIVec3(ox, oy, oz).putFloat(vis)}.
	 */
	static void writeChunkSectionSlot(
		final ByteBuffer bb,
		final int byteOffset,
		final int ox,
		final int oy,
		final int oz,
		final float visibility
	) {
		bb.putInt(byteOffset, ox);
		bb.putInt(byteOffset + 4, oy);
		bb.putInt(byteOffset + 8, oz);
		bb.putFloat(byteOffset + 12, visibility);
	}

	/** Direct zero-allocation Std140 writer for {@code TerrainUniform} ({@code mat4} + {@code ivec2}). */
	static void writeTerrainUniform(final ByteBuffer bb, final Matrix4fc viewRot, final int texW, final int texH) {
		viewRot.get(0, bb);
		bb.putInt(64, texW);
		bb.putInt(68, texH);
	}

	static int maxVisibleRegions(final boolean lowEnd) {
		return lowEnd ? MAX_VISIBLE_REGIONS_LOW_END : MAX_VISIBLE_REGIONS_DESKTOP;
	}

	static int maxVisibleRegions(final boolean lowEnd, final int lodDistanceChunks) {
		if (lowEnd) {
			if (lodDistanceChunks <= WebLodEngine.LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS) {
				return MAX_VISIBLE_REGIONS_LOW_END;
			}
			int extra = (lodDistanceChunks - WebLodEngine.LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS) * 8;
			return Math.min(MAX_VISIBLE_REGIONS_LOW_END_FAR, MAX_VISIBLE_REGIONS_LOW_END + extra);
		}
		if (lodDistanceChunks <= WebLodEngine.DEFAULT_LOD_DISTANCE_CHUNKS) {
			return MAX_VISIBLE_REGIONS_DESKTOP;
		}
		int extra = (lodDistanceChunks - WebLodEngine.DEFAULT_LOD_DISTANCE_CHUNKS) * 12;
		return Math.min(MAX_VISIBLE_REGIONS_DESKTOP_FAR, MAX_VISIBLE_REGIONS_DESKTOP + extra);
	}

	void clearPreparedFrame() {
		this.frameReady = false;
		this.opaqueReady = false;
		this.waterReady = false;
	}

	/**
	 * Performs frustum culling, distance sorting, UBO updates, and index-buffer sizing BEFORE
	 * the main {@link RenderPass} opens (safe on both WebGPU and WebGL2 while {@code passOpen == false}).
	 */
	void prepareDrawList(
		final CameraRenderState cameraState,
		final Matrix4fc viewRot,
		final Matrix4fc proj,
		final Long2ObjectOpenHashMap<WebLodMesher.LodRegionMesh> regions,
		final int lodDistanceChunks,
		final long nowMillis,
		final boolean lowEnd
	) {
		prepareDrawList(cameraState, viewRot, proj, regions, lodDistanceChunks, nowMillis, lowEnd, null);
	}

	void prepareDrawList(
		final CameraRenderState cameraState,
		final Matrix4fc viewRot,
		final Matrix4fc proj,
		final Long2ObjectOpenHashMap<WebLodMesher.LodRegionMesh> regions,
		final int lodDistanceChunks,
		final long nowMillis,
		final boolean lowEnd,
		final WebLodMaterials.@Nullable AtlasUvCache atlasCache
	) {
		prepareDrawListInternal(cameraState, viewRot, proj, regions, null, 0, lodDistanceChunks, nowMillis, lowEnd, atlasCache);
	}

	/**
	 * Zero-allocation dense-array fast path called by {@link WebLodEngine#prepareFrame}: iterates
	 * only non-empty regions in a flat array (no hash-table iterator or empty-slot skipping) and
	 * pre-splits visible regions into 4 render buckets ({@code Atlas/Grain x Opaque/Water}).
	 */
	void prepareDrawList(
		final CameraRenderState cameraState,
		final Matrix4fc viewRot,
		final Matrix4fc proj,
		final WebLodMesher.LodRegionMesh[] denseRegions,
		final int denseCount,
		final int lodDistanceChunks,
		final long nowMillis,
		final boolean lowEnd,
		final WebLodMaterials.@Nullable AtlasUvCache atlasCache
	) {
		prepareDrawListInternal(cameraState, viewRot, proj, null, denseRegions, denseCount, lodDistanceChunks, nowMillis, lowEnd, atlasCache);
	}

	private void resetVisibleBuckets() {
		this.visibleAtlasOpaqueCount = 0;
		this.visibleGrainOpaqueCount = 0;
		this.visibleAtlasWaterCount = 0;
		this.visibleGrainWaterCount = 0;
	}

	int cullRegionIntoBuckets(
		final WebLodMesher.LodRegionMesh reg,
		final double camX,
		final double camY,
		final double camZ,
		final float maxDistSq,
		final int maxVisible,
		final boolean requireSlices
	) {
		if (reg == null || !reg.hasGeometry()) {
			return 0;
		}
		final float regBlocks = (float) reg.regionBlocks;
		final float halfReg = regBlocks * 0.5F;
		float minX = (float) (reg.originX - camX);
		float minZ = (float) (reg.originZ - camZ);
		float maxX = minX + regBlocks;
		float maxZ = minZ + regBlocks;
		float cx = minX + halfReg;
		float cz = minZ + halfReg;
		float distSq = cx * cx + cz * cz;
		if (distSq > maxDistSq) {
			return 0;
		}
		float minY = (float) (reg.minY - camY);
		float maxY = (float) (reg.maxY - camY);
		if (!testAab5(minX, minY, minZ, maxX, maxY, maxZ)) {
			return 0;
		}
		reg.camDistSq = distSq;
		return addVisibleRegionToBuckets(reg, requireSlices);
	}

	private int addVisibleRegionToBuckets(final WebLodMesher.LodRegionMesh reg, final boolean requireSlices) {
		reg.frameUboSlot = -1;

		// Collect ALL frustum-visible regions first without premature truncation; sortAndCapVisibleBuckets()
		// enforces maxVisible strictly nearest-first so foreground/mid-range regions are never silently dropped.
		int maxIndices = 0;
		final boolean isAtlas = reg.builtTexturedAtlas;
		if (reg.opaqueIndexCount > 0 && (!requireSlices || reg.opaqueSlice != null)) {
			if (isAtlas) {
				if (this.visibleAtlasOpaqueCount >= this.visibleAtlasOpaque.length) {
					int next = Math.max(64, this.visibleAtlasOpaque.length << 1);
					this.visibleAtlasOpaque = Arrays.copyOf(this.visibleAtlasOpaque, next);
					this.visibleAtlasOpaqueSlots = Arrays.copyOf(this.visibleAtlasOpaqueSlots, next);
				}
				this.visibleAtlasOpaque[this.visibleAtlasOpaqueCount++] = reg;
			} else {
				if (this.visibleGrainOpaqueCount >= this.visibleGrainOpaque.length) {
					int next = Math.max(64, this.visibleGrainOpaque.length << 1);
					this.visibleGrainOpaque = Arrays.copyOf(this.visibleGrainOpaque, next);
					this.visibleGrainOpaqueSlots = Arrays.copyOf(this.visibleGrainOpaqueSlots, next);
				}
				this.visibleGrainOpaque[this.visibleGrainOpaqueCount++] = reg;
			}
			reg.frameUboSlot = -2; // Mark included in opaque pass for exact UBO slot counting
			if (reg.opaqueIndexCount > maxIndices) {
				maxIndices = reg.opaqueIndexCount;
			}
		}

		if (reg.waterIndexCount > 0 && (!requireSlices || reg.waterSlice != null)) {
			if (isAtlas) {
				if (this.visibleAtlasWaterCount >= this.visibleAtlasWater.length) {
					int next = Math.max(64, this.visibleAtlasWater.length << 1);
					this.visibleAtlasWater = Arrays.copyOf(this.visibleAtlasWater, next);
					this.visibleAtlasWaterSlots = Arrays.copyOf(this.visibleAtlasWaterSlots, next);
				}
				this.visibleAtlasWater[this.visibleAtlasWaterCount++] = reg;
			} else {
				if (this.visibleGrainWaterCount >= this.visibleGrainWater.length) {
					int next = Math.max(64, this.visibleGrainWater.length << 1);
					this.visibleGrainWater = Arrays.copyOf(this.visibleGrainWater, next);
					this.visibleGrainWaterSlots = Arrays.copyOf(this.visibleGrainWaterSlots, next);
				}
				this.visibleGrainWater[this.visibleGrainWaterCount++] = reg;
			}
			if (reg.waterIndexCount > maxIndices) {
				maxIndices = reg.waterIndexCount;
			}
		}
		return maxIndices;
	}

	private boolean ensureSimdCullScratch(final int count) {
		if (!MemoryUtil.LINEAR) {
			return false;
		}
		if (this.simdCandRegs.length < count) {
			this.simdCandRegs = new WebLodMesher.LodRegionMesh[Math.max(count, this.simdCandRegs.length << 1)];
		}
		if (this.simdCullPtr != MemoryUtil.NULL && this.simdCullCap >= count) {
			return true;
		}
		if (this.simdCullPtr != MemoryUtil.NULL) {
			MemoryUtil.nmemFree(this.simdCullPtr);
			this.simdCullPtr = MemoryUtil.NULL;
			this.simdCullCap = 0;
		}
		int cap = Math.max(256, (count + 31) & ~31);
		long floatBytes = (((long) cap * 4L) + 15L) & ~15L;
		long maskBytes = ((((long) ((cap + 31) >>> 5)) * 4L) + 15L) & ~15L;
		long totalBytes = 96L + (floatBytes * 6L) + maskBytes;
		long ptr = MemoryUtil.nmemAlloc(totalBytes);
		if (ptr == MemoryUtil.NULL) {
			return false;
		}
		this.simdCullPtr = ptr;
		this.simdCullCap = cap;
		return true;
	}

	/**
	 * 4-wide WASM-SIMD128 batched frustum culling of dense LOD regions using
	 * {@link WebSimdKernels#cullAabbsFrustumFogLinear}. Pre-filters by horizontal {@code maxDistSq},
	 * stages camera-relative expanded AABBs into linear SoA buffers (preserving full double->float
	 * precision at far world coordinates), and scatters only set visibility bits into render buckets.
	 */
	private boolean cullDenseRegionsSimd(
		final WebLodMesher.LodRegionMesh[] denseRegions,
		final int denseCount,
		final double camX,
		final double camY,
		final double camZ,
		final float maxDistSq,
		final boolean requireSlices
	) {
		if (denseCount < 16 || !MemoryUtil.LINEAR || !WebSimdKernels.ready() || !ensureSimdCullScratch(denseCount)) {
			return false;
		}
		final long planesPtr = this.simdCullPtr;
		final long floatStride = (((long) this.simdCullCap * 4L) + 15L) & ~15L;
		final long minXPtr = planesPtr + 96L;
		final long minYPtr = minXPtr + floatStride;
		final long minZPtr = minYPtr + floatStride;
		final long maxXPtr = minZPtr + floatStride;
		final long maxYPtr = maxXPtr + floatStride;
		final long maxZPtr = maxYPtr + floatStride;
		final long maskPtr = maxZPtr + floatStride;

		final WebLodMesher.LodRegionMesh[] cands = this.simdCandRegs;
		int candCount = 0;
		for (int i = 0; i < denseCount; i++) {
			WebLodMesher.LodRegionMesh reg = denseRegions[i];
			if (reg == null || !reg.hasGeometry()) {
				continue;
			}
			final float regBlocks = (float) reg.regionBlocks;
			final float minX = (float) (reg.originX - camX);
			final float minZ = (float) (reg.originZ - camZ);
			final float cx = minX + regBlocks * 0.5F;
			final float cz = minZ + regBlocks * 0.5F;
			final float distSq = cx * cx + cz * cz;
			if (distSq > maxDistSq) {
				continue;
			}
			final float minY = (float) (reg.minY - camY);
			final float maxY = (float) (reg.maxY - camY);
			reg.camDistSq = distSq;
			cands[candCount] = reg;
			final long off = (long) candCount << 2;
			MemoryUtil.memPutFloat(minXPtr + off, minX - FRUSTUM_BOB_MARGIN);
			MemoryUtil.memPutFloat(minYPtr + off, minY - FRUSTUM_BOB_MARGIN);
			MemoryUtil.memPutFloat(minZPtr + off, minZ - FRUSTUM_BOB_MARGIN);
			MemoryUtil.memPutFloat(maxXPtr + off, minX + regBlocks + FRUSTUM_BOB_MARGIN);
			MemoryUtil.memPutFloat(maxYPtr + off, maxY + FRUSTUM_BOB_MARGIN);
			MemoryUtil.memPutFloat(maxZPtr + off, minZ + regBlocks + FRUSTUM_BOB_MARGIN);
			candCount++;
		}
		if (candCount == 0) {
			return true;
		}
		// Copy 5 Z-independent clip planes + 6th always-true plane (0, 0, 0, 1) to stay Reversed-Z safe
		final float[] p = this.frustumPlanes;
		for (int i = 0; i < 20; i++) {
			MemoryUtil.memPutFloat(planesPtr + ((long) i << 2), p[i]);
		}
		MemoryUtil.memPutFloat(planesPtr + 80L, 0.0F);
		MemoryUtil.memPutFloat(planesPtr + 84L, 0.0F);
		MemoryUtil.memPutFloat(planesPtr + 88L, 0.0F);
		MemoryUtil.memPutFloat(planesPtr + 92L, 1.0F);

		if (!WebSimdKernels.cullAabbsFrustumFogLinear(
			planesPtr,
			0.0F, 0.0F, 0.0F,
			0.0F, 0.0F,
			minXPtr, minYPtr, minZPtr,
			maxXPtr, maxYPtr, maxZPtr,
			candCount,
			maskPtr
		)) {
			Arrays.fill(cands, 0, candCount, null);
			return false;
		}

		final int wordCount = (candCount + 31) >>> 5;
		for (int w = 0; w < wordCount; w++) {
			int word = MemoryUtil.memGetInt(maskPtr + ((long) w << 2));
			final int base = w << 5;
			while (word != 0) {
				int bit = Integer.numberOfTrailingZeros(word);
				word &= word - 1;
				int idx = base | bit;
				if (idx < candCount) {
					addVisibleRegionToBuckets(cands[idx], requireSlices);
				}
			}
		}
		Arrays.fill(cands, 0, candCount, null);
		return true;
	}

	void sortVisibleBuckets() {
		// Sort opaque front-to-back (better early-Z rejection) and water back-to-front (clean translucency)
		if (this.visibleAtlasOpaqueCount > 1) {
			sortByDistance(this.visibleAtlasOpaque, this.visibleAtlasOpaqueCount, true);
		}
		if (this.visibleGrainOpaqueCount > 1) {
			sortByDistance(this.visibleGrainOpaque, this.visibleGrainOpaqueCount, true);
		}
		if (this.visibleGrainWaterCount > 1) {
			sortByDistance(this.visibleGrainWater, this.visibleGrainWaterCount, false);
		}
		if (this.visibleAtlasWaterCount > 1) {
			sortByDistance(this.visibleAtlasWater, this.visibleAtlasWaterCount, false);
		}
	}

	/**
	 * Sorts visible buckets by distance and, when total visible references exceed {@code maxVisible},
	 * caps strictly to the {@code maxVisible} nearest unique regions across all 4 buckets (preserving
	 * water-only regions and matching opaque+water pairs with zero allocations), keeping opaque
	 * front-to-back and water back-to-front.
	 */
	void sortAndCapVisibleBuckets(final int maxVisible) {
		final int aoN = this.visibleAtlasOpaqueCount;
		final int goN = this.visibleGrainOpaqueCount;
		final int awN = this.visibleAtlasWaterCount;
		final int gwN = this.visibleGrainWaterCount;
		if (maxVisible <= 0) {
			resetVisibleBuckets();
			return;
		}
		if (aoN + goN + awN + gwN <= maxVisible) {
			sortVisibleBuckets();
			return;
		}
		if (aoN > 1) sortByDistance(this.visibleAtlasOpaque, aoN, true);
		if (goN > 1) sortByDistance(this.visibleGrainOpaque, goN, true);
		if (awN > 1) sortByDistance(this.visibleAtlasWater, awN, true);
		if (gwN > 1) sortByDistance(this.visibleGrainWater, gwN, true);

		for (int i = 0; i < aoN; i++) this.visibleAtlasOpaque[i].frameUboSlot = -1;
		for (int i = 0; i < goN; i++) this.visibleGrainOpaque[i].frameUboSlot = -1;
		for (int i = 0; i < awN; i++) this.visibleAtlasWater[i].frameUboSlot = -1;
		for (int i = 0; i < gwN; i++) this.visibleGrainWater[i].frameUboSlot = -1;

		int ia = 0, ig = 0, iwA = 0, iwG = 0;
		int wa = 0, wg = 0, wwA = 0, wwG = 0;
		int uniqueKept = 0;
		while (ia < aoN || ig < goN || iwA < awN || iwG < gwN) {
			int bestBucket = -1;
			float bestDist = Float.POSITIVE_INFINITY;
			if (ia < aoN) {
				float d = this.visibleAtlasOpaque[ia].camDistSq;
				if (d < bestDist) { bestDist = d; bestBucket = 0; }
			}
			if (ig < goN) {
				float d = this.visibleGrainOpaque[ig].camDistSq;
				if (d < bestDist) { bestDist = d; bestBucket = 1; }
			}
			if (iwA < awN) {
				float d = this.visibleAtlasWater[iwA].camDistSq;
				if (d < bestDist) { bestDist = d; bestBucket = 2; }
			}
			if (iwG < gwN) {
				float d = this.visibleGrainWater[iwG].camDistSq;
				if (d < bestDist) { bestDist = d; bestBucket = 3; }
			}
			final WebLodMesher.LodRegionMesh reg;
			if (bestBucket == 0) reg = this.visibleAtlasOpaque[ia++];
			else if (bestBucket == 1) reg = this.visibleGrainOpaque[ig++];
			else if (bestBucket == 2) reg = this.visibleAtlasWater[iwA++];
			else reg = this.visibleGrainWater[iwG++];

			boolean keep = (reg.frameUboSlot == -2);
			if (!keep && uniqueKept < maxVisible) {
				reg.frameUboSlot = -2;
				uniqueKept++;
				keep = true;
			}
			if (keep) {
				if (bestBucket == 0) this.visibleAtlasOpaque[wa++] = reg;
				else if (bestBucket == 1) this.visibleGrainOpaque[wg++] = reg;
				else if (bestBucket == 2) this.visibleAtlasWater[wwA++] = reg;
				else this.visibleGrainWater[wwG++] = reg;
			}
		}
		this.visibleAtlasOpaqueCount = wa;
		this.visibleGrainOpaqueCount = wg;
		this.visibleAtlasWaterCount = wwA;
		this.visibleGrainWaterCount = wwG;

		// Reverse retained water buckets to back-to-front translucency order
		reverseRegions(this.visibleAtlasWater, wwA);
		reverseRegions(this.visibleGrainWater, wwG);

		// Restore exact UBO dedup flags: -2 for regions present in opaque buckets, -1 for water-only
		for (int i = 0; i < wwA; i++) this.visibleAtlasWater[i].frameUboSlot = -1;
		for (int i = 0; i < wwG; i++) this.visibleGrainWater[i].frameUboSlot = -1;
		for (int i = 0; i < wa; i++) this.visibleAtlasOpaque[i].frameUboSlot = -2;
		for (int i = 0; i < wg; i++) this.visibleGrainOpaque[i].frameUboSlot = -2;
	}

	private static void reverseRegions(final WebLodMesher.LodRegionMesh[] arr, final int count) {
		for (int lo = 0, hi = count - 1; lo < hi; lo++, hi--) {
			WebLodMesher.LodRegionMesh tmp = arr[lo];
			arr[lo] = arr[hi];
			arr[hi] = tmp;
		}
	}

	/** Package-private headless test helper to verify 4-bucket dense culling & sorting without a live GpuDevice. */
	void cullAndSortDenseForTest(
		final Matrix4fc viewProj,
		final double camX,
		final double camY,
		final double camZ,
		final WebLodMesher.LodRegionMesh[] denseRegions,
		final int denseCount,
		final float maxDistBlocks,
		final int maxVisible
	) {
		resetVisibleBuckets();
		extractFrustum5(viewProj);
		float maxDistSq = maxDistBlocks * maxDistBlocks;
		for (int i = 0; i < denseCount; i++) {
			cullRegionIntoBuckets(denseRegions[i], camX, camY, camZ, maxDistSq, maxVisible, false);
		}
		sortAndCapVisibleBuckets(maxVisible);
	}

	private void prepareDrawListInternal(
		final CameraRenderState cameraState,
		final Matrix4fc viewRot,
		final Matrix4fc proj,
		final @Nullable Long2ObjectOpenHashMap<WebLodMesher.LodRegionMesh> regionMap,
		final WebLodMesher.LodRegionMesh @Nullable [] denseRegions,
		final int denseCount,
		final int lodDistanceChunks,
		final long nowMillis,
		final boolean lowEnd,
		final WebLodMaterials.@Nullable AtlasUvCache atlasCache
	) {
		this.frameReady = false;
		this.opaqueReady = false;
		this.waterReady = false;
		resetVisibleBuckets();
		this.lastRegionsDrawn = 0;
		this.lastAtlasRegionsDrawn = 0;
		this.lastOpaqueQuadsDrawn = 0;
		this.lastWaterQuadsDrawn = 0;
		this.lastSkippedByShaders = false;
		this.preparedAtlasView = null;
		this.preparedAtlasSampler = null;
		this.preparedAtlasTerrainSlice = null;
		this.preparedTerrainSlice = null;
		this.preparedInstanceSlice = null;
		this.preparedIndirectCmdBuffer = null;
		this.preparedShaderActive = false;
		this.preparedInstancedTerrain = false;
		this.preparedUseIndirect = false;
		this.slabBatchTotal = 0;
		this.atlasOpaqueBatchStart = 0;
		this.atlasOpaqueBatchCount = 0;
		this.grainOpaqueBatchStart = 0;
		this.grainOpaqueBatchCount = 0;
		this.grainWaterBatchStart = 0;
		this.grainWaterBatchCount = 0;
		this.atlasWaterBatchStart = 0;
		this.atlasWaterBatchCount = 0;

		boolean emptyInput = denseRegions != null ? (denseCount <= 0) : (regionMap == null || regionMap.isEmpty());
		if (cameraState == null || viewRot == null || proj == null || emptyInput) {
			return;
		}
		// Never run during shadow map pass
		if (ShaderPacks.isShadowPass()) {
			return;
		}
		// Skip completely inside opaque lava / powder snow blindness
		if (cameraState.fogType == FogType.LAVA || cameraState.fogType == FogType.POWDER_SNOW) {
			return;
		}
		GpuDevice device = RenderSystem.tryGetDevice();
		if (device == null) {
			return;
		}

		final boolean shaderActive = ShaderPacks.isActive();
		DeviceInfo devInfo = device.getDeviceInfo();
		final int maxIndirectDraws = devInfo != null ? devInfo.limits().maxDrawIndirectDrawCount() : 0;
		// MC 26.4.1 core/terrain uses TerrainVertexBuffer texel-buffer vertex pulling; WebLOD emits
		// DefaultVertexFormat.BLOCK vertex buffers rendered via RenderPipelines.block() + DynamicTransforms.
		final boolean useInstanced = false;
		final boolean useIndirect = false;
		this.preparedShaderActive = shaderActive;
		this.preparedInstancedTerrain = useInstanced;
		this.preparedMaxIndirectDraws = maxIndirectDraws > 0 ? maxIndirectDraws : 65536;

		ensureGpuResources(device, lowEnd);
		final int maxVisible = maxVisibleRegions(lowEnd, lodDistanceChunks);
		final int initialSlots = lowEnd ? INITIAL_SECTION_SLOTS_LOW_END : INITIAL_SECTION_SLOTS_DESKTOP;

		final float lodDistBlocks = lodDistanceChunks * 16.0F;
		final float maxDist = lodDistBlocks + WebLodMesher.MACRO_REGION_BLOCKS;
		final float maxDistSq = maxDist * maxDist;

		// Check if shared camera depthFar already covers full LOD horizon; never override Projection
		// under active shaderpacks (Camera.webDepthFarHook + ShaderUniforms already extend depthFar/far).
		final Matrix4fc activeProj;
		this.preparedFallbackProjSlice = null;
		if (!shaderActive && cameraState.depthFar < lodDistBlocks * 1.15F) {
			float wantFar = Math.max(cameraState.depthFar, lodDistBlocks * 1.6F);
			buildExtendedFarProjection(proj, 0.05F, wantFar, device.getDeviceInfo().isZZeroToOne(), this.scratchLodProj);
			if (this.fallbackProjBuffer == null) {
				this.fallbackProjBuffer = new ProjectionMatrixBuffer("WebLOD Projection");
			}
			this.preparedFallbackProjSlice = this.fallbackProjBuffer.getBuffer(this.scratchLodProj);
			activeProj = this.scratchLodProj;
		} else {
			activeProj = proj;
		}

		// Extract 5 Z-independent clip planes (Left, Right, Bottom, Top, Near-W) from activeProj * viewRot.
		// Avoiding row-2 Z eliminates WebGL2 Reversed-Z float32 cancellation near the horizon.
		this.scratchViewProj.set(activeProj).mul(viewRot);
		extractFrustum5(this.scratchViewProj);

		final Vec3 camPos = cameraState.pos != null ? cameraState.pos : Vec3.ZERO;
		final double camX = camPos.x;
		final double camY = camPos.y;
		final double camZ = camPos.z;

		if (denseRegions != null) {
			if (!cullDenseRegionsSimd(denseRegions, denseCount, camX, camY, camZ, maxDistSq, true)) {
				for (int i = 0; i < denseCount; i++) {
					cullRegionIntoBuckets(denseRegions[i], camX, camY, camZ, maxDistSq, maxVisible, true);
				}
			}
		} else {
			ObjectIterator<WebLodMesher.LodRegionMesh> it = regionMap.values().iterator();
			while (it.hasNext()) {
				cullRegionIntoBuckets(it.next(), camX, camY, camZ, maxDistSq, maxVisible, true);
			}
		}

		sortAndCapVisibleBuckets(maxVisible);

		final int totalOpaque = this.visibleAtlasOpaqueCount + this.visibleGrainOpaqueCount;
		final int totalWater = this.visibleAtlasWaterCount + this.visibleGrainWaterCount;
		if (totalOpaque == 0 && totalWater == 0) {
			return;
		}

		int maxIndices = 0;
		for (int i = 0; i < this.visibleAtlasOpaqueCount; i++) {
			int c = this.visibleAtlasOpaque[i].opaqueIndexCount;
			if (c > maxIndices) maxIndices = c;
		}
		for (int i = 0; i < this.visibleGrainOpaqueCount; i++) {
			int c = this.visibleGrainOpaque[i].opaqueIndexCount;
			if (c > maxIndices) maxIndices = c;
		}
		for (int i = 0; i < this.visibleAtlasWaterCount; i++) {
			int c = this.visibleAtlasWater[i].waterIndexCount;
			if (c > maxIndices) maxIndices = c;
		}
		for (int i = 0; i < this.visibleGrainWaterCount; i++) {
			int c = this.visibleGrainWater[i].waterIndexCount;
			if (c > maxIndices) maxIndices = c;
		}

		// Request & ensure quad index buffer capacity before RenderPass opens
		AutoStorageIndexBuffer autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		autoIndices.requestIndexCount(maxIndices);
		autoIndices.resizeToRequestedIndexCount();
		this.preparedMaxIndexCount = maxIndices;

		// Dirty-checked Fog UBO: reuse previous ring slice without rotating when all 10 floats are identical
		prepareLodFogUbo(cameraState.fogData, cameraState.fogType, lodDistBlocks);

		// Extract viewRot floats once for DynamicTransforms UBO slots
		viewRot.get(this.matScratch16);
		final boolean needAtlasTerrain = (this.visibleAtlasOpaqueCount > 0 || this.visibleAtlasWaterCount > 0)
			&& atlasCache != null && atlasCache.isReady()
			&& atlasCache.atlasView != null && !atlasCache.atlasView.isClosed()
			&& atlasCache.atlasSampler != null && atlasCache.atlasWidth > 0 && atlasCache.atlasHeight > 0;
		if (needAtlasTerrain) {
			this.preparedAtlasView = atlasCache.atlasView;
			this.preparedAtlasSampler = atlasCache.atlasSampler;
		}

		// Stage all per-region (originX, 0, originZ, vis) transforms, deduplicating regions drawn in
		// both opaque and water passes. Uses a packed 16B/region slot-1 instance VB on WebGPU
		// MultiDrawIndirect (reused with zero upload on static frames for RenderBundle hits!) and
		// standard ChunkSection UBOs on WebGL2 / non-instanced paths.
		int uniqueNeeded = totalOpaque;
		for (int i = 0; i < this.visibleGrainWaterCount; i++) {
			if (this.visibleGrainWater[i].frameUboSlot != -2) {
				uniqueNeeded++;
			}
		}
		for (int i = 0; i < this.visibleAtlasWaterCount; i++) {
			if (this.visibleAtlasWater[i].frameUboSlot != -2) {
				uniqueNeeded++;
			}
		}

		final int maxWritable;
		if (useInstanced) {
			ensureInstanceRingCapacity(uniqueNeeded, initialSlots, maxVisible);
			maxWritable = Math.min(Math.max(1, uniqueNeeded), this.instanceCapacity);
		} else {
			ensureSectionRingCapacity(uniqueNeeded, initialSlots, maxVisible);
			maxWritable = Math.min(Math.max(1, uniqueNeeded), this.sectionCapacity);
		}

		int needInstInts = maxWritable * 4;
		if (this.stagedInstInts.length < needInstInts) {
			int next = Math.max(needInstInts, this.stagedInstInts.length << 1);
			this.stagedInstInts = new int[next];
		}
		final int[] instInts = this.stagedInstInts;

		int slotIdx = 0;
		int drawnAtlasOpaque = 0;
		int drawnGrainOpaque = 0;
		int drawnGrainWater = 0;
		int drawnAtlasWater = 0;

		for (int i = 0; i < this.visibleAtlasOpaqueCount && slotIdx < maxWritable; i++) {
			WebLodMesher.LodRegionMesh reg = this.visibleAtlasOpaque[i];
			float vis = reg.firstBuildMillis == 0L ? 1.0F : Math.clamp((nowMillis - reg.firstBuildMillis) / FADE_IN_MILLIS, 0.05F, 1.0F);
			int p = slotIdx << 2;
			instInts[p] = Float.floatToRawIntBits((float) (reg.originX - camX));
			instInts[p + 1] = Float.floatToRawIntBits((float) (-camY));
			instInts[p + 2] = Float.floatToRawIntBits((float) (reg.originZ - camZ));
			instInts[p + 3] = Float.floatToRawIntBits(vis);
			reg.frameUboSlot = slotIdx;
			this.visibleAtlasOpaqueSlots[i] = slotIdx++;
			drawnAtlasOpaque++;
		}
		for (int i = 0; i < this.visibleGrainOpaqueCount && slotIdx < maxWritable; i++) {
			WebLodMesher.LodRegionMesh reg = this.visibleGrainOpaque[i];
			float vis = reg.firstBuildMillis == 0L ? 1.0F : Math.clamp((nowMillis - reg.firstBuildMillis) / FADE_IN_MILLIS, 0.05F, 1.0F);
			int p = slotIdx << 2;
			instInts[p] = Float.floatToRawIntBits((float) (reg.originX - camX));
			instInts[p + 1] = Float.floatToRawIntBits((float) (-camY));
			instInts[p + 2] = Float.floatToRawIntBits((float) (reg.originZ - camZ));
			instInts[p + 3] = Float.floatToRawIntBits(vis);
			reg.frameUboSlot = slotIdx;
			this.visibleGrainOpaqueSlots[i] = slotIdx++;
			drawnGrainOpaque++;
		}
		for (int i = 0; i < this.visibleGrainWaterCount; i++) {
			WebLodMesher.LodRegionMesh reg = this.visibleGrainWater[i];
			if (reg.frameUboSlot >= 0) {
				this.visibleGrainWaterSlots[drawnGrainWater] = reg.frameUboSlot;
				this.visibleGrainWater[drawnGrainWater] = reg;
				drawnGrainWater++;
				continue;
			}
			if (slotIdx >= maxWritable) {
				continue;
			}
			float vis = reg.firstBuildMillis == 0L ? 1.0F : Math.clamp((nowMillis - reg.firstBuildMillis) / FADE_IN_MILLIS, 0.05F, 1.0F);
			int p = slotIdx << 2;
			instInts[p] = Float.floatToRawIntBits((float) (reg.originX - camX));
			instInts[p + 1] = Float.floatToRawIntBits((float) (-camY));
			instInts[p + 2] = Float.floatToRawIntBits((float) (reg.originZ - camZ));
			instInts[p + 3] = Float.floatToRawIntBits(vis);
			reg.frameUboSlot = slotIdx;
			this.visibleGrainWaterSlots[drawnGrainWater] = slotIdx++;
			this.visibleGrainWater[drawnGrainWater] = reg;
			drawnGrainWater++;
		}
		for (int i = 0; i < this.visibleAtlasWaterCount; i++) {
			WebLodMesher.LodRegionMesh reg = this.visibleAtlasWater[i];
			if (reg.frameUboSlot >= 0) {
				this.visibleAtlasWaterSlots[drawnAtlasWater] = reg.frameUboSlot;
				this.visibleAtlasWater[drawnAtlasWater] = reg;
				drawnAtlasWater++;
				continue;
			}
			if (slotIdx >= maxWritable) {
				continue;
			}
			float vis = reg.firstBuildMillis == 0L ? 1.0F : Math.clamp((nowMillis - reg.firstBuildMillis) / FADE_IN_MILLIS, 0.05F, 1.0F);
			int p = slotIdx << 2;
			instInts[p] = Float.floatToRawIntBits((float) (reg.originX - camX));
			instInts[p + 1] = Float.floatToRawIntBits((float) (-camY));
			instInts[p + 2] = Float.floatToRawIntBits((float) (reg.originZ - camZ));
			instInts[p + 3] = Float.floatToRawIntBits(vis);
			reg.frameUboSlot = slotIdx;
			this.visibleAtlasWaterSlots[drawnAtlasWater] = slotIdx++;
			this.visibleAtlasWater[drawnAtlasWater] = reg;
			drawnAtlasWater++;
		}

		this.visibleAtlasOpaqueCount = drawnAtlasOpaque;
		this.visibleGrainOpaqueCount = drawnGrainOpaque;
		this.visibleGrainWaterCount = drawnGrainWater;
		this.visibleAtlasWaterCount = drawnAtlasWater;

		final int instIntCount = slotIdx << 2;
		if (useInstanced) {
			boolean sameInst = this.cachedInstValid
				&& instIntCount == this.cachedInstIntCount
				&& this.cachedLastInstanceSlice != null
				&& !this.instanceRing.currentBuffer().isClosed()
				&& intArrayEquals(instInts, this.cachedInstInts, instIntCount);
			if (sameInst) {
				this.preparedInstanceSlice = this.cachedLastInstanceSlice;
			} else {
				this.instanceRing.rotate();
				GpuBuffer targetBuf = this.instanceRing.currentBuffer();
				int mapBytes = Math.max(1, slotIdx) * INSTANCE_STRIDE_BYTES;
				try (MappedView view = targetBuf.map(0L, mapBytes, false, true)) {
					writePackedIntArray(view.data(), instInts, instIntCount);
				}
				if (this.cachedInstInts.length < instIntCount) {
					this.cachedInstInts = new int[Math.max(instIntCount, this.cachedInstInts.length << 1)];
				}
				System.arraycopy(instInts, 0, this.cachedInstInts, 0, instIntCount);
				this.cachedInstIntCount = instIntCount;
				this.cachedLastInstanceSlice = getOrCreateSingleSlice(this.cachedInstanceBufs, this.cachedInstanceSlices,
					targetBuf, (long) this.instanceCapacity * INSTANCE_STRIDE_BYTES);
				this.cachedInstValid = true;
				this.preparedInstanceSlice = this.cachedLastInstanceSlice;
			}
			this.preparedSectionBuffer = null;
			this.preparedSectionSlices = null;
		} else {
			this.sectionRing.rotate();
			GpuBuffer targetBuf = this.sectionRing.currentBuffer();
			int stride = this.sectionStrideBytes;
			int mapBytes = Math.max(1, slotIdx) * stride;
			final float[] mv = this.matScratch16;
			final int oneBits = Float.floatToRawIntBits(1.0F);
			try (MappedView view = targetBuf.map(0L, mapBytes, false, true)) {
				ByteBuffer bb = view.data();
				long baseAddr = bb.hasArray() ? -1L : MemoryUtil.memLinearAddress(bb);
				if (baseAddr >= 0L) {
					long p = baseAddr;
					for (int s = 0; s < slotIdx; s++) {
						int k = s << 2;
						for (int m = 0; m < 16; m++) {
							MemoryUtil.memPutFloat(p + ((long) m << 2), mv[m]);
						}
						// TextureMat = identity
						MemoryUtil.memPutInt(p + 64L, oneBits);
						MemoryUtil.memPutInt(p + 68L, 0);
						MemoryUtil.memPutInt(p + 72L, 0);
						MemoryUtil.memPutInt(p + 76L, 0);
						MemoryUtil.memPutInt(p + 80L, 0);
						MemoryUtil.memPutInt(p + 84L, oneBits);
						MemoryUtil.memPutInt(p + 88L, 0);
						MemoryUtil.memPutInt(p + 92L, 0);
						MemoryUtil.memPutInt(p + 96L, 0);
						MemoryUtil.memPutInt(p + 100L, 0);
						MemoryUtil.memPutInt(p + 104L, oneBits);
						MemoryUtil.memPutInt(p + 108L, 0);
						MemoryUtil.memPutInt(p + 112L, 0);
						MemoryUtil.memPutInt(p + 116L, 0);
						MemoryUtil.memPutInt(p + 120L, 0);
						MemoryUtil.memPutInt(p + 124L, oneBits);
						// ColorModulator = (1, 1, 1, vis)
						MemoryUtil.memPutInt(p + 128L, oneBits);
						MemoryUtil.memPutInt(p + 132L, oneBits);
						MemoryUtil.memPutInt(p + 136L, oneBits);
						MemoryUtil.memPutInt(p + 140L, instInts[k + 3]);
						// ModelOffset = (originX - camX, -camY, originZ - camZ)
						MemoryUtil.memPutInt(p + 144L, instInts[k]);
						MemoryUtil.memPutInt(p + 148L, instInts[k + 1]);
						MemoryUtil.memPutInt(p + 152L, instInts[k + 2]);
						MemoryUtil.memPutInt(p + 156L, 0);
						p += stride;
					}
				} else {
					for (int s = 0, off = 0; s < slotIdx; s++, off += stride) {
						int k = s << 2;
						for (int m = 0; m < 16; m++) {
							bb.putFloat(off + (m << 2), mv[m]);
						}
						// TextureMat = identity
						bb.putInt(off + 64, oneBits);
						bb.putInt(off + 68, 0);
						bb.putInt(off + 72, 0);
						bb.putInt(off + 76, 0);
						bb.putInt(off + 80, 0);
						bb.putInt(off + 84, oneBits);
						bb.putInt(off + 88, 0);
						bb.putInt(off + 92, 0);
						bb.putInt(off + 96, 0);
						bb.putInt(off + 100, 0);
						bb.putInt(off + 104, oneBits);
						bb.putInt(off + 108, 0);
						bb.putInt(off + 112, 0);
						bb.putInt(off + 116, 0);
						bb.putInt(off + 120, 0);
						bb.putInt(off + 124, oneBits);
						// ColorModulator = (1, 1, 1, vis)
						bb.putInt(off + 128, oneBits);
						bb.putInt(off + 132, oneBits);
						bb.putInt(off + 136, oneBits);
						bb.putInt(off + 140, instInts[k + 3]);
						// ModelOffset = (originX - camX, -camY, originZ - camZ)
						bb.putInt(off + 144, instInts[k]);
						bb.putInt(off + 148, instInts[k + 1]);
						bb.putInt(off + 152, instInts[k + 2]);
						bb.putInt(off + 156, 0);
					}
				}
			}
			this.preparedSectionBuffer = targetBuf;
			this.preparedSectionSlices = getOrCreateSectionSlices(targetBuf, this.sectionCapacity);
			this.preparedInstanceSlice = null;
		}

		// Build slab-grouped MultiDrawIndirect commands (1 drawIndexedIndirect per arena slab per bucket)
		if (useIndirect) {
			int totalDrawsMax = drawnAtlasOpaque + drawnGrainOpaque + drawnGrainWater + drawnAtlasWater;
			int needCmdInts = totalDrawsMax * 5;
			if (this.stagedCmdInts.length < needCmdInts) {
				this.stagedCmdInts = new int[Math.max(needCmdInts, this.stagedCmdInts.length << 1)];
			}
			int cmdDrawCursor = 0;
			boolean slabsOk = true;

			this.atlasOpaqueBatchStart = this.slabBatchTotal;
			int nextCursor = buildOpaqueSlabBatches(this.visibleAtlasOpaque, this.visibleAtlasOpaqueSlots, drawnAtlasOpaque, cmdDrawCursor);
			if (nextCursor < 0) {
				slabsOk = false;
			} else {
				cmdDrawCursor = nextCursor;
				this.atlasOpaqueBatchCount = this.slabBatchTotal - this.atlasOpaqueBatchStart;
			}

			if (slabsOk) {
				this.grainOpaqueBatchStart = this.slabBatchTotal;
				nextCursor = buildOpaqueSlabBatches(this.visibleGrainOpaque, this.visibleGrainOpaqueSlots, drawnGrainOpaque, cmdDrawCursor);
				if (nextCursor < 0) {
					slabsOk = false;
				} else {
					cmdDrawCursor = nextCursor;
					this.grainOpaqueBatchCount = this.slabBatchTotal - this.grainOpaqueBatchStart;
				}
			}

			if (slabsOk) {
				this.grainWaterBatchStart = this.slabBatchTotal;
				nextCursor = buildWaterRunBatches(this.visibleGrainWater, this.visibleGrainWaterSlots, drawnGrainWater, cmdDrawCursor);
				if (nextCursor < 0) {
					slabsOk = false;
				} else {
					cmdDrawCursor = nextCursor;
					this.grainWaterBatchCount = this.slabBatchTotal - this.grainWaterBatchStart;
				}
			}

			if (slabsOk) {
				this.atlasWaterBatchStart = this.slabBatchTotal;
				nextCursor = buildWaterRunBatches(this.visibleAtlasWater, this.visibleAtlasWaterSlots, drawnAtlasWater, cmdDrawCursor);
				if (nextCursor < 0) {
					slabsOk = false;
				} else {
					cmdDrawCursor = nextCursor;
					this.atlasWaterBatchCount = this.slabBatchTotal - this.atlasWaterBatchStart;
				}
			}

			if (slabsOk && cmdDrawCursor > 0) {
				ensureIndirectCmdRingCapacity(cmdDrawCursor, initialSlots);
				int cmdIntCount = cmdDrawCursor * 5;
				boolean sameCmds = this.cachedIndirectValid
					&& cmdIntCount == this.cachedCmdIntCount
					&& this.cachedLastIndirectBuf != null
					&& !this.cachedLastIndirectBuf.isClosed()
					&& intArrayEquals(this.stagedCmdInts, this.cachedCmdInts, cmdIntCount);
				if (sameCmds) {
					this.preparedIndirectCmdBuffer = this.cachedLastIndirectBuf;
				} else {
					this.indirectCmdRing.rotate();
					GpuBuffer cmdBuf = this.indirectCmdRing.currentBuffer();
					try (MappedView view = cmdBuf.map(0L, (long) cmdDrawCursor * INDIRECT_CMD_BYTES, false, true)) {
						writePackedIntArray(view.data(), this.stagedCmdInts, cmdIntCount);
					}
					if (this.cachedCmdInts.length < cmdIntCount) {
						this.cachedCmdInts = new int[Math.max(cmdIntCount, this.cachedCmdInts.length << 1)];
					}
					System.arraycopy(this.stagedCmdInts, 0, this.cachedCmdInts, 0, cmdIntCount);
					this.cachedCmdIntCount = cmdIntCount;
					this.cachedLastIndirectBuf = cmdBuf;
					this.cachedIndirectValid = true;
					this.preparedIndirectCmdBuffer = cmdBuf;
				}
				this.preparedUseIndirect = true;
			}
		}

		this.opaqueReady = (drawnAtlasOpaque + drawnGrainOpaque) > 0;
		this.waterReady = (drawnGrainWater + drawnAtlasWater) > 0;
		this.frameReady = this.opaqueReady || this.waterReady;
	}

	private static boolean intArrayEquals(final int[] a, final int[] b, final int len) {
		if (b.length < len) {
			return false;
		}
		for (int i = 0; i < len; i++) {
			if (a[i] != b[i]) {
				return false;
			}
		}
		return true;
	}

	private static void writePackedIntArray(final ByteBuffer bb, final int[] src, final int intCount) {
		if (intCount <= 0) {
			return;
		}
		long baseAddr = bb.hasArray() ? -1L : MemoryUtil.memLinearAddress(bb);
		if (baseAddr >= 0L) {
			long p = baseAddr;
			for (int i = 0; i < intCount; i++) {
				MemoryUtil.memPutInt(p, src[i]);
				p += 4L;
			}
		} else {
			for (int i = 0, off = 0; i < intCount; i++, off += 4) {
				bb.putInt(off, src[i]);
			}
		}
	}

	private void appendSlabBatch(
		final WebLodMesher.LodVertexArena.Slab slab,
		final int startDraw,
		final int drawCount,
		final int quadCount
	) {
		int idx = this.slabBatchTotal++;
		if (idx >= this.slabBatchSlabs.length) {
			int next = this.slabBatchSlabs.length << 1;
			this.slabBatchSlabs = Arrays.copyOf(this.slabBatchSlabs, next);
			this.slabBatchStartDraw = Arrays.copyOf(this.slabBatchStartDraw, next);
			this.slabBatchDrawCount = Arrays.copyOf(this.slabBatchDrawCount, next);
			this.slabBatchQuadCount = Arrays.copyOf(this.slabBatchQuadCount, next);
		}
		this.slabBatchSlabs[idx] = slab;
		this.slabBatchStartDraw[idx] = startDraw;
		this.slabBatchDrawCount[idx] = drawCount;
		this.slabBatchQuadCount[idx] = quadCount;
	}

	/**
	 * Groups opaque visible regions by arena slab in O(N) with zero allocations, preserving nearest-first
	 * order within each slab and ordering slabs by their nearest visible region.
	 *
	 * @return next indirect draw index, or {@code -1} if any region lacks a valid arena slab
	 */
	private int buildOpaqueSlabBatches(
		final WebLodMesher.LodRegionMesh[] regs,
		final int[] slots,
		final int count,
		final int startDrawCursor
	) {
		if (count <= 0) {
			return startDrawCursor;
		}
		if (this.tmpRegionSlabIdx.length < count) {
			this.tmpRegionSlabIdx = new int[Math.max(count, this.tmpRegionSlabIdx.length << 1)];
		}
		final int[] regSlabIdx = this.tmpRegionSlabIdx;
		int slabCount = 0;
		int validDraws = 0;
		for (int i = 0; i < count; i++) {
			WebLodMesher.LodRegionMesh reg = regs[i];
			if (reg.opaqueIndexCount <= 0) {
				regSlabIdx[i] = -1;
				continue;
			}
			WebLodMesher.LodVertexArena.Slab slab = reg.opaqueSlab;
			if (slab == null || slab.isClosed()) {
				Arrays.fill(this.tmpSlabs, 0, slabCount, null);
				return -1;
			}
			int found = -1;
			for (int s = 0; s < slabCount; s++) {
				if (this.tmpSlabs[s] == slab) {
					found = s;
					break;
				}
			}
			if (found < 0) {
				if (slabCount >= this.tmpSlabs.length) {
					int next = this.tmpSlabs.length << 1;
					this.tmpSlabs = Arrays.copyOf(this.tmpSlabs, next);
					this.tmpSlabCounts = Arrays.copyOf(this.tmpSlabCounts, next);
					this.tmpSlabQuads = Arrays.copyOf(this.tmpSlabQuads, next);
					this.tmpSlabCursors = Arrays.copyOf(this.tmpSlabCursors, next);
				}
				found = slabCount++;
				this.tmpSlabs[found] = slab;
				this.tmpSlabCounts[found] = 0;
				this.tmpSlabQuads[found] = 0;
			}
			regSlabIdx[i] = found;
			this.tmpSlabCounts[found]++;
			this.tmpSlabQuads[found] += reg.opaqueQuads;
			validDraws++;
		}
		if (validDraws == 0) {
			return startDrawCursor;
		}
		int cursor = startDrawCursor;
		for (int s = 0; s < slabCount; s++) {
			int dc = this.tmpSlabCounts[s];
			this.tmpSlabCursors[s] = cursor;
			appendSlabBatch(this.tmpSlabs[s], cursor, dc, this.tmpSlabQuads[s]);
			this.tmpSlabs[s] = null;
			cursor += dc;
		}
		final int[] cmds = this.stagedCmdInts;
		for (int i = 0; i < count; i++) {
			int s = regSlabIdx[i];
			if (s < 0) {
				continue;
			}
			WebLodMesher.LodRegionMesh reg = regs[i];
			int cmdIdx = this.tmpSlabCursors[s]++;
			int p = cmdIdx * 5;
			cmds[p] = reg.opaqueIndexCount;
			cmds[p + 1] = 1;
			cmds[p + 2] = 0;
			cmds[p + 3] = reg.opaqueBaseVertex;
			cmds[p + 4] = slots[i];
		}
		return cursor;
	}

	/**
	 * Run-length batches back-to-front sorted translucent water regions sharing consecutive arena slabs
	 * (preserving exact translucency draw order; typically 1 single batch because all water fits in 1 slab).
	 */
	private int buildWaterRunBatches(
		final WebLodMesher.LodRegionMesh[] regs,
		final int[] slots,
		final int count,
		final int startDrawCursor
	) {
		if (count <= 0) {
			return startDrawCursor;
		}
		final int[] cmds = this.stagedCmdInts;
		int cursor = startDrawCursor;
		WebLodMesher.LodVertexArena.Slab curSlab = null;
		int runStart = cursor;
		int runDraws = 0;
		int runQuads = 0;
		for (int i = 0; i < count; i++) {
			WebLodMesher.LodRegionMesh reg = regs[i];
			if (reg.waterIndexCount <= 0) {
				continue;
			}
			WebLodMesher.LodVertexArena.Slab slab = reg.waterSlab;
			if (slab == null || slab.isClosed()) {
				return -1;
			}
			if (curSlab != slab) {
				if (curSlab != null && runDraws > 0) {
					appendSlabBatch(curSlab, runStart, runDraws, runQuads);
				}
				curSlab = slab;
				runStart = cursor;
				runDraws = 0;
				runQuads = 0;
			}
			int p = cursor * 5;
			cmds[p] = reg.waterIndexCount;
			cmds[p + 1] = 1;
			cmds[p + 2] = 0;
			cmds[p + 3] = reg.waterBaseVertex;
			cmds[p + 4] = slots[i];
			cursor++;
			runDraws++;
			runQuads += reg.waterQuads;
		}
		if (curSlab != null && runDraws > 0) {
			appendSlabBatch(curSlab, runStart, runDraws, runQuads);
		}
		return cursor;
	}

	private int emitSlabIndirectBatches(final RenderPass renderPass, final int batchStart, final int batchCount) {
		GpuBuffer cmdBuf = this.preparedIndirectCmdBuffer;
		if (cmdBuf == null || batchCount <= 0) {
			return 0;
		}
		final int maxChunk = Math.max(1, this.preparedMaxIndirectDraws);
		int totalQuads = 0;
		for (int b = batchStart, end = batchStart + batchCount; b < end; b++) {
			WebLodMesher.LodVertexArena.Slab slab = this.slabBatchSlabs[b];
			int remaining = this.slabBatchDrawCount[b];
			if (slab == null || slab.isClosed() || remaining <= 0) {
				continue;
			}
			renderPass.setVertexBuffer(0, slab.fullSlice);
			long byteOff = (long) this.slabBatchStartDraw[b] * INDIRECT_CMD_BYTES;
			while (remaining > 0) {
				int chunk = Math.min(remaining, maxChunk);
				long lenBytes = (long) chunk * INDIRECT_CMD_BYTES;
				renderPass.drawIndexedIndirect(cmdBuf.slice(byteOff, lenBytes), chunk);
				remaining -= chunk;
				byteOff += lenBytes;
			}
			totalQuads += this.slabBatchQuadCount[b];
		}
		return totalQuads;
	}

	/**
	 * Executes the prepared LOD opaque terrain draws inside the active main {@link RenderPass}
	 * (right after {@code LevelRenderer.executeSolid} and BEFORE {@code ShaderPacks.beforeTranslucent}),
	 * then restores default uniforms.
	 */
	void drawPreparedOpaque(final RenderPass renderPass) {
		if (!this.opaqueReady || renderPass == null || ShaderPacks.isShadowPass()) {
			return;
		}
		this.opaqueReady = false;
		this.frameReady = this.waterReady;

		final boolean useInstanced = this.preparedInstancedTerrain;
		if (useInstanced ? (this.preparedInstanceSlice == null) : (this.preparedSectionBuffer == null)) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gameRenderer == null) {
			return;
		}

		AutoStorageIndexBuffer autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		if (!autoIndices.hasStorage(this.preparedMaxIndexCount)) {
			return;
		}
		GpuBuffer indexBuffer = autoIndices.getBuffer();
		IndexType indexType = autoIndices.type();
		if (indexBuffer == null || indexType == null) {
			return;
		}

		CompiledRenderPipeline solidPipeline = RenderSystem.getCompiledPipelineNullable(
			getSolidBlockPipeline(), renderPass.activeSubpass());
		if (solidPipeline == null) {
			this.lastDrawError = "BLOCK SOLID pipeline unavailable";
			return;
		}
		this.lastDrawError = null;

		final boolean shaderActive = this.preparedShaderActive && ShaderPacks.isActive();
		final boolean useIndirect = this.preparedUseIndirect && this.preparedIndirectCmdBuffer != null;
		GpuTextureView lightmap = mc.gameRenderer.lightmap();
		GpuSampler lightmapSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);

		renderPass.pushDebugGroup(DEBUG_GROUP_TERRAIN);

		if (this.preparedFallbackProjSlice != null) {
			renderPass.setUniform("Projection", this.preparedFallbackProjSlice);
		}
		renderPass.setUniform("Fog", this.preparedFogSlice);
		renderPass.setUniform("Sampler2", lightmap, lightmapSampler);
		renderPass.setIndexBuffer(indexBuffer, indexType);
		if (useInstanced) {
			renderPass.setVertexBuffer(1, this.preparedInstanceSlice);
		}

		final GpuBufferSlice[] secSlices = this.preparedSectionSlices;
		final boolean atlasBoundReady = this.preparedAtlasView != null
			&& !this.preparedAtlasView.isClosed()
			&& this.preparedAtlasSampler != null;

		int opaqueQuads = 0;
		int atlasDrawn = 0;

		// 1. Near-ring live AtlasIds.BLOCKS regions first (nearest to camera -> best early-Z rejection)
		if (this.visibleAtlasOpaqueCount > 0 && atlasBoundReady) {
			if (shaderActive) {
				ShaderPacks.beginLodDraw(false);
			}
			try {
				renderPass.setPipeline(solidPipeline);
				renderPass.setUniform("Sampler0", this.preparedAtlasView, this.preparedAtlasSampler);
				if (useIndirect && this.atlasOpaqueBatchCount > 0) {
					opaqueQuads += emitSlabIndirectBatches(renderPass, this.atlasOpaqueBatchStart, this.atlasOpaqueBatchCount);
					atlasDrawn = this.visibleAtlasOpaqueCount;
				} else {
					final WebLodMesher.LodRegionMesh[] regs = this.visibleAtlasOpaque;
					final int[] slots = this.visibleAtlasOpaqueSlots;
					for (int i = 0, n = this.visibleAtlasOpaqueCount; i < n; i++) {
						WebLodMesher.LodRegionMesh reg = regs[i];
						if (reg.opaqueSlice == null || reg.opaqueIndexCount <= 0) {
							continue;
						}
						int slot = slots[i];
						renderPass.setVertexBuffer(0, reg.opaqueSlice);
						if (useInstanced) {
							renderPass.drawIndexed(reg.opaqueIndexCount, 1, 0, 0, slot);
						} else {
							GpuBufferSlice secSlice = (secSlices != null && slot < secSlices.length)
								? secSlices[slot]
								: this.preparedSectionBuffer.slice((long) slot * this.sectionStrideBytes, DynamicGpuData.TRANSFORM_UBO_SIZE);
							renderPass.setUniform("DynamicTransforms", secSlice);
							renderPass.drawIndexed(reg.opaqueIndexCount, 1, 0, 0, 0);
						}
						opaqueQuads += reg.opaqueQuads;
						atlasDrawn++;
					}
				}
			} finally {
				if (shaderActive) {
					ShaderPacks.endLodDraw();
				}
			}
		}

		// 2. Mid/far greedy-merged regions with tileable 64x64 mipmapped Minecraft pixel-grain
		if (this.visibleGrainOpaqueCount > 0) {
			if (shaderActive) {
				ShaderPacks.beginLodDraw(true);
			}
			try {
				renderPass.setPipeline(solidPipeline);
				renderPass.setUniform("Sampler0", this.grainTextureView, this.grainSampler);
				if (useIndirect && this.grainOpaqueBatchCount > 0) {
					opaqueQuads += emitSlabIndirectBatches(renderPass, this.grainOpaqueBatchStart, this.grainOpaqueBatchCount);
				} else {
					final WebLodMesher.LodRegionMesh[] regs = this.visibleGrainOpaque;
					final int[] slots = this.visibleGrainOpaqueSlots;
					for (int i = 0, n = this.visibleGrainOpaqueCount; i < n; i++) {
						WebLodMesher.LodRegionMesh reg = regs[i];
						if (reg.opaqueSlice == null || reg.opaqueIndexCount <= 0) {
							continue;
						}
						int slot = slots[i];
						renderPass.setVertexBuffer(0, reg.opaqueSlice);
						if (useInstanced) {
							renderPass.drawIndexed(reg.opaqueIndexCount, 1, 0, 0, slot);
						} else {
							GpuBufferSlice secSlice = (secSlices != null && slot < secSlices.length)
								? secSlices[slot]
								: this.preparedSectionBuffer.slice((long) slot * this.sectionStrideBytes, DynamicGpuData.TRANSFORM_UBO_SIZE);
							renderPass.setUniform("DynamicTransforms", secSlice);
							renderPass.drawIndexed(reg.opaqueIndexCount, 1, 0, 0, 0);
						}
						opaqueQuads += reg.opaqueQuads;
					}
				}
			} finally {
				if (shaderActive) {
					ShaderPacks.endLodDraw();
				}
			}
		}

		renderPass.popDebugGroup();
		RenderSystem.bindDefaultUniforms(renderPass);

		this.lastRegionsDrawn = Math.max(this.lastRegionsDrawn, this.visibleAtlasOpaqueCount + this.visibleGrainOpaqueCount);
		this.lastAtlasRegionsDrawn = atlasDrawn;
		this.lastOpaqueQuadsDrawn = opaqueQuads;
	}

	/**
	 * Executes the prepared LOD translucent water draws inside the active translucent {@link RenderPass}
	 * (AFTER {@code ShaderPacks.beforeTranslucent()} and BEFORE vanilla translucent terrain &amp; clouds/weather),
	 * re-binding all pass uniforms/buffers fresh because {@code beforeTranslucent()} may have closed the
	 * physical WebGPU pass.
	 */
	void drawPreparedWater(final RenderPass renderPass) {
		if (!this.waterReady || renderPass == null || ShaderPacks.isShadowPass()) {
			return;
		}
		this.waterReady = false;
		this.frameReady = this.opaqueReady;

		final boolean useInstanced = this.preparedInstancedTerrain;
		if (useInstanced ? (this.preparedInstanceSlice == null) : (this.preparedSectionBuffer == null)) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gameRenderer == null) {
			return;
		}

		AutoStorageIndexBuffer autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		if (!autoIndices.hasStorage(this.preparedMaxIndexCount)) {
			return;
		}
		GpuBuffer indexBuffer = autoIndices.getBuffer();
		IndexType indexType = autoIndices.type();
		if (indexBuffer == null || indexType == null) {
			return;
		}

		CompiledRenderPipeline waterPipeline = RenderSystem.getCompiledPipelineNullable(
			getTranslucentBlockPipeline(), renderPass.activeSubpass());
		if (waterPipeline == null) {
			return;
		}

		final boolean shaderActive = this.preparedShaderActive && ShaderPacks.isActive();
		final boolean useIndirect = this.preparedUseIndirect && this.preparedIndirectCmdBuffer != null;
		GpuTextureView lightmap = mc.gameRenderer.lightmap();
		GpuSampler lightmapSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);

		renderPass.pushDebugGroup(DEBUG_GROUP_WATER);

		// Re-bind all pass state fresh (beforeTranslucent() closes physical WebGPU RenderPass)
		if (this.preparedFallbackProjSlice != null) {
			renderPass.setUniform("Projection", this.preparedFallbackProjSlice);
		}
		renderPass.setUniform("Fog", this.preparedFogSlice);
		renderPass.setUniform("Sampler2", lightmap, lightmapSampler);
		renderPass.setIndexBuffer(indexBuffer, indexType);
		if (useInstanced) {
			renderPass.setVertexBuffer(1, this.preparedInstanceSlice);
		}

		final GpuBufferSlice[] secSlices = this.preparedSectionSlices;
		final boolean atlasBoundReady = this.preparedAtlasView != null
			&& !this.preparedAtlasView.isClosed()
			&& this.preparedAtlasSampler != null;

		int waterQuads = 0;

		// 1. Far/mid grain water first (back-to-front translucency order)
		if (this.visibleGrainWaterCount > 0) {
			if (shaderActive) {
				ShaderPacks.beginLodDraw(true);
			}
			try {
				renderPass.setPipeline(waterPipeline);
				renderPass.setUniform("Sampler0", this.grainTextureView, this.grainSampler);
				if (useIndirect && this.grainWaterBatchCount > 0) {
					waterQuads += emitSlabIndirectBatches(renderPass, this.grainWaterBatchStart, this.grainWaterBatchCount);
				} else {
					final WebLodMesher.LodRegionMesh[] regs = this.visibleGrainWater;
					final int[] slots = this.visibleGrainWaterSlots;
					for (int i = 0, n = this.visibleGrainWaterCount; i < n; i++) {
						WebLodMesher.LodRegionMesh reg = regs[i];
						if (reg.waterSlice == null || reg.waterIndexCount <= 0) {
							continue;
						}
						int slot = slots[i];
						renderPass.setVertexBuffer(0, reg.waterSlice);
						if (useInstanced) {
							renderPass.drawIndexed(reg.waterIndexCount, 1, 0, 0, slot);
						} else {
							GpuBufferSlice secSlice = (secSlices != null && slot < secSlices.length)
								? secSlices[slot]
								: this.preparedSectionBuffer.slice((long) slot * this.sectionStrideBytes, DynamicGpuData.TRANSFORM_UBO_SIZE);
							renderPass.setUniform("DynamicTransforms", secSlice);
							renderPass.drawIndexed(reg.waterIndexCount, 1, 0, 0, 0);
						}
						waterQuads += reg.waterQuads;
					}
				}
			} finally {
				if (shaderActive) {
					ShaderPacks.endLodDraw();
				}
			}
		}

		// 2. Near-ring animated block/water_still atlas water second (back-to-front)
		if (this.visibleAtlasWaterCount > 0 && atlasBoundReady) {
			if (shaderActive) {
				ShaderPacks.beginLodDraw(false);
			}
			try {
				renderPass.setPipeline(waterPipeline);
				renderPass.setUniform("Sampler0", this.preparedAtlasView, this.preparedAtlasSampler);
				if (useIndirect && this.atlasWaterBatchCount > 0) {
					waterQuads += emitSlabIndirectBatches(renderPass, this.atlasWaterBatchStart, this.atlasWaterBatchCount);
				} else {
					final WebLodMesher.LodRegionMesh[] regs = this.visibleAtlasWater;
					final int[] slots = this.visibleAtlasWaterSlots;
					for (int i = 0, n = this.visibleAtlasWaterCount; i < n; i++) {
						WebLodMesher.LodRegionMesh reg = regs[i];
						if (reg.waterSlice == null || reg.waterIndexCount <= 0) {
							continue;
						}
						int slot = slots[i];
						renderPass.setVertexBuffer(0, reg.waterSlice);
						if (useInstanced) {
							renderPass.drawIndexed(reg.waterIndexCount, 1, 0, 0, slot);
						} else {
							GpuBufferSlice secSlice = (secSlices != null && slot < secSlices.length)
								? secSlices[slot]
								: this.preparedSectionBuffer.slice((long) slot * this.sectionStrideBytes, DynamicGpuData.TRANSFORM_UBO_SIZE);
							renderPass.setUniform("DynamicTransforms", secSlice);
							renderPass.drawIndexed(reg.waterIndexCount, 1, 0, 0, 0);
						}
						waterQuads += reg.waterQuads;
					}
				}
			} finally {
				if (shaderActive) {
					ShaderPacks.endLodDraw();
				}
			}
		}

		renderPass.popDebugGroup();
		RenderSystem.bindDefaultUniforms(renderPass);

		this.lastRegionsDrawn = Math.max(this.lastRegionsDrawn, this.visibleAtlasWaterCount + this.visibleGrainWaterCount);
		this.lastWaterQuadsDrawn = waterQuads;
	}

	/**
	 * Backwards-compatible combined entry point drawing both opaque LOD terrain and translucent LOD water.
	 */
	void drawPrepared(final RenderPass renderPass) {
		drawPreparedOpaque(renderPass);
		drawPreparedWater(renderPass);
	}

	/**
	 * Standalone fallback render when invoked outside an existing {@link RenderPass}.
	 */
	void drawStandalone() {
		if (!this.frameReady) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gameRenderer == null) {
			return;
		}
		RenderTarget mainTarget = mc.gameRenderer.mainRenderTarget();
		if (mainTarget == null) {
			return;
		}
		RenderSystem.resizeAllAutoStorageIndexBuffers();
		try (RenderPass pass = RenderSystem.getDevice()
			.createCommandEncoder()
			.createRenderPass(
				DEBUG_GROUP_STANDALONE,
				RenderPassLayouts.COLOR_DEPTH,
				mainTarget.getColorTextureView(),
				Optional.empty(),
				mainTarget.getDepthTextureView(),
				OptionalDouble.empty()
			)) {
			RenderSystem.bindDefaultUniforms(pass);
			drawPrepared(pass);
		}
	}

	/**
	 * Computes LOD fog start/end distances into {@code out[0..5]} ({@code envStart, envEnd, rdStart,
	 * rdEnd, skyEnd, cloudEnd}), preserving underwater/lava/powder-snow/blindness fog verbatim while
	 * matching {@link WebLodEngine#adjustVanillaFog} seamlessly across the vanilla/LOD border.
	 */
	static void computeLodFogDistances(
		final @Nullable FogData vanillaFog,
		final @Nullable FogType fogType,
		final float lodDistBlocks,
		final boolean fogEnabled,
		final float[] out
	) {
		if (!fogEnabled) {
			out[0] = Float.MAX_VALUE;
			out[1] = Float.MAX_VALUE;
			out[2] = Float.MAX_VALUE;
			out[3] = Float.MAX_VALUE;
			out[4] = vanillaFog != null ? Math.min(512.0F, vanillaFog.skyEnd) : Math.min(512.0F, lodDistBlocks);
			out[5] = lodDistBlocks;
			return;
		}

		float envStart = 0.0F;
		float envEnd = lodDistBlocks * 1.15F;
		float rdStart = lodDistBlocks * 0.65F;
		float rdEnd = lodDistBlocks;
		float skyEnd = Math.min(512.0F, lodDistBlocks);
		float cloudEnd = lodDistBlocks;

		if (vanillaFog != null) {
			// Preserve vanilla skyEnd (clamped <= 512, matching SkyRenderer's 512-block sky disc radius)
			// so the sky disc fades smoothly into horizon fog with zero sharp white band seam.
			skyEnd = Math.min(512.0F, vanillaFog.skyEnd);
			cloudEnd = Math.max(vanillaFog.cloudEnd, lodDistBlocks);

			if (fogType == FogType.WATER || fogType == FogType.LAVA || fogType == FogType.POWDER_SNOW) {
				// Preserve short underwater / lava / powder-snow visibility accurately
				envStart = vanillaFog.environmentalStart;
				envEnd = vanillaFog.environmentalEnd;
				rdStart = vanillaFog.renderDistanceStart;
				rdEnd = vanillaFog.renderDistanceEnd;
			} else if (vanillaFog.environmentalEnd > 0.0F && vanillaFog.environmentalEnd < 48.0F) {
				// Preserve Blindness / Darkness status effects
				envStart = vanillaFog.environmentalStart;
				envEnd = vanillaFog.environmentalEnd;
				rdStart = vanillaFog.renderDistanceStart;
				rdEnd = vanillaFog.renderDistanceEnd;
			} else {
				// Preserve vanilla environmentalStart so atmospheric haze is continuous across the
				// vanilla/LOD seam (no sudden drop from 12% haze to 0% haze at render distance edge).
				envStart = vanillaFog.environmentalStart;
				if (vanillaFog.environmentalEnd >= 256.0F) {
					envEnd = Math.max(vanillaFog.environmentalEnd, lodDistBlocks * 1.15F);
				} else if (vanillaFog.environmentalEnd > 0.0F) {
					// Rain / Nether haze: keep atmospheric thickness while letting silhouettes breathe
					envEnd = Math.max(vanillaFog.environmentalEnd, Math.min(lodDistBlocks * 0.85F, vanillaFog.environmentalEnd * 2.0F));
				}
				rdStart = Math.max(vanillaFog.renderDistanceStart, lodDistBlocks * 0.65F);
				rdEnd = Math.max(vanillaFog.renderDistanceEnd, lodDistBlocks);
			}
		}

		out[0] = envStart;
		out[1] = envEnd;
		out[2] = rdStart;
		out[3] = rdEnd;
		out[4] = skyEnd;
		out[5] = cloudEnd;
	}

	private void prepareLodFogUbo(
		final @Nullable FogData vanillaFog,
		final @Nullable FogType fogType,
		final float lodDistBlocks
	) {
		float r = 0.72F;
		float g = 0.82F;
		float b = 1.0F;
		float a = 1.0F;
		if (vanillaFog != null && vanillaFog.color != null) {
			r = vanillaFog.color.x;
			g = vanillaFog.color.y;
			b = vanillaFog.color.z;
			a = vanillaFog.color.w;
		}

		float[] fp = this.fogParamsScratch;
		computeLodFogDistances(vanillaFog, fogType, lodDistBlocks, FogRenderer.isFogEnabled(), fp);

		float[] vals = this.fogUploadScratch10;
		vals[0] = r;
		vals[1] = g;
		vals[2] = b;
		vals[3] = a;
		vals[4] = fp[0];
		vals[5] = fp[1];
		vals[6] = fp[2];
		vals[7] = fp[3];
		vals[8] = fp[4];
		vals[9] = fp[5];

		boolean same = matchesAndUpdateFloatBits(this.lastFogBits, this.fogCacheValid, vals, 10);
		if (same && this.cachedLastFogSlice != null && !this.fogRing.currentBuffer().isClosed()) {
			this.preparedFogSlice = this.cachedLastFogSlice;
			return;
		}

		this.fogRing.rotate();
		GpuBuffer fogBuffer = this.fogRing.currentBuffer();
		try (MappedView view = fogBuffer.map(false, true)) {
			ByteBuffer bb = view.data();
			bb.putFloat(0, r);
			bb.putFloat(4, g);
			bb.putFloat(8, b);
			bb.putFloat(12, a);
			bb.putFloat(16, fp[0]);
			bb.putFloat(20, fp[1]);
			bb.putFloat(24, fp[2]);
			bb.putFloat(28, fp[3]);
			bb.putFloat(32, fp[4]);
			bb.putFloat(36, fp[5]);
		}
		this.cachedLastFogSlice = getOrCreateSingleSlice(this.cachedFogBufs, this.cachedFogSlices, fogBuffer, FogRenderer.FOG_UBO_SIZE);
		this.fogCacheValid = true;
		this.preparedFogSlice = this.cachedLastFogSlice;
	}

	/**
	 * Extracts 5 Z-independent clip planes (Left, Right, Bottom, Top, Forward/Near W) from
	 * {@code viewProj}. Never reads row 2 (clip Z), making culling 100% invariant to WebGPU [0,1]
	 * vs WebGL2 [-1,1] and immune to float32 Reversed-Z cancellation at horizon distances.
	 */
	void extractFrustum5(final Matrix4fc m) {
		float[] p = this.frustumPlanes;
		float w0 = m.m03();
		float w1 = m.m13();
		float w2 = m.m23();
		float w3 = m.m33();

		// Left: clipW + clipX >= 0
		p[0] = w0 + m.m00();
		p[1] = w1 + m.m10();
		p[2] = w2 + m.m20();
		p[3] = w3 + m.m30();
		// Right: clipW - clipX >= 0
		p[4] = w0 - m.m00();
		p[5] = w1 - m.m10();
		p[6] = w2 - m.m20();
		p[7] = w3 - m.m30();
		// Bottom: clipW + clipY >= 0
		p[8] = w0 + m.m01();
		p[9] = w1 + m.m11();
		p[10] = w2 + m.m21();
		p[11] = w3 + m.m31();
		// Top: clipW - clipY >= 0
		p[12] = w0 - m.m01();
		p[13] = w1 - m.m11();
		p[14] = w2 - m.m21();
		p[15] = w3 - m.m31();
		// Forward / Near: clipW >= FRUSTUM_NEAR_W
		p[16] = w0;
		p[17] = w1;
		p[18] = w2;
		p[19] = w3 - FRUSTUM_NEAR_W;
	}

	boolean testAab5(
		final float minX,
		final float minY,
		final float minZ,
		final float maxX,
		final float maxY,
		final float maxZ
	) {
		final float x0 = minX - FRUSTUM_BOB_MARGIN;
		final float y0 = minY - FRUSTUM_BOB_MARGIN;
		final float z0 = minZ - FRUSTUM_BOB_MARGIN;
		final float x1 = maxX + FRUSTUM_BOB_MARGIN;
		final float y1 = maxY + FRUSTUM_BOB_MARGIN;
		final float z1 = maxZ + FRUSTUM_BOB_MARGIN;
		final float[] p = this.frustumPlanes;
		for (int i = 0; i < 20; i += 4) {
			float a = p[i];
			float b = p[i + 1];
			float c = p[i + 2];
			float d = p[i + 3];
			float px = a >= 0.0F ? x1 : x0;
			float py = b >= 0.0F ? y1 : y0;
			float pz = c >= 0.0F ? z1 : z0;
			if (a * px + b * py + c * pz + d < 0.0F) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Replaces only the Z-projection row of {@code srcProj} (preserving FOV, aspect, view bobbing,
	 * hurt tilt, and nausea transform) with a Reversed-Z far plane reaching {@code newFar}.
	 */
	private void buildExtendedFarProjection(
		final Matrix4fc srcProj,
		final float zNear,
		final float newFar,
		final boolean isZZeroToOne,
		final Matrix4f dst
	) {
		this.scratchDepthProj.setPerspective(1.0F, 1.0F, newFar, zNear, isZZeroToOne);
		float a = this.scratchDepthProj.m22();
		float c = this.scratchDepthProj.m32();
		dst.set(srcProj);
		dst.m02(-a * srcProj.m03());
		dst.m12(-a * srcProj.m13());
		dst.m22(-a * srcProj.m23());
		dst.m32(-a * srcProj.m33() + c);
	}

	/**
	 * Zero-allocation insertion/shell sort by squared distance to camera.
	 */
	private static void sortByDistance(
		final WebLodMesher.LodRegionMesh[] arr,
		final int count,
		final boolean ascending
	) {
		if (count <= 1) {
			return;
		}
		int gap = 1;
		while (gap < count / 3) {
			gap = gap * 3 + 1;
		}
		while (gap >= 1) {
			for (int i = gap; i < count; i++) {
				WebLodMesher.LodRegionMesh key = arr[i];
				float keyDist = key.camDistSq;
				int j = i;
				if (ascending) {
					while (j >= gap && arr[j - gap].camDistSq > keyDist) {
						arr[j] = arr[j - gap];
						j -= gap;
					}
				} else {
					while (j >= gap && arr[j - gap].camDistSq < keyDist) {
						arr[j] = arr[j - gap];
						j -= gap;
					}
				}
				arr[j] = key;
			}
			gap /= 3;
		}
	}

	@Override
	public void close() {
		this.frameReady = false;
		this.opaqueReady = false;
		this.waterReady = false;
		this.preparedShaderActive = false;
		this.preparedInstancedTerrain = false;
		this.preparedUseIndirect = false;
		this.slabBatchTotal = 0;
		Arrays.fill(this.slabBatchSlabs, null);
		Arrays.fill(this.tmpSlabs, null);
		Arrays.fill(this.simdCandRegs, null);
		if (this.simdCullPtr != MemoryUtil.NULL) {
			MemoryUtil.nmemFree(this.simdCullPtr);
			this.simdCullPtr = MemoryUtil.NULL;
			this.simdCullCap = 0;
		}
		resetVisibleBuckets();
		Arrays.fill(this.visibleAtlasOpaque, null);
		Arrays.fill(this.visibleGrainOpaque, null);
		Arrays.fill(this.visibleAtlasWater, null);
		Arrays.fill(this.visibleGrainWater, null);
		this.lastSkippedByShaders = false;
		this.lastDrawError = null;
		this.preparedSectionBuffer = null;
		this.preparedSectionSlices = null;
		this.preparedInstanceSlice = null;
		this.preparedIndirectCmdBuffer = null;
		this.cachedInstValid = false;
		this.cachedInstIntCount = 0;
		this.cachedLastInstanceSlice = null;
		this.cachedIndirectValid = false;
		this.cachedCmdIntCount = 0;
		this.cachedLastIndirectBuf = null;
		this.preparedFogSlice = null;
		this.preparedTerrainSlice = null;
		this.preparedAtlasTerrainSlice = null;
		this.preparedAtlasView = null;
		this.preparedAtlasSampler = null;
		this.preparedFallbackProjSlice = null;
		this.fogCacheValid = false;
		this.cachedLastFogSlice = null;
		this.grainTerrainCacheValid = false;
		this.cachedLastGrainTerrainSlice = null;
		this.atlasTerrainCacheValid = false;
		this.cachedLastAtlasTerrainSlice = null;
		Arrays.fill(this.cachedSectionBufs, null);
		Arrays.fill(this.cachedSectionSlices, null);
		Arrays.fill(this.cachedInstanceBufs, null);
		Arrays.fill(this.cachedInstanceSlices, null);
		Arrays.fill(this.cachedFogBufs, null);
		Arrays.fill(this.cachedFogSlices, null);
		Arrays.fill(this.cachedTerrainBufs, null);
		Arrays.fill(this.cachedTerrainSlices, null);
		Arrays.fill(this.cachedAtlasTerrainBufs, null);
		Arrays.fill(this.cachedAtlasTerrainSlices, null);

		if (this.fogRing != null) {
			this.fogRing.close();
			this.fogRing = null;
		}
		if (this.terrainUniformRing != null) {
			this.terrainUniformRing.close();
			this.terrainUniformRing = null;
		}
		if (this.atlasTerrainUniformRing != null) {
			this.atlasTerrainUniformRing.close();
			this.atlasTerrainUniformRing = null;
		}
		if (this.sectionRing != null) {
			this.sectionRing.close();
			this.sectionRing = null;
			this.sectionCapacity = 0;
		}
		if (this.instanceRing != null) {
			this.instanceRing.close();
			this.instanceRing = null;
			this.instanceCapacity = 0;
		}
		if (this.indirectCmdRing != null) {
			this.indirectCmdRing.close();
			this.indirectCmdRing = null;
			this.indirectCmdCapacity = 0;
		}
		if (this.fallbackProjBuffer != null) {
			this.fallbackProjBuffer.close();
			this.fallbackProjBuffer = null;
		}
		if (this.grainSampler != null) {
			this.grainSampler.close();
			this.grainSampler = null;
		}
		if (this.grainTextureView != null) {
			this.grainTextureView.close();
			this.grainTextureView = null;
		}
		if (this.grainTexture != null) {
			this.grainTexture.close();
			this.grainTexture = null;
		}
		this.gpuInitialized = false;
	}
}
