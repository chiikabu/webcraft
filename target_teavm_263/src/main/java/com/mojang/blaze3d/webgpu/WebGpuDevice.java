// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.blaze3d.webgpu;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.web.WebPackResources;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

final class WebGpuDevice implements GpuDeviceBackend {
	static final String WGSL_ROOT = "assets/minecraft/shaders/wgsl/";
	private static final int UPLOAD_SCRATCH_MAX = 524_288;
	private static final Set<String> WARNED = new HashSet<>();
	private static long uploadScratchPtr;
	private static int uploadScratchCap;
	static WebGpuDevice current;

	private final DeviceInfo info;
	final WebGpuCommandEncoder encoder;
	private final Map<String, JSObject> modules = new HashMap<>();
	private final Map<String, RuntimeStage> runtimeStages = new HashMap<>();
	private final JsonObject manifest;

	private static final class RuntimeStage {
		final JSObject module;
		final int[][] bindings;

		RuntimeStage(final JSObject module, final int[][] bindings) {
			this.module = module;
			this.bindings = bindings;
		}
	}
	final Map<String, Integer> bindingOf = new HashMap<>();
	final int uniformAlignment;
	final boolean indirectEnabled;
	final boolean useNativeIndirect;
	final boolean useMultiDrawIndirect;
	final WebGpuBuffer dummyUniform;
	final WebGpuTextureView dummyView;
	final WebGpuTextureView dummyCubeView;
	final WebGpuSampler dummySampler;
	int pipelinesCompiled;
	int pipelinesFailed;

