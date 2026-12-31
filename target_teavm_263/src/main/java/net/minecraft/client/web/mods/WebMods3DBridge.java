package net.minecraft.client.web.mods;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Float32Array;

/**
 * Live 3D WebGPU / WebGL2 world-pass overlay bridge exposed on {@code window.EaglerMods}.
 *
 * <p>Mod-submitted 3D quads and line segments are packed directly into a reusable little-endian
 * direct {@link ByteBuffer} using {@link DefaultVertexFormat#POSITION_COLOR} (16 bytes/vertex) and
 * rendered inside {@code LevelRenderer.addMainPass} sharing the live Reversed-Z world depth buffer
 * via pre-baked {@code core/position_color} pipelines (zero new WGSL files; identical on WebGPU and
 * WebGL2).
 *
 * <p>Zero overhead when idle: no GPU buffers, staging buffers, or pipelines are allocated until a
 * mod actually submits 3D geometry, and {@link #onPostOitRender} exits in a single integer check
 * when nothing is queued.
 */
final class WebMods3DBridge {
	static final int FLAG_DEPTH_TEST = 1;
	static final int FLAG_DEPTH_WRITE = 2;
	static final int FLAG_TRANSLUCENT = 4;
	static final int FLAG_NO_CULL = 8;
	static final int FLAG_WORLD_SPACE = 16;
	static final int FLAG_HAS_ORIGIN = 32;
	static final int FLAG_TEXTURED = 64;

	private static final int INPUT_STRIDE_FLOATS = 7;     // [x, y, z, r, g, b, a]
	private static final int TEX_INPUT_STRIDE_FLOATS = 9; // [x, y, z, r, g, b, a, u, v]
	private static final int VERTEX_BYTES = 16;           // float32 x,y,z + uint8x4 rgba
	private static final int TEX_VERTEX_BYTES = 24;       // float32 x,y,z + float32 u,v + uint8x4 rgba
	private static final int MAX_PACKED_VERTICES = 262_144; // 4 MiB per frame safety cap
	private static final int INITIAL_STAGING_BYTES = 65_536;
	private static final int MAX_BATCHES = 1024;
	private static final int MAX_TEX_BATCHES = 512;
	private static final int PIPELINE_SLOTS = 32;         // bit4=isLines, bits0..3=flags&0xF

	private static boolean installed;
	private static boolean everUsed3D;
	private static boolean capturedThisFrame;
	private static boolean hasCamera;
	private static double camX;
	private static double camY;
	private static double camZ;
	private static float camYaw;
	private static float camPitch;
	private static float camPartialTicks;
	private static float camDepthFar;
	private static int camViewportW;
	private static int camViewportH;
	private static final float[] viewMatScratch = new float[16];
	private static final float[] projMatScratch = new float[16];
	private static final Matrix4f fallbackMatScratch = new Matrix4f();
	private static Projection fallbackProjScratch;
	private static Float32Array viewMatJs;
	private static Float32Array projMatJs;

	// Lazily allocated reusable staging + GPU vertex buffers (zero per-frame allocations)
	private static ByteBuffer stagingBuf;
	private static GpuBuffer vertexBuffer;
	private static long vertexBufferCapacity;
	private static int packedVertexCount;

	// Coalesced draw batches for the current frame
	private static final int[] batchFirstVerts = new int[MAX_BATCHES];
	private static final int[] batchVertCounts = new int[MAX_BATCHES];
	private static final int[] batchPipelineKeys = new int[MAX_BATCHES];
	private static int batchCount;

	// Lazily built RenderPipelines reusing pre-baked core/position_color & core/position_tex_color
	private static RenderPipeline[] pipelines;
	private static RenderPipeline[] texPipelines;
	private static ByteBuffer texStagingBuf;
	private static GpuBuffer texVertexBuffer;
	private static long texVertexBufferCapacity;
	private static int texPackedVertexCount;
	private static final int[] texBatchFirstVerts = new int[MAX_TEX_BATCHES];
	private static final int[] texBatchVertCounts = new int[MAX_TEX_BATCHES];
	private static final int[] texBatchPipelineKeys = new int[MAX_TEX_BATCHES];
	private static final int[] texBatchHandles = new int[MAX_TEX_BATCHES];
	private static final String[] texBatchIds = new String[MAX_TEX_BATCHES];
	private static int texBatchCount;
	private static boolean loggedRenderError;

	private WebMods3DBridge() {
	}

	static void install() {
		if (installed) {
			return;
		}
		installed = true;
		jsInstall3DBridge(
			WebMods3DBridge::get3DCameraMatrices,
			WebMods3DBridge::submit3DQuads,
			WebMods3DBridge::submit3DTriangles,
			WebMods3DBridge::submit3DLines,
			WebMods3DBridge::submit3DBatch);
	}

	static boolean isActive() {
		return everUsed3D || packedVertexCount > 0 || batchCount > 0
			|| texPackedVertexCount > 0 || texBatchCount > 0;
	}

