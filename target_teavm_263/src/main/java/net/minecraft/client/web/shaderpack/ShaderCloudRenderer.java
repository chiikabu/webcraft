// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.RenderSystem.AutoStorageIndexBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.EntityRenderPipelineVariant;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

/**
 * Vertex-backed cloud renderer for active OptiFine/Iris shader packs on both WebGL2 and WebGPU.
 *
 * <p>MC 26.3's vanilla {@code CloudRenderer} draws clouds vertex-lessly from a storage/texture buffer
 * ({@code core/clouds} + {@code CloudFaces}), which has zero vertex attributes and therefore bypasses
 * shader-pack {@code gbuffers_clouds} programs, stamping raw unlit/sRGB clouds into the HDR scene
 * buffer. This renderer emits standard {@code DefaultVertexFormat.ENTITY} vertices (Position, Color,
 * UV0, UV1, UV2, Normal) rebuilt only on cloud cell crossings (~once per 20 s) and applies smooth
 * per-frame drift via {@code DynamicTransforms}, routing cleanly through {@code gbuffers_clouds}
 * ({@code STAGE_CLOUDS}) on both WebGL2 and WebGPU.
 */
public final class ShaderCloudRenderer implements AutoCloseable {
	private static final Identifier TEXTURE_LOCATION = Identifier.withDefaultNamespace("textures/environment/clouds.png");
	private static final float CELL_SIZE = 12.0F;
	private static final float CLOUD_HEIGHT = 4.0F;
	private static final int VERTEX_BYTES = 36; // DefaultVertexFormat.ENTITY: Pos(12)+Color(4)+UV0(8)+UV1(4)+UV2(4)+Normal(4)
	private static final int QUAD_BYTES = VERTEX_BYTES * 4;
	private static final int FULL_SKY_LIGHT_U = 0;
	private static final int FULL_SKY_LIGHT_V = 240;

	// Exact face shading factors from MC 26.3 core/clouds.vsh (DOWN, UP, NORTH, SOUTH, WEST, EAST)
	private static final float[] FACE_SHADE = {0.7F, 1.0F, 0.8F, 0.8F, 0.9F, 0.9F};

	// Packed vertex bitmasks from MC 26.3 core/clouds.vsh (6 faces * 4 vertices)
	private static final int PACKED_X = 0xF03CC3;
	private static final int PACKED_Y = 0x6666F0;
	private static final int PACKED_Z = 0xC3F066;

	// Direction unit normals as signed bytes (DOWN, UP, NORTH, SOUTH, WEST, EAST)
	private static final byte[] NORM_X = {0, 0, 0, 0, -127, 127};
	private static final byte[] NORM_Y = {-127, 127, 0, 0, 0, 0};
	private static final byte[] NORM_Z = {0, 0, -127, 127, 0, 0};

	private static final int REL_ABOVE = 0;
	private static final int REL_INSIDE = 1;
	private static final int REL_BELOW = 2;

	private long @Nullable [] cells;
	private int texWidth;
	private int texHeight;
	private boolean textureLoaded;

	private boolean needsRebuild = true;
	private int prevCellX = Integer.MIN_VALUE;
	private int prevCellZ = Integer.MIN_VALUE;
	private int prevRelPos = -1;
	private int prevRange = -1;
	private @Nullable CloudStatus prevStatus;
	private int prevQuantColor = Integer.MIN_VALUE;

	private float offsetX;
	private float offsetY;
	private float offsetZ;
	private int quadCount;

	private @Nullable GpuBuffer vertexBuffer;
	private int vertexBufferCapBytes;
	private @Nullable ByteBuffer stagingBuf;
	private @Nullable TextureResources whiteTexture;
	private @Nullable RenderPipeline fancyPipeline;
	private @Nullable RenderPipeline fastPipeline;
	private final Matrix4f mvScratch = new Matrix4f();

	public void markForRebuild() {
		this.needsRebuild = true;
		this.textureLoaded = false;
	}

