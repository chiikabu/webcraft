package net.minecraft.client.web.mods;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.webgpu.WebGpuBackend;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.resources.Identifier;
import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Float32Array;
import org.teavm.jso.typedarrays.Float64Array;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Shared dynamic GPU texture pool, rich {@link Component} JSON helpers, and bulk typed-array
 * copy helpers for mod 2D/3D rendering and chat/tooltip hooks.
 */
public final class WebModsDynamicTextures {

	public static final int MAX_DIM = 2048;
	public static final int MAX_TEXTURES = 64;
	/** Hard GPU VRAM budget across all dynamic mod textures (LRU-evicts oldest entries before exceeding). */
	public static final long MAX_TOTAL_BYTES = 32L * 1024L * 1024L;
	public static final String JSON_COMPONENT_PREFIX = "\0JSON:";

	/**
	 * Zero-linear-memory dynamic {@link TextureHandle}: owns only the GPU texture/view/sampler
	 * via {@link TextureResources} and uploads RGBA8 pixel data directly via
	 * {@link WebGpuBackend#writeTextureDirectJs} / {@link WebGpuBackend#writeTextureDirectBytes}
	 * without retaining a {@code NativeImage} in TeaVM WASM linear memory.
	 */
	private static final class DirectGpuDynamicTexture implements TextureHandle, AutoCloseable {
		private final TextureResources resources;
		private boolean closed;

		DirectGpuDynamicTexture(final String label, final int width, final int height, final boolean linearFilter) {
			GpuDevice dev = RenderSystem.getDevice();
			int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
			GpuTexture tex = dev.createTexture(label, usage, GpuFormat.RGBA8_UNORM, width, height, 1, 1);
			GpuTextureView view = dev.createTextureView(tex);
			GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(
				linearFilter ? FilterMode.LINEAR : FilterMode.NEAREST);
			this.resources = new TextureResources(tex, view, sampler);
		}

		TextureResources resources() {
			return this.resources;
		}

		@Override
		public GpuTextureView textureView() {
			return this.resources.textureView();
		}

		@Override
		public GpuSampler sampler() {
			return this.resources.sampler();
		}

		boolean isClosed() {
			return this.closed || this.resources.texture() == null || this.resources.texture().isClosed();
		}

		boolean uploadJs(final int x, final int y, final int w, final int h, final Int8Array rgba) {
			if (isClosed() || rgba == null) {
				return false;
			}
			if (WebGpuBackend.writeTextureDirectJs(this.resources.texture(), x, y, w, h, rgba)) {
				return true;
			}
			return uploadBytes(x, y, w, h, rgba.copyToJavaArray());
		}

		boolean uploadBytes(final int x, final int y, final int w, final int h, final byte[] rgba) {
			if (isClosed() || rgba == null) {
				return false;
			}
			if (WebGpuBackend.writeTextureDirectBytes(this.resources.texture(), x, y, w, h, rgba)) {
				return true;
			}
			int byteLen = w * h * 4;
			if (rgba.length < byteLen) {
				return false;
			}
			RenderSystem.getDevice().createCommandEncoder()
				.writeToTexture(this.resources.texture(), ByteBuffer.wrap(rgba, 0, byteLen), 0, 0, x, y, w, h);
			return true;
		}

		@Override
		public void close() {
			if (!this.closed) {
				this.closed = true;
				this.resources.close();
			}
		}
	}

	public static final class Entry {
		public final int handle;
		public final String texId;
		public final Identifier location;
		public final TextureHandle texture;
		final DirectGpuDynamicTexture gpuTexture;
		public final int width;
		public final int height;
		public final boolean linear;
		final long byteSize;
		long lastAccess;

		Entry(final int handle, final String texId, final Identifier location,
				final DirectGpuDynamicTexture texture, final int width, final int height,
				final boolean linear, final long byteSize, final long lastAccess) {
			this.handle = handle;
			this.texId = texId;
			this.location = location;
			this.texture = texture;
			this.gpuTexture = texture;
			this.width = width;
			this.height = height;
			this.linear = linear;
			this.byteSize = byteSize;
			this.lastAccess = lastAccess;
		}
	}

	private static final Map<Integer, Entry> BY_HANDLE = new HashMap<>();
	private static final Map<String, Integer> HANDLE_BY_ID = new HashMap<>();
	private static int nextHandle = 1;
	private static long totalPoolBytes;
	private static long accessSeq;
	private static int errorLogCount;

	private WebModsDynamicTextures() {
	}

	private static void logErrorThrottled(final String msg) {
		errorLogCount++;
		if (errorLogCount <= 5 || (errorLogCount & 255) == 0) {
			System.err.println(msg);
		}
	}