	private static void markUsed3D() {
		if (!everUsed3D) {
			everUsed3D = true;
			WebMods.enable3DHooksLazily();
		}
	}

	static void captureCamera(final CameraRenderState cameraState, final RenderTarget mainTarget) {
		if (cameraState == null) {
			return;
		}
		Vec3 pos = cameraState.pos;
		if (pos != null) {
			camX = pos.x;
			camY = pos.y;
			camZ = pos.z;
		}
		camYaw = cameraState.yRot;
		camPitch = cameraState.xRot;
		camPartialTicks = cameraState.cameraEntityPartialTicks;
		camDepthFar = cameraState.depthFar;
		if (cameraState.viewRotationMatrix != null) {
			cameraState.viewRotationMatrix.get(viewMatScratch);
		}
		if (cameraState.projectionMatrix != null) {
			cameraState.projectionMatrix.get(projMatScratch);
		}
		if (mainTarget != null) {
			camViewportW = mainTarget.width;
			camViewportH = mainTarget.height;
		}
		hasCamera = true;
		capturedThisFrame = true;
	}

	static void onWorldLeave() {
		hasCamera = false;
		capturedThisFrame = false;
		packedVertexCount = 0;
		batchCount = 0;
		texPackedVertexCount = 0;
		clearTexBatchRefs();
	}

	private static void clearTexBatchRefs() {
		for (int i = 0; i < texBatchCount; i++) {
			texBatchIds[i] = null;
		}
		texBatchCount = 0;
	}

	static void resetAll() {
		onWorldLeave();
		everUsed3D = false;
		loggedRenderError = false;
		if (vertexBuffer != null) {
			try {
				vertexBuffer.close();
			} catch (Throwable ignored) {
			}
			vertexBuffer = null;
			vertexBufferCapacity = 0L;
		}
		stagingBuf = null;
		if (texVertexBuffer != null) {
			try {
				texVertexBuffer.close();
			} catch (Throwable ignored) {
			}
			texVertexBuffer = null;
			texVertexBufferCapacity = 0L;
		}
		texStagingBuf = null;
	}

	static void onPostOitRender(final CameraRenderState cameraState, final RenderTarget mainTarget) {
		try {
			if (!capturedThisFrame && cameraState != null) {
				captureCamera(cameraState, mainTarget);
			}
			if (WebMods.hasWorldRenderEndHooks()) {
				WebMods.dispatchWorldRenderEndInsidePass();
			}
			if ((packedVertexCount <= 0 || batchCount <= 0) && (texPackedVertexCount <= 0 || texBatchCount <= 0)) {
				return;
			}
			flush(cameraState, mainTarget);
		} finally {
			capturedThisFrame = false;
		}
	}

	private static boolean ensureCameraCaptured() {
		if (hasCamera) {
			return true;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null || mc.gameRenderer == null) {
			return false;
		}
		Camera cam = mc.gameRenderer.mainCamera();
		if (cam == null) {
			return false;
		}
		Vec3 pos = cam.position();
		if (pos != null) {
			camX = pos.x;
			camY = pos.y;
			camZ = pos.z;
		}
		camYaw = cam.yRot();
		camPitch = cam.xRot();
		camPartialTicks = mc.getDeltaTracker() != null ? mc.getDeltaTracker().getGameTimeDeltaPartialTick(true) : 1.0F;
		RenderTarget target = mc.gameRenderer.mainRenderTarget();
		int w = target != null && target.width > 0 ? target.width : Math.max(1, mc.getWindow().getWidth());
		int h = target != null && target.height > 0 ? target.height : Math.max(1, mc.getWindow().getHeight());
		camViewportW = w;
		camViewportH = h;
		camDepthFar = Math.max(256.0F, mc.options.getEffectiveRenderDistance() * 64.0F);
		cam.getViewRotationMatrix(fallbackMatScratch).get(viewMatScratch);
		if (fallbackProjScratch == null) {
			fallbackProjScratch = new Projection();
		}
		fallbackProjScratch.setupPerspective(Camera.PROJECTION_Z_NEAR, camDepthFar, Math.max(1.0F, Math.min(175.0F, cam.getFov())), (float) w, (float) h);
		fallbackProjScratch.getMatrix(fallbackMatScratch).get(projMatScratch);
		hasCamera = true;
		return true;
	}

	private static JSObject get3DCameraMatrices() {
		markUsed3D();
		if (!ensureCameraCaptured()) {
			return null;
		}
		if (viewMatJs == null) {
			viewMatJs = Float32Array.create(16);
		}
		if (projMatJs == null) {
			projMatJs = Float32Array.create(16);
		}
		for (int i = 0; i < 16; i++) {
			viewMatJs.set(i, viewMatScratch[i]);
			projMatJs.set(i, projMatScratch[i]);
		}
		return jsMakeCameraMatrices(
			camX, camY, camZ, camYaw, camPitch, camPartialTicks, camDepthFar,
			viewMatJs, projMatJs, camViewportW, camViewportH);
	}