	private boolean ensureTextureLoaded() {
		if (this.textureLoaded) {
			return this.cells != null;
		}
		this.textureLoaded = true;
		this.cells = null;
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return false;
		}
		ResourceManager manager = mc.getResourceManager();
		if (manager == null) {
			return false;
		}
		try (InputStream input = manager.open(TEXTURE_LOCATION);
			 NativeImage img = NativeImage.read(input)) {
			int w = img.getWidth();
			int h = img.getHeight();
			long[] grid = new long[w * h];
			for (int y = 0; y < h; y++) {
				for (int x = 0; x < w; x++) {
					int color = img.getPixel(x, y);
					if (ARGB.alpha(color) < 10) {
						grid[x + y * w] = 0L;
					} else {
						boolean north = ARGB.alpha(img.getPixel(x, Math.floorMod(y - 1, h))) < 10;
						boolean east = ARGB.alpha(img.getPixel(Math.floorMod(x + 1, w), y)) < 10;
						boolean south = ARGB.alpha(img.getPixel(x, Math.floorMod(y + 1, h))) < 10;
						boolean west = ARGB.alpha(img.getPixel(Math.floorMod(x - 1, w), y)) < 10;
						grid[x + y * w] = ((long) color << 4)
							| (north ? 8L : 0L)
							| (east ? 4L : 0L)
							| (south ? 2L : 0L)
							| (west ? 1L : 0L);
					}
				}
			}
			this.cells = grid;
			this.texWidth = w;
			this.texHeight = h;
			return true;
		} catch (IOException ignored) {
			return false;
		}
	}

	private GpuTextureView ensureWhiteTextureView() {
		if (this.whiteTexture == null) {
			try (NativeImage img = new NativeImage(1, 1, false)) {
				img.setPixelABGR(0, 0, 0xFFFFFFFF);
				this.whiteTexture = TextureResources.from2dImage(() -> "ShaderCloudWhite", img);
			}
		}
		return this.whiteTexture.textureView();
	}

	/** Quantizes cloud ARGB so gradual sunrise/sunset tints rebuild sparingly while preserving smooth visual tone. */
	static int quantizeCloudColor(final int argb) {
		int a = (ARGB.alpha(argb) >> 2) & 0x3F;
		int r = (ARGB.red(argb) >> 2) & 0x3F;
		int g = (ARGB.green(argb) >> 2) & 0x3F;
		int b = (ARGB.blue(argb) >> 2) & 0x3F;
		return (a << 18) | (r << 12) | (g << 6) | b;
	}

	public void prepare(
		final int color,
		final CloudStatus cloudStatus,
		final float bottomY,
		final int range,
		final Vec3 cameraPosition,
		final long gameTime,
		final float partialTicks
	) {
		if (cloudStatus == CloudStatus.OFF || ARGB.alpha(color) <= 0 || !this.ensureTextureLoaded() || this.cells == null) {
			this.quadCount = 0;
			return;
		}

		float relBottomY = (float) (bottomY - cameraPosition.y);
		float relTopY = relBottomY + CLOUD_HEIGHT;
		int relPos = relTopY < 0.0F ? REL_ABOVE : (relBottomY > 0.0F ? REL_BELOW : REL_INSIDE);

		float cloudOffset = (float) (gameTime % (this.texWidth * 400L)) + partialTicks;
		double cloudX = cameraPosition.x + cloudOffset * 0.030000001F;
		double cloudZ = cameraPosition.z + 3.96F;
		double texWidthBlocks = this.texWidth * (double) CELL_SIZE;
		double texHeightBlocks = this.texHeight * (double) CELL_SIZE;
		cloudX -= Mth.floor(cloudX / texWidthBlocks) * texWidthBlocks;
		cloudZ -= Mth.floor(cloudZ / texHeightBlocks) * texHeightBlocks;
		int cellX = Mth.floor(cloudX / CELL_SIZE);
		int cellZ = Mth.floor(cloudZ / CELL_SIZE);
		this.offsetX = -(float) (cloudX - cellX * CELL_SIZE);
		this.offsetY = relBottomY;
		this.offsetZ = -(float) (cloudZ - cellZ * CELL_SIZE);

		int quantColor = quantizeCloudColor(color);
		if (this.needsRebuild
			|| cellX != this.prevCellX
			|| cellZ != this.prevCellZ
			|| relPos != this.prevRelPos
			|| range != this.prevRange
			|| cloudStatus != this.prevStatus
			|| quantColor != this.prevQuantColor) {
			this.needsRebuild = false;
			this.prevCellX = cellX;
			this.prevCellZ = cellZ;
			this.prevRelPos = relPos;
			this.prevRange = range;
			this.prevStatus = cloudStatus;
			this.prevQuantColor = quantColor;
			this.rebuildMesh(relPos, cellX, cellZ, cloudStatus == CloudStatus.FANCY, range, color);
		}

		if (this.quadCount > 0) {
			this.ensureWhiteTextureView();
			AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
			indices.requestIndexCount(6 * this.quadCount);
		}
	}

	private void rebuildMesh(
		final int relPos,
		final int centerCellX,
		final int centerCellZ,
		final boolean fancy,
		final int rangeChunks,
		final int cloudColor
	) {
		long[] grid = this.cells;
		if (grid == null) {
			this.quadCount = 0;
			return;
		}
		int radiusBlocks = Math.max(16, rangeChunks * 16);
		int radiusCells = Mth.ceil(radiusBlocks / CELL_SIZE);
		int radiusSq = radiusCells * radiusCells;
		int w = this.texWidth;
		int h = this.texHeight;

		// Pass 1: count quads so we allocate/resize staging and GPU buffers cleanly with zero overflow.
		int count = 0;
		for (int ring = 0; ring <= 2 * radiusCells; ring++) {
			for (int rx = -ring; rx <= ring; rx++) {
				int rz = ring - Math.abs(rx);
				if (rz >= 0 && rz <= radiusCells && rx * rx + rz * rz <= radiusSq) {
					if (rz != 0) {
						count += countCellQuads(relPos, centerCellX, centerCellZ, fancy, rx, -rz, w, h, grid);
					}
					count += countCellQuads(relPos, centerCellX, centerCellZ, fancy, rx, rz, w, h, grid);
				}
			}
		}
		this.quadCount = count;
		if (count <= 0) {
			return;
		}

		int byteSize = count * QUAD_BYTES;
		if (this.stagingBuf == null || this.stagingBuf.capacity() < byteSize) {
			int cap = Math.max(byteSize, this.stagingBuf == null ? 65536 : this.stagingBuf.capacity() * 2);
			this.stagingBuf = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
		}
		ByteBuffer bb = this.stagingBuf;
		bb.clear();

		float cr = ARGB.red(cloudColor) / 255.0F;
		float cg = ARGB.green(cloudColor) / 255.0F;
		float cb = ARGB.blue(cloudColor) / 255.0F;
		float ca = ARGB.alpha(cloudColor) / 255.0F;

		// Pass 2: emit DefaultVertexFormat.ENTITY quads (36 B/vertex).
		for (int ring = 0; ring <= 2 * radiusCells; ring++) {
			for (int rx = -ring; rx <= ring; rx++) {
				int rz = ring - Math.abs(rx);
				if (rz >= 0 && rz <= radiusCells && rx * rx + rz * rz <= radiusSq) {
					if (rz != 0) {
						emitCellQuads(bb, relPos, centerCellX, centerCellZ, fancy, rx, -rz, w, h, grid, cr, cg, cb, ca);
					}
					emitCellQuads(bb, relPos, centerCellX, centerCellZ, fancy, rx, rz, w, h, grid, cr, cg, cb, ca);
				}
			}
		}
		bb.flip();

		if (this.vertexBuffer == null || this.vertexBufferCapBytes < byteSize) {
			if (this.vertexBuffer != null) {
				this.vertexBuffer.close();
			}
			int alloc = Math.max(byteSize, this.vertexBufferCapBytes == 0 ? 65536 : this.vertexBufferCapBytes * 2);
			this.vertexBuffer = RenderSystem.getDevice().createBuffer(() -> "ShaderClouds VB", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, alloc);
			this.vertexBufferCapBytes = alloc;
		}
		RenderSystem.getDevice().createCommandEncoder().writeToBuffer(this.vertexBuffer.slice(0L, byteSize), bb);
	}

	private static int countCellQuads(
		final int relPos,
		final int cellX,
		final int cellZ,
		final boolean fancy,
		final int rx,
		final int rz,
		final int w,
		final int h,
		final long[] grid
	) {
		long cellData = grid[Math.floorMod(cellX + rx, w) + Math.floorMod(cellZ + rz, h) * w];
		if (cellData == 0L) {
			return 0;
		}
		if (!fancy) {
			return 1;
		}
		int q = 0;
		if (relPos != REL_BELOW) q++;
		if (relPos != REL_ABOVE) q++;
		if ((cellData & 8L) != 0L && rz > 0) q++;
		if ((cellData & 2L) != 0L && rz < 0) q++;
		if ((cellData & 1L) != 0L && rx > 0) q++;
		if ((cellData & 4L) != 0L && rx < 0) q++;
		if (Math.abs(rx) <= 1 && Math.abs(rz) <= 1) {
			q += 6;
		}
		return q;
	}

	private static void emitCellQuads(
		final ByteBuffer bb,
		final int relPos,
		final int cellX,
		final int cellZ,
		final boolean fancy,
		final int rx,
		final int rz,
		final int w,
		final int h,
		final long[] grid,
		final float cr,
		final float cg,
		final float cb,
		final float ca
	) {
		long cellData = grid[Math.floorMod(cellX + rx, w) + Math.floorMod(cellZ + rz, h) * w];
		if (cellData == 0L) {
			return;
		}
		int texColor = (int) (cellData >>> 4);
		float r = cr * (ARGB.red(texColor) / 255.0F);
		float g = cg * (ARGB.green(texColor) / 255.0F);
		float b = cb * (ARGB.blue(texColor) / 255.0F);
		float a = ca * (ARGB.alpha(texColor) / 255.0F);

		if (!fancy) {
			emitQuad(bb, rx, rz, 0, false, true, r, g, b, a);
			return;
		}
		if (relPos != REL_BELOW) {
			emitQuad(bb, rx, rz, 1, false, false, r, g, b, a);
		}
		if (relPos != REL_ABOVE) {
			emitQuad(bb, rx, rz, 0, false, false, r, g, b, a);
		}
		if ((cellData & 8L) != 0L && rz > 0) {
			emitQuad(bb, rx, rz, 2, false, false, r, g, b, a);
		}
		if ((cellData & 2L) != 0L && rz < 0) {
			emitQuad(bb, rx, rz, 3, false, false, r, g, b, a);
		}
		if ((cellData & 1L) != 0L && rx > 0) {
			emitQuad(bb, rx, rz, 4, false, false, r, g, b, a);
		}
		if ((cellData & 4L) != 0L && rx < 0) {
			emitQuad(bb, rx, rz, 5, false, false, r, g, b, a);
		}
		if (Math.abs(rx) <= 1 && Math.abs(rz) <= 1) {
			for (Direction dir : Direction.values()) {
				emitQuad(bb, rx, rz, dir.get3DDataValue(), true, false, r, g, b, a);
			}
		}
	}

	private static void emitQuad(
		final ByteBuffer bb,
		final int rx,
		final int rz,
		final int dir,
		final boolean inside,
		final boolean useTopColor,
		final float cr,
		final float cg,
		final float cb,
		final float ca
	) {
		float shade = FACE_SHADE[useTopColor ? 1 : dir];
		byte red = (byte) Math.max(0, Math.min(255, Math.round(cr * shade * 255.0F)));
		byte green = (byte) Math.max(0, Math.min(255, Math.round(cg * shade * 255.0F)));
		byte blue = (byte) Math.max(0, Math.min(255, Math.round(cb * shade * 255.0F)));
		byte alpha = (byte) Math.max(0, Math.min(255, Math.round(ca * 255.0F)));

		byte nx = inside ? (byte) -NORM_X[dir] : NORM_X[dir];
		byte ny = inside ? (byte) -NORM_Y[dir] : NORM_Y[dir];
		byte nz = inside ? (byte) -NORM_Z[dir] : NORM_Z[dir];

		float baseX = rx * CELL_SIZE;
		float baseZ = rz * CELL_SIZE;
		int baseIdx = dir * 4;

		for (int v = 0; v < 4; v++) {
			int idx = baseIdx + (inside ? (3 - v) : v);
			float vx = baseX + ((PACKED_X >> idx) & 1) * CELL_SIZE;
			float vy = ((PACKED_Y >> idx) & 1) * CLOUD_HEIGHT;
			float vz = baseZ + ((PACKED_Z >> idx) & 1) * CELL_SIZE;

			bb.putFloat(vx).putFloat(vy).putFloat(vz);
			bb.put(red).put(green).put(blue).put(alpha);
			bb.putFloat(0.5F).putFloat(0.5F);
			bb.putShort((short) 0).putShort((short) 10);
			bb.putShort((short) FULL_SKY_LIGHT_U).putShort((short) FULL_SKY_LIGHT_V);
			bb.put(nx).put(ny).put(nz).put((byte) 0);
		}
	}

	public void render(final CloudStatus cloudStatus, final RenderPass renderPass) {
		if (this.quadCount <= 0 || this.vertexBuffer == null || this.whiteTexture == null || ShaderPacks.isCloudsDisabled()) {
			return;
		}
		RenderPipeline pipeline;
		if (cloudStatus == CloudStatus.FANCY) {
			if (this.fancyPipeline == null) {
				this.fancyPipeline = RenderPipelines.entity(
					new RenderPipelines.EntityParameters(EntityRenderPipelineVariant.TRANSLUCENT_CULL, null));
			}
			pipeline = this.fancyPipeline;
		} else {
			if (this.fastPipeline == null) {
				this.fastPipeline = RenderPipelines.entity(
					new RenderPipelines.EntityParameters(EntityRenderPipelineVariant.TRANSLUCENT, null));
			}
			pipeline = this.fastPipeline;
		}
		AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		GpuBuffer indexBuffer = indices.getBuffer();
		this.mvScratch.set(RenderSystem.getModelViewMatrixCopy()).translate(this.offsetX, this.offsetY, this.offsetZ);
		GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms().writeTransform(this.mvScratch);
		GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
		GpuTextureView whiteView = this.whiteTexture.textureView();
		Minecraft mc = Minecraft.getInstance();

		renderPass.pushDebugGroup(() -> "ShaderClouds");
		ShaderPacks.beginCloudDraw();
		try {
			RenderSystem.bindDefaultUniforms(renderPass);
			renderPass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, renderPass.activeSubpass()));
			renderPass.setUniform("DynamicTransforms", dynamicTransforms);
			renderPass.setUniform("Sampler0", whiteView, nearest);
			if (mc != null && mc.gameRenderer != null) {
				renderPass.setUniform("Sampler1", mc.gameRenderer.overlayTexture().getTextureView(), nearest);
				renderPass.setUniform("Sampler2", mc.gameRenderer.lightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
			}
			renderPass.setVertexBuffer(0, this.vertexBuffer.slice(0L, (long) this.quadCount * QUAD_BYTES));
			renderPass.setIndexBuffer(indexBuffer, indices.type());
			renderPass.drawIndexed(6 * this.quadCount, 1, 0, 0, 0);
		} finally {
			ShaderPacks.endCloudDraw();
			renderPass.popDebugGroup();
		}
	}

	@Override
	public void close() {
		if (this.vertexBuffer != null) {
			this.vertexBuffer.close();
			this.vertexBuffer = null;
			this.vertexBufferCapBytes = 0;
		}
		if (this.whiteTexture != null) {
			this.whiteTexture.close();
			this.whiteTexture = null;
		}
		this.stagingBuf = null;
		this.cells = null;
		this.textureLoaded = false;
		this.quadCount = 0;
	}
}