	private static void evictIfNeeded(final long incomingBytes) {
		while ((BY_HANDLE.size() >= MAX_TEXTURES || totalPoolBytes + incomingBytes > MAX_TOTAL_BYTES)
				&& !BY_HANDLE.isEmpty()) {
			Entry oldest = null;
			for (Entry e : BY_HANDLE.values()) {
				if (oldest == null || e.lastAccess < oldest.lastAccess) {
					oldest = e;
				}
			}
			if (oldest == null) {
				break;
			}
			release(oldest.handle);
		}
	}

	public static int register(final String texId, final int width, final int height,
			final byte[] rgba, final boolean linearFilter) {
		if (width <= 0 || height <= 0 || width > MAX_DIM || height > MAX_DIM) {
			return 0;
		}
		long expected = (long) width * (long) height * 4L;
		if (expected > MAX_TOTAL_BYTES) {
			return 0;
		}
		if (rgba != null && rgba.length < expected) {
			return 0;
		}
		return registerInternal(texId, width, height, rgba, null, linearFilter, expected);
	}

	public static int registerJs(final String texId, final int width, final int height,
			final Int8Array rgba, final boolean linearFilter) {
		if (width <= 0 || height <= 0 || width > MAX_DIM || height > MAX_DIM) {
			return 0;
		}
		long expected = (long) width * (long) height * 4L;
		if (expected > MAX_TOTAL_BYTES) {
			return 0;
		}
		if (rgba != null && rgba.getByteLength() < expected) {
			return 0;
		}
		return registerInternal(texId, width, height, null, rgba, linearFilter, expected);
	}