	private static boolean submit3DQuads(final Float32Array posColorFloat32, final int vertCount, final int flags) {
		return submitUntextured(posColorFloat32, vertCount, 0, flags, 0.0, 0.0, 0.0);
	}

	private static boolean submit3DTriangles(final Float32Array posColorFloat32, final int vertCount, final int flags) {
		return submitUntextured(posColorFloat32, vertCount, 1, flags, 0.0, 0.0, 0.0);
	}

	private static boolean submit3DLines(final Float32Array posColorFloat32, final int vertCount, final int flags) {
		return submitUntextured(posColorFloat32, vertCount, 2, flags, 0.0, 0.0, 0.0);
	}

	private static boolean submit3DBatch(
			final Float32Array data, final int vertCount, final int topoOrd, final int flags,
			final double originX, final double originY, final double originZ,
			final int texHandle, final String texId) {
		if ((flags & FLAG_TEXTURED) != 0) {
			return submitTextured(data, vertCount, topoOrd, flags, originX, originY, originZ, texHandle, texId);
		}
		return submitUntextured(data, vertCount, topoOrd, flags, originX, originY, originZ);
	}

	private static boolean submitUntextured(
			final Float32Array f32, final int vertCount, final int topoOrd, final int flags,
			final double originX, final double originY, final double originZ) {
		if (f32 == null || vertCount <= 0 || topoOrd < 0 || topoOrd > 2) {
			return false;
		}
		int maxByBuf = f32.getLength() / INPUT_STRIDE_FLOATS;
		int usable = Math.min(vertCount, maxByBuf);
		int inVerts;
		int outVerts;
		if (topoOrd == 0) {
			int quadCount = usable >> 2;
			if (quadCount <= 0) return false;
			int rem = MAX_PACKED_VERTICES - packedVertexCount;
			if (rem < 6) return false;
			if (quadCount * 6 > rem) quadCount = rem / 6;
			inVerts = quadCount << 2;
			outVerts = quadCount * 6;
		} else if (topoOrd == 1) {
			int triCount = usable / 3;
			if (triCount <= 0) return false;
			int rem = (MAX_PACKED_VERTICES - packedVertexCount) / 3 * 3;
			if (rem < 3) return false;
			outVerts = Math.min(triCount * 3, rem);
			inVerts = outVerts;
		} else {
			int lineVerts = usable & ~1;
			if (lineVerts < 2) return false;
			int rem = (MAX_PACKED_VERTICES - packedVertexCount) & ~1;
			if (rem < 2) return false;
			outVerts = Math.min(lineVerts, rem);
			inVerts = outVerts;
		}
		markUsed3D();
		boolean hasOrigin = (flags & FLAG_HAS_ORIGIN) != 0;
		boolean worldSpace = (flags & FLAG_WORLD_SPACE) != 0;
		if ((hasOrigin || worldSpace) && !hasCamera) {
			ensureCameraCaptured();
		}
		int firstVert = packedVertexCount;
		int pipelineKey = (topoOrd == 2 ? 16 : 0) | (flags & 0xF);
		if (!recordBatch(pipelineKey, firstVert, outVerts)) {
			return false;
		}
		float[] src = WebModsDynamicTextures.copyFloatsBulk(f32, inVerts * INPUT_STRIDE_FLOATS);
		ensureStagingCapacity((firstVert + outVerts) * VERTEX_BYTES);
		ByteBuffer buf = stagingBuf;
		buf.limit(buf.capacity());
		buf.position(firstVert * VERTEX_BYTES);

		double dx = hasOrigin ? (camX - originX) : (worldSpace ? camX : 0.0);
		double dy = hasOrigin ? (camY - originY) : (worldSpace ? camY : 0.0);
		double dz = hasOrigin ? (camZ - originZ) : (worldSpace ? camZ : 0.0);

		if (topoOrd == 0) {
			int quadCount = inVerts >> 2;
			for (int q = 0; q < quadCount; q++) {
				int b0 = (q << 2) * INPUT_STRIDE_FLOATS;
				int b1 = b0 + INPUT_STRIDE_FLOATS;
				int b2 = b1 + INPUT_STRIDE_FLOATS;
				int b3 = b2 + INPUT_STRIDE_FLOATS;

				float x0 = (float) ((double) src[b0] - dx);
				float y0 = (float) ((double) src[b0 + 1] - dy);
				float z0 = (float) ((double) src[b0 + 2] - dz);
				int c0 = packRgba(src[b0 + 3], src[b0 + 4], src[b0 + 5], src[b0 + 6]);

				float x1 = (float) ((double) src[b1] - dx);
				float y1 = (float) ((double) src[b1 + 1] - dy);
				float z1 = (float) ((double) src[b1 + 2] - dz);
				int c1 = packRgba(src[b1 + 3], src[b1 + 4], src[b1 + 5], src[b1 + 6]);

				float x2 = (float) ((double) src[b2] - dx);
				float y2 = (float) ((double) src[b2 + 1] - dy);
				float z2 = (float) ((double) src[b2 + 2] - dz);
				int c2 = packRgba(src[b2 + 3], src[b2 + 4], src[b2 + 5], src[b2 + 6]);

				float x3 = (float) ((double) src[b3] - dx);
				float y3 = (float) ((double) src[b3 + 1] - dy);
				float z3 = (float) ((double) src[b3 + 2] - dz);
				int c3 = packRgba(src[b3 + 3], src[b3 + 4], src[b3 + 5], src[b3 + 6]);

				buf.putFloat(x0).putFloat(y0).putFloat(z0).putInt(c0);
				buf.putFloat(x1).putFloat(y1).putFloat(z1).putInt(c1);
				buf.putFloat(x2).putFloat(y2).putFloat(z2).putInt(c2);
				buf.putFloat(x0).putFloat(y0).putFloat(z0).putInt(c0);
				buf.putFloat(x2).putFloat(y2).putFloat(z2).putInt(c2);
				buf.putFloat(x3).putFloat(y3).putFloat(z3).putInt(c3);
			}
		} else {
			for (int v = 0; v < outVerts; v++) {
				int b = v * INPUT_STRIDE_FLOATS;
				float px = (float) ((double) src[b] - dx);
				float py = (float) ((double) src[b + 1] - dy);
				float pz = (float) ((double) src[b + 2] - dz);
				int col = packRgba(src[b + 3], src[b + 4], src[b + 5], src[b + 6]);
				buf.putFloat(px).putFloat(py).putFloat(pz).putInt(col);
			}
		}
		packedVertexCount = firstVert + outVerts;
		return true;
	}