	WebGpuDevice() {
		WebGpuNatives.install();
		WebGpuNatives.preloadWgslTranslator();
		JsonObject m = loadManifest();
		this.manifest = m;
		if (m != null) {
			for (Map.Entry<String, JsonElement> e : m.getAsJsonObject("bindings").entrySet()) {
				bindingOf.put(e.getKey(), e.getValue().getAsInt());
			}
		}
		String ident = WebGpuNatives.adapterIdentity();
		String[] parts = ident.split("\\|", 3);
		int maxTex = Math.max(2048, (int) WebGpuNatives.limit("maxTextureDimension2D", 8192));
		uniformAlignment = Math.max(32, (int) WebGpuNatives.limit("minUniformBufferOffsetAlignment", 256));
		long maxAlloc = Math.max((long) WebGpuNatives.limit("maxBufferSize", 1L << 28), 1L << 28);
		long maxStorageBytes = (long) WebGpuNatives.limit("maxStorageBufferBindingSize", 1L << 27);
		int maxTexelElements = (int) Math.min(Integer.MAX_VALUE, Math.max(65536L, maxStorageBytes / 16L));
		String indirectOverride = WebGpuNatives.indirectModeOverride();
		boolean indirectOff = "off".equals(indirectOverride) || "0".equals(indirectOverride) || "false".equals(indirectOverride);
		boolean indirectCore = "core".equals(indirectOverride) || "cpu".equals(indirectOverride);
		boolean indirectNative = "native".equals(indirectOverride);
		indirectEnabled = !indirectOff;
		boolean hasFirstInstance = WebGpuNatives.hasIndirectFirstInstance();
		boolean hasMdi = hasFirstInstance && WebGpuNatives.hasMultiDrawIndirect();
		useMultiDrawIndirect = indirectEnabled && !indirectCore && hasMdi;
		useNativeIndirect = indirectEnabled && !indirectCore && (useMultiDrawIndirect || (indirectNative && hasFirstInstance));
		String vendor = parts.length > 0 && !parts[0].isEmpty() ? parts[0] : "unknown";
		String name = parts.length > 1 && !parts[1].isEmpty() ? parts[1] : "WebGPU";
		String arch = parts.length > 2 ? parts[2] : "";
		info = new DeviceInfo(
			name,
			vendor,
			"WebGPU " + arch,
			true,
			"WebGPU",
			1.0f,
			new DeviceLimits(16, uniformAlignment, maxTex, maxAlloc, 0, indirectEnabled ? 65536 : 0, maxTexelElements),
			new DeviceFeatures(false, true, false, false, false, indirectEnabled, indirectEnabled, indirectEnabled, false),
			Set.of(),
			new HintsAndWorkarounds(false, false, false, false),
			classifyDeviceType(vendor, name, arch)
		);
		current = this;
		dummyUniform = (WebGpuBuffer) createBuffer(() -> "dummy uniform", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 65536);
		WebGpuTexture tex = (WebGpuTexture) createTexture("dummy texture", GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
		dummyView = new WebGpuTextureView(tex, 0, 1);
		WebGpuTexture cube = (WebGpuTexture) createTexture(
			"dummy cube", GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_CUBEMAP_COMPATIBLE, GpuFormat.RGBA8_UNORM, 1, 1, 6, 1
		);
		dummyCubeView = new WebGpuTextureView(cube, 0, 1);
		dummySampler = new WebGpuSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
		encoder = new WebGpuCommandEncoder(this);
		System.out.println("[26.3-web] webgpu: device up - " + info.name() + " (" + info.vendorName() + ", " + info.type() + "), uniform align " + uniformAlignment
			+ ", max texture " + maxTex + ", max buffer " + (maxAlloc >> 20) + "MB, indirect "
			+ (!indirectEnabled ? "off" : (useMultiDrawIndirect ? "mdi" : (useNativeIndirect ? "native" : "core")))
			+ ", WGSL pipelines in bundle: " + (m == null ? 0 : m.getAsJsonObject("pipelines").size()));
	}

	private static DeviceType classifyDeviceType(String vendor, String name, String arch) {
		String v = vendor == null ? "" : vendor.toLowerCase();
		String d = (v + " " + (name == null ? "" : name) + " " + (arch == null ? "" : arch)).toLowerCase();
		if (d.contains("swiftshader") || d.contains("llvmpipe") || d.contains("software")
			|| d.contains("microsoft basic render") || d.contains("warp")) {
			return DeviceType.CPU;
		}
		if (v.equals("nvidia") || d.contains("nvidia") || d.contains("geforce") || d.contains("rtx") || d.contains("gtx")
			|| d.contains("quadro") || d.contains("tesla") || d.contains("titan")
			|| d.contains("radeon rx") || d.contains("radeon pro") || d.contains("firepro")
			|| d.contains("arc a") || d.contains("arc b") || d.contains("xe-hpg") || d.contains("battlemage") || d.contains("alchemist")) {
			return DeviceType.DISCRETE;
		}
		if (v.equals("intel") || v.equals("apple") || v.equals("arm") || v.equals("qualcomm")
			|| d.contains("intel") || d.contains("apple") || d.contains("uhd") || d.contains("iris")
			|| d.contains("integrated") || d.contains("mali") || d.contains("adreno") || d.contains("powervr")
			|| d.contains("radeon(tm) graphics") || d.contains("vega")) {
			return DeviceType.INTEGRATED;
		}
		if (v.equals("amd") || d.contains("amd") || d.contains("radeon")) {
			return DeviceType.DISCRETE;
		}
		return DeviceType.INTEGRATED;
	}

	void flushPendingClears() {
		if (encoder != null) {
			encoder.flushPendingClears();
		}
	}

	void flushBeforeBlit() {
		if (encoder != null) {
			encoder.flushPendingEncoder();
		}
	}

	void abortFrameForRecovery() {
		if (encoder != null) {
			encoder.abortFrameForRecovery();
		}
	}

	private static boolean manifestLoaded;
	@Nullable
	private static JsonObject cachedManifest;

	@Nullable
	private static JsonObject loadManifest() {
		if (manifestLoaded) {
			return cachedManifest;
		}
		byte[] bytes = WebPackResources.rawAsset(WGSL_ROOT + "manifest.json");
		if (bytes == null) {
			manifestLoaded = true;
			System.out.println("[26.3-web] webgpu: " + WGSL_ROOT + "manifest.json missing from the asset bundle; no pipeline can compile");
			return null;
		}
		JsonObject parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
		cachedManifest = parsed;
		manifestLoaded = true;
		return parsed;
	}

	static boolean manifestPresent() {
		return loadManifest() != null;
	}

	static void warnOnce(String message) {
		if (WARNED.add(message)) {
			System.out.println("[26.3-web] webgpu: " + message);
		}
	}

	@Override
	public GpuSurfaceBackend createSurface(long windowHandle, BooleanSupplier isIconified, boolean dxgi) {
		if (dxgi) {
			throw new IllegalArgumentException("WebGPU does not support a DXGI surface");
		}
		return new WebGpuSurface(isIconified);
	}

	@Override
	public CommandEncoderBackend createCommandEncoder() {
		return encoder;
	}

	@Override
	public GpuSampler createSampler(
		AddressMode addressModeU, AddressMode addressModeV, FilterMode minFilter, FilterMode magFilter, int maxAnisotropy, OptionalDouble maxLod
	) {
		return new WebGpuSampler(addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
	}

	@Override
	public GpuTexture createTexture(@Nullable String label, int usage, GpuFormat format, int width, int height, int depthOrLayers, int mipLevels) {
		String fmt = wgpuFormat(format);
		int layers = Math.max(1, depthOrLayers);
		int mips = Math.max(1, mipLevels);
		String l = label == null ? "" : label;
		JSObject handle = WebGpuNatives.createTexture(width, height, layers, mips, fmt, texUsage(usage, format), l);
		return new WebGpuTexture(usage, l, format, width, height, layers, mips, handle, fmt);
	}

	@Override
	public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
		return new WebGpuTextureView((WebGpuTexture) texture, baseMipLevel, mipLevels);
	}

	static boolean shouldMirrorMapWrite(int usage, int bytes, boolean lowEnd) {
		if ((usage & GpuBuffer.USAGE_MAP_WRITE) == 0 || (usage & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0) {
			return false;
		}
		boolean isUniform = (usage & GpuBuffer.USAGE_UNIFORM) != 0;
		int cap = lowEnd ? (isUniform ? (2 << 20) : (256 << 10)) : (8 << 20);
		return bytes <= cap;
	}

	static int geometryCopySrcMirrorCap(boolean lowEnd) {
		return lowEnd ? (64 << 10) : (256 << 10);
	}

	@Override
	public GpuBuffer createBuffer(@Nullable Supplier<String> label, int usage, long size) {
		int bytes = (int) Math.min(Math.max(4, size), Integer.MAX_VALUE);
		bytes = (usage & GpuBuffer.USAGE_UNIFORM) != 0 ? (bytes + 15) & ~15 : (bytes + 3) & ~3;
		boolean isIndirect = (usage & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0;
		boolean isVertexOrIndex = (usage & (GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX)) != 0;
		boolean cpuOnlyIndirect = isIndirect && !useNativeIndirect
			&& (usage & (GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER)) == 0;
		boolean mirrorMapWrite = shouldMirrorMapWrite(usage, bytes, WebGpuNatives.isLowEnd());
		boolean mirrorCopySrc = (usage & GpuBuffer.USAGE_COPY_SRC) != 0 && !isVertexOrIndex;
		boolean mirrored = cpuOnlyIndirect
			|| (usage & GpuBuffer.USAGE_MAP_READ) != 0
			|| mirrorCopySrc
			|| mirrorMapWrite;
		JSObject handle = cpuOnlyIndirect ? null : WebGpuNatives.createBuffer(bytes, bufUsage(usage), label == null ? "" : label.get());
		boolean coalesceWrites = handle != null && mirrorMapWrite;
		WebGpuBuffer buf = new WebGpuBuffer(usage, size, handle, true, mirrored && !MemoryUtil.LINEAR ? new byte[bytes] : null, coalesceWrites);
		if (mirrored && MemoryUtil.LINEAR) {
			buf.cpu = MemoryUtil.nmemCalloc(bytes, 1);
		}
		return buf;
	}

	private static long acquireUploadScratch(int len) {
		if (uploadScratchPtr == 0L || uploadScratchCap < len) {
			if (uploadScratchPtr != 0L) {
				MemoryUtil.nmemFree(uploadScratchPtr);
			}
			int cap = Math.max(4096, Math.min(UPLOAD_SCRATCH_MAX, (len + 4095) & ~4095));
			uploadScratchPtr = MemoryUtil.nmemAlloc(cap);
			uploadScratchCap = cap;
		}
		return uploadScratchPtr;
	}

	static void copyBytesInFast(byte[] src, int srcOff, long dstPtr, int len) {
		int i = 0;
		int limit = len & ~3;
		long p = dstPtr;
		while (i < limit) {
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

	@Override
	public GpuBuffer createBuffer(@Nullable Supplier<String> label, int usage, ByteBuffer data) {
		int len = data.remaining();
		WebGpuBuffer buf = (WebGpuBuffer) createBuffer(label, usage | GpuBuffer.USAGE_COPY_DST, len);
		if (len <= 0) {
			return buf;
		}
		int padded = (len + 3) & ~3;
		long addr = data.hasArray() ? -1L : MemoryUtil.memLinearAddress(data);
		if (addr >= 0) {
			if (buf.cpu != 0) {
				MemoryUtil.memCopy(addr, buf.cpu, len);
			} else if (buf.shadow != null) {
				MemoryUtil.copyOut(addr, buf.shadow, 0, len);
			}
			if (buf.handle != null) {
				if ((len & 3) == 0) {
					WebGpuNatives.writeBufferMem(buf.handle, 0, (int) addr, len);
				} else if (buf.cpu != 0) {
					WebGpuNatives.writeBufferMem(buf.handle, 0, (int) buf.cpu, padded);
				} else if (padded <= UPLOAD_SCRATCH_MAX) {
					long scratch = acquireUploadScratch(padded);
					MemoryUtil.memCopy(addr, scratch, len);
					for (int z = len; z < padded; z++) {
						MemoryUtil.memPutByte(scratch + z, (byte) 0);
					}
					WebGpuNatives.writeBufferMem(buf.handle, 0, (int) scratch, padded);
				} else {
					byte[] bytes = new byte[padded];
					MemoryUtil.copyOut(addr, bytes, 0, len);
					WebGpuNatives.writeBuffer(buf.handle, 0, toJs(bytes, 0, padded));
				}
			}
			return buf;
		}
		if (MemoryUtil.LINEAR && data.hasArray() && padded <= UPLOAD_SCRATCH_MAX) {
			byte[] arr = data.array();
			int arrOff = data.arrayOffset() + data.position();
			if (buf.cpu != 0) {
				copyBytesInFast(arr, arrOff, buf.cpu, len);
				if (buf.handle != null) {
					WebGpuNatives.writeBufferMem(buf.handle, 0, (int) buf.cpu, padded);
				}
			} else {
				if (buf.shadow != null) {
					System.arraycopy(arr, arrOff, buf.shadow, 0, len);
				}
				if (buf.handle != null) {
					long scratch = acquireUploadScratch(padded);
					copyBytesInFast(arr, arrOff, scratch, len);
					for (int z = len; z < padded; z++) {
						MemoryUtil.memPutByte(scratch + z, (byte) 0);
					}
					WebGpuNatives.writeBufferMem(buf.handle, 0, (int) scratch, padded);
				}
			}
			return buf;
		}
		byte[] bytes = new byte[padded];
		data.duplicate().get(bytes, 0, len);
		if (buf.cpu != 0) {
			copyBytesInFast(bytes, 0, buf.cpu, len);
		} else if (buf.shadow != null) {
			System.arraycopy(bytes, 0, buf.shadow, 0, len);
		}
		if (buf.handle != null) {
			WebGpuNatives.writeBuffer(buf.handle, 0, toJs(bytes, 0, bytes.length));
		}
		return buf;
	}

	@Override
	public List<String> getLastDebugMessages() {
		String err = WebGpuNatives.lastError();
		return err == null || err.isEmpty() ? Collections.emptyList() : List.of(err);
	}

	@Override
	public boolean isDebuggingEnabled() {
		return false;
	}

	@Override
	public BackendRenderPipeline.Pending compilePipeline(CompiledRenderPipeline.CreateInfo createInfo) {
		WebGpuPipeline pipeline = compile(createInfo);
		if (pipeline == null) {
			pipelinesFailed++;
			return BackendRenderPipeline.Pending.NULL;
		}
		pipelinesCompiled++;
		return () -> pipeline;
	}

	@Override
	public void close() {
		encoder.close();
		modules.clear();
		dummyView.close();
		dummyView.tex.close();
		dummyCubeView.close();
		dummyCubeView.tex.close();
		dummySampler.close();
		dummyUniform.close();
		if (uploadScratchPtr != 0L) {
			MemoryUtil.nmemFree(uploadScratchPtr);
			uploadScratchPtr = 0L;
			uploadScratchCap = 0;
		}
		WebGpuBuffer.releaseMapScratch();
		if (current == this) {
			current = null;
		}
	}

	@Override
	public GpuQueryPool createTimestampQueryPool(int size) {
		return new WebGpuQueryPool(size);
	}

	@Override
	public long getTimestampCalibrationOffset() {
		return 0L;
	}

	@Override
	public DeviceInfo getDeviceInfo() {
		return info;
	}

	@Nullable
	static String pipelineKey(CompiledRenderPipeline.CreateInfo createInfo) {
		String vertex = null;
		String fragment = null;
		for (SpvModule shader : createInfo.shaders()) {
			if (!(shader instanceof SPIRVModule module) || module.bakeKey == null) {
				return null;
			}
			if (module.type() == ShaderType.VERTEX) {
				vertex = module.bakeKey;
			} else if (module.type() == ShaderType.FRAGMENT) {
				fragment = module.bakeKey;
			}
		}
		if (vertex == null || fragment == null) {
			return null;
		}
		String[] v = vertex.split("\\|", -1);
		String[] f = fragment.split("\\|", -1);
		if (v.length != 4 || f.length != 4) {
			return null;
		}
		return v[0] + "|" + f[0] + "|" + v[2].replace(',', ';') + "|" + v[3].replace(',', ';');
	}

	@Nullable
	private WebGpuPipeline compile(CompiledRenderPipeline.CreateInfo createInfo) {
		String label = createInfo.name();
		if (hasRuntimeShader(createInfo)) {
			return compileRuntimeModPipeline(createInfo);
		}
		if (manifest == null) {
			return null;
		}
		String key = pipelineKey(createInfo);
		if (key == null) {
			warnOnce("pipeline " + label + " has no bake key; cannot pick its WGSL");
			return null;
		}
		JsonObject entry = manifest.getAsJsonObject("pipelines").getAsJsonObject(key);
		if (entry == null) {
			warnOnce("no WGSL for " + label + " (key " + key + "); regenerate with scripts/webgpu_generate_wgsl.py");
			return null;
		}
		if (createInfo.pushConstantsSize() > 0) {
			warnOnce("pipeline " + label + " uses push constants, which the WGSL bundle has no slot for");
		}
		String vertFile = entry.get("vert").getAsString();
		String fragFile = entry.get("frag").getAsString();
		JSObject vert = module(vertFile);
		JSObject frag = module(fragFile);
		if (vert == null || frag == null) {
			return null;
		}
		JsonObject shaders = manifest.getAsJsonObject("shaders");
		JsonObject v = shaders.getAsJsonObject(vertFile);
		JsonObject f = shaders.getAsJsonObject(fragFile);
		Map<String, Integer> inputs = new HashMap<>();
		if (v.has("inputs")) {
			for (Map.Entry<String, JsonElement> e : v.getAsJsonObject("inputs").entrySet()) {
				inputs.put(e.getKey(), e.getValue().getAsInt());
			}
		}
		return new WebGpuPipeline(this, createInfo, vert, frag, bindings(v), bindings(f), inputs, label);
	}

	private static boolean hasRuntimeShader(final CompiledRenderPipeline.CreateInfo createInfo) {
		for (SpvModule shader : createInfo.shaders()) {
			if (shader instanceof SPIRVModule sm && sm.runtimeShader != null) {
				return true;
			}
		}
		return false;
	}

	@Nullable
	private WebGpuPipeline compileRuntimeModPipeline(final CompiledRenderPipeline.CreateInfo createInfo) {
		String label = createInfo.name();
		try {
			com.mojang.renderpearl.frontend.shaders.RuntimeModShader.linkStageVaryings(createInfo.shaders());
		} catch (Exception ex) {
			warnOnce("runtime mod pipeline " + label + " varying link error: " + ex.getMessage());
			return null;
		}
		JSObject vert = null;
		JSObject frag = null;
		int[][] vertBindings = null;
		int[][] fragBindings = null;
		Map<String, Integer> inputs = new HashMap<>();

		for (SpvModule shader : createInfo.shaders()) {
			if (!(shader instanceof SPIRVModule sm)) {
				warnOnce("runtime mod pipeline " + label + " has non-SPIRVModule stage");
				return null;
			}
			boolean isFrag = sm.type() == ShaderType.FRAGMENT;
			if (sm.runtimeShader != null) {
				String glsl450 = sm.runtimeShader.emitVulkanGlsl450(this.bindingOf);
				String cacheKey = (isFrag ? "F:" : "V:") + glsl450;
				RuntimeStage stage = this.runtimeStages.get(cacheKey);
				if (stage == null) {
					String jsonStr = WebGpuNatives.translateGlsl450Sync(isFrag, glsl450);
					JsonObject resp;
					try {
						resp = JsonParser.parseString(jsonStr).getAsJsonObject();
					} catch (Exception ex) {
						warnOnce("runtime WGSL JSON parse error for " + label + ": " + ex.getMessage());
						return null;
					}
					if (!resp.has("ok") || !resp.get("ok").getAsBoolean() || !resp.has("stage")) {
						String err = resp.has("error") ? resp.get("error").getAsString() : "unknown error";
						warnOnce("runtime WGSL translation failed for " + label + " (" + shader.name() + "): " + err);
						return null;
					}
					JsonObject stObj = resp.getAsJsonObject("stage");
					String wgsl = stObj.get("wgsl").getAsString();
					JSObject mod = WebGpuNatives.createModModule(wgsl, label + (isFrag ? ".frag" : ".vert"));
					if (mod == null) {
						warnOnce("runtime WGSL module creation failed for " + label + " (" + shader.name() + ")");
						return null;
					}
					int[][] bnd = runtimeBindings(stObj, label);
					if (bnd == null) {
						return null;
					}
					stage = new RuntimeStage(mod, bnd);
					this.runtimeStages.put(cacheKey, stage);
				}
				if (isFrag) {
					frag = stage.module;
					fragBindings = stage.bindings;
				} else {
					vert = stage.module;
					vertBindings = stage.bindings;
					inputs.putAll(sm.runtimeShader.vertexInputLocations());
				}
			} else if (sm.bakeKey != null && manifest != null) {
				String file = findBakedStageFile(sm.bakeKey, isFrag);
				if (file == null) {
					warnOnce("runtime mod pipeline " + label + " references unbaked vanilla stage " + sm.bakeKey);
					return null;
				}
				JSObject mod = module(file);
				if (mod == null) {
					return null;
				}
				JsonObject sObj = manifest.getAsJsonObject("shaders").getAsJsonObject(file);
				int[][] bnd = bindings(sObj);
				if (isFrag) {
					frag = mod;
					fragBindings = bnd;
				} else {
					vert = mod;
					vertBindings = bnd;
					if (sObj.has("inputs")) {
						for (Map.Entry<String, JsonElement> e : sObj.getAsJsonObject("inputs").entrySet()) {
							inputs.put(e.getKey(), e.getValue().getAsInt());
						}
					}
				}
			} else {
				warnOnce("runtime mod pipeline " + label + " missing shader stage " + shader.name());
				return null;
			}
		}

		if (vert == null || frag == null || vertBindings == null || fragBindings == null) {
			warnOnce("runtime mod pipeline " + label + " incomplete stages");
			return null;
		}
		return new WebGpuPipeline(this, createInfo, vert, frag, vertBindings, fragBindings, inputs, label);
	}

	@Nullable
	private String findBakedStageFile(final String bakeKey, final boolean isFrag) {
		if (manifest == null) {
			return null;
		}
		String[] parts = bakeKey.split("\\|", -1);
		if (parts.length != 4) {
			return null;
		}
		String wantName = parts[0];
		String wantVals = parts[2].replace(',', ';');
		String wantFlags = parts[3].replace(',', ';');
		JsonObject pipelines = manifest.getAsJsonObject("pipelines");
		for (Map.Entry<String, JsonElement> e : pipelines.entrySet()) {
			String[] kp = e.getKey().split("\\|", -1);
			if (kp.length != 4) {
				continue;
			}
			String stageName = isFrag ? kp[1] : kp[0];
			if (wantName.equals(stageName) && wantVals.equals(kp[2]) && wantFlags.equals(kp[3])) {
				return e.getValue().getAsJsonObject().get(isFrag ? "frag" : "vert").getAsString();
			}
		}
		return null;
	}

	@Nullable
	private static int[][] runtimeBindings(final JsonObject stObj, final String label) {
		List<int[]> out = new ArrayList<>();
		for (JsonElement e : stObj.getAsJsonArray("bindings")) {
			int binding = e.getAsJsonArray().get(0).getAsInt();
			String rawKind = e.getAsJsonArray().get(1).getAsString();
			String normalizedKind = switch (rawKind) {
				case "uniform" -> "uniform";
				case "storage" -> "storage";
				case "sampler" -> "sampler";
				case "texture_2d", "texture:float:2d" -> "texture_2d";
				case "texture_cube", "texture:float:cube" -> "texture_cube";
				case "texture:sint:2d" -> "texture_sint_2d";
				case "texture:uint:2d" -> "texture_uint_2d";
				case "texture:depth:2d" -> "texture_depth_2d";
				case "texture:float:2d-array" -> "texture_2d_array";
				case "texture:float:3d" -> "texture_3d";
				default -> null;
			};
			if (normalizedKind == null) {
				warnOnce("runtime WGSL binding " + binding + " in " + label + " uses unsupported WebGPU resource kind: " + rawKind);
				return null;
			}
			out.add(new int[]{binding, WebGpuPipeline.kindCode(normalizedKind)});
		}
		return out.toArray(new int[0][]);
	}

	private static int[][] bindings(JsonObject shader) {
		List<int[]> out = new ArrayList<>();
		for (JsonElement e : shader.getAsJsonArray("bindings")) {
			int binding = e.getAsJsonArray().get(0).getAsInt();
			String kind = e.getAsJsonArray().get(1).getAsString();
			out.add(new int[]{binding, WebGpuPipeline.kindCode(kind)});
		}
		return out.toArray(new int[0][]);
	}

	@Nullable
	private JSObject module(String file) {
		JSObject m = modules.get(file);
		if (m != null) {
			return m;
		}
		byte[] bytes = WebPackResources.rawAsset(WGSL_ROOT + file.replace('\\', '/'));
		if (bytes == null) {
			warnOnce("missing module " + file);
			return null;
		}
		m = WebGpuNatives.createModule(new String(bytes, StandardCharsets.UTF_8), file);
		modules.put(file, m);
		return m;
	}

	static void write(WebGpuBuffer buf, int offset, ByteBuffer data) {
		int len = data.remaining();
		if (data.hasArray()) {
			upload(buf, offset, data.array(), data.arrayOffset() + data.position(), len);
		} else {
			long addr = MemoryUtil.memLinearAddress(data);
			if (addr >= 0) {
				uploadLinear(buf, offset, addr, len);
				return;
			}
			byte[] bytes = new byte[len];
			data.duplicate().get(bytes);
			upload(buf, offset, bytes, 0, len);
		}
	}

	static boolean prepareMapWrite(WebGpuBuffer buf, int start, int end) {
		if (end <= start || buf.handle == null) {
			return false;
		}
		WebGpuCommandEncoder enc = current == null ? null : current.encoder;
		if (enc == null) {
			return false;
		}
		int frame = enc.frameIndex;
		if (buf.stagedFrame == frame) {
			if (buf.isDirty()) {
				buf.flushDirtyNow();
			}
			return true;
		}
		boolean alreadyReadThisFrame = buf.lastReadFrame == frame;
		boolean overlap = buf.overlapsDirty(start, end);
		if ((alreadyReadThisFrame && (!buf.isDirty() || overlap)) || (enc.frameHasGpuWork() && overlap)) {
			if (buf.isDirty()) {
				buf.flushDirtyNow();
			}
			buf.stagedFrame = frame;
			return true;
		}
		return false;
	}

	static void finishMapWrite(WebGpuBuffer buf, int start, int end, boolean stage) {
		if (end <= start || buf.handle == null) {
			return;
		}
		buf.writeGen++;
		WebGpuCommandEncoder enc = current == null ? null : current.encoder;
		int len = end - start;
		if (stage) {
			if (buf.cpu != 0) {
				if (enc != null && !enc.passOpen() && buf.owned) {
					enc.stagedWriteLinear(buf, start, buf.cpu + start, len);
				} else {
					WebGpuNatives.writeBufferMem(buf.handle, start, (int) (buf.cpu + start), len);
				}
			} else if (buf.shadow != null) {
				if (enc != null && !enc.passOpen() && buf.owned) {
					enc.stagedWrite(buf, start, buf.shadow, start, len);
				} else {
					WebGpuNatives.writeBuffer(buf.handle, start, toJs(buf.shadow, start, len));
				}
			}
			return;
		}
		if (enc != null) {
			enc.markDirty(buf, start, end);
		} else if (buf.cpu != 0) {
			WebGpuNatives.writeBufferMem(buf.handle, start, (int) (buf.cpu + start), len);
		} else if (buf.shadow != null) {
			WebGpuNatives.writeBuffer(buf.handle, start, toJs(buf.shadow, start, len));
		}
	}

	static void upload(WebGpuBuffer buf, int offset, byte[] src, int srcOff, int len) {
		if (len <= 0) {
			return;
		}
		buf.writeGen++;
		int start = offset & ~3;
		int end = (offset + len + 3) & ~3;
		if (buf.handle == null) {
			if (buf.cpu != 0) {
				copyBytesInFast(src, srcOff, buf.cpu + offset, len);
			} else if (buf.shadow != null && !(src == buf.shadow && srcOff == offset)) {
				System.arraycopy(src, srcOff, buf.shadow, offset, len);
			}
			return;
		}
		if (buf.coalesceWrites) {
			boolean stage = prepareMapWrite(buf, start, end);
			if (buf.cpu != 0) {
				copyBytesInFast(src, srcOff, buf.cpu + offset, len);
			} else if (buf.shadow != null && !(src == buf.shadow && srcOff == offset)) {
				System.arraycopy(src, srcOff, buf.shadow, offset, len);
			}
			finishMapWrite(buf, start, end, stage);
			return;
		}
		if (buf.cpu != 0) {
			copyBytesInFast(src, srcOff, buf.cpu + offset, len);
			pushLinear(buf, start, buf.cpu + start, end - start);
			return;
		}
		if (buf.shadow != null && !(src == buf.shadow && srcOff == offset)) {
			System.arraycopy(src, srcOff, buf.shadow, offset, len);
		}
		int n = end - start;
		if (MemoryUtil.LINEAR && n <= UPLOAD_SCRATCH_MAX) {
			long scratch = acquireUploadScratch(n);
			if (start == offset && end == offset + len) {
				copyBytesInFast(src, srcOff, scratch, n);
			} else if (buf.shadow != null) {
				copyBytesInFast(buf.shadow, start, scratch, n);
			} else {
				warnOnce("unaligned write to a buffer without a shadow (offset " + offset + ", len " + len + "); neighbour bytes zeroed");
				int head = offset - start;
				for (int z = 0; z < head; z++) {
					MemoryUtil.memPutByte(scratch + z, (byte) 0);
				}
				copyBytesInFast(src, srcOff, scratch + head, len);
				for (int z = head + len; z < n; z++) {
					MemoryUtil.memPutByte(scratch + z, (byte) 0);
				}
			}
			pushLinear(buf, start, scratch, n);
			return;
		}
		byte[] bytes;
		int off;
		if (start == offset && end == offset + len) {
			bytes = src;
			off = srcOff;
		} else if (buf.shadow != null) {
			bytes = buf.shadow;
			off = start;
		} else {
			warnOnce("unaligned write to a buffer without a shadow (offset " + offset + ", len " + len + "); neighbour bytes zeroed");
			bytes = new byte[n];
			System.arraycopy(src, srcOff, bytes, offset - start, len);
			off = 0;
		}
		WebGpuCommandEncoder enc = current == null ? null : current.encoder;
		if (enc != null && !enc.passOpen() && buf.owned && (buf.lastReadFrame == enc.frameIndex || buf.stagedFrame == enc.frameIndex)) {
			enc.stagedWrite(buf, start, bytes, off, n);
		} else {
			WebGpuNatives.writeBuffer(buf.handle, start, toJs(bytes, off, n));
		}
	}

	static void uploadLinear(WebGpuBuffer buf, int offset, long addr, int len) {
		if (len <= 0) {
			return;
		}
		buf.writeGen++;
		int start = offset & ~3;
		int end = (offset + len + 3) & ~3;
		if (buf.handle == null) {
			if (buf.cpu != 0) {
				if (addr != buf.cpu + offset) {
					MemoryUtil.memCopy(addr, buf.cpu + offset, len);
				}
			} else if (buf.shadow != null) {
				MemoryUtil.copyOut(addr, buf.shadow, offset, len);
			}
			return;
		}
		if (buf.coalesceWrites) {
			boolean stage = prepareMapWrite(buf, start, end);
			if (buf.cpu != 0) {
				if (addr != buf.cpu + offset) {
					MemoryUtil.memCopy(addr, buf.cpu + offset, len);
				}
			} else if (buf.shadow != null) {
				MemoryUtil.copyOut(addr, buf.shadow, offset, len);
			}
			finishMapWrite(buf, start, end, stage);
			return;
		}
		if (buf.cpu != 0) {
			if (addr != buf.cpu + offset) {
				MemoryUtil.memCopy(addr, buf.cpu + offset, len);
			}
			pushLinear(buf, start, buf.cpu + start, end - start);
			return;
		}
		if (buf.shadow != null) {
			MemoryUtil.copyOut(addr, buf.shadow, offset, len);
		}
		if (start != offset || end != offset + len) {
			byte[] bytes = new byte[len];
			MemoryUtil.copyOut(addr, bytes, 0, len);
			upload(buf, offset, bytes, 0, len);
			return;
		}
		pushLinear(buf, start, addr, len);
	}

	static void pushLinear(WebGpuBuffer buf, int start, long addr, int len) {
		if (len <= 0 || buf.handle == null) {
			return;
		}
		WebGpuCommandEncoder enc = current == null ? null : current.encoder;
		if (enc != null && !enc.passOpen() && buf.owned && (buf.lastReadFrame == enc.frameIndex || buf.stagedFrame == enc.frameIndex)) {
			enc.stagedWriteLinear(buf, start, addr, len);
		} else {
			WebGpuNatives.writeBufferMem(buf.handle, start, (int) addr, len);
		}
	}

	static Int8Array toJs(byte[] bytes, int off, int len) {
		if (off == 0 && len == bytes.length) {
			return Int8Array.copyFromJavaArray(bytes);
		}
		byte[] tmp = new byte[len];
		System.arraycopy(bytes, off, tmp, 0, len);
		return Int8Array.copyFromJavaArray(tmp);
	}

	static void writeTex(WebGpuTexture tex, ByteBuffer data, int mip, int layer, int x, int y, int w, int h) {
		int bpp = Math.max(1, tex.getFormat().blockSize());
		int len = w * h * bpp;
		long addr = data.hasArray() ? -1L : MemoryUtil.memLinearAddress(data);
		if (addr >= 0) {
			WebGpuNatives.writeTextureMem(tex.handle, mip, x, y, layer, w, h, (int) addr, w * bpp);
			return;
		}
		if (MemoryUtil.LINEAR && data.hasArray() && len <= UPLOAD_SCRATCH_MAX) {
			long scratch = acquireUploadScratch(len);
			copyBytesInFast(data.array(), data.arrayOffset() + data.position(), scratch, len);
			WebGpuNatives.writeTextureMem(tex.handle, mip, x, y, layer, w, h, (int) scratch, w * bpp);
			return;
		}
		Int8Array js;
		if (data.hasArray()) {
			js = toJs(data.array(), data.arrayOffset() + data.position(), len);
		} else {
			byte[] bytes = new byte[len];
			data.duplicate().get(bytes);
			js = toJs(bytes, 0, len);
		}
		WebGpuNatives.writeTexture(tex.handle, mip, x, y, layer, w, h, js, w * bpp);
	}

	static String wgpuFormat(GpuFormat format) {
		return switch (format) {
			case RGBA8_UNORM -> "rgba8unorm";
			case R8_UNORM -> "r8unorm";
			case RG8_UNORM -> "rg8unorm";
			case R8_SINT -> "r8sint";
			case R8_UINT -> "r8uint";
			case R16_FLOAT -> "r16float";
			case RG16_FLOAT -> "rg16float";
			case RGBA16_FLOAT -> "rgba16float";
			case R32_FLOAT -> "r32float";
			case RG32_FLOAT -> "rg32float";
			case RGBA32_FLOAT -> "rgba32float";
			case D32_FLOAT -> "depth32float";
			case D24_UNORM_S8_UINT -> "depth24plus-stencil8";
			case D32_FLOAT_S8_UINT -> "depth32float-stencil8";
			case D16_UNORM -> "depth16unorm";
			case S8_UINT -> "stencil8";
			case RGBA8_SNORM -> "rgba8snorm";
			case RG8_SNORM -> "rg8snorm";
			case R8_SNORM -> "r8snorm";
			case RGBA8_UINT -> "rgba8uint";
			case RGBA8_SINT -> "rgba8sint";
			case R16_UINT -> "r16uint";
			case R16_SINT -> "r16sint";
			case RGBA16_UINT -> "rgba16uint";
			case R32_UINT -> "r32uint";
			case R32_SINT -> "r32sint";
			case RG32_UINT -> "rg32uint";
			case RGBA32_UINT -> "rgba32uint";
			case RGB10A2_UNORM -> "rgb10a2unorm";
			case RGB10A2_UINT -> "rgb10a2uint";
			case RG11B10_FLOAT -> "rg11b10ufloat";
			default -> {
				warnOnce("texture format " + format + " mapped to rgba8unorm");
				yield "rgba8unorm";
			}
		};
	}

	static String vertexFormat(GpuFormat format) {
		int n = format.componentCount();
		String base = switch (format.componentType()) {
			case UNORM_8 -> "unorm8";
			case SNORM_8 -> "snorm8";
			case UINT_8 -> "uint8";
			case SINT_8 -> "sint8";
			case UNORM_16 -> "unorm16";
			case SNORM_16 -> "snorm16";
			case UINT_16 -> "uint16";
			case SINT_16 -> "sint16";
			case FLOAT_16 -> "float16";
			case UINT_32 -> "uint32";
			case SINT_32 -> "sint32";
			case FLOAT_32 -> "float32";
			default -> "float32";
		};
		boolean wide = base.endsWith("32");
		if (n == 1) {
			return base;
		}
		if (n == 3 && !wide) {
			warnOnce("vertex format " + format + " has no 3-component WebGPU form; reading 4");
			n = 4;
		}
		return base + "x" + n;
	}

	private static int texUsage(int usage, GpuFormat format) {
		int out = 0;
		if ((usage & GpuTexture.USAGE_COPY_SRC) != 0) {
			out |= WebGpuNatives.TEX_COPY_SRC;
		}
		if ((usage & GpuTexture.USAGE_COPY_DST) != 0) {
			out |= WebGpuNatives.TEX_COPY_DST;
		}
		if ((usage & GpuTexture.USAGE_TEXTURE_BINDING) != 0) {
			out |= WebGpuNatives.TEX_BINDING;
		}
		if ((usage & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0) {
			out |= WebGpuNatives.TEX_RENDER | WebGpuNatives.TEX_COPY_DST | WebGpuNatives.TEX_COPY_SRC;
		}
		if (out == 0) {
			out = WebGpuNatives.TEX_BINDING | WebGpuNatives.TEX_COPY_DST;
		}
		return out;
	}

	private static int bufUsage(int usage) {
		int out = WebGpuNatives.BUF_COPY_DST | WebGpuNatives.BUF_COPY_SRC;
		if ((usage & GpuBuffer.USAGE_VERTEX) != 0) {
			out |= WebGpuNatives.BUF_VERTEX;
		}
		if ((usage & GpuBuffer.USAGE_INDEX) != 0) {
			out |= WebGpuNatives.BUF_INDEX;
		}
		if ((usage & GpuBuffer.USAGE_UNIFORM) != 0) {
			out |= WebGpuNatives.BUF_UNIFORM;
		}
		if ((usage & GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER) != 0) {
			out |= WebGpuNatives.BUF_STORAGE;
		}
		if ((usage & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0) {
			out |= WebGpuNatives.BUF_INDIRECT;
		}
		return out;
	}
}