	private static int registerInternal(final String texId, final int width, final int height,
			final byte[] rgbaBytes, final Int8Array rgbaJs, final boolean linearFilter, final long expectedBytes) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.getTextureManager() == null) {
			return 0;
		}
		String key = (texId != null && !texId.isEmpty()) ? texId : ("anon_" + nextHandle);
		Integer existing = HANDLE_BY_ID.get(key);
		if (existing != null) {
			Entry prev = BY_HANDLE.get(existing);
			if (prev != null && prev.width == width && prev.height == height
					&& prev.linear == linearFilter && !prev.gpuTexture.isClosed()) {
				prev.lastAccess = ++accessSeq;
				if (rgbaJs != null) {
					updateJs(prev.handle, 0, 0, width, height, rgbaJs);
				} else if (rgbaBytes != null) {
					update(prev.handle, 0, 0, width, height, rgbaBytes);
				}
				return prev.handle;
			}
			release(existing);
		}
		evictIfNeeded(expectedBytes);
		if (BY_HANDLE.size() >= MAX_TEXTURES || totalPoolBytes + expectedBytes > MAX_TOTAL_BYTES) {
			return 0;
		}
		DirectGpuDynamicTexture tex = null;
		try {
			int handle = nextHandle++;
			String safePath = "mod/dyn/" + handle + "_" + Integer.toHexString(key.hashCode());
			Identifier loc = Identifier.fromNamespaceAndPath("minecraft_web", safePath);
			tex = new DirectGpuDynamicTexture("mod_dyn_" + handle, width, height, linearFilter);
			if (rgbaJs != null) {
				tex.uploadJs(0, 0, width, height, rgbaJs);
			} else if (rgbaBytes != null) {
				tex.uploadBytes(0, 0, width, height, rgbaBytes);
			}
			mc.getTextureManager().registerProvider(loc, new ExternalTextureProvider(tex.resources()));
			Entry entry = new Entry(handle, key, loc, tex, width, height, linearFilter, expectedBytes, ++accessSeq);
			BY_HANDLE.put(handle, entry);
			HANDLE_BY_ID.put(key, handle);
			totalPoolBytes += expectedBytes;
			return handle;
		} catch (Throwable t) {
			if (tex != null && !tex.isClosed()) {
				try {
					tex.close();
				} catch (Throwable ignored) {
				}
			}
			logErrorThrottled("[WebModsDynamicTextures] register failed for " + key + ": " + t.getMessage());
			return 0;
		}
	}

	public static boolean update(final int handle, final int x, final int y,
			final int w, final int h, final byte[] rgba) {
		if (handle <= 0 || rgba == null || w <= 0 || h <= 0) {
			return false;
		}
		Entry entry = BY_HANDLE.get(handle);
		if (entry == null || entry.gpuTexture.isClosed()) {
			return false;
		}
		if (x < 0 || y < 0 || x + w > entry.width || y + h > entry.height) {
			return false;
		}
		long needed = (long) w * (long) h * 4L;
		if (rgba.length < needed) {
			return false;
		}
		entry.lastAccess = ++accessSeq;
		try {
			return entry.gpuTexture.uploadBytes(x, y, w, h, rgba);
		} catch (Throwable t) {
			logErrorThrottled("[WebModsDynamicTextures] update failed for handle " + handle + ": " + t.getMessage());
			return false;
		}
	}

	public static boolean updateJs(final int handle, final int x, final int y,
			final int w, final int h, final Int8Array rgba) {
		if (handle <= 0 || rgba == null || w <= 0 || h <= 0) {
			return false;
		}
		Entry entry = BY_HANDLE.get(handle);
		if (entry == null || entry.gpuTexture.isClosed()) {
			return false;
		}
		if (x < 0 || y < 0 || x + w > entry.width || y + h > entry.height) {
			return false;
		}
		long needed = (long) w * (long) h * 4L;
		if (rgba.getByteLength() < needed) {
			return false;
		}
		entry.lastAccess = ++accessSeq;
		try {
			return entry.gpuTexture.uploadJs(x, y, w, h, rgba);
		} catch (Throwable t) {
			logErrorThrottled("[WebModsDynamicTextures] update failed for handle " + handle + ": " + t.getMessage());
			return false;
		}
	}

	public static void release(final int handle) {
		Entry entry = BY_HANDLE.remove(handle);
		if (entry == null) {
			return;
		}
		totalPoolBytes = Math.max(0L, totalPoolBytes - entry.byteSize);
		Integer mapped = HANDLE_BY_ID.get(entry.texId);
		if (mapped != null && mapped.intValue() == handle) {
			HANDLE_BY_ID.remove(entry.texId);
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.getTextureManager() != null) {
			try {
				mc.getTextureManager().release(entry.location);
			} catch (Throwable t) {
				logErrorThrottled("[WebModsDynamicTextures] release failed for handle " + handle + ": " + t.getMessage());
			}
		}
		if (!entry.gpuTexture.isClosed()) {
			try {
				entry.gpuTexture.close();
			} catch (Throwable ignored) {
			}
		}
	}

	public static void releaseAll() {
		if (BY_HANDLE.isEmpty()) {
			totalPoolBytes = 0L;
			return;
		}
		Integer[] handles = BY_HANDLE.keySet().toArray(new Integer[0]);
		for (Integer h : handles) {
			if (h != null) {
				release(h);
			}
		}
		BY_HANDLE.clear();
		HANDLE_BY_ID.clear();
		totalPoolBytes = 0L;
	}

	public static Entry get(final int handle) {
		if (handle <= 0) {
			return null;
		}
		Entry entry = BY_HANDLE.get(handle);
		if (entry != null) {
			entry.lastAccess = ++accessSeq;
		}
		return entry;
	}

	public static String encodeComponentJson(final Component component, final RegistryAccess access) {
		if (component == null) {
			return "";
		}
		try {
			DynamicOps<JsonElement> ops = access != null
				? access.createSerializationContext(JsonOps.INSTANCE)
				: JsonOps.INSTANCE;
			JsonElement el = ComponentSerialization.CODEC.encodeStart(ops, component).result().orElse(null);
			return el != null ? el.toString() : "";
		} catch (Throwable ignored) {
			return "";
		}
	}

	public static Component decodeComponentJsonOrNull(final String json, final RegistryAccess access) {
		if (json == null || json.isEmpty()) {
			return null;
		}
		try {
			JsonElement el = JsonParser.parseString(json);
			DynamicOps<JsonElement> ops = access != null
				? access.createSerializationContext(JsonOps.INSTANCE)
				: JsonOps.INSTANCE;
			return ComponentSerialization.CODEC.parse(ops, el).result().orElse(null);
		} catch (Throwable ignored) {
			return null;
		}
	}

	public static Component decodePrefixedOrLiteral(final String text, final RegistryAccess access) {
		if (text == null) {
			return Component.empty();
		}
		if (text.startsWith(JSON_COMPONENT_PREFIX)) {
			String rawJson = text.substring(JSON_COMPONENT_PREFIX.length());
			Component parsed = decodeComponentJsonOrNull(rawJson, access);
			if (parsed != null) {
				return parsed;
			}
			return Component.literal(rawJson);
		}
		return Component.literal(text);
	}

	public static double[] copyDoublesBulk(final Float64Array src, final int count) {
		if (src == null || count <= 0) {
			return new double[0];
		}
		Float64Array view = jsSliceF64(src, count);
		return view.copyToJavaArray();
	}

	public static float[] copyFloatsBulk(final Float32Array src, final int count) {
		if (src == null || count <= 0) {
			return new float[0];
		}
		Float32Array view = jsSliceF32(src, count);
		return view.copyToJavaArray();
	}

	@JSBody(params = {"src", "count"}, script = "return src.length === count ? src : src.subarray(0, count);")
	private static native Float64Array jsSliceF64(Float64Array src, int count);

	@JSBody(params = {"src", "count"}, script = "return src.length === count ? src : src.subarray(0, count);")
	private static native Float32Array jsSliceF32(Float32Array src, int count);
}