	private static boolean submitTextured(
			final Float32Array f32, final int vertCount, final int topoOrd, final int flags,
			final double originX, final double originY, final double originZ,
			final int texHandle, final String texId) {
		if (f32 == null || vertCount <= 0 || (topoOrd != 0 && topoOrd != 1)) {
			return false;
		}
		if (texHandle <= 0 && (texId == null || texId.isEmpty())) {
			return false;
		}
		int maxByBuf = f32.getLength() / TEX_INPUT_STRIDE_FLOATS;
		int usable = Math.min(vertCount, maxByBuf);
		int inVerts;
		int outVerts;
		if (topoOrd == 0) {
			int quadCount = usable >> 2;
			if (quadCount <= 0) return false;
			int rem = MAX_PACKED_VERTICES - texPackedVertexCount;
			if (rem < 6) return false;
			if (quadCount * 6 > rem) quadCount = rem / 6;
			inVerts = quadCount << 2;
			outVerts = quadCount * 6;
		} else {
			int triCount = usable / 3;
			if (triCount <= 0) return false;
			int rem = (MAX_PACKED_VERTICES - texPackedVertexCount) / 3 * 3;
			if (rem < 3) return false;
			outVerts = Math.min(triCount * 3, rem);
			inVerts = outVerts;
		}
		markUsed3D();
		boolean hasOrigin = (flags & FLAG_HAS_ORIGIN) != 0;
		boolean worldSpace = (flags & FLAG_WORLD_SPACE) != 0;
		if ((hasOrigin || worldSpace) && !hasCamera) {
			ensureCameraCaptured();
		}
		int firstVert = texPackedVertexCount;
		int pipelineKey = flags & 0xF;
		String normTexId = texHandle > 0 ? null : texId;
		if (!recordTexBatch(pipelineKey, firstVert, outVerts, texHandle, normTexId)) {
			return false;
		}
		float[] src = WebModsDynamicTextures.copyFloatsBulk(f32, inVerts * TEX_INPUT_STRIDE_FLOATS);
		ensureTexStagingCapacity((firstVert + outVerts) * TEX_VERTEX_BYTES);
		ByteBuffer buf = texStagingBuf;
		buf.limit(buf.capacity());
		buf.position(firstVert * TEX_VERTEX_BYTES);

		double dx = hasOrigin ? (camX - originX) : (worldSpace ? camX : 0.0);
		double dy = hasOrigin ? (camY - originY) : (worldSpace ? camY : 0.0);
		double dz = hasOrigin ? (camZ - originZ) : (worldSpace ? camZ : 0.0);

		if (topoOrd == 0) {
			int quadCount = inVerts >> 2;
			for (int q = 0; q < quadCount; q++) {
				int b0 = (q << 2) * TEX_INPUT_STRIDE_FLOATS;
				int b1 = b0 + TEX_INPUT_STRIDE_FLOATS;
				int b2 = b1 + TEX_INPUT_STRIDE_FLOATS;
				int b3 = b2 + TEX_INPUT_STRIDE_FLOATS;
				putTexVert(buf, src, b0, dx, dy, dz);
				putTexVert(buf, src, b1, dx, dy, dz);
				putTexVert(buf, src, b2, dx, dy, dz);
				putTexVert(buf, src, b0, dx, dy, dz);
				putTexVert(buf, src, b2, dx, dy, dz);
				putTexVert(buf, src, b3, dx, dy, dz);
			}
		} else {
			for (int v = 0; v < outVerts; v++) {
				putTexVert(buf, src, v * TEX_INPUT_STRIDE_FLOATS, dx, dy, dz);
			}
		}
		texPackedVertexCount = firstVert + outVerts;
		return true;
	}

	private static void putTexVert(final ByteBuffer buf, final float[] src, final int b,
			final double dx, final double dy, final double dz) {
		// DefaultVertexFormat.POSITION_TEX_COLOR: Position (f32x3), UV0 (f32x2), Color (u8x4)
		float px = (float) ((double) src[b] - dx);
		float py = (float) ((double) src[b + 1] - dy);
		float pz = (float) ((double) src[b + 2] - dz);
		int col = packRgba(src[b + 3], src[b + 4], src[b + 5], src[b + 6]);
		float u = src[b + 7];
		float v = src[b + 8];
		buf.putFloat(px).putFloat(py).putFloat(pz).putFloat(u).putFloat(v).putInt(col);
	}

	private static boolean recordTexBatch(final int pipelineKey, final int firstVert, final int vertCount,
			final int texHandle, final String texId) {
		if (texBatchCount > 0) {
			int last = texBatchCount - 1;
			boolean sameTex = texHandle > 0
				? (texBatchHandles[last] == texHandle)
				: (texBatchHandles[last] <= 0 && texId != null && texId.equals(texBatchIds[last]));
			if (sameTex && texBatchPipelineKeys[last] == pipelineKey
					&& texBatchFirstVerts[last] + texBatchVertCounts[last] == firstVert) {
				texBatchVertCounts[last] += vertCount;
				return true;
			}
		}
		if (texBatchCount >= MAX_TEX_BATCHES) {
			return false;
		}
		texBatchPipelineKeys[texBatchCount] = pipelineKey;
		texBatchFirstVerts[texBatchCount] = firstVert;
		texBatchVertCounts[texBatchCount] = vertCount;
		texBatchHandles[texBatchCount] = texHandle;
		texBatchIds[texBatchCount] = texId;
		texBatchCount++;
		return true;
	}

	private static void ensureTexStagingCapacity(final int requiredBytes) {
		if (texStagingBuf != null && texStagingBuf.capacity() >= requiredBytes) {
			return;
		}
		int newCap = texStagingBuf != null ? texStagingBuf.capacity() : INITIAL_STAGING_BYTES;
		while (newCap < requiredBytes) {
			newCap <<= 1;
		}
		ByteBuffer next = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
		if (texStagingBuf != null && texPackedVertexCount > 0) {
			int copyBytes = texPackedVertexCount * TEX_VERTEX_BYTES;
			texStagingBuf.position(0);
			texStagingBuf.limit(copyBytes);
			next.put(texStagingBuf);
		}
		texStagingBuf = next;
	}

	private static boolean ensureTexVertexBuffer(final GpuDevice device, final int requiredBytes) {
		if (texVertexBuffer != null && !texVertexBuffer.isClosed() && texVertexBufferCapacity >= requiredBytes) {
			return true;
		}
		if (texVertexBuffer != null) {
			try {
				if (!texVertexBuffer.isClosed()) {
					texVertexBuffer.close();
				}
			} catch (Throwable ignored) {
			}
			texVertexBuffer = null;
			texVertexBufferCapacity = 0L;
		}
		long newCap = INITIAL_STAGING_BYTES;
		while (newCap < requiredBytes) {
			newCap <<= 1;
		}
		texVertexBuffer = device.createBuffer(
			() -> "WebMods3D Textured VBO",
			GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
			newCap);
		if (texVertexBuffer == null) {
			return false;
		}
		texVertexBufferCapacity = newCap;
		return true;
	}

	private static CompiledRenderPipeline getCompiledTexPipeline(final int key, final RenderPassLayout.Subpass subpass) {
		int slot = key & 0xF;
		if (texPipelines == null) {
			texPipelines = new RenderPipeline[16];
		}
		RenderPipeline pipe = texPipelines[slot];
		if (pipe == null) {
			boolean depthTest = (slot & FLAG_DEPTH_TEST) != 0;
			boolean depthWrite = (slot & FLAG_DEPTH_WRITE) != 0;
			boolean translucent = (slot & FLAG_TRANSLUCENT) != 0;
			boolean noCull = (slot & FLAG_NO_CULL) != 0;
			pipe = RenderPipeline.builder()
				.withLocation("pipeline/webmods_3d_tex_" + slot)
				.withBindGroupLayout(BindGroupLayouts.GLOBALS)
				.withBindGroupLayout(BindGroupLayouts.PROJECTION)
				.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
				.withBindGroupLayout(BindGroupLayouts.SAMPLER0)
				.withVertexShader("core/position_tex_color")
				.withFragmentShader("core/position_tex_color")
				.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
				.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
				.withCull(!noCull)
				.withColorTargetState(translucent ? new ColorTargetState(BlendFunction.TRANSLUCENT) : ColorTargetState.DEFAULT)
				.withDepthStencilState(new DepthStencilState(
					depthTest ? CompareOp.GREATER_THAN_OR_EQUAL : CompareOp.ALWAYS_PASS,
					depthWrite))
				.build();
			texPipelines[slot] = pipe;
		}
		return RenderSystem.getCompiledPipelineNullable(pipe, subpass);
	}

	private static boolean recordBatch(final int pipelineKey, final int firstVert, final int vertCount) {
		if (batchCount > 0) {
			int last = batchCount - 1;
			if (batchPipelineKeys[last] == pipelineKey
					&& batchFirstVerts[last] + batchVertCounts[last] == firstVert) {
				batchVertCounts[last] += vertCount;
				return true;
			}
		}
		if (batchCount >= MAX_BATCHES) {
			return false;
		}
		batchPipelineKeys[batchCount] = pipelineKey;
		batchFirstVerts[batchCount] = firstVert;
		batchVertCounts[batchCount] = vertCount;
		batchCount++;
		return true;
	}

	private static int packRgba(final float r, final float g, final float b, final float a) {
		int ir = clampByte(r);
		int ig = clampByte(g);
		int ib = clampByte(b);
		int ia = clampByte(a);
		return (ia << 24) | (ib << 16) | (ig << 8) | ir;
	}

	private static int clampByte(final float c) {
		if (!Float.isFinite(c) || c <= 0.0F) {
			return 0;
		}
		if (c >= 1.0F) {
			return 255;
		}
		return (int) (c * 255.0F + 0.5F);
	}

	private static void ensureStagingCapacity(final int requiredBytes) {
		if (stagingBuf != null && stagingBuf.capacity() >= requiredBytes) {
			return;
		}
		int newCap = stagingBuf != null ? stagingBuf.capacity() : INITIAL_STAGING_BYTES;
		while (newCap < requiredBytes) {
			newCap <<= 1;
		}
		ByteBuffer next = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
		if (stagingBuf != null && packedVertexCount > 0) {
			int copyBytes = packedVertexCount * VERTEX_BYTES;
			stagingBuf.position(0);
			stagingBuf.limit(copyBytes);
			next.put(stagingBuf);
		}
		stagingBuf = next;
	}

	private static boolean ensureVertexBuffer(final GpuDevice device, final int requiredBytes) {
		if (vertexBuffer != null && !vertexBuffer.isClosed() && vertexBufferCapacity >= requiredBytes) {
			return true;
		}
		if (vertexBuffer != null) {
			try {
				if (!vertexBuffer.isClosed()) {
					vertexBuffer.close();
				}
			} catch (Throwable ignored) {
			}
			vertexBuffer = null;
			vertexBufferCapacity = 0L;
		}
		long newCap = INITIAL_STAGING_BYTES;
		while (newCap < requiredBytes) {
			newCap <<= 1;
		}
		vertexBuffer = device.createBuffer(
			() -> "WebMods3D Dynamic VBO",
			GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
			newCap);
		if (vertexBuffer == null) {
			return false;
		}
		vertexBufferCapacity = newCap;
		return true;
	}

	private static CompiledRenderPipeline getCompiledPipeline(final int key, final RenderPassLayout.Subpass subpass) {
		if (key < 0 || key >= PIPELINE_SLOTS) {
			return null;
		}
		if (pipelines == null) {
			pipelines = new RenderPipeline[PIPELINE_SLOTS];
		}
		RenderPipeline pipe = pipelines[key];
		if (pipe == null) {
			boolean isLines = (key & 16) != 0;
			boolean depthTest = (key & FLAG_DEPTH_TEST) != 0;
			boolean depthWrite = (key & FLAG_DEPTH_WRITE) != 0;
			boolean translucent = (key & FLAG_TRANSLUCENT) != 0;
			boolean noCull = (key & FLAG_NO_CULL) != 0;
			pipe = RenderPipeline.builder()
				.withLocation("pipeline/webmods_3d_" + key)
				.withBindGroupLayout(BindGroupLayouts.GLOBALS)
				.withBindGroupLayout(BindGroupLayouts.PROJECTION)
				.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
				.withVertexShader("core/position_color")
				.withFragmentShader("core/position_color")
				.withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
				.withPrimitiveTopology(isLines ? PrimitiveTopology.DEBUG_LINES : PrimitiveTopology.TRIANGLES)
				.withCull(!noCull)
				.withColorTargetState(translucent ? new ColorTargetState(BlendFunction.TRANSLUCENT) : ColorTargetState.DEFAULT)
				.withDepthStencilState(new DepthStencilState(
					depthTest ? CompareOp.GREATER_THAN_OR_EQUAL : CompareOp.ALWAYS_PASS,
					depthWrite))
				.build();
			pipelines[key] = pipe;
		}
		return RenderSystem.getCompiledPipelineNullable(pipe, subpass);
	}

	private static void flush(final CameraRenderState cameraState, final RenderTarget mainTarget) {
		int totalVerts = packedVertexCount;
		int count = batchCount;
		int totalTexVerts = texPackedVertexCount;
		int tCount = texBatchCount;
		try {
			if (cameraState == null || cameraState.viewRotationMatrix == null || mainTarget == null) {
				return;
			}
			if (mainTarget.getColorTextureView() == null || mainTarget.getDepthTextureView() == null) {
				return;
			}
			GpuDevice device = RenderSystem.tryGetDevice();
			if (device == null) {
				return;
			}
			boolean hasUntex = totalVerts > 0 && count > 0 && stagingBuf != null;
			boolean hasTex = totalTexVerts > 0 && tCount > 0 && texStagingBuf != null;
			int totalBytes = hasUntex ? totalVerts * VERTEX_BYTES : 0;
			int totalTexBytes = hasTex ? totalTexVerts * TEX_VERTEX_BYTES : 0;
			if (hasUntex && !ensureVertexBuffer(device, totalBytes)) {
				hasUntex = false;
			}
			if (hasTex && !ensureTexVertexBuffer(device, totalTexBytes)) {
				hasTex = false;
			}
			if (!hasUntex && !hasTex) {
				return;
			}
			CommandEncoder encoder = device.createCommandEncoder();
			if (hasUntex) {
				stagingBuf.position(0);
				stagingBuf.limit(totalBytes);
				encoder.writeToBuffer(vertexBuffer.slice(0L, totalBytes), stagingBuf);
			}
			if (hasTex) {
				texStagingBuf.position(0);
				texStagingBuf.limit(totalTexBytes);
				encoder.writeToBuffer(texVertexBuffer.slice(0L, totalTexBytes), texStagingBuf);
			}

			GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms().writeTransform(cameraState.viewRotationMatrix);

			try (RenderPass renderPass = encoder.createRenderPass(
					() -> "WebMods 3D Overlay",
					RenderPassLayouts.COLOR_DEPTH,
					mainTarget.getColorTextureView(),
					Optional.empty(),
					mainTarget.getDepthTextureView(),
					OptionalDouble.empty())) {
				RenderPassLayout.Subpass subpass = renderPass.activeSubpass();
				RenderSystem.bindDefaultUniforms(renderPass);
				renderPass.setUniform("DynamicTransforms", dynamicTransforms);
				if (hasUntex) {
					renderPass.setVertexBuffer(0, vertexBuffer.slice(0L, totalBytes));
					int boundKey = -1;
					for (int i = 0; i < count; i++) {
						int key = batchPipelineKeys[i];
						int vCount = batchVertCounts[i];
						if (vCount <= 0) {
							continue;
						}
						if (key != boundKey) {
							CompiledRenderPipeline compiled = getCompiledPipeline(key, subpass);
							if (compiled == null) {
								continue;
							}
							renderPass.setPipeline(compiled);
							boundKey = key;
						}
						renderPass.draw(vCount, 1, batchFirstVerts[i], 0);
					}
				}
				if (hasTex) {
					Minecraft mc = Minecraft.getInstance();
					renderPass.setVertexBuffer(0, texVertexBuffer.slice(0L, totalTexBytes));
					int boundTexKey = -1;
					for (int i = 0; i < tCount; i++) {
						int vCount = texBatchVertCounts[i];
						if (vCount <= 0) {
							continue;
						}
						com.mojang.renderpearl.api.textures.GpuTextureView view = null;
						com.mojang.renderpearl.api.textures.GpuSampler samp = null;
						int h = texBatchHandles[i];
						if (h > 0) {
							WebModsDynamicTextures.Entry e = WebModsDynamicTextures.get(h);
							if (e != null && e.texture != null) {
								view = e.texture.textureView();
								samp = RenderSystem.getSamplerCache().getClampToEdge(
									e.linear
										? com.mojang.renderpearl.api.textures.FilterMode.LINEAR
										: com.mojang.renderpearl.api.textures.FilterMode.NEAREST);
							}
						} else if (mc != null && mc.getTextureManager() != null && texBatchIds[i] != null) {
							net.minecraft.resources.Identifier loc = net.minecraft.resources.Identifier.tryParse(texBatchIds[i]);
							if (loc != null) {
								TextureHandle at = mc.getTextureManager().getTexture(loc);
								if (at != null) {
									view = at.textureView();
									samp = at.sampler();
									if (samp == null) {
										samp = RenderSystem.getSamplerCache().getClampToEdge(
											com.mojang.renderpearl.api.textures.FilterMode.NEAREST);
									}
								}
							}
						}
						if (view == null || samp == null) {
							continue;
						}
						int key = texBatchPipelineKeys[i];
						if (key != boundTexKey) {
							CompiledRenderPipeline compiled = getCompiledTexPipeline(key, subpass);
							if (compiled == null) {
								continue;
							}
							renderPass.setPipeline(compiled);
							boundTexKey = key;
						}
						renderPass.setUniform("Sampler0", view, samp);
						renderPass.draw(vCount, 1, texBatchFirstVerts[i], 0);
					}
				}
			}
		} catch (Throwable t) {
			if (!loggedRenderError) {
				loggedRenderError = true;
				System.err.println("[webmods] WebMods3DBridge render error: " + t);
			}
		} finally {
			packedVertexCount = 0;
			batchCount = 0;
			texPackedVertexCount = 0;
			clearTexBatchRefs();
		}
	}

	@JSFunctor
	private interface VoidToObj extends JSObject {
		JSObject call();
	}

	@JSFunctor
	private interface Submit3DFn extends JSObject {
		boolean call(Float32Array data, int vertCount, int flags);
	}

	@JSFunctor
	private interface Submit3DBatchFn extends JSObject {
		boolean call(Float32Array data, int vertCount, int topoOrd, int flags,
			double ox, double oy, double oz, int texHandle, String texId);
	}

	@JSBody(params = {"x", "y", "z", "yaw", "pitch", "partialTicks", "depthFar", "viewRotMat", "projMat", "viewportW", "viewportH"},
		script = ""
		+ "return {"
		+ "  x: x, y: y, z: z, yaw: yaw, pitch: pitch,"
		+ "  partialTicks: partialTicks, depthFar: depthFar,"
		+ "  viewRotMat: viewRotMat, projMat: projMat,"
		+ "  viewportW: viewportW | 0, viewportH: viewportH | 0"
		+ "};")
	private static native JSObject jsMakeCameraMatrices(
			double x, double y, double z, float yaw, float pitch, float partialTicks, float depthFar,
			Float32Array viewRotMat, Float32Array projMat, int viewportW, int viewportH);

	@JSBody(params = {"fnGetCamera", "fnSubmitQuads", "fnSubmitTriangles", "fnSubmitLines", "fnSubmitBatch"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.get3DCameraMatrices = function() {"
		+ "  return fnGetCamera();"
		+ "};"
		+ "api.submit3DQuads = function(posColorFloat32, vertCount, flags) {"
		+ "  if (!posColorFloat32) { return false; }"
		+ "  var arr = (posColorFloat32 instanceof Float32Array) ? posColorFloat32 : new Float32Array(posColorFloat32);"
		+ "  var cnt = (vertCount == null) ? Math.floor(arr.length / 7) : (vertCount | 0);"
		+ "  var flg = (flags == null) ? 1 : (flags | 0);"
		+ "  return !!fnSubmitQuads(arr, cnt, flg);"
		+ "};"
		+ "api.submit3DTriangles = function(posColorFloat32, vertCount, flags) {"
		+ "  if (!posColorFloat32) { return false; }"
		+ "  var arr = (posColorFloat32 instanceof Float32Array) ? posColorFloat32 : new Float32Array(posColorFloat32);"
		+ "  var cnt = (vertCount == null) ? Math.floor(arr.length / 7) : (vertCount | 0);"
		+ "  var flg = (flags == null) ? 1 : (flags | 0);"
		+ "  return !!fnSubmitTriangles(arr, cnt, flg);"
		+ "};"
		+ "api.submit3DLines = function(posColorFloat32, vertCount, flags) {"
		+ "  if (!posColorFloat32) { return false; }"
		+ "  var arr = (posColorFloat32 instanceof Float32Array) ? posColorFloat32 : new Float32Array(posColorFloat32);"
		+ "  var cnt = (vertCount == null) ? Math.floor(arr.length / 7) : (vertCount | 0);"
		+ "  var flg = (flags == null) ? 1 : (flags | 0);"
		+ "  return !!fnSubmitLines(arr, cnt, flg);"
		+ "};"
		+ "api.submit3DBatch = function(f32, vertCount, topoOrd, flags, ox, oy, oz, texHandleOrId) {"
		+ "  if (!f32) { return false; }"
		+ "  var arr = (f32 instanceof Float32Array) ? f32 : new Float32Array(f32);"
		+ "  var flg = (flags == null) ? 1 : (flags | 0);"
		+ "  var stride = (flg & 64) ? 9 : 7;"
		+ "  var cnt = (vertCount == null) ? Math.floor(arr.length / stride) : (vertCount | 0);"
		+ "  var th = (typeof texHandleOrId === 'number') ? (texHandleOrId | 0) : 0;"
		+ "  var tid = (typeof texHandleOrId === 'string') ? texHandleOrId : '';"
		+ "  return !!fnSubmitBatch(arr, cnt, topoOrd | 0, flg, +(ox || 0), +(oy || 0), +(oz || 0), th, tid);"
		+ "};")
	private static native void jsInstall3DBridge(
			VoidToObj fnGetCamera,
			Submit3DFn fnSubmitQuads,
			Submit3DFn fnSubmitTriangles,
			Submit3DFn fnSubmitLines,
			Submit3DBatchFn fnSubmitBatch);
}
