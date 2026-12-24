// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.webgpu.WebGpuPackBridge;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.system.MemoryUtil;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

public final class WebGpuShaderPackRuntime implements ShaderPackBackend, WebGpuPackBridge.WorldHook {
	private static final int BUF_COPY_DST = 8;
	private static final int BUF_VERTEX = 32;
	private static final int BUF_UNIFORM = 64;

	private static final int TEX_COPY_SRC = 1;
	private static final int TEX_COPY_DST = 2;
	private static final int TEX_BINDING = 4;
	private static final int TEX_RENDER = 16;

	private static final int VIS_BOTH = 3;

	private static final int RING_BYTES = 512 * 1024;
	private static final int CONST_VB_BYTES = 64;

	private static final int MAX_FIXER_RETRIES = 2;
	private static final long WGSL_INIT_TIMEOUT_MS = 30_000L;

	private static final String WGSL_CACHE_PREFIX = "/*MCWGSL3*/";
	private static final String WGSL_CACHE_VERT_SEP = "\n/*MCWGSL3_VERT*/\n";

	private static final int K_COLOR = 0;
	private static final int K_DEPTH = 1;
	private static final int K_NOISE = 2;
	private static final int K_SHADOW = 3;
	private static final int K_WHITE = 4;
	private static final int K_BLACK = 5;
	private static final int K_CUSTOM = 6;
	private static final int K_ATLAS = 10;
	private static final int K_LIGHTMAP = 11;
	private static final int K_FLAT_NORMAL = 12;
	private static final int K_SHADOW_COLOR = 13;
	private static final int K_OVERLAY = 14;
	private static final int K_BLOCK_ID = 15;

	private static final int SK_FLOAT = 0;
	private static final int SK_SHADOW = 1;
	private static final int SK_SINT = 2;
	private static final int SK_UINT = 3;

	private static final int BLK_PACK_UBO = 0;
	private static final int BLK_GLOBALS = 1;
	private static final int BLK_DYNAMIC_TRANSFORMS = 2;
	private static final int BLK_CHUNK_SECTION = 3;
	private static final int BLK_UNKNOWN = 4;

	private static final int JOB_QUEUED = 0;
	private static final int JOB_TRANSLATING = 1;
	private static final int JOB_COMPILING = 2;
	private static final int JOB_DONE = 3;
	private static final int JOB_FAILED = 4;

	private static final int WGSL_IDLE = 0;
	private static final int WGSL_LOADING = 1;
	private static final int WGSL_READY = 2;
	private static final int WGSL_FAILED = 3;

	private static final int[] EMPTY_INTS = new int[0];
	private static final String[] EMPTY_STRINGS = new String[0];
	private static final float[] WHITE_CLEAR = {1.0F, 1.0F, 1.0F, 1.0F};

	private static final Set<String> SUPPORTED_WORLD_ROLES = new HashSet<>(Arrays.asList(
		"gbuffers_terrain", "gbuffers_terrain_solid", "gbuffers_terrain_cutout", "gbuffers_water",
		"shadow", "shadow_solid", "shadow_cutout",
		"gbuffers_entities", "gbuffers_entities_translucent", "gbuffers_entities_glowing",
		"gbuffers_spidereyes", "gbuffers_armor_glint", "gbuffers_block", "gbuffers_beaconbeam",
		"gbuffers_particles", "gbuffers_weather", "gbuffers_clouds",
		"gbuffers_skybasic", "gbuffers_skytextured"
	));

	private static final Pattern MAIN_DECL = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(void\\s*)?\\)");
	private static final Pattern CHUNK_SECTION_UBO = Pattern.compile(
		"layout\\s*\\(\\s*std140\\s*\\)\\s*uniform\\s+iris_ChunkSection\\s*\\{[^}]*\\}\\s*;");
	private static final Pattern ANGLE_MULTIDRAW_EXT = Pattern.compile(
		"(?m)^[ \\t]*#extension\\s+GL_ANGLE_multi_draw\\s*:\\s*\\w+[ \\t]*$");
	private static final Pattern SECTION_TABLE_UBO = Pattern.compile(
		"layout\\s*\\(\\s*std140\\s*\\)\\s*uniform\\s+Web263SectionTable\\s*\\{[^}]*\\}\\s*;");
	private static final Pattern FS_VS_IN_DECL = Pattern.compile(
		"(?m)^[ \\t]*(?:layout\\s*\\([^)]*\\)\\s*)?in\\s+(?:(?:highp|mediump|lowp)\\s+)?(\\w+)\\s+(\\w+)\\s*;");
	private static final Pattern ANGLE_ERR_LINE = Pattern.compile("ERROR:\\s*\\d+:\\d+:");
	private static final Pattern NAGA_LINE_COLON = Pattern.compile("(?:line\\s+|:(?:\\w+\\.)?(?:vert|frag|glsl)?:|:)(\\d+)(?::\\d+)?\\s*[:\\-]?(.*)");

	/**
	 * When true, vertex shaders append OpenGL-to-WebGPU clip-space adjustment
	 * ({@code gl_Position.y = -gl_Position.y; gl_Position.z = (gl_Position.z + gl_Position.w) * 0.5;}).
	 * Default {@code false} because the Naga GLSL-&gt;WGSL adapter ({@code adapt.rs}) already emits it.
	 */
	public static boolean adjustVertexClipSpace = false;

	private static final String FULLSCREEN_HELPER_VERT_WGSL = ""
		+ "struct VsOut {\n"
		+ "  @builtin(position) pos: vec4<f32>,\n"
		+ "  @location(0) uv: vec2<f32>,\n"
		+ "};\n"
		+ "@vertex fn main(@builtin(vertex_index) vid: u32) -> VsOut {\n"
		+ "  var o: VsOut;\n"
		+ "  let x = f32(i32(vid & 1u) * 4 - 1);\n"
		+ "  let y = f32(i32(vid & 2u) * 2 - 1);\n"
		+ "  o.pos = vec4<f32>(x, -y, 0.5, 1.0);\n"
		+ "  o.uv = vec2<f32>((x + 1.0) * 0.5, (y + 1.0) * 0.5);\n"
		+ "  return o;\n"
		+ "}\n";

	private static final String COPY_FRAG_WGSL = ""
		+ "@group(0) @binding(0) var srcTex: texture_2d<f32>;\n"
		+ "@fragment fn main(@builtin(position) pos: vec4<f32>) -> @location(0) vec4<f32> {\n"
		+ "  let dim = vec2<i32>(textureDimensions(srcTex, 0));\n"
		+ "  let px = clamp(i32(pos.x), 0, max(0, dim.x - 1));\n"
		+ "  let py = clamp(i32(pos.y), 0, max(0, dim.y - 1));\n"
		+ "  return textureLoad(srcTex, vec2<i32>(px, py), 0);\n"
		+ "}\n";

	private static final String PREP_SCENE_FRAG_WGSL = ""
		+ "struct PrepParams { keepSky: f32, directScene: f32, pad0: f32, pad1: f32 };\n"
		+ "@group(0) @binding(0) var<uniform> u: PrepParams;\n"
		+ "@group(0) @binding(1) var sceneColor: texture_2d<f32>;\n"
		+ "@group(0) @binding(2) var sceneDepth: texture_2d<f32>;\n"
		+ "@fragment fn main(@builtin(position) pos: vec4<f32>) -> @location(0) vec4<f32> {\n"
		+ "  let dim = vec2<i32>(textureDimensions(sceneDepth, 0));\n"
		+ "  let px = clamp(i32(pos.x), 0, max(0, dim.x - 1));\n"
		+ "  let py = clamp(i32(pos.y), 0, max(0, dim.y - 1));\n"
		+ "  let d = textureLoad(sceneDepth, vec2<i32>(px, py), 0).r;\n"
		+ "  if (u.keepSky > 0.5 && d >= 0.999999) { discard; }\n"
		+ "  let cdim = vec2<i32>(textureDimensions(sceneColor, 0));\n"
		+ "  let cx = clamp(px, 0, max(0, cdim.x - 1));\n"
		+ "  let cy = clamp(py, 0, max(0, cdim.y - 1));\n"
		+ "  let c = textureLoad(sceneColor, vec2<i32>(cx, cy), 0);\n"
		+ "  if (u.directScene > 0.5 && c.a == 0.0) { discard; }\n"
		+ "  return c;\n"
		+ "}\n";

	@JSFunctor
	private interface WgslReadyCallback extends JSObject {
		void onReady();
	}

	@JSFunctor
	private interface WgslErrorCallback extends JSObject {
		void onError(String message);
	}

	@JSFunctor
	private interface WgslTranslateCallback extends JSObject {
		void onResult(String id, String json);
	}

	@JSBody(params = {"onReady", "onError"}, script = ""
		+ "var settled = false;"
		+ "var ok = function() {"
		+ "  if (settled) { return; }"
		+ "  settled = true;"
		+ "  onReady();"
		+ "};"
		+ "var fail = function(err) {"
		+ "  if (settled) { return; }"
		+ "  settled = true;"
		+ "  onError(err == null ? 'mcwgsl init failed' : String(err));"
		+ "};"
		+ "var start = function() {"
		+ "  if (!window.__mcwgsl || typeof window.__mcwgsl.ensureReady !== 'function') {"
		+ "    fail('window.__mcwgsl.ensureReady unavailable');"
		+ "    return;"
		+ "  }"
		+ "  try {"
		+ "    var ret = window.__mcwgsl.ensureReady(ok, fail);"
		+ "    if (ret && typeof ret.then === 'function') {"
		+ "      ret.then(function() {}, fail);"
		+ "    }"
		+ "  } catch (e) {"
		+ "    fail(e);"
		+ "  }"
		+ "};"
		+ "if (window.__mcwgsl && typeof window.__mcwgsl.ensureReady === 'function') {"
		+ "  start();"
		+ "} else if (typeof window.__minecraftEnsureWgsl === 'function') {"
		+ "  Promise.resolve(window.__minecraftEnsureWgsl()).then(start, fail);"
		+ "} else {"
		+ "  start();"
		+ "}")
	private static native void wgslEnsureReady(WgslReadyCallback onReady, WgslErrorCallback onError);

	@JSBody(params = {"id", "vs", "fs", "cb"}, script = ""
		+ "if (!window.__mcwgsl || typeof window.__mcwgsl.translateProgram !== 'function') {"
		+ "  cb(String(id), JSON.stringify({ error: 'window.__mcwgsl.translateProgram unavailable' }));"
		+ "  return;"
		+ "}"
		+ "try {"
		+ "  window.__mcwgsl.translateProgram(id, vs, fs, function(resId, json) {"
		+ "    var sid = resId == null ? String(id) : String(resId);"
		+ "    var payload = typeof json === 'string' ? json : JSON.stringify(json || { error: 'empty result' });"
		+ "    cb(sid, payload);"
		+ "  });"
		+ "} catch (e) {"
		+ "  cb(String(id), JSON.stringify({ error: String(e) }));"
		+ "}")
	private static native void wgslTranslateProgram(String id, String vs, String fs, WgslTranslateCallback cb);

	@JSBody(script = ""
		+ "try {"
		+ "  if (window.__mcwgsl && typeof window.__mcwgsl.releaseWorkers === 'function') {"
		+ "    window.__mcwgsl.releaseWorkers();"
		+ "  }"
		+ "} catch (e) {}")
	private static native void wgslReleaseWorkers();

	private static final class WgpuFormat {
		final String glName;
		final String wgpu;
		/** 0 = float/norm, 1 = sint, 2 = uint. */
		final int intKind;
		final int bytesPerPixel;
		final boolean filterable;
		final boolean blendable;
		final boolean isFloatStorage;
		final boolean isHighPrecision;

		WgpuFormat(final String glName, final String wgpu, final int intKind, final int bytesPerPixel,
			final boolean filterable, final boolean blendable, final boolean isFloatStorage, final boolean isHighPrecision) {
			this.glName = glName;
			this.wgpu = wgpu;
			this.intKind = intKind;
			this.bytesPerPixel = bytesPerPixel;
			this.filterable = filterable;
			this.blendable = blendable;
			this.isFloatStorage = isFloatStorage;
			this.isHighPrecision = isHighPrecision;
		}
	}

	private WgpuFormat resolveFormat(final String rawName, final boolean mipmap) {
		String n = rawName == null ? "RGBA8" : rawName.toUpperCase(Locale.ROOT);
		// Integer formats (all color-renderable in core WebGPU, non-filterable, non-blendable)
		switch (n) {
			case "R8I": return new WgpuFormat(n, "r8sint", 1, 1, false, false, false, true);
			case "R8UI": return new WgpuFormat(n, "r8uint", 2, 1, false, false, false, true);
			case "R16I": return new WgpuFormat(n, "r16sint", 1, 2, false, false, false, true);
			case "R16UI": return new WgpuFormat(n, "r16uint", 2, 2, false, false, false, true);
			case "R32I": return new WgpuFormat(n, "r32sint", 1, 4, false, false, false, true);
			case "R32UI": return new WgpuFormat(n, "r32uint", 2, 4, false, false, false, true);
			case "RG8I": return new WgpuFormat(n, "rg8sint", 1, 2, false, false, false, true);
			case "RG8UI": return new WgpuFormat(n, "rg8uint", 2, 2, false, false, false, true);
			case "RG16I": return new WgpuFormat(n, "rg16sint", 1, 4, false, false, false, true);
			case "RG16UI": return new WgpuFormat(n, "rg16uint", 2, 4, false, false, false, true);
			case "RG32I": return new WgpuFormat(n, "rg32sint", 1, 8, false, false, false, true);
			case "RG32UI": return new WgpuFormat(n, "rg32uint", 2, 8, false, false, false, true);
			case "RGB8I":
			case "RGBA8I": return new WgpuFormat("RGBA8I", "rgba8sint", 1, 4, false, false, false, true);
			case "RGB8UI":
			case "RGBA8UI": return new WgpuFormat("RGBA8UI", "rgba8uint", 2, 4, false, false, false, true);
			case "RGB16I":
			case "RGBA16I": return new WgpuFormat("RGBA16I", "rgba16sint", 1, 8, false, false, false, true);
			case "RGB16UI":
			case "RGBA16UI": return new WgpuFormat("RGBA16UI", "rgba16uint", 2, 8, false, false, false, true);
			case "RGB32I":
			case "RGBA32I": return new WgpuFormat("RGBA32I", "rgba32sint", 1, 16, false, false, false, true);
			case "RGB32UI":
			case "RGBA32UI": return new WgpuFormat("RGBA32UI", "rgba32uint", 2, 16, false, false, false, true);
			case "RGB10_A2UI": return new WgpuFormat("RGB10_A2UI", "rgb10a2uint", 2, 4, false, false, false, true);
			default: break;
		}

		// Native SNORM and 16-bit UNORM/SNORM formats when texture-formats-tier1 is available
		boolean useTier1 = this.hasTier1 && ShaderPackRuntime.nativeNorm;
		boolean promote16To32 = !useTier1 && !mipmap && !ShaderPacks.isLowEndGpu()
			&& this.hasFloat32Filterable && this.hasFloat32Blendable
			&& this.maxColorAttachmentBytesPerSample >= 64;

		switch (n) {
			case "R8": return new WgpuFormat(n, "r8unorm", 0, 1, true, true, false, false);
			case "RG8": return new WgpuFormat(n, "rg8unorm", 0, 2, true, true, false, false);
			case "RGB8":
			case "RGBA8":
			case "RGBA":
			case "RGB":
			case "RGB5_A1":
			case "RGBA4":
				return new WgpuFormat("RGBA8", "rgba8unorm", 0, 4, true, true, false, false);
			case "RGB10_A2":
				return new WgpuFormat(n, "rgb10a2unorm", 0, 4, true, true, false, true);
			case "R11F_G11F_B10F":
				if (this.hasRg11b10Renderable) {
					return new WgpuFormat(n, "rg11b10ufloat", 0, 4, true, true, true, true);
				}
				return new WgpuFormat("RGBA16F", "rgba16float", 0, 8, true, true, true, true);

			case "R8_SNORM":
				return useTier1
					? new WgpuFormat(n, "r8snorm", 0, 1, true, true, false, false)
					: new WgpuFormat("R16F", "r16float", 0, 2, true, true, true, true);
			case "RG8_SNORM":
				return useTier1
					? new WgpuFormat(n, "rg8snorm", 0, 2, true, true, false, false)
					: new WgpuFormat("RG16F", "rg16float", 0, 4, true, true, true, true);
			case "RGB8_SNORM":
			case "RGBA8_SNORM":
				return useTier1
					? new WgpuFormat("RGBA8_SNORM", "rgba8snorm", 0, 4, true, true, false, false)
					: new WgpuFormat("RGBA16F", "rgba16float", 0, 8, true, true, true, true);

			case "R16":
				return promote16To32
					? new WgpuFormat("R32F", "r32float", 0, 4, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("R16F", "r16float", 0, 2, true, true, true, true);
			case "RG16":
				return promote16To32
					? new WgpuFormat("RG32F", "rg32float", 0, 8, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("RG16F", "rg16float", 0, 4, true, true, true, true);
			case "RGB16":
			case "RGBA16":
				return promote16To32
					? new WgpuFormat("RGBA32F", "rgba32float", 0, 16, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("RGBA16F", "rgba16float", 0, 8, true, true, true, true);

			case "R16_SNORM":
				return promote16To32
					? new WgpuFormat("R32F", "r32float", 0, 4, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("R16F", "r16float", 0, 2, true, true, true, true);
			case "RG16_SNORM":
				return promote16To32
					? new WgpuFormat("RG32F", "rg32float", 0, 8, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("RG16F", "rg16float", 0, 4, true, true, true, true);
			case "RGB16_SNORM":
			case "RGBA16_SNORM":
				return promote16To32
					? new WgpuFormat("RGBA32F", "rgba32float", 0, 16, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("RGBA16F", "rgba16float", 0, 8, true, true, true, true);

			case "R16F":
				return new WgpuFormat(n, "r16float", 0, 2, true, true, true, true);
			case "RG16F":
				return new WgpuFormat(n, "rg16float", 0, 4, true, true, true, true);
			case "R32F":
				return this.hasFloat32Filterable
					? new WgpuFormat(n, "r32float", 0, 4, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("R16F", "r16float", 0, 2, true, true, true, true);
			case "RG32F":
				return this.hasFloat32Filterable
					? new WgpuFormat(n, "rg32float", 0, 8, true, this.hasFloat32Blendable, true, true)
					: new WgpuFormat("RG16F", "rg16float", 0, 4, true, true, true, true);
			case "RGB32F":
			case "RGBA32F":
				if (!this.hasFloat32Filterable || this.maxColorAttachmentBytesPerSample < 64) {
					return new WgpuFormat("RGBA16F", "rgba16float", 0, 8, true, true, true, true);
				}
				return new WgpuFormat("RGBA32F", "rgba32float", 0, 16, true, this.hasFloat32Blendable, true, true);
			default:
				// RGB16F, RGBA16F, unknown HDR formats
				return new WgpuFormat("RGBA16F", "rgba16float", 0, 8, true, true, true, true);
		}
	}

	private static final class Target {
		final int index;
		WgpuFormat format;
		int mainTex;
		int mainView;      // full mip chain (for sampling)
		int mainBaseView;  // mip 0 only (for render pass attachment)
		int altTex;
		int altView;
		int altBaseView;
		int width;
		int height;
		int mipLevels = 1;
		boolean mipmap;
		boolean nearest;
		boolean clear = true;
		boolean blendedWrite;
		boolean needsAlt = true;
		float[] clearColor = {0.0F, 0.0F, 0.0F, 0.0F};

		Target(final int index, final WgpuFormat format) {
			this.index = index;
			this.format = format;
		}
	}

	private static final class UniformField {
		final String name;
		final int offset;
		final int kind;
		final int byteSize;
		ShaderUniforms.Slot slot;
		ShaderUniforms.Slot shadowSlot;
		boolean perDraw;

		UniformField(final String name, final int offset, final int kind) {
			this.name = name;
			this.offset = offset;
			this.kind = kind;
			this.byteSize = kindByteSize(kind);
		}
	}

	private static final class SamplerSlot {
		final String name;
		final int texBinding;
		final int sampBinding;
		final int wgslKind; // SK_FLOAT, SK_SHADOW, SK_SINT, SK_UINT
		final String viewDim; // "2d", "3d", "cube", "2d-array"
		final boolean is2d;
		int semanticKind;   // K_COLOR, K_DEPTH, ...
		int semanticIndex;  // colortex idx, depth idx, custom tex view handle, etc.
		int customSamplerHandle;
		int initialView;
		boolean unfilterable;

		SamplerSlot(final String name, final int texBinding, final int sampBinding, final int wgslKind, final String viewDim) {
			this.name = name;
			this.texBinding = texBinding;
			this.sampBinding = sampBinding;
			this.wgslKind = wgslKind;
			this.viewDim = viewDim;
			this.is2d = "2d".equals(viewDim);
		}
	}

	private static final class BlockSlot {
		final String name;
		final int binding;
		final int blockKind; // BLK_PACK_UBO, BLK_GLOBALS, BLK_DYNAMIC_TRANSFORMS, BLK_CHUNK_SECTION, BLK_UNKNOWN
		boolean dynamicOffset;

		BlockSlot(final String name, final int binding, final int blockKind) {
			this.name = name;
			this.binding = binding;
			this.blockKind = blockKind;
		}
	}

	private static final class AttrSlot {
		final String name;
		final int location;
		final String type;

		AttrSlot(final String name, final int location, final String type) {
			this.name = name;
			this.location = location;
			this.type = type;
		}
	}

	private static final class OutputSlot {
		final String name;
		final int location;
		final int intKind; // 0=float, 1=sint, 2=uint

		OutputSlot(final String name, final int location, final int intKind) {
			this.name = name;
			this.location = location;
			this.intKind = intKind;
		}
	}

	private static final class CachedBindGroup {
		final int bgHandle;
		final int[] key;
		final int hash;
		int lastUsedFrame;

		CachedBindGroup(final int bgHandle, final int[] key, final int hash, final int frame) {
			this.bgHandle = bgHandle;
			this.key = key;
			this.hash = hash;
			this.lastUsedFrame = frame;
		}

		boolean matches(final int[] probe, final int len) {
			if (this.key.length != len) {
				return false;
			}
			for (int i = 0; i < len; i++) {
				if (this.key[i] != probe[i]) {
					return false;
				}
			}
			return true;
		}
	}

	private static final class PipelineVariant {
		volatile int pipeHandle; // 0 while compiling, >0 ready, -1 failed
		final int constVbSlot;   // -1 if no constant VBO needed

		PipelineVariant(final int constVbSlot) {
			this.constVbSlot = constVbSlot;
		}
	}

	private static final class WgpuPass {
		static final int SLICE_CACHE_CAP = 16;
		static final int BG_DIRECT_MASK = 127;

		String name;
		String cacheKey;
		boolean isFinal;
		boolean isWorldPass;
		boolean isShadow;
		boolean isDepthOnly;
		boolean terrainLayout;
		boolean marksScene;
		boolean hasCustomAlphaTest;
		boolean hasDiscard;
		int postStage;
		int outputLocMask;
		int postOrderIndex = -1;
		int[] drawBuffers = EMPTY_INTS;
		int[] compiledShadowDrawBuffers = EMPTY_INTS;
		float scaleX = 1.0F;
		float scaleY = 1.0F;
		int mipmapMask;
		PackExpression enabledExpr;
		int flipMask;
		int flipValue;

		boolean hasCustomBlend;
		boolean blendOff;
		String[] globalBlend;
		Map<Integer, String[]> perBufferBlend;

		String vsGlsl;
		String fsGlsl;
		String vertWgsl;
		String fragWgsl;
		String metaJson;
		int vertModHandle;
		int fragModHandle;
		int bglHandle;

		int uboSize;
		int alignedUboSize;
		UniformField[] fields = new UniformField[0];
		UniformField[] activeFields = new UniformField[0];
		UniformField[] perDrawFields = new UniformField[0];
		int[] lastPdVersions;
		int[] fieldVersions;
		ByteBuffer uboCacheBuf;
		long uboCacheAddr;
		boolean uboCacheShadow;
		ShaderUniforms slotsResolvedFor;
		int lastPackedFrame = -1;
		int lastPackedEpoch = -1;
		boolean lastPackedShadow;
		int lastPerDrawHash;
		int lastPackedOffset = -1;
		int frameBaseFrame = -1;
		int frameBaseEpoch = -1;
		boolean frameBaseShadow;
		int frameBaseOffset = -1;
		final int[] sliceCacheHashes = new int[SLICE_CACHE_CAP];
		final int[] sliceCacheOffsets = new int[SLICE_CACHE_CAP];
		int sliceCacheCount;
		int sliceCacheNext;
		int sliceCacheFrame = -1;
		int sliceCacheEpoch = -1;
		boolean sliceCacheShadow;

		BlockSlot[] blocks = new BlockSlot[0];
		BlockSlot[] dynamicBlocks = new BlockSlot[0];
		SamplerSlot[] samplers = new SamplerSlot[0];
		AttrSlot[] attributes = new AttrSlot[0];
		OutputSlot[] outputs = new OutputSlot[0];

		int primaryPipeHandle;
		int primaryConstVbSlot = -1;
		int afterPrepassPipeHandle;
		WgpuPass depthOnly;

		static final int VAR_CACHE_CAP = 24;
		final Map<String, PipelineVariant> variants = new HashMap<>();
		int varCacheCount;
		VanillaRoute[] varRoutes;
		int[] varColorCounts;
		String[][] varColorFmts;
		String[] varDepthFmts;
		String[] varDepthCompares;
		int[] varDepthBiases;
		float[] varDepthSlopes;
		int[] varFlags;
		PipelineVariant[] varResults;

		void ensureVariantCache() {
			if (this.varRoutes != null) {
				return;
			}
			this.varRoutes = new VanillaRoute[VAR_CACHE_CAP];
			this.varColorCounts = new int[VAR_CACHE_CAP];
			this.varColorFmts = new String[VAR_CACHE_CAP][8];
			this.varDepthFmts = new String[VAR_CACHE_CAP];
			this.varDepthCompares = new String[VAR_CACHE_CAP];
			this.varDepthBiases = new int[VAR_CACHE_CAP];
			this.varDepthSlopes = new float[VAR_CACHE_CAP];
			this.varFlags = new int[VAR_CACHE_CAP];
			this.varResults = new PipelineVariant[VAR_CACHE_CAP];
		}

		final List<CachedBindGroup> bgCache = new ArrayList<>(16);
		CachedBindGroup[] bgDirect;
		CachedBindGroup lastBg;
		int bgGen = -1;
		int bgCloseGen = -1;
	}

	private static final class WorldProgramGroup {
		PackPrograms.Program source;
		String fragment;
		final boolean terrainLayout;
		final boolean isShadow;
		final boolean marksScene;
		boolean submitted;
		WgpuPass pass;
		PendingJob pendingMain;
		PendingJob pendingDepthOnly;

		WorldProgramGroup(final PackPrograms.Program source, final String fragment,
			final boolean terrainLayout, final boolean isShadow, final boolean marksScene) {
			this.source = source;
			this.fragment = fragment;
			this.terrainLayout = terrainLayout;
			this.isShadow = isShadow;
			this.marksScene = marksScene;
		}
	}

	private static final class PendingJob {
		final String jobId;
		final String cacheKey;
		final WgpuPass pass;
		final PackPrograms.Program source;
		final boolean isWorld;
		final boolean terrainLayout;
		final boolean isShadow;
		final boolean isDepthOnly;
		final boolean precompilePrimary;
		boolean wantAfterPrepass;
		int state = JOB_QUEUED;
		int retryCount;
		int pendingPipelines;
		String cachedVertWgsl;
		String cachedFragWgsl;
		String cachedMetaJson;

		PendingJob(final String jobId, final String cacheKey, final WgpuPass pass, final PackPrograms.Program source,
			final boolean isWorld, final boolean terrainLayout, final boolean isShadow,
			final boolean isDepthOnly, final boolean precompilePrimary) {
			this.jobId = jobId;
			this.cacheKey = cacheKey;
			this.pass = pass;
			this.source = source;
			this.isWorld = isWorld;
			this.terrainLayout = terrainLayout;
			this.isShadow = isShadow;
			this.isDepthOnly = isDepthOnly;
			this.precompilePrimary = precompilePrimary;
		}
	}

	private static final class VanillaRoute {
		static final int ROLE_NONE = 0;
		static final int ROLE_SOLID = 1;
		static final int ROLE_CUTOUT = 2;
		static final int ROLE_TRANSLUCENT = 3;
		static final int ROLE_WORLD_GROUP = 4;

		final String role; // "solid_terrain", "cutout_terrain", "translucent_terrain", "gbuffers_*", or null (vanilla)
		final int roleKind;
		WorldProgramGroup cachedGroup;
		int cachedGroupGen = -1;
		final boolean terrain;
		final boolean opaqueTerrain;
		final boolean translucent;
		final boolean sky;
		final boolean celestial;
		final int renderStage;
		final float alphaTestRef;
		final boolean keepVanillaSampler;
		final boolean useDynTextureMat;
		final String layoutJson;
		final String layoutKey;
		final boolean hasInstanceLayout;
		final boolean blendEnabled;
		final String[] blendFactors;
		final String blendKey;
		final boolean cullEnabled;
		final boolean depthWrite;
		final String depthCompare;
		final int depthBias;
		final float depthSlope;
		final boolean valid; // false if vertex-less (e.g. clouds storage buffer)

		VanillaRoute(final String role, final boolean terrain, final boolean opaqueTerrain, final boolean translucent,
			final boolean sky, final int renderStage, final float alphaTestRef, final boolean keepVanillaSampler,
			final String layoutJson, final boolean blendEnabled, final boolean cullEnabled, final boolean valid) {
			this(role, terrain, opaqueTerrain, translucent, sky, false, renderStage, alphaTestRef, keepVanillaSampler,
				layoutJson, blendEnabled, null, cullEnabled, !sky, "greater-equal", 0, 0.0F, valid);
		}

		VanillaRoute(final String role, final boolean terrain, final boolean opaqueTerrain, final boolean translucent,
			final boolean sky, final boolean celestial, final int renderStage, final float alphaTestRef, final boolean keepVanillaSampler,
			final String layoutJson, final boolean blendEnabled, final String[] blendFactors, final boolean cullEnabled,
			final boolean depthWrite, final String depthCompare, final int depthBias, final float depthSlope, final boolean valid) {
			this(role, terrain, opaqueTerrain, translucent, sky, celestial, renderStage, alphaTestRef, keepVanillaSampler,
				false, layoutJson, blendEnabled, blendFactors, cullEnabled, depthWrite, depthCompare, depthBias, depthSlope, valid);
		}

		VanillaRoute(final String role, final boolean terrain, final boolean opaqueTerrain, final boolean translucent,
			final boolean sky, final boolean celestial, final int renderStage, final float alphaTestRef, final boolean keepVanillaSampler,
			final boolean useDynTextureMat, final String layoutJson, final boolean blendEnabled, final String[] blendFactors, final boolean cullEnabled,
			final boolean depthWrite, final String depthCompare, final int depthBias, final float depthSlope, final boolean valid) {
			this.role = role;
			if (role == null) {
				this.roleKind = ROLE_NONE;
			} else if ("solid_terrain".equals(role)) {
				this.roleKind = ROLE_SOLID;
			} else if ("cutout_terrain".equals(role)) {
				this.roleKind = ROLE_CUTOUT;
			} else if ("translucent_terrain".equals(role)) {
				this.roleKind = ROLE_TRANSLUCENT;
			} else {
				this.roleKind = ROLE_WORLD_GROUP;
			}
			this.terrain = terrain;
			this.opaqueTerrain = opaqueTerrain;
			this.translucent = translucent;
			this.sky = sky;
			this.celestial = celestial;
			this.renderStage = renderStage;
			this.alphaTestRef = alphaTestRef;
			this.keepVanillaSampler = keepVanillaSampler;
			this.useDynTextureMat = useDynTextureMat;
			this.layoutJson = layoutJson;
			this.layoutKey = layoutJson == null ? "" : Integer.toHexString(layoutJson.hashCode()) + ":" + layoutJson.length();
			this.hasInstanceLayout = layoutJson != null && layoutJson.contains("\"instance\"");
			this.blendEnabled = blendEnabled;
			this.blendFactors = blendFactors;
			this.blendKey = blendFactors != null && blendFactors.length == 4
				? blendFactors[0] + "/" + blendFactors[1] + "/" + blendFactors[2] + "/" + blendFactors[3]
				: (blendEnabled || translucent ? "alpha" : "none");
			this.cullEnabled = cullEnabled;
			this.depthWrite = depthWrite;
			this.depthCompare = depthCompare != null ? depthCompare : "greater-equal";
			this.depthBias = depthBias;
			this.depthSlope = depthSlope;
			this.valid = valid;
		}
	}

	private static final VanillaRoute VANILLA_PASSTHROUGH = new VanillaRoute(
		null, false, false, false, false, ShaderUniforms.STAGE_NONE, 0.0F, true, "", false, false, false);

	private final ShaderPack.Directives directives;
	private final boolean hasFloat32Filterable;
	private final boolean hasFloat32Blendable;
	private final boolean hasRg11b10Renderable;
	private final boolean hasTier1;
	private final int maxColorAttachments;
	private final int maxTextureDim;
	private final int minUniformAlign;
	private final int maxColorAttachmentBytesPerSample;

	public final List<String> log = new ArrayList<>();
	public boolean customShadowResolution;

	private final Target[] targets = new Target[ShaderPack.MAX_COLOR_TARGETS];
	private int depth0Tex;
	private int depth0View;
	private int depth1Tex;
	private int depth1View;
	private int shadowTex;
	private int shadowView;
	private int farDepthTex;
	private int farDepthView;
	private final int[] shadowColorTex = new int[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final int[] shadowColorView = new int[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final int[] shadowColorBaseView = new int[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final WgpuFormat[] shadowColorFmts = new WgpuFormat[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final int[] shadowColorMips = new int[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final boolean[] usedShadowColors = new boolean[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private int[] shadowDrawBuffers = EMPTY_INTS;
	private boolean hasAnyShadowColorTarget;
	private int shadowRes;
	private float shadowDist = 160.0F;

	// Static & custom textures
	private int whiteTex;
	private int whiteView;
	private int blackTex;
	private int blackView;
	private int flatNormalTex;
	private int flatNormalView;
	private int dummySintTex;
	private int dummySintView;
	private int dummyUintTex;
	private int dummyUintView;
	private int dummy3dTex;
	private int dummy3dView;
	private int dummyCubeTex;
	private int dummyCubeView;
	private int dummyArrayTex;
	private int dummyArrayView;
	private int noiseTex;
	private int noiseView;
	private int blockIdTex;
	private int blockIdView;
	private final List<Integer> customTexHandles = new ArrayList<>();
	private final List<Integer> customViewHandles = new ArrayList<>();
	private final Map<String, Integer> customViewBySampler = new HashMap<>();
	private final Map<Integer, Integer> customFlagsByView = new HashMap<>();

	// Samplers
	private int samplerLinear;
	private int samplerNearest;
	private int samplerRepeat;
	private int samplerRepeatNearest;
	private int samplerMip;
	private int samplerNearestMip;
	private int samplerShadowLinear;
	private int samplerShadowNearest;
	private int samplerAtlas;

	// Dynamic ring UBO (triple-buffered for inter-frame overlap + pooled overflow chunks to avoid mid-pass flushEncoder)
	private static final int RING_SLOTS = 3;
	private static final int MAX_RING_CHUNKS_PER_SLOT = 8;
	private final int[][] ringChainBufs = new int[RING_SLOTS][MAX_RING_CHUNKS_PER_SLOT];
	private int ringSlot;
	private int ringChunkIdx;
	private int ringBufHandle;
	private ByteBuffer ringCpuBuf;
	private long ringCpuAddr;
	private int ringOffset;
	private int ringFlushed;
	private int ringEpoch;
	private boolean ringOverflowed;
	private boolean ringOverflowWarned;
	private int constVbHandle;
	private int dummyUboHandle;

	// Inline helper shaders (copy & prepScene)
	private int helperVertMod;
	private int copyFragMod;
	private int copyBgl;
	private int copyPipe;
	private final List<CachedBindGroup> copyBgCache = new ArrayList<>(8);
	private int prepSceneFragMod;
	private int prepSceneBgl;
	private int prepScenePipe;
	private String prepScenePipeFmt;
	private final List<CachedBindGroup> prepSceneBgCache = new ArrayList<>(4);

	// Passes & world program groups
	private final List<WgpuPass> passes = new ArrayList<>();
	private final List<WorldProgramGroup> buildWorldGroups = new ArrayList<>();
	private final Map<PackPrograms.Program, WorldProgramGroup> worldGroupsByProgram = new IdentityHashMap<>();
	private final Map<String, WorldProgramGroup> worldGroupsByName = new HashMap<>();
	private WgpuPass terrainPass;
	private WgpuPass terrainSolidPass;
	private WgpuPass terrainCutoutPass;
	private WgpuPass waterPass;
	private WgpuPass shadowPass;
	private WgpuPass shadowSolidPass;
	private WgpuPass shadowCutoutPass;

	// Build state & WGSL worker coordination
	private PackPrograms buildPrograms;
	private boolean buildTerrainValid;
	private final List<Runnable> buildSteps = new ArrayList<>();
	private int buildNext;
	private final List<PendingJob> allJobs = new ArrayList<>();
	private final Map<String, PendingJob> jobsById = new HashMap<>();
	private final List<PendingJob> pendingTranslateQueue = new ArrayList<>();
	private int nextJobSeq;
	private int wgslState = WGSL_IDLE;
	private long wgslInitStartedMs;
	private boolean wgslWorkersUsed;
	private boolean ready;
	private boolean closed;
	private boolean broken;
	private Map<String, CachedPassSource> cachedPassSources;
	private boolean instancedTerrain;

	// Derivative hoist telemetry
	private int hoistLod0;
	private int hoistHoisted;
	private int hoistKept;
	private int currentPassMipmapMask;
	// -1 before buildFinish; bitmask of colortex targets actually mip-sampled by at least one active pass
	private int anyPassMipmapMask = -1;
	private ByteBuffer bgScratchBuf;
	private long bgScratchAddr;
	private int bgScratchCap;

	// Frame & target state
	private int width = -1;
	private int height = -1;
	private int resizeGen;
	private int frameSeq;
	private int sceneTarget;
	private boolean directScene;
	private boolean packedSceneTarget;
	private boolean hasPreparePasses;
	private boolean hasDeferredPasses;
	private boolean[] fullScreenWritten;
	private int translucentReadWriteMask;
	private final boolean[] flipped = new boolean[ShaderPack.MAX_COLOR_TARGETS];
	private final ShaderPack.StageWrites stageWrites = new ShaderPack.StageWrites();
	private int staleColorMainMask;
	private int staleColorAltMask;
	private int staleShadowColorMask;
	private int worldWrittenTargetsMask;
	private int hookStateVersion;

	// Per-frame world interception state
	private boolean worldFrame;
	private boolean worldRan;
	private boolean prepareRanThisFrame;
	private boolean sceneTargetPrepared;
	private boolean skyBasicRanThisFrame;
	private boolean midDeferred;
	private boolean depthSnapshotted;
	private boolean needsOpaqueDepth;
	private boolean needsDepth1;
	private boolean opaqueDepthValid;
	private boolean depth1AliasesDepth0;
	private boolean vanillaWorldDrewToMainColor;
	private boolean prepassMode;
	private boolean prepassDone;
	private boolean prepassLogged;
	private boolean lodDrawActive;
	private boolean lodGrainSampler;
	private boolean cloudDrawActive;
	private String cloudsSetting;
	private boolean cloudsDisabled;
	private int worldGroupsGen;
	private boolean shadowMode;
	private boolean shadowClearPending;
	private boolean shadowValid;
	private boolean shadowReuse;
	private int shadowAge;
	private int worldWidth;
	private int worldHeight;
	private int worldMainColorTex;
	private int worldMainColorView;
	private String worldMainColorFmt = "rgba8unorm";
	private int worldMainDepthTex;
	private int worldMainDepthView;
	private ShaderUniforms worldUniforms;

	// Physical pass deduplication state during active world pass
	private final int[] activeColorViews = new int[8];
	private int activeColorCount = -1;
	private int activeDepthView = -1;
	private int activePassW = -1;
	private int activePassH = -1;
	private boolean activePassIsPack;
	private final int[] scratchViews = new int[8];
	private final int[] scratchTexHandles = new int[8];
	private final String[] scratchFormats = new String[8];
	private int[] scratchBgKey = new int[96];
	private final int[] singleViewScratch = new int[1];
	private final String[] singleFmtScratch = new String[1];
	private final int[] clearPendingViews = new int[ShaderPack.MAX_COLOR_TARGETS * 2];
	private final int[] clearPendingW = new int[ShaderPack.MAX_COLOR_TARGETS * 2];
	private final int[] clearPendingH = new int[ShaderPack.MAX_COLOR_TARGETS * 2];
	private final int[] clearPendingBpp = new int[ShaderPack.MAX_COLOR_TARGETS * 2];
	private final float[] clearPendingRgba = new float[ShaderPack.MAX_COLOR_TARGETS * 2 * 4];
	private final boolean[] clearPendingDone = new boolean[ShaderPack.MAX_COLOR_TARGETS * 2];
	private final int[] clearBatchViews = new int[8];
	private final float[] clearBatchRgba = new float[8 * 4];

	// Cached vanilla pipeline routing
	private final Map<Object, VanillaRoute> vanillaRouteCache = new IdentityHashMap<>();

	public WebGpuShaderPackRuntime(final ShaderPack.Directives directives) {
		this.directives = directives;
		this.shadowDist = Math.max(16.0F, directives.constFloat("shadowDistance", 160.0F));
		this.hasFloat32Filterable = WebGpuPackBridge.hasFeature("float32-filterable");
		this.hasFloat32Blendable = WebGpuPackBridge.hasFeature("float32-blendable");
		this.hasRg11b10Renderable = WebGpuPackBridge.hasFeature("rg11b10ufloat-renderable");
		this.hasTier1 = WebGpuPackBridge.hasFeature("texture-formats-tier1");
		this.maxColorAttachments = Math.min(8, Math.max(4, WebGpuPackBridge.limit("maxColorAttachments", 8)));
		this.maxTextureDim = Math.max(2048, WebGpuPackBridge.limit("maxTextureDimension2D", 8192));
		this.minUniformAlign = Math.max(256, WebGpuPackBridge.limit("minUniformBufferOffsetAlignment", 256));
		this.maxColorAttachmentBytesPerSample = Math.max(32, WebGpuPackBridge.limit("maxColorAttachmentBytesPerSample", 32));
	}

	@Override
	public List<String> log() {
		return this.log;
	}

	@Override
	public void setCustomShadowResolution(final boolean custom) {
		this.customShadowResolution = custom;
	}

	@Override
	public void setCachedPassSources(final Map<String, CachedPassSource> sources) {
		this.cachedPassSources = sources;
	}

	@Override
	public Map<String, CachedPassSource> exportFinalPassSources() {
		Map<String, CachedPassSource> out = new LinkedHashMap<>();
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			exportPassWgsl(this.passes.get(i), out);
		}
		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (g.pass != null) {
				exportPassWgsl(g.pass, out);
				if (g.pass.depthOnly != null) {
					exportPassWgsl(g.pass.depthOnly, out);
				}
			}
		}
		return out;
	}

	private static void exportPassWgsl(final WgpuPass p, final Map<String, CachedPassSource> out) {
		if (p == null || p.cacheKey == null || p.vertWgsl == null || p.fragWgsl == null || p.metaJson == null) {
			return;
		}
		out.put(p.cacheKey, new CachedPassSource(
			null, null, p.hasCustomAlphaTest, p.marksScene,
			p.vertWgsl, p.fragWgsl, p.metaJson));
	}

	@Override
	public boolean broken() {
		return this.broken;
	}

	@Override
	public boolean hasWorldProgram() {
		return this.terrainPass != null && !this.broken;
	}

	@Override
	public boolean hasShadowPass() {
		return this.shadowPass != null && this.terrainPass != null && !this.broken;
	}

	@Override
	public boolean isShadowMode() {
		return this.shadowMode;
	}

	@Override
	public int shadowResolution() {
		return this.shadowRes;
	}

	@Override
	public float shadowDistance() {
		return this.shadowDist;
	}

	@Override
	public boolean isCurrentWorldProgramMultiDrawReady() {
		// WebGPU uses ChunkSectionsToRender.DrawIndirect + G.replayMultiDraw(), never WebGL2 ANGLE_multi_draw
		return false;
	}

	@Override
	public void onPipelineBound(final Object pipeline) {
		// WebGL2-only hook; WebGPU intercepts via WebGpuPackBridge.WorldHook.overridePipelineHandle
	}

	private boolean initSharedResources(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags) {
		if (!WebGpuPackBridge.isLive()) {
			this.log.add("WebGPU backend is not live");
			return false;
		}
		this.buildPrograms = programs;
		this.instancedTerrain = programs.webgpuInstancedTerrain;
		this.cloudsSetting = programs != null && programs.directives != null ? programs.directives.clouds : null;
		this.cloudsDisabled = programs != null && programs.cloudsDisabled;

		this.ringCpuBuf = MemoryUtil.memAlloc(RING_BYTES);
		this.ringCpuAddr = MemoryUtil.memAddress(this.ringCpuBuf);
		MemoryUtil.memSet(this.ringCpuAddr, 0, RING_BYTES);
		for (int i = 0; i < RING_SLOTS; i++) {
			this.ringChainBufs[i][0] = WebGpuPackBridge.createBuffer(RING_BYTES, BUF_UNIFORM | BUF_COPY_DST, "shaderpack-ubo-ring-" + i);
		}
		this.ringSlot = 0;
		this.ringChunkIdx = 0;
		this.ringBufHandle = this.ringChainBufs[0][0];
		this.dummyUboHandle = WebGpuPackBridge.createBuffer(256, BUF_UNIFORM | BUF_COPY_DST, "shaderpack-dummy-ubo");
		WebGpuPackBridge.writeBufferMem(this.dummyUboHandle, 0, this.ringCpuAddr, 256);

		// Shared 64-byte stepMode="instance" constant VBO for missing vertex attributes:
		//  0..15 : float4(0, 0, 0, 0)     -> zero Position / UV0 / mc_Entity / mc_midTexCoord / ChunkPosition
		// 16..31 : float4(1, 0, 0, 1)     -> at_tangent (float32x4), ChunkVisibility (float32 = 1.0)
		// 32..43 : float3(0, 1, 0)        -> iris_Normal (float32x3)
		// 44..47 : ubyte4(255,255,255,255)-> iris_Color (unorm8x4 -> vec4(1))
		// 48..51 : short2(240, 240)       -> iris_UV2i (sint16x2)
		// 52..55 : float(1.0)             -> pad / scalar one
		// 56..63 : float2(240, 240)       -> iris_UV2 (float32x2)
		ByteBuffer cvb = MemoryUtil.memAlloc(CONST_VB_BYTES);
		try {
			long a = MemoryUtil.memAddress(cvb);
			MemoryUtil.memSet(a, 0, CONST_VB_BYTES);
			MemoryUtil.memPutFloat(a + 16L, 1.0F);
			MemoryUtil.memPutFloat(a + 28L, 1.0F);
			MemoryUtil.memPutFloat(a + 36L, 1.0F);
			MemoryUtil.memPutByte(a + 44L, (byte) 255);
			MemoryUtil.memPutByte(a + 45L, (byte) 255);
			MemoryUtil.memPutByte(a + 46L, (byte) 255);
			MemoryUtil.memPutByte(a + 47L, (byte) 255);
			MemoryUtil.memPutShort(a + 48L, (short) 240);
			MemoryUtil.memPutShort(a + 50L, (short) 240);
			MemoryUtil.memPutFloat(a + 52L, 1.0F);
			MemoryUtil.memPutFloat(a + 56L, 240.0F);
			MemoryUtil.memPutFloat(a + 60L, 240.0F);
			this.constVbHandle = WebGpuPackBridge.createBuffer(CONST_VB_BYTES, BUF_VERTEX | BUF_COPY_DST, "shaderpack-const-vb");
			WebGpuPackBridge.writeBufferMem(this.constVbHandle, 0, a, CONST_VB_BYTES);
		} finally {
			MemoryUtil.memFree(cvb);
		}

		this.samplerLinear = WebGpuPackBridge.createSampler(true, false, false, false);
		this.samplerNearest = WebGpuPackBridge.createSampler(false, false, false, false);
		this.samplerRepeat = WebGpuPackBridge.createSampler(true, true, false, false);
		this.samplerRepeatNearest = WebGpuPackBridge.createSampler(false, true, false, false);
		this.samplerMip = WebGpuPackBridge.createSampler(true, false, false, true);
		this.samplerNearestMip = WebGpuPackBridge.createSampler(false, false, false, true);
		this.samplerShadowLinear = WebGpuPackBridge.createSampler(true, false, true, false);
		this.samplerShadowNearest = WebGpuPackBridge.createSampler(false, false, true, false);
		this.samplerAtlas = WebGpuPackBridge.createSampler(false, false, false, true);

		int[] white = createSolidRgbaTexture((byte) 255, (byte) 255, (byte) 255, (byte) 255, "sp-white");
		this.whiteTex = white[0];
		this.whiteView = white[1];
		int[] black = createSolidRgbaTexture((byte) 0, (byte) 0, (byte) 0, (byte) 0, "sp-black");
		this.blackTex = black[0];
		this.blackView = black[1];
		int[] flatN = createSolidRgbaTexture((byte) 128, (byte) 128, (byte) 255, (byte) 255, "sp-flat-normal");
		this.flatNormalTex = flatN[0];
		this.flatNormalView = flatN[1];

		this.dummySintTex = WebGpuPackBridge.createTexture(1, 1, 1, 1, "rgba8sint", TEX_BINDING | TEX_COPY_DST, "2d", "sp-dummy-sint");
		this.dummySintView = WebGpuPackBridge.createTextureView(this.dummySintTex, "2d", "all", 0, 1);
		this.dummyUintTex = WebGpuPackBridge.createTexture(1, 1, 1, 1, "rgba8uint", TEX_BINDING | TEX_COPY_DST, "2d", "sp-dummy-uint");
		this.dummyUintView = WebGpuPackBridge.createTextureView(this.dummyUintTex, "2d", "all", 0, 1);

		// 1x1 far-depth placeholder cleared to 1.0 so unbound shadow reads unshadowed
		this.farDepthTex = WebGpuPackBridge.createTexture(1, 1, 1, 1, "depth32float", TEX_BINDING | TEX_RENDER | TEX_COPY_DST, "2d", "sp-far-depth");
		this.farDepthView = WebGpuPackBridge.createTextureView(this.farDepthTex, "2d", "depth-only", 0, 1);
		this.clearDepthTarget(this.farDepthView, 1.0F);
		this.shadowTex = this.farDepthTex;
		this.shadowView = this.farDepthView;

		this.initNoiseAndCustomTextures(customTextureImages, customTextureFlags);

		float[] ids = ShaderBlockIds.table;
		int rows = Math.max(1, (ids.length + 255) / 256);
		byte[] idBytes = new byte[256 * rows * 4];
		for (int i = 0; i < ids.length; i++) {
			int v = Math.max(0, (int) ids[i]);
			idBytes[i * 4] = (byte) v;
			idBytes[i * 4 + 1] = (byte) (v >> 8);
			idBytes[i * 4 + 2] = (byte) (v >> 16);
			idBytes[i * 4 + 3] = (byte) 255;
		}
		int[] blockId = uploadRgbaTexture(256, rows, idBytes, "sp-block-ids");
		this.blockIdTex = blockId[0];
		this.blockIdView = blockId[1];

		this.sceneTarget = programs.sceneTarget;
		Target st = this.target(this.sceneTarget);
		this.target(0);
		this.initHelperShaders(st.format.wgpu);

		this.packedSceneTarget = ShaderPackRuntime.fixedPointRange(this.directives.formats[this.sceneTarget]) != null;
		boolean terrainValid = programs.terrain != null && programs.terrain.errors.isEmpty() && programs.terrain.drawBuffers != null;
		this.buildTerrainValid = terrainValid;
		this.directScene = terrainValid
			&& (st.format.isHighPrecision || this.packedSceneTarget)
			&& containsTarget(programs.terrain.drawBuffers, this.sceneTarget)
			&& programs.terrain.drawBuffers.length < this.maxColorAttachments;

		this.buildSteps.clear();
		this.buildNext = 0;
		this.allJobs.clear();
		this.jobsById.clear();
		this.pendingTranslateQueue.clear();
		this.buildWorldGroups.clear();
		this.worldGroupsByProgram.clear();
		this.worldGroupsByName.clear();
		this.worldGroupsGen++;
		return true;
	}

	private void initHelperShaders(final String sceneFormat) {
		this.helperVertMod = WebGpuPackBridge.createShaderModule(FULLSCREEN_HELPER_VERT_WGSL, "sp-helper-vs");
		this.copyFragMod = WebGpuPackBridge.createShaderModule(COPY_FRAG_WGSL, "sp-copy-fs");
		this.copyBgl = WebGpuPackBridge.createBindGroupLayout(
			"[{\"binding\":0,\"visibility\":2,\"texture\":{\"sampleType\":\"unfilterable-float\",\"viewDimension\":\"2d\"}}]");
		String copyDesc = "{\"label\":\"sp-copy\",\"buffers\":[],\"topology\":\"triangle-list\",\"cull\":\"none\","
			+ "\"targets\":[{\"format\":\"rgba8unorm\",\"writeMask\":15}]}";
		WebGpuPackBridge.createPipelineAsync(copyDesc, this.helperVertMod, this.copyFragMod, this.copyBgl, pipe -> {
			if (this.closed) {
				destroySafe(pipe);
				return;
			}
			this.copyPipe = pipe;
		}, err -> this.log.add("sp-copy pipeline failed: " + err));

		this.prepSceneFragMod = WebGpuPackBridge.createShaderModule(PREP_SCENE_FRAG_WGSL, "sp-prep-scene-fs");
		this.prepSceneBgl = WebGpuPackBridge.createBindGroupLayout(
			"[{\"binding\":0,\"visibility\":2,\"buffer\":{\"type\":\"uniform\",\"hasDynamicOffset\":true}},"
				+ "{\"binding\":1,\"visibility\":2,\"texture\":{\"sampleType\":\"unfilterable-float\",\"viewDimension\":\"2d\"}},"
				+ "{\"binding\":2,\"visibility\":2,\"texture\":{\"sampleType\":\"unfilterable-float\",\"viewDimension\":\"2d\"}}]");
		this.ensurePrepScenePipeline(sceneFormat);
	}

	private void ensurePrepScenePipeline(final String targetFmt) {
		if (targetFmt == null || targetFmt.equals(this.prepScenePipeFmt) || formatIntKind(targetFmt) != 0) {
			return;
		}
		this.prepScenePipeFmt = targetFmt;
		if (this.prepScenePipe != 0) {
			destroySafe(this.prepScenePipe);
			this.prepScenePipe = 0;
		}
		String desc = "{\"label\":\"sp-prep-scene\",\"buffers\":[],\"topology\":\"triangle-list\",\"cull\":\"none\","
			+ "\"targets\":[{\"format\":\"" + targetFmt + "\",\"writeMask\":15}]}";
		WebGpuPackBridge.createPipelineAsync(desc, this.helperVertMod, this.prepSceneFragMod, this.prepSceneBgl, pipe -> {
			if (this.closed || !targetFmt.equals(this.prepScenePipeFmt)) {
				destroySafe(pipe);
				return;
			}
			this.prepScenePipe = pipe;
		}, err -> this.log.add("sp-prep-scene pipeline failed: " + err));
	}

	private void initNoiseAndCustomTextures(final Map<String, byte[]> images, final Map<String, Integer> flagsMap) {
		byte[] noisePng = images == null ? null : images.get("noisetex");
		int noiseFlags = flagsMap != null ? flagsMap.getOrDefault("noisetex", ShaderPackRuntime.CUSTOM_FLAG_BLUR)
			: ShaderPackRuntime.CUSTOM_FLAG_BLUR;
		int[] noisePair = noisePng != null ? decodeAndUploadPng(noisePng, "sp-noise") : null;
		if (noisePair != null) {
			this.noiseTex = noisePair[0];
			this.noiseView = noisePair[1];
			this.customFlagsByView.put(this.noiseView, noiseFlags);
		} else {
			int size = Math.max(1, Math.min((int) this.directives.constFloat("noiseTextureResolution", 256.0F), 2048));
			Random random = new Random(0L);
			byte[] data = new byte[size * size * 4];
			for (int i = 0; i < size * size; i++) {
				int v = random.nextInt();
				data[i * 4] = (byte) (v >> 16);
				data[i * 4 + 1] = (byte) (v >> 8);
				data[i * 4 + 2] = (byte) v;
				data[i * 4 + 3] = (byte) 255;
			}
			int[] gen = uploadRgbaTexture(size, size, data, "sp-noise-gen");
			this.noiseTex = gen[0];
			this.noiseView = gen[1];
			this.customFlagsByView.put(this.noiseView, ShaderPackRuntime.CUSTOM_FLAG_BLUR);
		}

		if (images != null) {
			for (Map.Entry<String, byte[]> e : images.entrySet()) {
				if ("noisetex".equals(e.getKey()) || e.getValue() == null) {
					continue;
				}
				int flags = flagsMap != null ? flagsMap.getOrDefault(e.getKey(), ShaderPackRuntime.CUSTOM_FLAG_BLUR)
					: ShaderPackRuntime.CUSTOM_FLAG_BLUR;
				int[] uploaded = decodeAndUploadPng(e.getValue(), "sp-custom-" + e.getKey());
				if (uploaded != null) {
					this.customTexHandles.add(uploaded[0]);
					this.customViewHandles.add(uploaded[1]);
					this.customViewBySampler.put(e.getKey(), uploaded[1]);
					this.customFlagsByView.put(uploaded[1], flags);
				}
			}
		}
	}

	private static int[] decodeAndUploadPng(final byte[] png, final String label) {
		try (NativeImage image = NativeImage.read(png)) {
			int w = image.getWidth();
			int h = image.getHeight();
			int[] abgr = image.getPixelsABGR();
			byte[] rgba = new byte[w * h * 4];
			for (int i = 0; i < abgr.length; i++) {
				int p = abgr[i];
				rgba[i * 4] = (byte) p;
				rgba[i * 4 + 1] = (byte) (p >> 8);
				rgba[i * 4 + 2] = (byte) (p >> 16);
				rgba[i * 4 + 3] = (byte) (p >>> 24);
			}
			return uploadRgbaTexture(w, h, rgba, label);
		} catch (Throwable e) {
			System.out.println("[shaderpack-wgpu] could not decode custom texture " + label + ": " + e);
			return null;
		}
	}

	private static int[] createSolidRgbaTexture(final byte r, final byte g, final byte b, final byte a, final String label) {
		return uploadRgbaTexture(1, 1, new byte[] {r, g, b, a}, label);
	}

	private static int[] uploadRgbaTexture(final int w, final int h, final byte[] rgba, final String label) {
		int tex = WebGpuPackBridge.createTexture(w, h, 1, 1, "rgba8unorm", TEX_BINDING | TEX_COPY_DST, "2d", label);
		int view = WebGpuPackBridge.createTextureView(tex, "2d", "all", 0, 1);
		ByteBuffer staging = MemoryUtil.memAlloc(rgba.length);
		try {
			long addr = MemoryUtil.memAddress(staging);
			MemoryUtil.copyIn(rgba, 0, addr, rgba.length);
			WebGpuPackBridge.writeTextureMem(tex, addr, w, h, w * 4);
		} finally {
			MemoryUtil.memFree(staging);
		}
		return new int[] {tex, view};
	}

	@Override
	public boolean buildBeginStreaming(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags) {
		return this.initSharedResources(programs, customTextureImages, customTextureFlags);
	}

	@Override
	public boolean buildBegin(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags) {
		if (!this.initSharedResources(programs, customTextureImages, customTextureFlags)) {
			return false;
		}

		if (this.buildTerrainValid) {
			this.registerWorldProgram("gbuffers_terrain", programs.terrain, true, false);
			this.registerWorldProgram("gbuffers_terrain_solid", programs.worldProgram("gbuffers_terrain_solid"), true, false);
			this.registerWorldProgram("gbuffers_terrain_cutout", programs.worldProgram("gbuffers_terrain_cutout"), true, false);
			this.registerWorldProgram("gbuffers_water", programs.water != null ? programs.water : programs.worldProgram("gbuffers_water"), true, false);

			this.registerWorldProgram("shadow", programs.shadow, true, true);
			this.registerWorldProgram("shadow_solid", programs.worldProgram("shadow_solid"), true, true);
			this.registerWorldProgram("shadow_cutout", programs.worldProgram("shadow_cutout"), true, true);

			this.registerWorldProgram("gbuffers_entities", programs.entities, false, false);
			String[] extraEntityNames = {
				"gbuffers_entities_translucent", "gbuffers_entities_glowing", "gbuffers_spidereyes",
				"gbuffers_armor_glint", "gbuffers_block", "gbuffers_beaconbeam",
				"gbuffers_particles", "gbuffers_weather", "gbuffers_clouds",
				"gbuffers_skybasic", "gbuffers_skytextured"
			};
			for (String req : extraEntityNames) {
				PackPrograms.Program wp = programs.worldProgram(req);
				if (wp != null && wp != programs.terrain) {
					this.registerWorldProgram(req, wp, false, false);
				}
			}
		}

		for (WorldProgramGroup g : this.buildWorldGroups) {
			final WorldProgramGroup grp = g;
			this.buildSteps.add(() -> {
				if (!grp.submitted) {
					grp.submitted = true;
					this.submitWorldGroup(grp);
				}
			});
		}

		for (PackPrograms.Program p : programs.programs) {
			final PackPrograms.Program prog = p;
			this.buildSteps.add(() -> this.submitPostProgram(prog));
		}
		return true;
	}

	@Override
	public void submitBuiltEntry(final PackPrograms.BuiltEntry entry) {
		if (entry == null || entry.program == null) {
			return;
		}
		if (entry.worldRole != null) {
			if (!this.buildTerrainValid || !SUPPORTED_WORLD_ROLES.contains(entry.worldRole)) {
				return;
			}
			if (!entry.terrainLayout && this.buildPrograms != null && entry.program == this.buildPrograms.terrain) {
				return;
			}
			this.registerWorldProgram(entry.worldRole, entry.program, entry.terrainLayout, entry.isShadow);
			WorldProgramGroup g = this.worldGroupsByName.get(entry.worldRole);
			if (g != null && !g.submitted) {
				g.submitted = true;
				this.submitWorldGroup(g);
			}
			return;
		}
		this.submitPostProgram(entry.program);
	}

	@Override
	public void submitRemainingPrelinkLayouts() {
		if (!this.buildTerrainValid) {
			return;
		}
		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (!g.submitted) {
				g.submitted = true;
				this.submitWorldGroup(g);
			}
		}
	}

	@Override
	public boolean buildStep() {
		if (this.buildNext >= this.buildSteps.size()) {
			return false;
		}
		this.buildSteps.get(this.buildNext++).run();
		return this.buildNext < this.buildSteps.size();
	}

	@Override
	public int buildStepsDone() {
		return this.buildNext;
	}

	@Override
	public int buildStepsTotal() {
		return this.buildSteps.size();
	}

	@Override
	public int linksStarted() {
		int total = this.allJobs.size();
		return (this.wgslState == WGSL_LOADING && total == 0) ? 1 : total;
	}

	@Override
	public int linksDone() {
		// Timeout safety guard if window.__mcwgsl.ensureReady never settles
		if (this.wgslState == WGSL_LOADING && System.currentTimeMillis() - this.wgslInitStartedMs > WGSL_INIT_TIMEOUT_MS) {
			this.onWgslInitError("window.__mcwgsl initialization timed out after " + WGSL_INIT_TIMEOUT_MS + " ms");
		}
		if (this.wgslState == WGSL_READY && !this.pendingTranslateQueue.isEmpty()) {
			this.flushPendingTranslations();
		}
		int done = 0;
		for (int i = 0, n = this.allJobs.size(); i < n; i++) {
			int st = this.allJobs.get(i).state;
			if (st == JOB_DONE || st == JOB_FAILED) {
				done++;
			}
		}
		return done;
	}

	@Override
	public boolean repairStep() {
		// GlslFixer retries run automatically in-flight during Naga callbacks
		return false;
	}

	@Override
	public int warmupDone() {
		return 0;
	}

	@Override
	public int warmupTotal() {
		// Dawn compiles pipelines in parallel via createPipelineAsync; zero warmup draws needed
		return 0;
	}

	@Override
	public boolean warmupStep() {
		return false;
	}

	private void registerWorldProgram(final String logicalName, final PackPrograms.Program prog,
		final boolean terrainLayout, final boolean isShadow) {
		if (prog == null || !prog.errors.isEmpty()) {
			return;
		}
		WorldProgramGroup existing = this.worldGroupsByProgram.get(prog);
		if (existing != null) {
			this.worldGroupsByName.put(logicalName, existing);
			return;
		}
		String fs = prog.fragment;
		boolean marks = false;
		if (!isShadow && this.directScene && prog.drawBuffers != null
			&& containsTarget(prog.drawBuffers, this.sceneTarget)
			&& prog.drawBuffers.length < this.maxColorAttachments) {
			String markedFs = markScene(fs, prog.drawBuffers.length);
			if (markedFs != fs) {
				fs = markedFs;
				marks = true;
			}
		}
		WorldProgramGroup g = new WorldProgramGroup(prog, fs, terrainLayout, isShadow, marks);
		this.worldGroupsByProgram.put(prog, g);
		this.worldGroupsByName.put(logicalName, g);
		this.buildWorldGroups.add(g);
	}

	private void submitWorldGroup(final WorldProgramGroup g) {
		PackPrograms.Program prog = g.source;
		int[] db = g.isShadow ? shadowProgramDrawBuffers(prog) : (prog.drawBuffers == null ? EMPTY_INTS : prog.drawBuffers);
		String cacheKey = (g.terrainLayout ? "WGSL:WT:" : "WGSL:WE:") + prog.name;

		WgpuPass pass = new WgpuPass();
		pass.name = prog.name;
		pass.cacheKey = cacheKey;
		pass.isWorldPass = true;
		pass.isShadow = g.isShadow;
		pass.terrainLayout = g.terrainLayout;
		pass.marksScene = g.marksScene;
		pass.drawBuffers = db;
		pass.mipmapMask = prog.mipmapMask;
		parseBlendDirectives(pass, prog.blend, prog.bufferBlends);
		if (!g.isShadow) {
			for (int idx : db) {
				if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) {
					this.target(idx);
				}
			}
		}

		PendingJob job = new PendingJob("j" + (++this.nextJobSeq) + ":" + prog.name, cacheKey, pass, prog,
			true, g.terrainLayout, g.isShadow, false, g.terrainLayout);
		boolean wantDepthPrepass = this.wantsDepthPrepass(g);
		job.wantAfterPrepass = wantDepthPrepass;

		if (this.tryAttachCachedWgsl(job, g.marksScene)) {
			g.pendingMain = job;
			this.allJobs.add(job);
			this.jobsById.put(job.jobId, job);
			this.startCachedCompilation(job);
		} else {
			String vs = g.terrainLayout ? this.prepareTerrainVertexGlsl(prog.vertex) : prog.vertex;
			boolean applyAlpha = g.isShadow || !prog.name.equals("gbuffers_water") || prog.alphaTest != null;
			String fs = this.prepareFragmentGlsl(prog.name, g.fragment, db, prog.outputs, prog.outputTypes,
				prog.mipmapMask, applyAlpha, prog.alphaTest, g.isShadow, pass);
			if (adjustVertexClipSpace) {
				vs = appendWebGpuClipSpace(vs);
			}
			pass.vsGlsl = vs;
			pass.fsGlsl = fs;
			g.pendingMain = job;
			this.enqueueTranslation(job);
		}

		// Depth pre-pass variant for heavy opaque terrain fragment shaders
		if (wantDepthPrepass) {
			String depthCacheKey = "WGSL:WD:" + prog.name;
			WgpuPass depthPass = new WgpuPass();
			depthPass.name = prog.name;
			depthPass.cacheKey = depthCacheKey;
			depthPass.isWorldPass = true;
			depthPass.isDepthOnly = true;
			depthPass.terrainLayout = true;
			depthPass.drawBuffers = EMPTY_INTS;
			depthPass.hasCustomAlphaTest = pass.hasCustomAlphaTest;
			depthPass.mipmapMask = prog.mipmapMask;

			PendingJob depthJob = new PendingJob("j" + (++this.nextJobSeq) + ":" + prog.name + "#depth",
				depthCacheKey, depthPass, prog, true, true, false, true, true);
			if (this.tryAttachCachedWgsl(depthJob, false)) {
				g.pendingDepthOnly = depthJob;
				this.allJobs.add(depthJob);
				this.jobsById.put(depthJob.jobId, depthJob);
				this.startCachedCompilation(depthJob);
			} else {
				depthPass.vsGlsl = pass.vsGlsl != null ? pass.vsGlsl
					: (adjustVertexClipSpace ? appendWebGpuClipSpace(this.prepareTerrainVertexGlsl(prog.vertex))
						: this.prepareTerrainVertexGlsl(prog.vertex));
				String baseFs = pass.fsGlsl != null ? pass.fsGlsl
					: this.prepareFragmentGlsl(prog.name, g.fragment, db, prog.outputs, prog.outputTypes,
						prog.mipmapMask, true, prog.alphaTest, false, depthPass);
				depthPass.fsGlsl = ShaderPackRuntime.depthOnlyFragment(baseFs);
				g.pendingDepthOnly = depthJob;
				this.enqueueTranslation(depthJob);
			}
		}
	}

	private void submitPostProgram(final PackPrograms.Program p) {
		if (p == null) {
			return;
		}
		if (!p.errors.isEmpty()) {
			this.log.add(p.name + ": " + p.errors.get(0));
			return;
		}
		int[] db = p.drawBuffers == null ? EMPTY_INTS : p.drawBuffers;
		boolean isFinal = "final".equals(p.name);
		if (!isFinal) {
			for (int idx : db) {
				if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) {
					this.target(idx);
				}
			}
		}

		String cacheKey = "WGSL:P:" + p.postOrderIndex + ":" + p.name;
		WgpuPass pass = new WgpuPass();
		pass.name = p.name;
		pass.cacheKey = cacheKey;
		pass.isFinal = isFinal;
		pass.postOrderIndex = p.postOrderIndex;
		pass.drawBuffers = db;
		int fMask = 0;
		int fVal = 0;
		for (Map.Entry<Integer, Boolean> fe : p.flips.entrySet()) {
			int idx = fe.getKey();
			if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) {
				int bit = 1 << idx;
				fMask |= bit;
				if (Boolean.TRUE.equals(fe.getValue())) {
					fVal |= bit;
				}
			}
		}
		pass.flipMask = fMask;
		pass.flipValue = fVal;
		pass.scaleX = p.scaleX > 0.0F && p.scaleX <= 1.0F ? p.scaleX : (p.scale > 0.0F && p.scale <= 1.0F ? p.scale : 1.0F);
		pass.scaleY = p.scaleY > 0.0F && p.scaleY <= 1.0F ? p.scaleY : (p.scale > 0.0F && p.scale <= 1.0F ? p.scale : 1.0F);
		pass.enabledExpr = p.enabledExpr;
		pass.mipmapMask = p.mipmapMask;
		parseBlendDirectives(pass, p.blend, p.bufferBlends);

		PendingJob job = new PendingJob("j" + (++this.nextJobSeq) + ":" + p.name, cacheKey, pass, p,
			false, false, false, false, true);
		if (this.tryAttachCachedWgsl(job, false)) {
			this.allJobs.add(job);
			this.jobsById.put(job.jobId, job);
			this.startCachedCompilation(job);
		} else {
			String vs = prepareFullscreenVertexGlsl(p.vertex, isFinal);
			if (adjustVertexClipSpace) {
				vs = appendWebGpuClipSpace(vs);
			}
			String fs = this.prepareFragmentGlsl(p.name, p.fragment, db, p.outputs, p.outputTypes,
				p.mipmapMask, false, null, false, pass);
			pass.vsGlsl = vs;
			pass.fsGlsl = fs;
			this.enqueueTranslation(job);
		}
	}

	private boolean tryAttachCachedWgsl(final PendingJob job, final boolean expectMarksScene) {
		if (this.cachedPassSources == null) {
			return false;
		}
		CachedPassSource cached = this.cachedPassSources.get(job.cacheKey);
		if (cached == null || cached.marksScene != expectMarksScene) {
			return false;
		}
		if (cached.vertWgsl != null && cached.fragWgsl != null && cached.metaJson != null) {
			job.cachedVertWgsl = cached.vertWgsl;
			job.cachedFragWgsl = cached.fragWgsl;
			job.cachedMetaJson = cached.metaJson;
			job.pass.hasCustomAlphaTest = cached.hasCustomAlphaTest;
			return true;
		}
		if (cached.vertex == null || cached.fragment == null || !cached.vertex.startsWith(WGSL_CACHE_PREFIX)) {
			return false;
		}
		int sep = cached.vertex.indexOf(WGSL_CACHE_VERT_SEP, WGSL_CACHE_PREFIX.length());
		if (sep < 0) {
			return false;
		}
		job.cachedMetaJson = cached.vertex.substring(WGSL_CACHE_PREFIX.length(), sep);
		job.cachedVertWgsl = cached.vertex.substring(sep + WGSL_CACHE_VERT_SEP.length());
		job.cachedFragWgsl = cached.fragment;
		job.pass.hasCustomAlphaTest = cached.hasCustomAlphaTest;
		return true;
	}

	private void startCachedCompilation(final PendingJob job) {
		try {
			JsonObject meta = JsonParser.parseString(job.cachedMetaJson).getAsJsonObject();
			this.applyReflectionAndCompile(job, job.cachedVertWgsl, job.cachedFragWgsl, meta, job.cachedMetaJson);
		} catch (Throwable e) {
			this.log.add(job.pass.name + ": cached WGSL corrupt (" + e.getMessage() + ")");
			job.state = JOB_FAILED;
		}
	}

	private void enqueueTranslation(final PendingJob job) {
		this.allJobs.add(job);
		this.jobsById.put(job.jobId, job);
		if (this.wgslState == WGSL_FAILED) {
			job.state = JOB_FAILED;
			return;
		}
		this.pendingTranslateQueue.add(job);
		if (this.wgslState == WGSL_IDLE) {
			this.startWgslWorkers();
		} else if (this.wgslState == WGSL_READY) {
			this.flushPendingTranslations();
		}
	}

	private void startWgslWorkers() {
		this.wgslState = WGSL_LOADING;
		this.wgslInitStartedMs = System.currentTimeMillis();
		this.wgslWorkersUsed = true;
		wgslEnsureReady(() -> {
			if (this.closed) {
				wgslReleaseWorkers();
				return;
			}
			this.wgslState = WGSL_READY;
			this.flushPendingTranslations();
		}, this::onWgslInitError);
	}

	private void onWgslInitError(final String error) {
		if (this.closed || this.wgslState == WGSL_FAILED) {
			return;
		}
		this.wgslState = WGSL_FAILED;
		this.log.add("WGSL compiler init failed: " + error);
		for (int i = 0, n = this.pendingTranslateQueue.size(); i < n; i++) {
			this.pendingTranslateQueue.get(i).state = JOB_FAILED;
		}
		this.pendingTranslateQueue.clear();
	}

	private void flushPendingTranslations() {
		if (this.closed || this.wgslState != WGSL_READY) {
			return;
		}
		int n = this.pendingTranslateQueue.size();
		if (n == 0) {
			return;
		}
		List<PendingJob> batch = new ArrayList<>(this.pendingTranslateQueue);
		this.pendingTranslateQueue.clear();
		for (int i = 0; i < batch.size(); i++) {
			this.dispatchTranslation(batch.get(i));
		}
	}

	private void dispatchTranslation(final PendingJob job) {
		if (this.closed) {
			job.state = JOB_FAILED;
			return;
		}
		job.state = JOB_TRANSLATING;
		wgslTranslateProgram(job.jobId, job.pass.vsGlsl, job.pass.fsGlsl, this::onWgslTranslateResult);
	}

	private void onWgslTranslateResult(final String id, final String jsonText) {
		if (this.closed) {
			return;
		}
		PendingJob job = this.jobsById.get(id);
		if (job == null || job.state == JOB_DONE || job.state == JOB_FAILED) {
			return;
		}
		try {
			JsonObject obj = JsonParser.parseString(jsonText).getAsJsonObject();
			String error = getString(obj, "error");
			if (error != null && !error.isEmpty()) {
				if (job.retryCount < MAX_FIXER_RETRIES && this.tryGlslFixerRetry(job, error)) {
					job.retryCount++;
					this.dispatchTranslation(job);
					return;
				}
				this.log.add(job.pass.name + ": WGSL translate error: " + firstLines(error, 3));
				job.state = JOB_FAILED;
				return;
			}
			String vertWgsl = getString(obj, "vertWgsl");
			String fragWgsl = getString(obj, "fragWgsl");
			if (vertWgsl == null || vertWgsl.isEmpty() || fragWgsl == null || fragWgsl.isEmpty()) {
				this.log.add(job.pass.name + ": WGSL translator returned empty stage source");
				job.state = JOB_FAILED;
				return;
			}
			// Build compact metadata JSON (excluding WGSL strings) for IDB WGSL caching
			String metaJson = buildMetaJson(obj);
			this.applyReflectionAndCompile(job, vertWgsl, fragWgsl, obj, metaJson);
		} catch (Throwable e) {
			this.log.add(job.pass.name + ": WGSL callback parse error: " + e.getMessage());
			job.state = JOB_FAILED;
		}
	}

	private boolean tryGlslFixerRetry(final PendingJob job, final String error) {
		String normalized = normalizeNagaErrorsForFixer(error);
		String lower = error.toLowerCase(Locale.ROOT);
		boolean preferVert = lower.contains("vertex") || lower.contains(".vsh") || lower.contains("vert:");
		boolean preferFrag = lower.contains("fragment") || lower.contains(".fsh") || lower.contains("frag:");
		boolean changed = false;
		if (preferVert && !preferFrag) {
			String fixedVs = GlslFixer.fix(job.pass.vsGlsl, normalized);
			if (fixedVs != null && !fixedVs.equals(job.pass.vsGlsl)) {
				job.pass.vsGlsl = fixedVs;
				changed = true;
			}
		} else {
			String fixedFs = GlslFixer.fix(job.pass.fsGlsl, normalized);
			if (fixedFs != null && !fixedFs.equals(job.pass.fsGlsl)) {
				job.pass.fsGlsl = fixedFs;
				changed = true;
			}
			if (!changed && !preferFrag) {
				String fixedVs = GlslFixer.fix(job.pass.vsGlsl, normalized);
				if (fixedVs != null && !fixedVs.equals(job.pass.vsGlsl)) {
					job.pass.vsGlsl = fixedVs;
					changed = true;
				}
			}
		}
		return changed;
	}

	private static String normalizeNagaErrorsForFixer(final String err) {
		if (ANGLE_ERR_LINE.matcher(err).find()) {
			return err;
		}
		StringBuilder sb = new StringBuilder();
		for (String raw : err.split("\n")) {
			Matcher m = NAGA_LINE_COLON.matcher(raw);
			if (m.find()) {
				sb.append("ERROR: 0:").append(m.group(1)).append(": ").append(m.group(2).trim()).append('\n');
			}
		}
		return sb.length() > 0 ? sb.toString() : err;
	}

	private static String buildMetaJson(final JsonObject full) {
		JsonObject meta = new JsonObject();
		if (full.has("uboSize")) {
			meta.add("uboSize", full.get("uboSize"));
		}
		if (full.has("uniforms")) {
			meta.add("uniforms", full.get("uniforms"));
		}
		if (full.has("samplers")) {
			meta.add("samplers", full.get("samplers"));
		}
		if (full.has("blocks")) {
			meta.add("blocks", full.get("blocks"));
		}
		if (full.has("attributes")) {
			meta.add("attributes", full.get("attributes"));
		}
		if (full.has("outputs")) {
			meta.add("outputs", full.get("outputs"));
		}
		return meta.toString();
	}

	private void applyReflectionAndCompile(final PendingJob job, final String vertWgsl, final String fragWgsl,
		final JsonObject meta, final String metaJson) {
		WgpuPass pass = job.pass;
		pass.vertWgsl = vertWgsl;
		pass.fragWgsl = fragWgsl;
		pass.metaJson = metaJson;
		pass.uboSize = meta.has("uboSize") && meta.get("uboSize").isJsonPrimitive() ? Math.max(0, meta.get("uboSize").getAsInt()) : 0;
		pass.alignedUboSize = pass.uboSize > 0 ? alignUp(Math.max(16, pass.uboSize), this.minUniformAlign) : 0;

		if (meta.has("uniforms") && meta.get("uniforms").isJsonArray()) {
			JsonArray arr = meta.getAsJsonArray("uniforms");
			List<UniformField> list = new ArrayList<>(arr.size());
			for (int i = 0; i < arr.size(); i++) {
				JsonObject u = arr.get(i).getAsJsonObject();
				String uname = getString(u, "name");
				int offset = u.has("offset") ? u.get("offset").getAsInt() : 0;
				String type = getString(u, "type");
				int kind = parseUniformKind(type);
				if (uname != null && !uname.isEmpty() && kind > 0) {
					list.add(new UniformField(uname, offset, kind));
				}
			}
			pass.fields = list.toArray(new UniformField[0]);
		}

		List<BlockSlot> blockList = new ArrayList<>(4);
		boolean hasPackBlock = false;
		if (meta.has("blocks") && meta.get("blocks").isJsonArray()) {
			JsonArray arr = meta.getAsJsonArray("blocks");
			for (int i = 0; i < arr.size(); i++) {
				JsonObject b = arr.get(i).getAsJsonObject();
				String bname = getString(b, "name");
				int binding = b.has("binding") ? b.get("binding").getAsInt() : -1;
				if (binding < 0) {
					continue;
				}
				int bk = classifyBlockKind(bname);
				if (bk == BLK_PACK_UBO) {
					hasPackBlock = true;
				}
				blockList.add(new BlockSlot(bname == null ? "" : bname, binding, bk));
			}
		}
		if (!hasPackBlock && pass.uboSize > 0) {
			blockList.add(0, new BlockSlot("iris_PackUniforms", 0, BLK_PACK_UBO));
		}
		blockList.sort((a, b) -> Integer.compare(a.binding, b.binding));
		List<BlockSlot> dynBlocks = new ArrayList<>(2);
		for (int i = 0; i < blockList.size(); i++) {
			BlockSlot bs = blockList.get(i);
			if (bs.blockKind == BLK_PACK_UBO) {
				bs.dynamicOffset = true;
				dynBlocks.add(bs);
			}
		}
		for (int i = 0; i < blockList.size() && dynBlocks.size() < 2; i++) {
			BlockSlot bs = blockList.get(i);
			if (!bs.dynamicOffset && (bs.blockKind == BLK_DYNAMIC_TRANSFORMS || bs.blockKind == BLK_CHUNK_SECTION)) {
				bs.dynamicOffset = true;
				dynBlocks.add(bs);
			}
		}
		for (int i = 0; i < blockList.size() && dynBlocks.size() < 2; i++) {
			BlockSlot bs = blockList.get(i);
			if (!bs.dynamicOffset && bs.blockKind == BLK_GLOBALS) {
				bs.dynamicOffset = true;
				dynBlocks.add(bs);
			}
		}
		dynBlocks.sort((a, b) -> Integer.compare(a.binding, b.binding));
		pass.blocks = blockList.toArray(new BlockSlot[0]);
		pass.dynamicBlocks = dynBlocks.toArray(new BlockSlot[0]);

		// Honor Naga's hasSampler:false when texelFetch-only compacts out sampler binding
		String stage = ShaderPack.stageOf(pass.name);
		pass.postStage = ShaderPack.postStage(stage);
		if (meta.has("samplers") && meta.get("samplers").isJsonArray()) {
			JsonArray arr = meta.getAsJsonArray("samplers");
			List<SamplerSlot> sList = new ArrayList<>(arr.size());
			for (int i = 0; i < arr.size(); i++) {
				JsonObject s = arr.get(i).getAsJsonObject();
				String sname = getString(s, "name");
				int tb = s.has("texBinding") ? s.get("texBinding").getAsInt() : -1;
				boolean hasSamp = !s.has("hasSampler") || s.get("hasSampler").getAsBoolean();
				int sb = hasSamp && s.has("sampBinding") ? s.get("sampBinding").getAsInt() : -1;
				String kindStr = getString(s, "kind");
				int wgslKind = parseSamplerWgslKind(kindStr);
				String viewDim = parseSamplerViewDim(kindStr);
				if (sname == null || tb < 0) {
					continue;
				}
				SamplerSlot slot = new SamplerSlot(sname, tb, sb, wgslKind, viewDim);
				this.resolveSamplerSemantics(slot, pass.isWorldPass, stage);
				sList.add(slot);
			}
			pass.samplers = sList.toArray(new SamplerSlot[0]);
		}

		if (meta.has("attributes") && meta.get("attributes").isJsonArray()) {
			JsonArray arr = meta.getAsJsonArray("attributes");
			List<AttrSlot> aList = new ArrayList<>(arr.size());
			for (int i = 0; i < arr.size(); i++) {
				JsonObject a = arr.get(i).getAsJsonObject();
				String aname = getString(a, "name");
				int loc = a.has("location") ? a.get("location").getAsInt() : -1;
				String atype = getString(a, "type");
				if (aname != null && loc >= 0) {
					aList.add(new AttrSlot(aname, loc, atype));
				}
			}
			pass.attributes = aList.toArray(new AttrSlot[0]);
		}

		if (meta.has("outputs") && meta.get("outputs").isJsonArray()) {
			JsonArray arr = meta.getAsJsonArray("outputs");
			List<OutputSlot> oList = new ArrayList<>(arr.size());
			for (int i = 0; i < arr.size(); i++) {
				JsonObject o = arr.get(i).getAsJsonObject();
				String oname = getString(o, "name");
				int loc = o.has("location") ? o.get("location").getAsInt() : -1;
				int ik = parseOutputIntKind(getString(o, "type"));
				if (loc >= 0) {
					oList.add(new OutputSlot(oname == null ? "" : oname, loc, ik));
				}
			}
			pass.outputs = oList.toArray(new OutputSlot[0]);
		}
		int outMask = 0;
		for (int i = 0; i < pass.outputs.length; i++) {
			int loc = pass.outputs[i].location;
			if (loc >= 0 && loc < 8) {
				outMask |= 1 << loc;
			}
		}
		pass.outputLocMask = outMask;
		pass.hasDiscard = hasDiscardStatement(fragWgsl);

		pass.vertModHandle = WebGpuPackBridge.createShaderModule(vertWgsl, pass.name + ".vert");
		pass.fragModHandle = WebGpuPackBridge.createShaderModule(fragWgsl, pass.name + ".frag");
		String bglJson = buildBindGroupLayoutJson(pass);
		pass.bglHandle = WebGpuPackBridge.createBindGroupLayout(bglJson);
		if (pass.vertModHandle == 0 || pass.fragModHandle == 0 || pass.bglHandle == 0) {
			this.log.add(pass.name + ": failed to create WebGPU shader modules or BGL");
			job.state = JOB_FAILED;
			return;
		}

		if (!job.precompilePrimary) {
			job.state = JOB_DONE;
			return;
		}

		job.state = JOB_COMPILING;
		boolean needAfterPrepass = job.wantAfterPrepass && !job.isDepthOnly;
		job.pendingPipelines = needAfterPrepass ? 2 : 1;

		int[] constSlotOut = new int[] {-1};
		String primaryDesc = this.buildPrimaryPipelineDesc(pass, false, constSlotOut);
		pass.primaryConstVbSlot = constSlotOut[0];
		WebGpuPackBridge.createPipelineAsync(primaryDesc, pass.vertModHandle, pass.fragModHandle, pass.bglHandle, pipe -> {
			if (this.closed) {
				destroySafe(pipe);
				return;
			}
			pass.primaryPipeHandle = pipe;
			if (--job.pendingPipelines <= 0) {
				job.state = pass.primaryPipeHandle != 0 ? JOB_DONE : JOB_FAILED;
				if (job.state == JOB_FAILED) {
					this.log.add(pass.name + ": WebGPU pipeline creation failed");
				}
			}
		}, err -> {
			if (this.closed) {
				return;
			}
			this.log.add(pass.name + ": WebGPU pipeline error: " + firstLines(err, 2));
			if (--job.pendingPipelines <= 0) {
				job.state = pass.primaryPipeHandle != 0 ? JOB_DONE : JOB_FAILED;
			}
		});

		if (needAfterPrepass) {
			int[] unusedSlot = new int[] {-1};
			String eqDesc = this.buildPrimaryPipelineDesc(pass, true, unusedSlot);
			WebGpuPackBridge.createPipelineAsync(eqDesc, pass.vertModHandle, pass.fragModHandle, pass.bglHandle, pipe -> {
				if (this.closed) {
					destroySafe(pipe);
					return;
				}
				pass.afterPrepassPipeHandle = pipe;
				if (--job.pendingPipelines <= 0) {
					job.state = pass.primaryPipeHandle != 0 ? JOB_DONE : JOB_FAILED;
				}
			}, err -> {
				if (this.closed) {
					return;
				}
				this.log.add(pass.name + "#eq: WebGPU pipeline error: " + firstLines(err, 2));
				if (--job.pendingPipelines <= 0) {
					job.state = pass.primaryPipeHandle != 0 ? JOB_DONE : JOB_FAILED;
				}
			});
		}
	}

	@Override
	public boolean buildFinish() {
		PackPrograms programs = this.buildPrograms;
		this.buildPrograms = null;

		// Release Naga Web Workers immediately so worker WASM memory drops to 0
		if (this.wgslWorkersUsed) {
			wgslReleaseWorkers();
			this.wgslWorkersUsed = false;
		}
		this.wgslState = WGSL_IDLE;
		this.pendingTranslateQueue.clear();

		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (g.pendingMain != null && g.pendingMain.state == JOB_DONE) {
				g.pass = g.pendingMain.pass;
				g.pass.vsGlsl = null;
				g.pass.fsGlsl = null;
				if (g.pendingDepthOnly != null && g.pendingDepthOnly.state == JOB_DONE) {
					g.pass.depthOnly = g.pendingDepthOnly.pass;
					g.pass.depthOnly.vsGlsl = null;
					g.pass.depthOnly.fsGlsl = null;
					this.log.add("world program " + g.pass.name + ": WebGPU depth pre-pass ready");
				} else if (g.pendingDepthOnly != null) {
					this.destroyPass(g.pendingDepthOnly.pass);
				}
			} else {
				if (g.pendingMain != null) {
					this.destroyPass(g.pendingMain.pass);
				}
				if (g.pendingDepthOnly != null) {
					this.destroyPass(g.pendingDepthOnly.pass);
				}
			}
			g.pendingMain = null;
			g.pendingDepthOnly = null;
			g.source = null;
			g.fragment = null;
		}
		this.worldGroupsByProgram.clear();
		this.worldGroupsGen++;

		WorldProgramGroup terrainGroup = this.worldGroupsByName.get("gbuffers_terrain");
		this.terrainPass = terrainGroup != null ? terrainGroup.pass : null;
		WorldProgramGroup solidGroup = this.worldGroupsByName.get("gbuffers_terrain_solid");
		this.terrainSolidPass = solidGroup != null && solidGroup.pass != null ? solidGroup.pass : this.terrainPass;
		WorldProgramGroup cutoutGroup = this.worldGroupsByName.get("gbuffers_terrain_cutout");
		this.terrainCutoutPass = cutoutGroup != null && cutoutGroup.pass != null ? cutoutGroup.pass : this.terrainPass;
		WorldProgramGroup waterGroup = this.worldGroupsByName.get("gbuffers_water");
		this.waterPass = waterGroup != null ? waterGroup.pass : null;
		WorldProgramGroup shadowGroup = this.worldGroupsByName.get("shadow");
		this.shadowPass = this.terrainPass != null && shadowGroup != null ? shadowGroup.pass : null;
		WorldProgramGroup shadowSolidGroup = this.worldGroupsByName.get("shadow_solid");
		this.shadowSolidPass = this.shadowPass != null && shadowSolidGroup != null && shadowSolidGroup.pass != null
			? shadowSolidGroup.pass : this.shadowPass;
		WorldProgramGroup shadowCutoutGroup = this.worldGroupsByName.get("shadow_cutout");
		this.shadowCutoutPass = this.shadowPass != null && shadowCutoutGroup != null && shadowCutoutGroup.pass != null
			? shadowCutoutGroup.pass : this.shadowPass;

		List<WgpuPass> postList = new ArrayList<>();
		for (int i = 0, n = this.allJobs.size(); i < n; i++) {
			PendingJob j = this.allJobs.get(i);
			if (!j.isWorld) {
				if (j.state == JOB_DONE && j.pass.primaryPipeHandle != 0) {
					j.pass.vsGlsl = null;
					j.pass.fsGlsl = null;
					postList.add(j.pass);
				} else {
					this.destroyPass(j.pass);
				}
			}
		}
		postList.sort((a, b) -> Integer.compare(a.postOrderIndex, b.postOrderIndex));
		this.passes.clear();
		for (int i = 0, n = postList.size(); i < n; i++) {
			WgpuPass p = postList.get(i);
			if (p.name.startsWith("prepare")) {
				this.hasPreparePasses = true;
			} else if (p.name.startsWith("deferred")) {
				this.hasDeferredPasses = true;
			}
			this.passes.add(p);
		}
		this.allJobs.clear();
		this.jobsById.clear();
		this.buildSteps.clear();
		this.buildNext = 0;
		this.cachedPassSources = null;
		this.customFlagsByView.clear();

		// Allocate shadow map & shadowcolor textures if shadow pass succeeded
		if (this.shadowPass != null) {
			this.setupShadowTargets();
		}

		// Translucent read-write conflict detection (WebGPU forbids sampling an attached color target)
		WgpuPass translucent = this.waterPass != null ? this.waterPass : this.terrainPass;
		if (translucent != null) {
			this.recordTranslucentReadWrite(translucent);
			for (String tName : new String[] {"gbuffers_entities_translucent", "gbuffers_particles", "gbuffers_weather"}) {
				WorldProgramGroup tg = this.worldGroupsByName.get(tName);
				if (tg != null && tg.pass != null) {
					this.recordTranslucentReadWrite(tg.pass);
				}
			}
		}

		// Compute active mipmap bitmask across all linked passes so unused mip chains are not allocated (+33% VRAM saved)
		int mipMask = 0;
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			mipMask |= this.passes.get(i).mipmapMask;
		}
		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (g.pass != null) {
				mipMask |= g.pass.mipmapMask;
				if (g.pass.depthOnly != null) {
					mipMask |= g.pass.depthOnly.mipmapMask;
				}
			}
		}
		this.anyPassMipmapMask = mipMask;

		// Finalize target directives (mipmap, nearest, clear, clearColor, blendedWrite, sharedAlt).
		// Keep t.format invariant with the formats already baked into compiled render pipelines above
		// (re-resolving 16-bit targets from rgba16float -> rgba32float after narrowing anyPassMipmapMask
		// would mismatch compiled pipeline color-target formats and cause WebGPU to drop passes).
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t == null) {
				continue;
			}
			boolean targetWantsMip = this.directives.mipmap[i] && (this.anyPassMipmapMask & (1 << i)) != 0;
			t.mipmap = targetWantsMip && t.format.filterable;
			t.nearest = this.directives.nearest[i] || !t.format.filterable;
			Boolean clear = this.directives.clear[i];
			t.clear = clear == null || clear;
			float[] c = this.directives.clearColor[i];
			t.clearColor = c != null ? c.clone() : (i == 1 ? new float[] {1.0F, 1.0F, 1.0F, 1.0F} : new float[] {0.0F, 0.0F, 0.0F, 0.0F});
		}
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			WgpuPass p = this.passes.get(i);
			if (p.hasCustomBlend && p.drawBuffers != null) {
				for (int idx : p.drawBuffers) {
					if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS && this.targets[idx] != null) {
						this.targets[idx].blendedWrite = true;
					}
				}
			}
		}

		// Exact sharedAlt analysis: allocate alt != main ONLY when a target actually requires ping-ponging
		// (same-pass read+write, flip=false, partial overwrite, mismatched buffer size in pass, or !clear).
		this.fullScreenWritten = new boolean[ShaderPack.MAX_COLOR_TARGETS];
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			WgpuPass p = this.passes.get(i);
			if (p.isFinal || p.drawBuffers == null || p.drawBuffers.length == 0) {
				continue;
			}
			int sampledMask = 0;
			if (p.samplers != null) {
				for (int si = 0; si < p.samplers.length; si++) {
					SamplerSlot s = p.samplers[si];
					if (s.semanticKind == K_COLOR && s.semanticIndex >= 0 && s.semanticIndex < ShaderPack.MAX_COLOR_TARGETS) {
						sampledMask |= 1 << s.semanticIndex;
					}
				}
			}
			boolean partialPass = passHasAnyBlend(p) || p.hasDiscard || p.scaleX < 1.0F || p.scaleY < 1.0F;
			ShaderPack.BufferSize firstBs = null;
			boolean hasFirstBs = false;
			int len = Math.min(p.drawBuffers.length, this.maxColorAttachments);
			for (int slot = 0; slot < len; slot++) {
				int idx = p.drawBuffers[slot];
				if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS) {
					continue;
				}
				ShaderPack.BufferSize bs = this.directives.bufferSizes[idx];
				if (!hasFirstBs) {
					firstBs = bs;
					hasFirstBs = true;
				}
				boolean sizeMismatch = !sameBufferSize(firstBs, bs);
				if (fullscreenWriteNeedsAlt(idx, slot, sampledMask, p.flipMask, p.flipValue, p.outputLocMask, partialPass || sizeMismatch)) {
					this.fullScreenWritten[idx] = true;
				}
			}
		}
		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			WgpuPass wp = g != null && !g.isShadow ? g.pass : null;
			if (wp == null || wp.drawBuffers == null || wp.samplers == null) {
				continue;
			}
			for (int si = 0; si < wp.samplers.length; si++) {
				SamplerSlot s = wp.samplers[si];
				if (s.semanticKind != K_COLOR || s.semanticIndex < 0 || s.semanticIndex >= ShaderPack.MAX_COLOR_TARGETS) {
					continue;
				}
				for (int idx : wp.drawBuffers) {
					if (idx == s.semanticIndex) {
						this.fullScreenWritten[idx] = true;
					}
				}
			}
		}
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t != null) {
				t.needsAlt = this.needsAlt(i);
			}
		}

		if (this.hoistLod0 + this.hoistHoisted + this.hoistKept > 0) {
			this.log.add("derivative hoist: " + this.hoistLod0 + " lod0, " + this.hoistHoisted + " hoisted, " + this.hoistKept + " kept");
		}
		int totalPost = programs == null ? this.passes.size() : programs.programs.size();
		this.log.add("WebGPU shader pack built " + this.passes.size() + " of " + totalPost + " post passes"
			+ (this.terrainPass != null ? "; world terrain active" : "; vanilla world")
			+ (this.shadowPass != null ? "; shadows " + this.shadowRes + "x" + this.shadowRes : ""));

		boolean ok = !this.passes.isEmpty() || totalPost == 0 || this.terrainPass != null;
		if (ok) {
			this.ready = true;
			WebGpuPackBridge.setWorldHook(this);
		}
		return ok;
	}

	private void ensureShadowColorTarget(final int idx) {
		if (idx < 0 || idx >= ShaderPack.MAX_SHADOW_COLOR_TARGETS || this.shadowColorTex[idx] != 0) {
			return;
		}
		boolean wantMip = this.directives.shadowColorMipmap[idx];
		WgpuFormat fmt = this.resolveFormat(this.directives.shadowColorFormats[idx], wantMip);
		int mips = (wantMip && fmt.filterable) ? 32 - Integer.numberOfLeadingZeros(this.shadowRes) : 1;
		int usage = TEX_BINDING | TEX_RENDER | TEX_COPY_SRC | TEX_COPY_DST;
		int tex = WebGpuPackBridge.createTexture(this.shadowRes, this.shadowRes, 1, mips, fmt.wgpu, usage, "2d", "sp-shadowcolor" + idx);
		int view = WebGpuPackBridge.createTextureView(tex, "2d", "all", 0, mips);
		int baseView = mips > 1 ? WebGpuPackBridge.createTextureView(tex, "2d", "all", 0, 1) : view;
		this.shadowColorTex[idx] = tex;
		this.shadowColorView[idx] = view;
		this.shadowColorBaseView[idx] = baseView;
		this.shadowColorFmts[idx] = fmt;
		this.shadowColorMips[idx] = mips;
		this.hasAnyShadowColorTarget = true;
	}

	private void setupShadowTargets() {
		int res = (int) this.directives.constFloat("shadowMapResolution", 2048.0F);
		if (!this.customShadowResolution && ShaderPacks.isLowEndGpu() && res > 1024) {
			res = 1024;
		}
		this.shadowRes = Math.max(256, Math.min(res, Math.min(4096, this.maxTextureDim)));
		this.shadowTex = WebGpuPackBridge.createTexture(this.shadowRes, this.shadowRes, 1, 1, "depth32float",
			TEX_BINDING | TEX_RENDER | TEX_COPY_SRC | TEX_COPY_DST, "2d", "sp-shadowtex0");
		this.shadowView = WebGpuPackBridge.createTextureView(this.shadowTex, "2d", "depth-only", 0, 1);
		this.clearDepthTarget(this.shadowView, 1.0F);
		this.shadowDist = Math.max(16.0F, this.directives.constFloat("shadowDistance", 160.0F));

		int[] sdb = this.shadowPass != null ? this.shadowPass.compiledShadowDrawBuffers : EMPTY_INTS;
		if (sdb != null && sdb.length > 0) {
			int count = Math.min(sdb.length, this.maxColorAttachments);
			int[] active = new int[count];
			boolean any = false;
			for (int i = 0; i < count; i++) {
				int idx = sdb[i];
				if (idx >= 0 && idx < ShaderPack.MAX_SHADOW_COLOR_TARGETS) {
					this.ensureShadowColorTarget(idx);
					active[i] = idx;
					any = true;
				} else {
					active[i] = -1;
				}
			}
			this.shadowDrawBuffers = any ? active : EMPTY_INTS;
		} else {
			this.shadowDrawBuffers = EMPTY_INTS;
		}
		for (WgpuPass spExtra : new WgpuPass[] {this.shadowSolidPass, this.shadowCutoutPass}) {
			if (spExtra == null || spExtra == this.shadowPass || spExtra.compiledShadowDrawBuffers == null) {
				continue;
			}
			for (int idx : spExtra.compiledShadowDrawBuffers) {
				this.ensureShadowColorTarget(idx);
			}
		}
	}

	private void recordTranslucentReadWrite(final WgpuPass p) {
		if (p == null || p.drawBuffers == null || p.samplers == null) {
			return;
		}
		for (int i = 0; i < p.samplers.length; i++) {
			SamplerSlot s = p.samplers[i];
			if (s.semanticKind != K_COLOR) {
				continue;
			}
			for (int idx : p.drawBuffers) {
				if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS && idx == s.semanticIndex) {
					this.translucentReadWriteMask |= 1 << idx;
				}
			}
		}
	}

	@Override
	public Set<String> collectActiveUniformNames() {
		Set<String> names = new HashSet<>();
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			collectPassUniformNames(this.passes.get(i), names);
		}
		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (g.pass != null) {
				collectPassUniformNames(g.pass, names);
				collectPassUniformNames(g.pass.depthOnly, names);
			}
		}
		return names;
	}

	private static void collectPassUniformNames(final WgpuPass p, final Set<String> out) {
		if (p == null) {
			return;
		}
		for (int i = 0; i < p.fields.length; i++) {
			out.add(p.fields[i].name);
		}
		if (p.enabledExpr != null) {
			out.addAll(p.enabledExpr.referencedVars());
		}
	}

	private Target target(final int index) {
		Target t = this.targets[index];
		if (t == null) {
			boolean targetWantsMip = this.directives.mipmap[index] && (this.anyPassMipmapMask & (1 << index)) != 0;
			// Always resolve format using the declared directives.mipmap[index] so pipeline color-target
			// formats match wrapFixedPointClamping() and never drift after anyPassMipmapMask narrows.
			WgpuFormat fmt = this.resolveFormat(this.directives.formats[index], this.directives.mipmap[index]);
			t = new Target(index, fmt);
			t.mipmap = targetWantsMip && fmt.filterable;
			t.nearest = this.directives.nearest[index] || !fmt.filterable;
			Boolean clear = this.directives.clear[index];
			t.clear = clear == null || clear;
			float[] c = this.directives.clearColor[index];
			t.clearColor = c != null ? c.clone() : (index == 1 ? new float[] {1.0F, 1.0F, 1.0F, 1.0F} : new float[] {0.0F, 0.0F, 0.0F, 0.0F});
			t.needsAlt = this.needsAlt(index);
			this.targets[index] = t;
			if (this.width > 0 && this.height > 0) {
				this.allocateTargetTextures(t, this.width, this.height);
				this.clearTarget(t, true);
			}
		}
		return t;
	}

	static boolean sameBufferSize(final ShaderPack.BufferSize a, final ShaderPack.BufferSize b) {
		if (a == b) {
			return true;
		}
		if (a == null || b == null) {
			return false;
		}
		return a.relative == b.relative
			&& Float.floatToRawIntBits(a.width) == Float.floatToRawIntBits(b.width)
			&& Float.floatToRawIntBits(a.height) == Float.floatToRawIntBits(b.height);
	}

	static boolean fullscreenWriteNeedsAlt(final int targetIdx, final int drawBufSlot, final int sampledColorMask,
		final int flipMask, final int flipValue, final int outputLocMask, final boolean partialOrMismatch) {
		int bit = 1 << targetIdx;
		if ((sampledColorMask & bit) != 0) {
			return true;
		}
		if ((flipMask & bit) != 0 && (flipValue & bit) == 0) {
			return true;
		}
		if (partialOrMismatch || (outputLocMask & (1 << drawBufSlot)) == 0) {
			return true;
		}
		return false;
	}

	private boolean needsAlt(final int index) {
		if (this.fullScreenWritten == null || this.fullScreenWritten[index] || (this.translucentReadWriteMask & (1 << index)) != 0) {
			return true;
		}
		Boolean clear = this.directives.clear[index];
		return clear != null && !clear;
	}

	private void ensureSize(final int w, final int h) {
		if (w <= 0 || h <= 0 || (w == this.width && h == this.height)) {
			return;
		}
		this.width = w;
		this.height = h;
		this.resizeGen++;
		this.hookStateVersion++;
		this.staleColorMainMask = 0;
		this.staleColorAltMask = 0;
		this.invalidateAllBindGroups();

		// Recreate depthtex0 (r32float), and depthtex1 ONLY when referenced by the pack
		destroySafe(this.depth0View);
		destroySafe(this.depth0Tex);
		destroySafe(this.depth1View);
		destroySafe(this.depth1Tex);
		this.depth1View = 0;
		this.depth1Tex = 0;
		this.depth1AliasesDepth0 = false;
		this.depth0Tex = WebGpuPackBridge.createTexture(w, h, 1, 1, "r32float",
			TEX_BINDING | TEX_RENDER | TEX_COPY_SRC | TEX_COPY_DST, "2d", "sp-depthtex0");
		this.depth0View = WebGpuPackBridge.createTextureView(this.depth0Tex, "2d", "all", 0, 1);
		this.clearColorTarget(this.depth0View, "r32float", 1.0F, 1.0F, 1.0F, 1.0F);
		if (this.needsDepth1) {
			this.ensureDepth1Target(w, h);
		}

		// Recreate color targets honoring size.buffer.* and sharedAlt
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t == null) {
				continue;
			}
			destroyTargetTextures(t);
			this.allocateTargetTextures(t, w, h);
			this.clearTarget(t, true);
		}
	}

	private void allocateTargetTextures(final Target t, final int screenW, final int screenH) {
		int tw = screenW;
		int th = screenH;
		ShaderPack.BufferSize bs = this.directives.bufferSizes[t.index];
		if (bs != null) {
			tw = bs.relative ? Math.max(1, Math.round(screenW * bs.width)) : Math.max(1, Math.round(bs.width));
			th = bs.relative ? Math.max(1, Math.round(screenH * bs.height)) : Math.max(1, Math.round(bs.height));
		}
		tw = Math.min(tw, this.maxTextureDim);
		th = Math.min(th, this.maxTextureDim);
		int mips = t.mipmap ? (32 - Integer.numberOfLeadingZeros(Math.max(tw, th))) : 1;
		int usage = TEX_BINDING | TEX_RENDER | TEX_COPY_SRC | TEX_COPY_DST;

		t.width = tw;
		t.height = th;
		t.mipLevels = mips;
		t.mainTex = WebGpuPackBridge.createTexture(tw, th, 1, mips, t.format.wgpu, usage, "2d", "sp-colortex" + t.index + "-m");
		t.mainView = WebGpuPackBridge.createTextureView(t.mainTex, "2d", "all", 0, mips);
		t.mainBaseView = mips > 1 ? WebGpuPackBridge.createTextureView(t.mainTex, "2d", "all", 0, 1) : t.mainView;

		if (ShaderPackRuntime.sharedAlt && !t.needsAlt) {
			t.altTex = t.mainTex;
			t.altView = t.mainView;
			t.altBaseView = t.mainBaseView;
		} else {
			t.altTex = WebGpuPackBridge.createTexture(tw, th, 1, mips, t.format.wgpu, usage, "2d", "sp-colortex" + t.index + "-a");
			t.altView = WebGpuPackBridge.createTextureView(t.altTex, "2d", "all", 0, mips);
			t.altBaseView = mips > 1 ? WebGpuPackBridge.createTextureView(t.altTex, "2d", "all", 0, 1) : t.altView;
		}
	}

	private static void destroyTargetTextures(final Target t) {
		if (t.mainBaseView != 0 && t.mainBaseView != t.mainView) {
			destroySafe(t.mainBaseView);
		}
		destroySafe(t.mainView);
		destroySafe(t.mainTex);
		if (t.altTex != t.mainTex) {
			if (t.altBaseView != 0 && t.altBaseView != t.altView) {
				destroySafe(t.altBaseView);
			}
			destroySafe(t.altView);
			destroySafe(t.altTex);
		}
		t.mainTex = 0;
		t.mainView = 0;
		t.mainBaseView = 0;
		t.altTex = 0;
		t.altView = 0;
		t.altBaseView = 0;
	}

	private void clearColorTarget(final int viewHandle, final String fmt, final float r, final float g, final float b, final float a) {
		if (viewHandle <= 0) {
			return;
		}
		WebGpuPackBridge.endActivePhysicalPass();
		this.resetActivePassTracking();
		this.singleViewScratch[0] = viewHandle;
		this.singleFmtScratch[0] = fmt;
		WebGpuPackBridge.switchActivePass(this.singleViewScratch, this.singleFmtScratch, 1, 0, null, true, r, g, b, a, false, 0.0F);
		WebGpuPackBridge.endActivePhysicalPass();
	}

	private void clearDepthTarget(final int depthViewHandle, final float depthVal) {
		if (depthViewHandle <= 0) {
			return;
		}
		WebGpuPackBridge.endActivePhysicalPass();
		this.resetActivePassTracking();
		WebGpuPackBridge.switchActivePass(null, null, 0, depthViewHandle, "depth32float", false, 0.0F, 0.0F, 0.0F, 0.0F, true, depthVal);
		WebGpuPackBridge.endActivePhysicalPass();
	}

	private void clearTarget(final Target t, final boolean alsoAlt) {
		float[] c = t.clearColor;
		this.clearColorTarget(t.mainBaseView, t.format.wgpu, c[0], c[1], c[2], c[3]);
		if (alsoAlt && t.altTex != t.mainTex && t.altBaseView != 0) {
			this.clearColorTarget(t.altBaseView, t.format.wgpu, c[0], c[1], c[2], c[3]);
		}
	}

	private int appendPendingClear(int pending, final int viewHandle, final int w, final int h, final int bpp,
		final float r, final float g, final float b, final float a) {
		if (viewHandle <= 0 || w <= 0 || h <= 0) {
			return pending;
		}
		if (pending >= this.clearPendingViews.length) {
			this.flushClearBatchList(pending);
			pending = 0;
		}
		this.clearPendingViews[pending] = viewHandle;
		this.clearPendingW[pending] = w;
		this.clearPendingH[pending] = h;
		this.clearPendingBpp[pending] = bpp;
		int ci = pending << 2;
		this.clearPendingRgba[ci] = r;
		this.clearPendingRgba[ci + 1] = g;
		this.clearPendingRgba[ci + 2] = b;
		this.clearPendingRgba[ci + 3] = a;
		return pending + 1;
	}

	private void flushClearBatchList(final int pendingCount) {
		if (pendingCount <= 0) {
			return;
		}
		WebGpuPackBridge.endActivePhysicalPass();
		this.resetActivePassTracking();
		int maxAtts = Math.min(8, this.maxColorAttachments);
		int maxBytes = this.maxColorAttachmentBytesPerSample;
		for (int i = 0; i < pendingCount; i++) {
			this.clearPendingDone[i] = false;
		}
		for (int i = 0; i < pendingCount; i++) {
			if (this.clearPendingDone[i]) {
				continue;
			}
			int groupW = this.clearPendingW[i];
			int groupH = this.clearPendingH[i];
			int batchN = 0;
			int batchBytes = 0;
			for (int j = i; j < pendingCount; j++) {
				if (this.clearPendingDone[j] || this.clearPendingW[j] != groupW || this.clearPendingH[j] != groupH) {
					continue;
				}
				int bpp = Math.max(1, this.clearPendingBpp[j]);
				int align = Math.min(4, bpp);
				int alignedBytes = (batchBytes + align - 1) & ~(align - 1);
				int nextBytes = alignedBytes + bpp;
				if (batchN > 0 && (batchN >= maxAtts || nextBytes > maxBytes)) {
					WebGpuPackBridge.clearColorBatch(this.clearBatchViews, this.clearBatchRgba, batchN);
					batchN = 0;
					batchBytes = 0;
					nextBytes = bpp;
				}
				this.clearBatchViews[batchN] = this.clearPendingViews[j];
				int dstC = batchN << 2;
				int srcC = j << 2;
				this.clearBatchRgba[dstC] = this.clearPendingRgba[srcC];
				this.clearBatchRgba[dstC + 1] = this.clearPendingRgba[srcC + 1];
				this.clearBatchRgba[dstC + 2] = this.clearPendingRgba[srcC + 2];
				this.clearBatchRgba[dstC + 3] = this.clearPendingRgba[srcC + 3];
				batchN++;
				batchBytes = nextBytes;
				this.clearPendingDone[j] = true;
			}
			if (batchN > 0) {
				WebGpuPackBridge.clearColorBatch(this.clearBatchViews, this.clearBatchRgba, batchN);
			}
		}
	}

	private void clearTargetsForFrame(final ShaderUniforms uniforms, final boolean includeSceneTarget) {
		Target t0 = this.targets[0];
		if (t0 != null && t0.clear && this.directives.clearColor[0] == null) {
			float[] fog = uniforms.value("fogColor");
			if (fog != null && fog.length >= 3) {
				t0.clearColor[0] = fog[0];
				t0.clearColor[1] = fog[1];
				t0.clearColor[2] = fog[2];
				t0.clearColor[3] = 1.0F;
			}
		}
		int pending = 0;
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t == null || !t.clear || t.mainBaseView <= 0 || t.width <= 0 || t.height <= 0) {
				continue;
			}
			if (i == this.sceneTarget && !includeSceneTarget) {
				continue;
			}
			float[] c = t.clearColor;
			int bpp = t.format != null ? t.format.bytesPerPixel : 8;
			pending = this.appendPendingClear(pending, t.mainBaseView, t.width, t.height, bpp, c[0], c[1], c[2], c[3]);
			if (t.blendedWrite && t.altTex != t.mainTex && t.altBaseView > 0) {
				pending = this.appendPendingClear(pending, t.altBaseView, t.width, t.height, bpp, c[0], c[1], c[2], c[3]);
			}
			if (t.mipmap) {
				this.worldWrittenTargetsMask |= 1 << i;
				if (t.blendedWrite && t.altTex != t.mainTex) {
					this.staleColorAltMask |= 1 << i;
				}
			}
		}
		this.flushClearBatchList(pending);
	}

	private void ensureMainViews(final GpuTexture mainColor, final GpuTexture mainDepth) {
		int mainColorTex = WebGpuPackBridge.textureHandle(mainColor);
		int mainDepthTex = WebGpuPackBridge.textureHandle(mainDepth);
		if (mainColor != null && mainColor.getFormat() != null) {
			GpuFormat f = mainColor.getFormat();
			if (f == GpuFormat.RGBA16_FLOAT) {
				this.worldMainColorFmt = "rgba16float";
			} else if (f == GpuFormat.RGBA32_FLOAT) {
				this.worldMainColorFmt = "rgba32float";
			} else if (f == GpuFormat.RGB10A2_UNORM) {
				this.worldMainColorFmt = "rgb10a2unorm";
			} else if (f == GpuFormat.RG11B10_FLOAT) {
				this.worldMainColorFmt = "rg11b10ufloat";
			} else {
				this.worldMainColorFmt = "rgba8unorm";
			}
		}
		if (mainColorTex != this.worldMainColorTex) {
			destroySafe(this.worldMainColorView);
			this.worldMainColorTex = mainColorTex;
			this.worldMainColorView = mainColorTex != 0
				? WebGpuPackBridge.createTextureView(mainColorTex, "2d", "all", 0, 1) : 0;
			this.clearBgList(this.prepSceneBgCache);
		}
		if (mainDepthTex != this.worldMainDepthTex) {
			destroySafe(this.worldMainDepthView);
			this.worldMainDepthTex = mainDepthTex;
			this.worldMainDepthView = mainDepthTex != 0
				? WebGpuPackBridge.createTextureView(mainDepthTex, "2d", "depth-only", 0, 1) : 0;
		}
	}

	private void beginFrameRing() {
		this.frameSeq++;
		this.ringSlot = (this.ringSlot + 1) % RING_SLOTS;
		this.ringChunkIdx = 0;
		this.ringBufHandle = this.ringChainBufs[this.ringSlot][0];
		this.ringOffset = 0;
		this.ringFlushed = 0;
		this.ringOverflowed = false;
	}

	private void flushRingUbo() {
		if (this.ringBufHandle > 0 && this.ringOffset > this.ringFlushed && this.ringCpuAddr != 0L) {
			int start = this.ringFlushed & ~3;
			int len = ((this.ringOffset - start) + 3) & ~3;
			if (len > 0 && start + len <= RING_BYTES) {
				WebGpuPackBridge.writeBufferMem(this.ringBufHandle, start, this.ringCpuAddr + start, len);
				this.ringFlushed = start + len;
			}
		}
	}

	private int allocateRingSlice(final int sizeBytes) {
		int aligned = alignUp(Math.max(16, sizeBytes), this.minUniformAlign);
		int off = alignUp(this.ringOffset, this.minUniformAlign);
		if (off + aligned > RING_BYTES) {
			if (this.ringOffset > 0 && aligned <= RING_BYTES) {
				// Flush current chunk via queue.writeBuffer (does NOT break active physical RenderPass!)
				this.flushRingUbo();
				int nextChunk = this.ringChunkIdx + 1;
				if (nextChunk < MAX_RING_CHUNKS_PER_SLOT) {
					int[] chain = this.ringChainBufs[this.ringSlot];
					int nextBuf = chain[nextChunk];
					if (nextBuf == 0) {
						nextBuf = WebGpuPackBridge.createBuffer(RING_BYTES, BUF_UNIFORM | BUF_COPY_DST,
							"shaderpack-ubo-ring-" + this.ringSlot + "-ovf" + nextChunk);
						chain[nextChunk] = nextBuf;
					}
					if (nextBuf > 0) {
						this.ringChunkIdx = nextChunk;
						this.ringBufHandle = nextBuf;
						this.ringOffset = 0;
						this.ringFlushed = 0;
						this.ringEpoch++;
						off = 0;
					} else {
						WebGpuPackBridge.flushEncoder();
						this.ringOffset = 0;
						this.ringFlushed = 0;
						this.ringEpoch++;
						off = 0;
					}
				} else {
					WebGpuPackBridge.flushEncoder();
					this.ringChunkIdx = 0;
					this.ringBufHandle = this.ringChainBufs[this.ringSlot][0];
					this.ringOffset = 0;
					this.ringFlushed = 0;
					this.ringEpoch++;
					off = 0;
				}
			} else {
				this.ringOverflowed = true;
				if (!this.ringOverflowWarned) {
					this.ringOverflowWarned = true;
					this.log.add("dynamic UBO ring reached " + (RING_BYTES >> 10) + " KB limit; clamping trailing slice");
				}
				return Math.max(0, RING_BYTES - aligned);
			}
		}
		this.ringOffset = off + aligned;
		return off;
	}

	private int packPassUniforms(final WgpuPass pass, final ShaderUniforms uniforms, final boolean shadowRemap) {
		if (pass.uboSize <= 0 || uniforms == null || this.ringCpuAddr == 0L) {
			return 0;
		}
		if (pass.slotsResolvedFor != uniforms) {
			List<UniformField> active = new ArrayList<>(pass.fields.length);
			List<UniformField> perDraw = new ArrayList<>(4);
			for (int i = 0; i < pass.fields.length; i++) {
				UniformField f = pass.fields[i];
				f.slot = uniforms.slotOf(f.name);
				f.shadowSlot = uniforms.slotOf(f.name, true);
				if (f.slot != null && f.offset >= 0 && f.offset + f.byteSize <= pass.uboSize) {
					active.add(f);
					f.perDraw = uniforms.isPerDrawSlot(f.slot);
					if (f.perDraw) {
						perDraw.add(f);
					}
				} else {
					f.perDraw = false;
				}
			}
			pass.activeFields = active.toArray(new UniformField[0]);
			pass.perDrawFields = perDraw.toArray(new UniformField[0]);
			if (pass.lastPdVersions == null || pass.lastPdVersions.length != pass.perDrawFields.length) {
				pass.lastPdVersions = new int[pass.perDrawFields.length];
			}
			Arrays.fill(pass.lastPdVersions, Integer.MIN_VALUE);
			if (pass.uboCacheBuf == null) {
				pass.uboCacheBuf = MemoryUtil.memAlloc(pass.uboSize);
				pass.uboCacheAddr = MemoryUtil.memAddress(pass.uboCacheBuf);
				MemoryUtil.memSet(pass.uboCacheAddr, 0, pass.uboSize);
			}
			if (pass.fieldVersions == null || pass.fieldVersions.length != pass.activeFields.length) {
				pass.fieldVersions = new int[pass.activeFields.length];
			}
			Arrays.fill(pass.fieldVersions, -1);
			pass.uboCacheShadow = false;
			pass.slotsResolvedFor = uniforms;
			pass.lastPackedFrame = -1;
			pass.lastPackedEpoch = -1;
			pass.frameBaseFrame = -1;
			pass.frameBaseEpoch = -1;
			pass.frameBaseOffset = -1;
			pass.sliceCacheCount = 0;
			pass.sliceCacheNext = 0;
			pass.sliceCacheFrame = -1;
		}

		UniformField[] pdFields = pass.perDrawFields;
		int pdLen = pdFields.length;
		int curEpoch = this.ringEpoch;
		// O(pdLen) version fast-path: skip Float.floatToRawIntBits hash loop when per-draw slots are unchanged
		if (pass.lastPackedFrame == this.frameSeq && pass.lastPackedEpoch == curEpoch
			&& pass.lastPackedShadow == shadowRemap && pass.lastPackedOffset >= 0) {
			boolean sameVersions = true;
			int[] lastVers = pass.lastPdVersions;
			for (int i = 0; i < pdLen; i++) {
				ShaderUniforms.Slot s = shadowRemap ? pdFields[i].shadowSlot : pdFields[i].slot;
				int ver = s != null ? s.version : -2;
				if (lastVers[i] != ver) {
					sameVersions = false;
					break;
				}
			}
			if (sameVersions) {
				return pass.lastPackedOffset;
			}
		}

		int pdHash = 17;
		if (pdLen > 0) {
			for (int i = 0; i < pdLen; i++) {
				ShaderUniforms.Slot s = shadowRemap ? pdFields[i].shadowSlot : pdFields[i].slot;
				if (s != null && s.value != null) {
					float[] v = s.value;
					for (int k = 0; k < v.length; k++) {
						pdHash = pdHash * 31 + Float.floatToRawIntBits(v[k]);
					}
				} else {
					pdHash = pdHash * 31;
				}
			}
		}
		if (pass.lastPackedFrame == this.frameSeq && pass.lastPackedEpoch == curEpoch
			&& pass.lastPackedShadow == shadowRemap
			&& pass.lastPerDrawHash == pdHash && pass.lastPackedOffset >= 0) {
			recordPerDrawVersions(pass.lastPdVersions, pdFields, pdLen, shadowRemap);
			return pass.lastPackedOffset;
		}
		if (pass.sliceCacheFrame == this.frameSeq && pass.sliceCacheEpoch == curEpoch && pass.sliceCacheShadow == shadowRemap) {
			for (int i = 0, n = pass.sliceCacheCount; i < n; i++) {
				if (pass.sliceCacheHashes[i] == pdHash) {
					int reused = pass.sliceCacheOffsets[i];
					pass.lastPackedFrame = this.frameSeq;
					pass.lastPackedEpoch = curEpoch;
					pass.lastPackedShadow = shadowRemap;
					pass.lastPerDrawHash = pdHash;
					pass.lastPackedOffset = reused;
					recordPerDrawVersions(pass.lastPdVersions, pdFields, pdLen, shadowRemap);
					return reused;
				}
			}
		} else {
			pass.sliceCacheFrame = this.frameSeq;
			pass.sliceCacheEpoch = curEpoch;
			pass.sliceCacheShadow = shadowRemap;
			pass.sliceCacheCount = 0;
			pass.sliceCacheNext = 0;
		}

		int sliceOff = this.allocateRingSlice(pass.uboSize);
		curEpoch = this.ringEpoch;
		if (pass.sliceCacheEpoch != curEpoch) {
			pass.sliceCacheFrame = this.frameSeq;
			pass.sliceCacheEpoch = curEpoch;
			pass.sliceCacheShadow = shadowRemap;
			pass.sliceCacheCount = 0;
			pass.sliceCacheNext = 0;
		}
		long baseAddr = this.ringCpuAddr + sliceOff;
		if (!this.ringOverflowed && pass.frameBaseFrame == this.frameSeq && pass.frameBaseEpoch == curEpoch
			&& pass.frameBaseShadow == shadowRemap
			&& pass.frameBaseOffset >= 0 && pass.frameBaseOffset != sliceOff
			&& pass.frameBaseOffset + pass.uboSize <= RING_BYTES
			&& sliceOff + pass.uboSize <= RING_BYTES) {
			MemoryUtil.memCopy(this.ringCpuAddr + pass.frameBaseOffset, baseAddr, pass.uboSize);
			for (int i = 0; i < pdLen; i++) {
				UniformField f = pdFields[i];
				ShaderUniforms.Slot s = shadowRemap ? f.shadowSlot : f.slot;
				if (s != null && s.value != null) {
					ShaderUniforms.packValueToLinear(s.value, baseAddr + f.offset, f.kind);
				}
			}
		} else {
			long cacheAddr = pass.uboCacheAddr;
			int[] versions = pass.fieldVersions;
			if (pass.uboCacheShadow != shadowRemap) {
				Arrays.fill(versions, -1);
				pass.uboCacheShadow = shadowRemap;
			}
			UniformField[] fields = pass.activeFields;
			for (int i = 0, fn = fields.length; i < fn; i++) {
				UniformField f = fields[i];
				ShaderUniforms.Slot s = shadowRemap ? f.shadowSlot : f.slot;
				if (s != null) {
					int ver = s.version;
					if (versions[i] != ver) {
						versions[i] = ver;
						if (s.value != null) {
							ShaderUniforms.packValueToLinear(s.value, cacheAddr + f.offset, f.kind);
						}
					}
				}
			}
			MemoryUtil.memCopy(cacheAddr, baseAddr, pass.uboSize);
			if (!this.ringOverflowed && sliceOff + pass.uboSize <= RING_BYTES) {
				pass.frameBaseFrame = this.frameSeq;
				pass.frameBaseEpoch = curEpoch;
				pass.frameBaseShadow = shadowRemap;
				pass.frameBaseOffset = sliceOff;
			}
		}
		if (!this.ringOverflowed) {
			int si;
			if (pass.sliceCacheCount < WgpuPass.SLICE_CACHE_CAP) {
				si = pass.sliceCacheCount++;
			} else {
				si = pass.sliceCacheNext;
				pass.sliceCacheNext = (si + 1) & (WgpuPass.SLICE_CACHE_CAP - 1);
			}
			pass.sliceCacheHashes[si] = pdHash;
			pass.sliceCacheOffsets[si] = sliceOff;
		}
		pass.lastPackedFrame = this.frameSeq;
		pass.lastPackedEpoch = curEpoch;
		pass.lastPackedShadow = shadowRemap;
		pass.lastPerDrawHash = pdHash;
		pass.lastPackedOffset = sliceOff;
		recordPerDrawVersions(pass.lastPdVersions, pdFields, pdLen, shadowRemap);
		return sliceOff;
	}

	private static void recordPerDrawVersions(final int[] dst, final UniformField[] pdFields,
		final int pdLen, final boolean shadowRemap) {
		for (int i = 0; i < pdLen; i++) {
			ShaderUniforms.Slot s = shadowRemap ? pdFields[i].shadowSlot : pdFields[i].slot;
			dst[i] = s != null ? s.version : -2;
		}
	}

	@Override
	public void beginWorld(final GpuTexture mainColor, final GpuTexture mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		this.worldFrame = false;
		this.worldRan = false;
		this.prepareRanThisFrame = false;
		this.sceneTargetPrepared = false;
		this.skyBasicRanThisFrame = false;
		this.midDeferred = false;
		this.depthSnapshotted = false;
		this.opaqueDepthValid = false;
		this.depth1AliasesDepth0 = false;
		this.vanillaWorldDrewToMainColor = false;
		this.prepassMode = false;
		this.prepassDone = false;
		this.lodDrawActive = false;
		this.lodGrainSampler = false;
		this.shadowMode = false;
		this.shadowClearPending = false;
		this.worldWrittenTargetsMask = 0;
		this.hookStateVersion++;
		this.resetActivePassTracking();

		if (!this.ready || this.terrainPass == null || this.broken) {
			return;
		}
		try {
			this.beginFrameRing();
			WebGpuPackBridge.endActivePhysicalPass();
			this.ensureMainViews(mainColor, mainDepth);
			this.ensureSize(w, h);
			this.clearTargetsForFrame(uniforms, this.directScene || this.hasPreparePasses);
			Arrays.fill(this.flipped, false);
			this.stageWrites.reset();

			// Run prepare* fullscreen passes before shadow/terrain/entities (Iris order)
			if (this.hasPreparePasses) {
				for (int i = 0, n = this.passes.size(); i < n; i++) {
					WgpuPass p = this.passes.get(i);
					if (p.name.startsWith("prepare")) {
						if (p.enabledExpr != null && !uniforms.evalEnabled(p.enabledExpr)) {
							continue;
						}
						this.runFullscreenPass(p, uniforms, w, h);
						for (int idx : p.drawBuffers) {
							if (idx == this.sceneTarget) {
								this.sceneTargetPrepared = true;
							}
						}
					}
				}
			}

			this.prepareRanThisFrame = true;
			this.worldWidth = w;
			this.worldHeight = h;
			this.worldUniforms = uniforms;
			this.worldFrame = true;
		} catch (RuntimeException e) {
			this.fail("WebGPU world setup failed: " + e);
		}
	}

	@Override
	public boolean reuseShadowThisFrame() {
		int interval = ShaderPackRuntime.effectiveShadowInterval;
		this.shadowReuse = this.shadowPass != null && this.shadowValid
			&& interval > 1 && ++this.shadowAge < interval;
		return this.shadowReuse;
	}

	@Override
	public boolean beginShadow() {
		if (!this.worldFrame || this.shadowPass == null || this.broken || this.shadowReuse) {
			return false;
		}
		WebGpuPackBridge.endActivePhysicalPass();
		this.resetActivePassTracking();

		// Clear all allocated shadowcolor attachments (including shadow_solid/shadow_cutout-only targets)
		// across the full shadowRes x shadowRes area so the 1px border rim stays clean under CLAMP_TO_EDGE.
		// Fast-path skip when the pack uses depth-only shadows.
		if (this.hasAnyShadowColorTarget) {
			int pending = 0;
			for (int idx = 0; idx < ShaderPack.MAX_SHADOW_COLOR_TARGETS; idx++) {
				if (this.shadowColorBaseView[idx] <= 0) {
					continue;
				}
				Boolean clear = this.directives.shadowColorClear[idx];
				if (clear == null || clear) {
					float[] c = this.directives.shadowColorClearColor[idx];
					float[] col = c != null ? c : WHITE_CLEAR;
					int bpp = this.shadowColorFmts[idx] != null ? this.shadowColorFmts[idx].bytesPerPixel : 8;
					pending = this.appendPendingClear(pending, this.shadowColorBaseView[idx],
						this.shadowRes, this.shadowRes, bpp, col[0], col[1], col[2], col[3]);
				}
			}
			this.flushClearBatchList(pending);
		}

		this.shadowMode = true;
		this.shadowClearPending = true;
		this.hookStateVersion++;
		return true;
	}

	@Override
	public void endShadow() {
		if (!this.shadowMode) {
			return;
		}
		WebGpuPackBridge.clearActivePassScissor();
		WebGpuPackBridge.endActivePhysicalPass();
		this.resetActivePassTracking();
		if (this.shadowClearPending && this.shadowView != 0) {
			this.clearDepthTarget(this.shadowView, 1.0F);
		}
		this.shadowMode = false;
		this.shadowClearPending = false;
		this.shadowValid = true;
		this.shadowAge = 0;
		this.hookStateVersion++;

		for (int i = 0; i < this.shadowColorTex.length; i++) {
			if (this.shadowColorTex[i] != 0 && this.shadowColorMips[i] > 1) {
				this.staleShadowColorMask |= 1 << i;
			}
		}
		if (this.worldUniforms != null) {
			this.worldUniforms.commitShadow();
		}
	}

	@Override
	public boolean beginDepthPrepass() {
		this.prepassMode = false;
		this.prepassDone = false;
		this.hookStateVersion++;
		if (!ShaderPackRuntime.depthPrepass || !this.worldFrame || this.broken || this.shadowMode
			|| this.midDeferred || ShaderPackRuntime.debugPasses >= 0) {
			return false;
		}
		WgpuPass solid = this.terrainSolidPass;
		WgpuPass cutout = this.terrainCutoutPass;
		if (solid == null || cutout == null || solid.depthOnly == null || cutout.depthOnly == null
			|| solid.depthOnly.primaryPipeHandle == 0 || cutout.depthOnly.primaryPipeHandle == 0
			|| solid.afterPrepassPipeHandle == 0 || cutout.afterPrepassPipeHandle == 0) {
			return false;
		}
		if (!this.prepassLogged) {
			this.prepassLogged = true;
			System.out.println("[shaderpack-wgpu] depth pre-pass active for opaque terrain");
		}
		WebGpuPackBridge.endActivePhysicalPass();
		this.resetActivePassTracking();
		this.prepassMode = true;
		return true;
	}

	@Override
	public void endDepthPrepass() {
		if (this.prepassMode) {
			WebGpuPackBridge.endActivePhysicalPass();
			this.resetActivePassTracking();
			this.prepassMode = false;
			this.prepassDone = true;
			this.hookStateVersion++;
		}
	}

	@Override
	public void endOpaqueTerrain() {
		this.prepassMode = false;
		this.prepassDone = false;
		this.hookStateVersion++;
	}

	private void ensureDepth1Target(final int w, final int h) {
		if (!this.needsDepth1 || this.depth1Tex != 0 || w <= 0 || h <= 0) {
			return;
		}
		this.depth1Tex = WebGpuPackBridge.createTexture(w, h, 1, 1, "r32float",
			TEX_BINDING | TEX_RENDER | TEX_COPY_SRC | TEX_COPY_DST, "2d", "sp-depthtex1");
		this.depth1View = WebGpuPackBridge.createTextureView(this.depth1Tex, "2d", "all", 0, 1);
		this.clearColorTarget(this.depth1View, "r32float", 1.0F, 1.0F, 1.0F, 1.0F);
		this.invalidateAllBindGroups();
	}

	private void preserveOpaqueDepthBeforeOverwrite(final int w, final int h) {
		if (!this.needsDepth1 || !this.opaqueDepthValid || !this.depth1AliasesDepth0) {
			return;
		}
		this.ensureDepth1Target(w, h);
		if (this.depth1Tex != 0 && this.depth1View != 0) {
			int tmpTex = this.depth0Tex;
			int tmpView = this.depth0View;
			this.depth0Tex = this.depth1Tex;
			this.depth0View = this.depth1View;
			this.depth1Tex = tmpTex;
			this.depth1View = tmpView;
			this.depth1AliasesDepth0 = false;
		}
	}

	@Override
	public void refreshBlockIds() {
		if (this.closed) {
			return;
		}
		float[] ids = ShaderBlockIds.table;
		int rows = Math.max(1, (ids.length + 255) / 256);
		byte[] idBytes = new byte[256 * rows * 4];
		for (int i = 0; i < ids.length; i++) {
			int v = Math.max(0, (int) ids[i]);
			idBytes[i * 4] = (byte) v;
			idBytes[i * 4 + 1] = (byte) (v >> 8);
			idBytes[i * 4 + 2] = (byte) (v >> 16);
			idBytes[i * 4 + 3] = (byte) 255;
		}
		int[] blockId = uploadRgbaTexture(256, rows, idBytes, "sp-block-ids");
		int oldView = this.blockIdView;
		int oldTex = this.blockIdTex;
		this.blockIdTex = blockId[0];
		this.blockIdView = blockId[1];
		destroySafe(oldView);
		destroySafe(oldTex);
		this.invalidateAllBindGroups();
		this.hookStateVersion++;
	}

	@Override
	public boolean beforeTranslucent() {
		if (!this.worldFrame || !this.worldRan || this.midDeferred || this.depthSnapshotted || this.broken
			|| this.shadowMode || ShaderPackRuntime.debugPasses >= 0) {
			return false;
		}
		if (!this.hasDeferredPasses && !this.hasPreparePasses && !this.needsOpaqueDepth) {
			return false;
		}
		int w = this.worldWidth;
		int h = this.worldHeight;
		if (w <= 0 || h <= 0 || this.worldMainDepthView == 0 || this.depth0View == 0) {
			return false;
		}
		try {
			WebGpuPackBridge.endActivePhysicalPass();
			this.resetActivePassTracking();
			this.flushWorldWrittenMips();

			// Convert reversed-Z mainDepth (1.0 - d) into depthtex0 (r32float); alias depthtex1 to depthtex0
			// with zero full-screen copy until renderUnchecked() swaps them right before translucent depth overwrite.
			WebGpuPackBridge.prepDepth(this.worldMainDepthView, this.depth0View, 0, 0, "");
			this.depth1AliasesDepth0 = true;
			this.depthSnapshotted = true;
			this.opaqueDepthValid = true;

			if (!this.hasDeferredPasses && !this.hasPreparePasses) {
				return true;
			}

			// Copy vanilla sky / non-world pixels from mainColor into colortex[sceneTarget], then run deferred*
			this.runPrepSceneIfNeeded(w, h);
			this.worldUniforms.setRenderStage(ShaderUniforms.STAGE_NONE);
			for (int i = 0, n = this.passes.size(); i < n; i++) {
				WgpuPass p = this.passes.get(i);
				if (p.name.startsWith("deferred")) {
					if (p.enabledExpr != null && !this.worldUniforms.evalEnabled(p.enabledExpr)) {
						continue;
					}
					this.runFullscreenPass(p, this.worldUniforms, w, h);
				}
			}

			// Copy targets that translucent passes both read and write to avoid WebGPU read+write hazards
			int rwMask = this.translucentReadWriteMask;
			for (int idx = 0; rwMask != 0 && idx < ShaderPack.MAX_COLOR_TARGETS; idx++, rwMask >>>= 1) {
				if ((rwMask & 1) == 0) {
					continue;
				}
				Target t = this.targets[idx];
				if (t == null || t.mainTex == 0 || t.altTex == t.mainTex) {
					continue;
				}
				boolean side = this.flipped[idx];
				int src = side ? t.altTex : t.mainTex;
				int dst = side ? t.mainTex : t.altTex;
				WebGpuPackBridge.copyTexture(src, dst, t.width, t.height);
				this.markColorMipStale(t, dst);
			}
			this.midDeferred = true;
			this.hookStateVersion++;
			return true;
		} catch (RuntimeException e) {
			this.fail("WebGPU beforeTranslucent failed: " + e);
			return false;
		}
	}

	@Override
	public void endWorldPass() {
		this.worldFrame = false;
		this.shadowMode = false;
		this.prepassMode = false;
		this.prepassDone = false;
		this.lodDrawActive = false;
		this.lodGrainSampler = false;
		this.cloudDrawActive = false;
		this.hookStateVersion++;
		this.resetActivePassTracking();
	}

	@Override
	public void setLodDrawState(final boolean active, final boolean grainSampler) {
		boolean wantGrain = active && grainSampler;
		if (this.lodDrawActive != active || this.lodGrainSampler != wantGrain) {
			this.lodDrawActive = active;
			this.lodGrainSampler = wantGrain;
			this.hookStateVersion++;
		}
	}

	@Override
	public void setCloudDrawState(final boolean active) {
		if (this.cloudDrawActive != active) {
			this.cloudDrawActive = active;
			this.hookStateVersion++;
		}
	}

	@Override
	public String cloudsSetting() {
		return this.cloudsSetting;
	}

	@Override
	public boolean isCloudsDisabled() {
		return this.cloudsDisabled;
	}

	@Override
	public boolean isWebGpuInstancedTerrainActive() {
		return this.ready && !this.broken && this.instancedTerrain && this.terrainPass != null;
	}

	@Override
	public void render(final GpuTexture mainColor, final GpuTexture mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		if (!this.ready || this.broken) {
			return;
		}
		try {
			this.renderUnchecked(mainColor, mainDepth, w, h, uniforms);
		} catch (RuntimeException e) {
			this.fail("WebGPU render failed: " + e);
		}
	}

	private void renderUnchecked(final GpuTexture mainColor, final GpuTexture mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		this.worldFrame = false;
		uniforms.setRenderStage(ShaderUniforms.STAGE_NONE);
		WebGpuPackBridge.endActivePhysicalPass();
		this.resetActivePassTracking();

		if (!this.prepareRanThisFrame) {
			this.beginFrameRing();
		}
		this.ensureMainViews(mainColor, mainDepth);
		boolean mid = this.midDeferred && this.width == w && this.height == h;
		boolean snapped = this.depthSnapshotted && this.width == w && this.height == h;
		this.midDeferred = false;
		this.depthSnapshotted = false;
		this.opaqueDepthValid = mid || snapped;

		this.ensureSize(w, h);
		this.flushWorldWrittenMips();

		if (mid) {
			// Swap depth0 <-> depth1 (zero-copy!) so depth1 preserves opaque depth before depth0 receives translucent depth
			this.preserveOpaqueDepthBeforeOverwrite(w, h);
			WebGpuPackBridge.prepDepth(this.worldMainDepthView, this.depth0View, 0, 0, "");
		} else {
			if (!this.prepareRanThisFrame) {
				this.clearTargetsForFrame(uniforms, this.hasPreparePasses);
				Arrays.fill(this.flipped, false);
				this.stageWrites.reset();
				this.sceneTargetPrepared = false;
				for (int i = 0, n = this.passes.size(); i < n; i++) {
					WgpuPass p = this.passes.get(i);
					if (p.name.startsWith("prepare")) {
						if (p.enabledExpr != null && !uniforms.evalEnabled(p.enabledExpr)) {
							continue;
						}
						this.runFullscreenPass(p, uniforms, w, h);
						for (int idx : p.drawBuffers) {
							if (idx == this.sceneTarget) {
								this.sceneTargetPrepared = true;
							}
						}
					}
				}
			}
			if (this.opaqueDepthValid) {
				this.preserveOpaqueDepthBeforeOverwrite(w, h);
			}
			WebGpuPackBridge.prepDepth(this.worldMainDepthView, this.depth0View, 0, 0, "");
			if (!this.opaqueDepthValid) {
				this.depth1AliasesDepth0 = true;
				this.opaqueDepthValid = true;
			}
			this.runPrepSceneIfNeeded(w, h);
			for (int i = 0, n = this.passes.size(); i < n; i++) {
				WgpuPass p = this.passes.get(i);
				if (p.name.startsWith("deferred")) {
					if (p.enabledExpr != null && !uniforms.evalEnabled(p.enabledExpr)) {
						continue;
					}
					this.runFullscreenPass(p, uniforms, w, h);
				}
			}
		}

		// composite* and final passes in exact Iris order
		int passIndex = 0;
		boolean finalRan = false;
		int debugPasses = ShaderPackRuntime.debugPasses;
		int debugShow = ShaderPackRuntime.debugShow;
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			WgpuPass p = this.passes.get(i);
			if (p.name.startsWith("prepare") || p.name.startsWith("deferred")) {
				continue;
			}
			if (p.enabledExpr != null && !uniforms.evalEnabled(p.enabledExpr)) {
				continue;
			}
			if (debugPasses >= 0 && passIndex >= debugPasses) {
				break;
			}
			passIndex++;
			if (p.isFinal) {
				if (debugShow >= 0) {
					continue;
				}
				this.runFinalPass(p, uniforms, w, h);
				finalRan = true;
				continue;
			}
			this.runFullscreenPass(p, uniforms, w, h);
		}

		if (!finalRan && this.copyPipe != 0 && this.worldMainColorView != 0) {
			int show = debugShow >= 0 && debugShow < ShaderPack.MAX_COLOR_TARGETS && this.targets[debugShow] != null
				? debugShow : this.sceneTarget;
			Target st = this.targets[show];
			if (st != null && st.mainView != 0) {
				int srcView = this.flipped[st.index] ? st.altView : st.mainView;
				int bg = this.getOrCreateCopyBg(srcView);
				WebGpuPackBridge.fullscreenDrawSingle(this.copyPipe, bg, -1, this.worldMainColorView, true, 0, w, h);
			}
		}

		// Persistent buffers (!clear) swap so next frame always reads from main
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t != null && !t.clear && this.flipped[i] && t.altTex != t.mainTex) {
				int tmpTex = t.mainTex;
				int tmpView = t.mainView;
				int tmpBase = t.mainBaseView;
				t.mainTex = t.altTex;
				t.mainView = t.altView;
				t.mainBaseView = t.altBaseView;
				t.altTex = tmpTex;
				t.altView = tmpView;
				t.altBaseView = tmpBase;
				int bit = 1 << i;
				if (((this.staleColorMainMask & bit) != 0) != ((this.staleColorAltMask & bit) != 0)) {
					this.staleColorMainMask ^= bit;
					this.staleColorAltMask ^= bit;
				}
			}
		}

		this.flushRingUbo();
		this.prepareRanThisFrame = false;
	}

	private void runPrepSceneIfNeeded(final int w, final int h) {
		Target t0 = this.target(this.sceneTarget);
		if (t0 == null || t0.format.intKind != 0 || t0.mainBaseView == 0 || this.worldMainColorView == 0 || this.depth0View == 0) {
			return;
		}
		boolean direct = this.directScene && this.worldRan;
		boolean keepSky = direct ? (this.sceneTargetPrepared || this.skyBasicRanThisFrame || this.packedSceneTarget)
			: this.sceneTargetPrepared;
		// When directScene wrote pack geometry straight into colortex[sceneTarget] (marking mainColor.a = 0),
		// keepSky discards all sky pixels, and no un-overridden vanilla world draw touched mainColor,
		// prepScene would discard 100% of fragments -> skip the entire full-screen render pass!
		if (direct && keepSky && !this.vanillaWorldDrewToMainColor) {
			return;
		}
		this.ensurePrepScenePipeline(t0.format.wgpu);
		if (this.prepScenePipe == 0) {
			return;
		}
		int sliceOff = this.allocateRingSlice(16);
		long addr = this.ringCpuAddr + sliceOff;
		MemoryUtil.memPutFloat(addr, keepSky ? 1.0F : 0.0F);
		MemoryUtil.memPutFloat(addr + 4L, direct ? 1.0F : 0.0F);
		MemoryUtil.memPutFloat(addr + 8L, 0.0F);
		MemoryUtil.memPutFloat(addr + 12L, 0.0F);

		int bg = this.getOrCreatePrepSceneBg(this.ringBufHandle, this.worldMainColorView, this.depth0View);
		int dstView = this.flipped[t0.index] ? t0.altBaseView : t0.mainBaseView;
		int dstTex = this.flipped[t0.index] ? t0.altTex : t0.mainTex;
		WebGpuPackBridge.fullscreenDrawSingle(this.prepScenePipe, bg, sliceOff, dstView, false, 0, w, h);
		this.markColorMipStale(t0, dstTex);
	}

	static boolean hasDiscardStatement(final String src) {
		if (src == null || src.isEmpty()) {
			return false;
		}
		int n = src.length();
		boolean inLineComment = false;
		boolean inBlockComment = false;
		for (int i = 0; i < n; i++) {
			char c = src.charAt(i);
			if (inLineComment) {
				if (c == '\n') {
					inLineComment = false;
				}
				continue;
			}
			if (inBlockComment) {
				if (c == '*' && i + 1 < n && src.charAt(i + 1) == '/') {
					inBlockComment = false;
					i++;
				}
				continue;
			}
			if (c == '/' && i + 1 < n) {
				char nxt = src.charAt(i + 1);
				if (nxt == '/') {
					inLineComment = true;
					i++;
					continue;
				}
				if (nxt == '*') {
					inBlockComment = true;
					i++;
					continue;
				}
			}
			if (c == 'd' && i + 7 <= n && src.regionMatches(i, "discard", 0, 7)) {
				boolean prevOk = i == 0 || !isShaderIdentChar(src.charAt(i - 1));
				boolean nextOk = (i + 7 == n) || !isShaderIdentChar(src.charAt(i + 7));
				if (prevOk && nextOk) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isShaderIdentChar(final char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
	}

	private static boolean passHasAnyBlend(final WgpuPass p) {
		return p.hasCustomBlend && (!p.blendOff || (p.perBufferBlend != null && !p.perBufferBlend.isEmpty()));
	}

	private void runFullscreenPass(final WgpuPass p, final ShaderUniforms uniforms, final int w, final int h) {
		if (p.primaryPipeHandle == 0) {
			return;
		}
		int[] db = p.drawBuffers;
		int len = db == null ? 0 : Math.min(db.length, this.maxColorAttachments);
		int baseW = w;
		int baseH = h;
		boolean foundBase = false;
		boolean anyTarget = false;
		for (int i = 0; i < len; i++) {
			int idx = db[i];
			if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS || this.targets[idx] == null) {
				this.scratchViews[i] = 0;
				this.scratchTexHandles[i] = 0;
			} else {
				Target t = this.targets[idx];
				boolean writeMain = this.flipped[idx];
				this.scratchViews[i] = writeMain ? t.mainBaseView : t.altBaseView;
				this.scratchTexHandles[i] = writeMain ? t.mainTex : t.altTex;
				if (this.scratchViews[i] > 0) {
					anyTarget = true;
				}
				if (!foundBase && t.width > 0 && t.height > 0) {
					baseW = t.width;
					baseH = t.height;
					foundBase = true;
				}
			}
		}
		if (!anyTarget) {
			return;
		}

		this.flushSampledMipmaps(p);
		int dynOff = p.uboSize > 0 ? this.packPassUniforms(p, uniforms, false) : -1;
		int bg = this.getOrCreatePassBindGroup(p, null, null, null, null, null, this.scratchTexHandles, len);
		int vw = Math.max(1, Math.round(baseW * p.scaleX));
		int vh = Math.max(1, Math.round(baseH * p.scaleY));
		// Avoid tile-memory DRAM loads on Mali/Adreno/Intel GPUs when a non-blended, non-discard
		// fullscreen pass unconditionally overwrites 100% of an attachment.
		int clearFlags = 0;
		if (!passHasAnyBlend(p) && !p.hasDiscard && p.scaleX >= 1.0F && p.scaleY >= 1.0F) {
			int outMask = p.outputLocMask;
			for (int i = 0; i < len; i++) {
				if (this.scratchViews[i] <= 0 || (outMask & (1 << i)) == 0) {
					continue;
				}
				int idx = db[i];
				if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) {
					Target t = this.targets[idx];
					if (t != null && t.width == vw && t.height == vh) {
						clearFlags |= 1 << i;
					}
				}
			}
		}
		WebGpuPackBridge.fullscreenDrawViews(p.primaryPipeHandle, bg, dynOff, this.scratchViews, len, clearFlags, 0, vw, vh);

		for (int i = 0; i < len; i++) {
			int idx = db[i];
			if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS || this.targets[idx] == null) {
				continue;
			}
			Target writtenTarget = this.targets[idx];
			int writtenTex = this.scratchTexHandles[i];
			int bit = 1 << idx;
			this.stageWrites.publish(p.postStage, bit, i, p.outputLocMask, p.flipMask, p.flipValue);
			if (writtenTarget.altTex != writtenTarget.mainTex && ((p.flipMask & bit) == 0 || (p.flipValue & bit) != 0)) {
				this.flipped[idx] = !this.flipped[idx];
			}
			this.markColorMipStale(writtenTarget, writtenTex);
		}
	}

	private void runFinalPass(final WgpuPass p, final ShaderUniforms uniforms, final int w, final int h) {
		if (p.primaryPipeHandle == 0 || this.worldMainColorView == 0) {
			return;
		}
		this.flushSampledMipmaps(p);
		int dynOff = p.uboSize > 0 ? this.packPassUniforms(p, uniforms, false) : -1;
		this.scratchTexHandles[0] = this.worldMainColorTex;
		int bg = this.getOrCreatePassBindGroup(p, null, null, null, null, null, this.scratchTexHandles, 1);
		boolean clearMain = !passHasAnyBlend(p) && !p.hasDiscard && p.scaleX >= 1.0F && p.scaleY >= 1.0F && (p.outputLocMask & 1) != 0;
		WebGpuPackBridge.fullscreenDrawSingle(p.primaryPipeHandle, bg, dynOff, this.worldMainColorView, clearMain, 0, w, h);
	}

	private void markColorMipStale(final Target t, final int tex) {
		if (t == null || !t.mipmap || tex == 0) {
			return;
		}
		int bit = 1 << t.index;
		if (tex == t.mainTex) {
			this.staleColorMainMask |= bit;
		} else if (tex == t.altTex) {
			this.staleColorAltMask |= bit;
		}
	}

	private boolean consumeColorMipStale(final Target t, final int tex) {
		if (t == null || tex == 0) {
			return false;
		}
		int bit = 1 << t.index;
		if (tex == t.mainTex) {
			if ((this.staleColorMainMask & bit) == 0) {
				return false;
			}
			this.staleColorMainMask &= ~bit;
			return true;
		}
		if (tex == t.altTex) {
			if ((this.staleColorAltMask & bit) == 0) {
				return false;
			}
			this.staleColorAltMask &= ~bit;
			return true;
		}
		return false;
	}

	private void flushWorldWrittenMips() {
		int mask = this.worldWrittenTargetsMask;
		if (mask == 0) {
			return;
		}
		this.worldWrittenTargetsMask = 0;
		for (int i = 0; mask != 0 && i < ShaderPack.MAX_COLOR_TARGETS; i++, mask >>>= 1) {
			if ((mask & 1) == 0) {
				continue;
			}
			Target t = this.targets[i];
			if (t != null && t.mipmap) {
				this.markColorMipStale(t, this.flipped[i] ? t.altTex : t.mainTex);
			}
		}
	}

	private void flushSampledMipmaps(final WgpuPass p) {
		if ((this.staleColorMainMask | this.staleColorAltMask | this.staleShadowColorMask) == 0 || p.samplers == null) {
			return;
		}
		for (int i = 0; i < p.samplers.length; i++) {
			SamplerSlot s = p.samplers[i];
			if (s.semanticKind == K_COLOR) {
				int idx = s.semanticIndex;
				if (s.initialView != 0 && this.stageWrites.initial(p.postStage, idx)) {
					continue;
				}
				Target t = (idx >= 0 && idx < this.targets.length) ? this.targets[idx] : null;
				if (t != null && t.mipmap && (p.mipmapMask & (1 << idx)) != 0) {
					int tex = this.readableColorTex(t);
					if (this.consumeColorMipStale(t, tex)) {
						WebGpuPackBridge.endActivePhysicalPass();
						this.resetActivePassTracking();
						WebGpuPackBridge.generateMipmaps(tex, t.format.wgpu, t.width, t.height, t.mipLevels);
					}
				}
			} else if (s.semanticKind == K_SHADOW_COLOR && !this.shadowMode) {
				int sIdx = s.semanticIndex;
				if (sIdx >= 0 && sIdx < this.shadowColorTex.length && this.shadowColorTex[sIdx] != 0
					&& this.shadowColorMips[sIdx] > 1 && (this.staleShadowColorMask & (1 << sIdx)) != 0) {
					this.staleShadowColorMask &= ~(1 << sIdx);
					WebGpuPackBridge.endActivePhysicalPass();
					this.resetActivePassTracking();
					WebGpuPackBridge.generateMipmaps(this.shadowColorTex[sIdx], this.shadowColorFmts[sIdx].wgpu,
						this.shadowRes, this.shadowRes, this.shadowColorMips[sIdx]);
				}
			}
		}
	}

	@Override
	public boolean isActive() {
		return this.ready && this.worldFrame && !this.broken && this.terrainPass != null;
	}

	@Override
	public int stateVersion() {
		return this.hookStateVersion;
	}

	@Override
	public int overridePipelineHandle(final Object renderPass, final Object vanillaBackendPipeline, final int vanillaPipeId,
		final int[] vanillaTexHandles, final int[] vanillaSampHandles, final int[] vanillaUboHandles,
		final int[] vanillaUboOffsets, final int[] vanillaUboSizes, final int[] outResult) {
		if (!this.isActive() || vanillaBackendPipeline == null) {
			return 0;
		}
		VanillaRoute route = this.routeForVanillaPipeline(vanillaBackendPipeline);
		if (this.shadowMode) {
			return this.overrideShadowDraw(renderPass, route, vanillaTexHandles, vanillaSampHandles,
				vanillaUboHandles, vanillaUboOffsets, vanillaUboSizes, outResult);
		}
		if (!route.valid || route.role == null) {
			// Vanilla draw (GUI, debug, outline, or vertex-less clouds): restore vanilla/scene target pass
			this.restoreVanillaPassIfNeeded(renderPass);
			return 0;
		}

		WgpuPass want;
		if (this.cloudDrawActive) {
			if (this.cloudsDisabled) {
				return -1;
			}
			WorldProgramGroup cg = this.resolveWorldGroup("gbuffers_clouds");
			want = cg != null ? cg.pass : null;
		} else {
			switch (route.roleKind) {
				case VanillaRoute.ROLE_SOLID:
					want = this.terrainSolidPass;
					break;
				case VanillaRoute.ROLE_CUTOUT:
					want = this.terrainCutoutPass;
					break;
				case VanillaRoute.ROLE_TRANSLUCENT:
					want = this.waterPass != null ? this.waterPass : this.terrainPass;
					break;
				case VanillaRoute.ROLE_WORLD_GROUP: {
					WorldProgramGroup g;
					if (route.cachedGroupGen == this.worldGroupsGen) {
						g = route.cachedGroup;
					} else {
						g = this.resolveWorldGroup(route.role);
						route.cachedGroup = g;
						route.cachedGroupGen = this.worldGroupsGen;
					}
					want = g != null ? g.pass : null;
					break;
				}
				default:
					want = null;
					break;
			}
		}
		if (want == null) {
			this.restoreVanillaPassIfNeeded(renderPass);
			return 0;
		}

		// WebLOD / Distant Horizons draws did not run in the vanilla pre-pass, so bypass depthPass/afterDepthPass.
		boolean depthPass = !this.lodDrawActive && route.opaqueTerrain && this.prepassMode
			&& want.depthOnly != null && want.depthOnly.primaryPipeHandle != 0;
		boolean afterDepthPass = !this.lodDrawActive && route.opaqueTerrain && this.prepassDone && !this.prepassMode
			&& want.depthOnly != null && want.afterPrepassPipeHandle != 0;
		WgpuPass run = depthPass ? want.depthOnly : want;

		// Build attachment list for this draw
		int colorCount = 0;
		if (!depthPass) {
			int dbLen = Math.min(want.drawBuffers.length, this.maxColorAttachments);
			boolean marked = this.directScene && want.marksScene && !this.midDeferred && dbLen < this.maxColorAttachments;
			for (int i = 0; i < dbLen; i++) {
				int idx = want.drawBuffers[i];
				if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS || this.targets[idx] == null) {
					this.scratchViews[i] = 0;
					this.scratchTexHandles[i] = 0;
					this.scratchFormats[i] = null;
				} else {
					Target t = this.targets[idx];
					boolean side = this.flipped[idx];
					if (!this.midDeferred && !this.directScene && idx == this.sceneTarget) {
						this.scratchViews[i] = this.worldMainColorView;
						this.scratchTexHandles[i] = this.worldMainColorTex;
						this.scratchFormats[i] = this.worldMainColorFmt;
					} else {
						this.scratchViews[i] = side ? t.altBaseView : t.mainBaseView;
						this.scratchTexHandles[i] = side ? t.altTex : t.mainTex;
						this.scratchFormats[i] = t.format.wgpu;
						if (t.mipmap) {
							this.worldWrittenTargetsMask |= 1 << idx;
						}
					}
				}
			}
			colorCount = dbLen;
			if (marked) {
				this.scratchViews[dbLen] = this.worldMainColorView;
				this.scratchTexHandles[dbLen] = this.worldMainColorTex;
				this.scratchFormats[dbLen] = this.worldMainColorFmt;
				colorCount = dbLen + 1;
			}
		}

		// Resolve or trigger async compilation of the exact WebGPU RenderPipeline
		int pipeHandle;
		int constSlot;
		if (route.terrain && run.terrainLayout) {
			pipeHandle = depthPass ? run.primaryPipeHandle
				: (afterDepthPass ? run.afterPrepassPipeHandle : run.primaryPipeHandle);
			constSlot = run.primaryConstVbSlot;
			// If directScene/non-directScene target format or non-multidraw vertex layout differs from primary, use dynamic variant
			if (!depthPass && !afterDepthPass && !matchesPrimaryTerrainConfig(route, this.scratchFormats, colorCount, run)) {
				PipelineVariant pv = this.getOrCompileWorldVariant(run, route, this.scratchFormats, colorCount,
					"depth32float", route.depthWrite, route.depthCompare, route.depthBias, route.depthSlope,
					route.cullEnabled, route.translucent || route.blendEnabled);
				if (pv == null || pv.pipeHandle <= 0) {
					this.restoreVanillaPassIfNeeded(renderPass);
					return 0;
				}
				pipeHandle = pv.pipeHandle;
				constSlot = pv.constVbSlot;
			}
		} else {
			PipelineVariant pv = this.getOrCompileWorldVariant(run, route, this.scratchFormats, colorCount,
				"depth32float", route.depthWrite, route.depthCompare, route.depthBias, route.depthSlope,
				route.cullEnabled, this.cloudDrawActive || route.translucent || route.blendEnabled);
			if (pv == null || pv.pipeHandle <= 0) {
				if ((route.celestial || this.cloudDrawActive) && pv != null && pv.pipeHandle == 0) {
					return -1;
				}
				// Async pipeline still compiling in Dawn: let vanilla draw cleanly until ready
				this.restoreVanillaPassIfNeeded(renderPass);
				return 0;
			}
			pipeHandle = pv.pipeHandle;
			constSlot = pv.constVbSlot;
		}
		if (pipeHandle <= 0) {
			this.restoreVanillaPassIfNeeded(renderPass);
			return 0;
		}

		// Flush any stale mipmaps before opening/switching physical render pass
		this.flushSampledMipmaps(run);

		// Switch physical WebGPU RenderPass ONLY when MRT color/depth attachments actually changed
		this.switchWorldPassIfChanged(this.scratchViews, this.scratchFormats, colorCount,
			this.worldMainDepthView, "depth32float", false, 0.0F, this.worldWidth, this.worldHeight, true);

		// Update per-draw uniforms and pack dynamic UBO slice
		int stage = this.cloudDrawActive ? ShaderUniforms.STAGE_CLOUDS : route.renderStage;
		if (!this.cloudDrawActive && route.celestial) {
			String passLabel = WebGpuPackBridge.renderPassLabel(renderPass);
			if ("Moon".equals(passLabel)) {
				stage = ShaderUniforms.STAGE_MOON;
			} else if ("End flash".equals(passLabel)) {
				stage = ShaderUniforms.STAGE_SKY;
			} else {
				stage = ShaderUniforms.STAGE_SUN;
			}
		}
		this.worldUniforms.setRenderStage(stage);
		if (!want.hasCustomAlphaTest) {
			this.worldUniforms.setAlphaTestRef(this.cloudDrawActive ? 0.01F : route.alphaTestRef);
		}
		this.worldUniforms.setUseDynTextureMat(!this.cloudDrawActive && route.useDynTextureMat);
		if (route.sky) {
			this.skyBasicRanThisFrame = true;
		}
		int packDynOff = this.packPassUniforms(run, this.worldUniforms, false);
		int bgHandle = this.getOrCreatePassBindGroup(run, vanillaTexHandles, vanillaSampHandles,
			vanillaUboHandles, vanillaUboOffsets, vanillaUboSizes, this.scratchTexHandles, colorCount);
		if (bgHandle <= 0) {
			this.restoreVanillaPassIfNeeded(renderPass);
			return 0;
		}

		// Populate dynamic offsets matching run.dynamicBlocks ascending binding order
		int dyn0 = -1;
		int dyn1 = -1;
		for (int i = 0; i < run.dynamicBlocks.length && i < 2; i++) {
			int off = resolveDynamicBlockOffset(run.dynamicBlocks[i], packDynOff, vanillaUboHandles, vanillaUboOffsets);
			if (i == 0) {
				dyn0 = off;
			} else {
				dyn1 = off;
			}
		}

		outResult[0] = pipeHandle;
		outResult[1] = bgHandle;
		outResult[2] = dyn0;
		outResult[3] = dyn1;
		outResult[4] = constSlot >= 0 ? this.constVbHandle : 0;
		outResult[5] = constSlot;
		this.worldRan = true;
		return 1;
	}

	private int overrideShadowDraw(final Object renderPass, final VanillaRoute route,
		final int[] vanillaTexHandles, final int[] vanillaSampHandles, final int[] vanillaUboHandles,
		final int[] vanillaUboOffsets, final int[] vanillaUboSizes, final int[] outResult) {
		if (this.lodDrawActive || !route.opaqueTerrain) {
			return -1; // Skip WebLOD and non-opaque-terrain draws during shadow map pass
		}
		boolean solid = route.roleKind == VanillaRoute.ROLE_SOLID;
		WgpuPass sp = solid ? this.shadowSolidPass : this.shadowCutoutPass;
		if (sp == null || sp.primaryPipeHandle == 0 || this.shadowView == 0) {
			return -1;
		}

		int[] sdb = sp.compiledShadowDrawBuffers != null ? sp.compiledShadowDrawBuffers : EMPTY_INTS;
		int colorCount = sdb.length;
		for (int i = 0; i < colorCount; i++) {
			int idx = sdb[i];
			if (idx >= 0 && idx < this.shadowColorBaseView.length && this.shadowColorBaseView[idx] != 0) {
				this.scratchViews[i] = this.shadowColorBaseView[idx];
				this.scratchTexHandles[i] = this.shadowColorTex[idx];
				this.scratchFormats[i] = this.shadowColorFmts[idx].wgpu;
			} else {
				this.scratchViews[i] = 0;
				this.scratchTexHandles[i] = 0;
				this.scratchFormats[i] = null;
			}
		}

		boolean clearDepth = this.shadowClearPending;
		this.shadowClearPending = false;
		this.switchWorldPassIfChanged(this.scratchViews, this.scratchFormats, colorCount,
			this.shadowView, "depth32float", clearDepth, 1.0F, this.shadowRes, this.shadowRes, true);
		// Preserve 1px cleared border rim on shadowtex0/shadowcolor* under CLAMP_TO_EDGE without touching vanilla FrontendRenderPass scissor.
		if (this.shadowRes > 2) {
			WebGpuPackBridge.setActivePassScissor(1, 1, this.shadowRes - 2, this.shadowRes - 2);
		}

		this.worldUniforms.setRenderStage(solid ? ShaderUniforms.STAGE_TERRAIN_SOLID : ShaderUniforms.STAGE_TERRAIN_CUTOUT);
		if (!sp.hasCustomAlphaTest) {
			this.worldUniforms.setAlphaTestRef(solid ? 0.0F : 0.1F);
		}
		int packDynOff = this.packPassUniforms(sp, this.worldUniforms, true);
		int bgHandle = this.getOrCreatePassBindGroup(sp, vanillaTexHandles, vanillaSampHandles,
			vanillaUboHandles, vanillaUboOffsets, vanillaUboSizes, this.scratchTexHandles, colorCount);

		int dyn0 = -1;
		int dyn1 = -1;
		for (int i = 0; i < sp.dynamicBlocks.length && i < 2; i++) {
			int off = resolveDynamicBlockOffset(sp.dynamicBlocks[i], packDynOff, vanillaUboHandles, vanillaUboOffsets);
			if (i == 0) {
				dyn0 = off;
			} else {
				dyn1 = off;
			}
		}

		outResult[0] = sp.primaryPipeHandle;
		outResult[1] = bgHandle;
		outResult[2] = dyn0;
		outResult[3] = dyn1;
		outResult[4] = sp.primaryConstVbSlot >= 0 ? this.constVbHandle : 0;
		outResult[5] = sp.primaryConstVbSlot;
		return 1;
	}

	@Override
	public void onPassClosing(final Object renderPass) {
		this.resetActivePassTracking();
	}

	@Override
	public void onBeforeSubmit() {
		this.flushRingUbo();
	}

	private void restoreVanillaPassIfNeeded(final Object renderPass) {
		if (!this.midDeferred && !this.shadowMode) {
			this.vanillaWorldDrewToMainColor = true;
		}
		if (this.midDeferred) {
			Target t0 = this.targets[this.sceneTarget];
			if (t0 != null && t0.mainBaseView != 0) {
				int sceneView = this.flipped[t0.index] ? t0.altBaseView : t0.mainBaseView;
				this.scratchViews[0] = sceneView;
				this.scratchFormats[0] = t0.format.wgpu;
				this.switchWorldPassIfChanged(this.scratchViews, this.scratchFormats, 1,
					this.worldMainDepthView, "depth32float", false, 0.0F, this.worldWidth, this.worldHeight, true);
				if (t0.mipmap) {
					this.worldWrittenTargetsMask |= 1 << this.sceneTarget;
				}
				return;
			}
		}
		if (this.worldMainColorView != 0
			&& (this.activePassIsPack || this.activeColorCount != 1
				|| this.activeColorViews[0] != this.worldMainColorView
				|| this.activeDepthView != this.worldMainDepthView)) {
			this.scratchViews[0] = this.worldMainColorView;
			this.scratchFormats[0] = this.worldMainColorFmt;
			this.switchWorldPassIfChanged(this.scratchViews, this.scratchFormats, 1,
				this.worldMainDepthView, "depth32float", false, 0.0F, this.worldWidth, this.worldHeight, false);
		}
	}

	private void switchWorldPassIfChanged(final int[] colorViews, final String[] colorFmts,
		final int colorCount, final int depthView, final String depthFmt, final boolean clearDepth,
		final float clearDepthVal, final int w, final int h, final boolean isPackPass) {
		if (!clearDepth && this.activeColorCount == colorCount && this.activeDepthView == depthView
			&& this.activePassW == w && this.activePassH == h) {
			boolean same = true;
			for (int i = 0; i < colorCount; i++) {
				if (this.activeColorViews[i] != colorViews[i]) {
					same = false;
					break;
				}
			}
			if (same) {
				this.activePassIsPack = isPackPass;
				return;
			}
		}
		WebGpuPackBridge.switchActivePass(colorViews, colorFmts, colorCount,
			depthView, depthFmt, false, 0.0F, 0.0F, 0.0F, 0.0F, clearDepth, clearDepthVal);
		for (int i = 0; i < colorCount; i++) {
			this.activeColorViews[i] = colorViews[i];
		}
		this.activeColorCount = colorCount;
		this.activeDepthView = depthView;
		this.activePassW = w;
		this.activePassH = h;
		this.activePassIsPack = isPackPass;
	}

	private void resetActivePassTracking() {
		this.activeColorCount = -1;
		this.activeDepthView = -1;
		this.activePassW = -1;
		this.activePassH = -1;
		this.activePassIsPack = false;
		this.hookStateVersion++;
	}

	private boolean matchesPrimaryTerrainConfig(final VanillaRoute route, final String[] colorFmts,
		final int colorCount, final WgpuPass run) {
		if (this.instancedTerrain && !route.hasInstanceLayout) {
			return false;
		}
		int dbLen = Math.min(run.drawBuffers.length, this.maxColorAttachments);
		int expectCount = dbLen + (this.directScene && run.marksScene && dbLen < this.maxColorAttachments ? 1 : 0);
		if (colorCount != expectCount) {
			return false;
		}
		for (int i = 0; i < dbLen; i++) {
			int idx = run.drawBuffers[i];
			String expected;
			if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS && this.targets[idx] != null) {
				expected = (!this.directScene && idx == this.sceneTarget) ? this.worldMainColorFmt : this.targets[idx].format.wgpu;
			} else {
				expected = null;
			}
			String actual = colorFmts[i];
			if (expected != actual && (expected == null || !expected.equals(actual))) {
				return false;
			}
		}
		return true;
	}

	private static void cacheWorldVariant(final WgpuPass pass, final VanillaRoute route,
		final String[] colorFmts, final int colorCount, final String depthFmt, final String depthCompare,
		final int depthBias, final float depthSlope, final int flags, final PipelineVariant pv) {
		if (colorCount > 8) {
			return;
		}
		pass.ensureVariantCache();
		int slot = pass.varCacheCount < WgpuPass.VAR_CACHE_CAP ? pass.varCacheCount++ : (WgpuPass.VAR_CACHE_CAP - 1);
		pass.varRoutes[slot] = route;
		pass.varColorCounts[slot] = colorCount;
		String[] dstFmts = pass.varColorFmts[slot];
		for (int i = 0; i < colorCount; i++) {
			dstFmts[i] = colorFmts[i];
		}
		pass.varDepthFmts[slot] = depthFmt;
		pass.varDepthCompares[slot] = depthCompare;
		pass.varDepthBiases[slot] = depthBias;
		pass.varDepthSlopes[slot] = depthSlope;
		pass.varFlags[slot] = flags;
		pass.varResults[slot] = pv;
	}

	private PipelineVariant getOrCompileWorldVariant(final WgpuPass pass, final VanillaRoute route,
		final String[] colorFmts, final int colorCount, final String depthFmt, final boolean depthWrite,
		final String depthCompare, final int depthBias, final float depthSlope, final boolean cullEnabled, final boolean vanillaBlend) {
		int flags = (depthWrite ? 1 : 0) | (cullEnabled ? 2 : 0) | (vanillaBlend ? 4 : 0);
		int vc = pass.varCacheCount;
		if (vc > 0 && colorCount <= 8) {
			for (int slot = 0; slot < vc; slot++) {
				if (pass.varRoutes[slot] == route
					&& pass.varColorCounts[slot] == colorCount
					&& pass.varFlags[slot] == flags
					&& pass.varDepthFmts[slot] == depthFmt
					&& pass.varDepthCompares[slot] == depthCompare
					&& pass.varDepthBiases[slot] == depthBias
					&& pass.varDepthSlopes[slot] == depthSlope) {
					boolean fmtsMatch = true;
					String[] cachedFmts = pass.varColorFmts[slot];
					for (int i = 0; i < colorCount; i++) {
						if (cachedFmts[i] != colorFmts[i]) {
							fmtsMatch = false;
							break;
						}
					}
					if (fmtsMatch) {
						PipelineVariant hit = pass.varResults[slot];
						if (slot > 0) {
							int prev = slot - 1;
							VanillaRoute tr = pass.varRoutes[prev]; pass.varRoutes[prev] = pass.varRoutes[slot]; pass.varRoutes[slot] = tr;
							int tc = pass.varColorCounts[prev]; pass.varColorCounts[prev] = pass.varColorCounts[slot]; pass.varColorCounts[slot] = tc;
							String[] tf = pass.varColorFmts[prev]; pass.varColorFmts[prev] = pass.varColorFmts[slot]; pass.varColorFmts[slot] = tf;
							String td = pass.varDepthFmts[prev]; pass.varDepthFmts[prev] = pass.varDepthFmts[slot]; pass.varDepthFmts[slot] = td;
							String tdc = pass.varDepthCompares[prev]; pass.varDepthCompares[prev] = pass.varDepthCompares[slot]; pass.varDepthCompares[slot] = tdc;
							int tb = pass.varDepthBiases[prev]; pass.varDepthBiases[prev] = pass.varDepthBiases[slot]; pass.varDepthBiases[slot] = tb;
							float ts = pass.varDepthSlopes[prev]; pass.varDepthSlopes[prev] = pass.varDepthSlopes[slot]; pass.varDepthSlopes[slot] = ts;
							int tfl = pass.varFlags[prev]; pass.varFlags[prev] = pass.varFlags[slot]; pass.varFlags[slot] = tfl;
							PipelineVariant tp = pass.varResults[prev]; pass.varResults[prev] = hit; pass.varResults[slot] = tp;
						}
						return hit;
					}
				}
			}
		}
		String[] defaultBlend = route.blendFactors != null ? route.blendFactors : (vanillaBlend ? ALPHA_BLEND : null);
		StringBuilder key = new StringBuilder(96);
		key.append(route.layoutKey).append('|').append(depthFmt).append(':')
			.append(depthWrite ? '1' : '0').append(':').append(depthCompare)
			.append(':').append(depthBias).append(':').append(depthSlope).append('|')
			.append(cullEnabled ? '1' : '0').append(':').append(defaultBlend == null ? "0" : route.blendKey);
		for (int i = 0; i < colorCount; i++) {
			key.append('|').append(colorFmts[i] == null ? "-" : colorFmts[i]);
		}
		String k = key.toString();
		PipelineVariant existing = pass.variants.get(k);
		if (existing != null) {
			cacheWorldVariant(pass, route, colorFmts, colorCount, depthFmt, depthCompare, depthBias, depthSlope, flags, existing);
			return existing;
		}
		int[] constSlotOut = new int[] {-1};
		String buffersJson = buildMatchedVertexBuffersJson(pass.attributes, route.layoutJson, constSlotOut);
		String label = pass.name + "#v" + (pass.variants.size() + 1);
		String descJson = this.buildPipelineDescriptorJson(label, pass, buffersJson, colorFmts, colorCount,
			depthFmt, depthWrite, depthCompare, depthBias, depthSlope, cullEnabled ? "back" : "none", defaultBlend);
		PipelineVariant pv = new PipelineVariant(constSlotOut[0]);
		pass.variants.put(k, pv);
		cacheWorldVariant(pass, route, colorFmts, colorCount, depthFmt, depthCompare, depthBias, depthSlope, flags, pv);
		WebGpuPackBridge.createPipelineAsync(descJson, pass.vertModHandle, pass.fragModHandle, pass.bglHandle,
			pipe -> {
				if (this.closed) {
					destroySafe(pipe);
					return;
				}
				pv.pipeHandle = pipe != 0 ? pipe : -1;
				this.hookStateVersion++;
			},
			err -> {
				if (this.closed) {
					return;
				}
				pv.pipeHandle = -1;
				this.hookStateVersion++;
				this.log.add(label + ": WebGPU variant error: " + firstLines(err, 2));
			});
		return pv;
	}

	private VanillaRoute routeForVanillaPipeline(final Object vanillaBackendPipeline) {
		VanillaRoute cached = this.vanillaRouteCache.get(vanillaBackendPipeline);
		if (cached != null) {
			return cached;
		}
		String loc = WebGpuPackBridge.pipelineLocation(vanillaBackendPipeline);
		String layoutJson = WebGpuPackBridge.pipelineVertexLayoutJson(vanillaBackendPipeline);
		boolean blend = WebGpuPackBridge.pipelineBlendEnabled(vanillaBackendPipeline);
		String[] blendFactors = WebGpuPackBridge.pipelineBlendFactors(vanillaBackendPipeline);
		boolean cull = WebGpuPackBridge.pipelineCullEnabled(vanillaBackendPipeline);
		boolean depthWrite = WebGpuPackBridge.pipelineDepthWrite(vanillaBackendPipeline);
		String depthCompare = WebGpuPackBridge.pipelineDepthCompare(vanillaBackendPipeline);
		int depthBias = WebGpuPackBridge.pipelineDepthBias(vanillaBackendPipeline);
		float depthSlope = WebGpuPackBridge.pipelineDepthSlope(vanillaBackendPipeline);
		VanillaRoute route = classifyVanillaPipeline(loc, layoutJson, blend, blendFactors, cull,
			depthWrite, depthCompare, depthBias, depthSlope);
		this.vanillaRouteCache.put(vanillaBackendPipeline, route);
		return route;
	}

	private static VanillaRoute classifyVanillaPipeline(final String rawLoc, final String layoutJson,
		final boolean blend, final String[] blendFactors, final boolean cull,
		final boolean depthWrite, final String depthCompare, final int depthBias, final float depthSlope) {
		if (rawLoc == null || rawLoc.isEmpty()) {
			return VANILLA_PASSTHROUGH;
		}
		String loc = rawLoc.toLowerCase(Locale.ROOT);
		int slash = loc.lastIndexOf('/');
		if (slash >= 0) {
			loc = loc.substring(slash + 1);
		}
		if (loc.contains("gui") || loc.contains("oit_") || loc.contains("debug")
			|| loc.contains("outline") || loc.equals("lines") || loc.startsWith("lines_")
			|| loc.contains("wireframe") || loc.equals("text") || loc.startsWith("text_")
			|| loc.contains("blit") || loc.contains("post") || loc.contains("animate_sprite")) {
			return VANILLA_PASSTHROUGH;
		}
		// Reject vertex-less pipelines (e.g. 26.3 core/clouds using storage buffer CloudFaces)
		boolean hasVertices = layoutJson != null && layoutJson.contains("\"attributes\"") && layoutJson.contains("\"shaderLocation\"");
		if (!hasVertices) {
			return VANILLA_PASSTHROUGH;
		}

		if (loc.contains("solid_terrain")) {
			return new VanillaRoute("solid_terrain", true, true, false, false, false,
				ShaderUniforms.STAGE_TERRAIN_SOLID, 0.0F, false, layoutJson, false, null, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("cutout_terrain") || loc.contains("tripwire")) {
			return new VanillaRoute("cutout_terrain", true, true, false, false, false,
				ShaderUniforms.STAGE_TERRAIN_CUTOUT, 0.1F, false, layoutJson, false, null, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("translucent_terrain")) {
			return new VanillaRoute("translucent_terrain", true, false, true, false, false,
				ShaderUniforms.STAGE_TERRAIN_TRANSLUCENT, 0.0F, false, layoutJson, true, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("eyes")) {
			return new VanillaRoute("gbuffers_spidereyes", false, false, true, false, false,
				ShaderUniforms.STAGE_ENTITIES, 0.0F, true, layoutJson, blend, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.equals("glint")) {
			return new VanillaRoute("gbuffers_armor_glint", false, false, true, false, false,
				ShaderUniforms.STAGE_ENTITIES, 0.1F, true, true, layoutJson, blend, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("beacon_beam")) {
			return new VanillaRoute("gbuffers_beaconbeam", false, false, blend, false, false,
				ShaderUniforms.STAGE_BLOCK_ENTITIES, 0.0F, true, layoutJson, blend, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("entity") || loc.contains("item") || loc.contains("armor") || loc.contains("banner")
			|| loc.contains("breeze_wind") || loc.contains("energy_swirl")) {
			boolean trans = blend || loc.contains("translucent") || loc.contains("breeze_wind")
				|| loc.contains("banner_pattern") || loc.contains("energy_swirl");
			float alpha = loc.contains("solid") ? 0.0F : 0.1F;
			boolean useDynTexMat = loc.contains("breeze_wind") || loc.contains("energy_swirl");
			return new VanillaRoute(trans ? "gbuffers_entities_translucent" : "gbuffers_entities",
				false, false, trans, false, false, ShaderUniforms.STAGE_ENTITIES, alpha, true, useDynTexMat,
				layoutJson, blend, blendFactors, cull, depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("block") && !loc.contains("crumbling")) {
			return new VanillaRoute("gbuffers_block", false, false, blend, false, false,
				ShaderUniforms.STAGE_BLOCK_ENTITIES, 0.1F, false, layoutJson, blend, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("weather")) {
			return new VanillaRoute("gbuffers_weather", false, false, true, false, false,
				ShaderUniforms.STAGE_RAIN_SNOW, 0.1F, true, layoutJson, true, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("particle")) {
			return new VanillaRoute("gbuffers_particles", false, false, blend, false, false,
				ShaderUniforms.STAGE_PARTICLES, 0.1F, true, layoutJson, blend, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("sunrise_sunset")) {
			return new VanillaRoute("gbuffers_skybasic", false, false, true, true, false,
				ShaderUniforms.STAGE_SUNSET, 0.0F, true, layoutJson, true, blendFactors, false,
				false, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("stars")) {
			return new VanillaRoute("gbuffers_skybasic", false, false, false, true, false,
				ShaderUniforms.STAGE_STARS, 0.0F, true, layoutJson, blend, blendFactors, false,
				false, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("celestial")) {
			return new VanillaRoute("gbuffers_skytextured", false, false, blend, true, true,
				ShaderUniforms.STAGE_SUN, 0.0F, true, layoutJson, blend, blendFactors, false,
				false, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("end_sky")) {
			return new VanillaRoute("gbuffers_skytextured", false, false, blend, true, false,
				ShaderUniforms.STAGE_SKY, 0.0F, true, layoutJson, blend, blendFactors, false,
				false, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("sky")) {
			return new VanillaRoute("gbuffers_skybasic", false, false, false, true, false,
				ShaderUniforms.STAGE_SKY, 0.0F, true, layoutJson, blend, blendFactors, false,
				false, depthCompare, depthBias, depthSlope, true);
		}
		if (loc.contains("clouds")) {
			return new VanillaRoute("gbuffers_clouds", false, false, blend, false, false,
				ShaderUniforms.STAGE_CLOUDS, 0.1F, true, layoutJson, blend, blendFactors, cull,
				depthWrite, depthCompare, depthBias, depthSlope, true);
		}
		return VANILLA_PASSTHROUGH;
	}

	private WorldProgramGroup resolveWorldGroup(final String key) {
		WorldProgramGroup g = this.worldGroupsByName.get(key);
		if (g != null) {
			return g;
		}
		if ("gbuffers_entities_translucent".equals(key) || "gbuffers_spidereyes".equals(key)
			|| "gbuffers_armor_glint".equals(key) || "gbuffers_block".equals(key)
			|| "gbuffers_beaconbeam".equals(key) || "gbuffers_entities_glowing".equals(key)
			|| "gbuffers_clouds".equals(key)) {
			return this.worldGroupsByName.get("gbuffers_entities");
		}
		return null;
	}

	private String buildBindGroupLayoutJson(final WgpuPass pass) {
		StringBuilder sb = new StringBuilder(512);
		sb.append('[');
		boolean first = true;

		for (int i = 0; i < pass.blocks.length; i++) {
			BlockSlot bs = pass.blocks[i];
			if (!first) {
				sb.append(',');
			}
			first = false;
			sb.append("{\"binding\":").append(bs.binding)
				.append(",\"visibility\":").append(VIS_BOTH)
				.append(",\"buffer\":{\"type\":\"uniform\",\"hasDynamicOffset\":")
				.append(bs.dynamicOffset).append("}}");
		}

		for (int i = 0; i < pass.samplers.length; i++) {
			SamplerSlot s = pass.samplers[i];
			String sampleType;
			String sampType;
			if (s.wgslKind == SK_SHADOW) {
				sampleType = "depth";
				sampType = "comparison";
			} else if (s.wgslKind == SK_SINT) {
				sampleType = "sint";
				sampType = "non-filtering";
			} else if (s.wgslKind == SK_UINT) {
				sampleType = "uint";
				sampType = "non-filtering";
			} else if (s.unfilterable) {
				sampleType = "unfilterable-float";
				sampType = "non-filtering";
			} else {
				sampleType = "float";
				sampType = "filtering";
			}
			if (!first) {
				sb.append(',');
			}
			first = false;
			sb.append("{\"binding\":").append(s.texBinding)
				.append(",\"visibility\":").append(VIS_BOTH)
				.append(",\"texture\":{\"sampleType\":\"").append(sampleType)
				.append("\",\"viewDimension\":\"").append(s.viewDim).append("\"}}");
			if (s.sampBinding >= 0) {
				sb.append(",{\"binding\":").append(s.sampBinding)
					.append(",\"visibility\":").append(VIS_BOTH)
					.append(",\"sampler\":{\"type\":\"").append(sampType).append("\"}}");
			}
		}

		sb.append(']');
		return sb.toString();
	}

	private boolean bindGroupResourcesAlive(final WgpuPass pass, final int[] key) {
		int p = 0;
		for (int i = 0, n = pass.blocks.length; i < n; i++) {
			BlockSlot bs = pass.blocks[i];
			int buf = key[p];
			p += 3;
			if (bs.blockKind != BLK_PACK_UBO && buf > 0 && buf != this.dummyUboHandle && !WebGpuPackBridge.handleAlive(buf)) {
				return false;
			}
		}
		for (int i = 0, n = pass.samplers.length; i < n; i++) {
			SamplerSlot s = pass.samplers[i];
			int view = key[p++];
			int samp = key[p++];
			if (s.semanticKind != K_ATLAS && s.semanticKind != K_LIGHTMAP) {
				continue;
			}
			if (view > 0 && view != this.whiteView && !WebGpuPackBridge.handleAlive(view)) {
				return false;
			}
			if (samp > 0 && samp != this.samplerAtlas && samp != this.samplerNearest && samp != this.samplerLinear
				&& !WebGpuPackBridge.handleAlive(samp)) {
				return false;
			}
		}
		return true;
	}

	private long ensureBgScratch(final int entryCount) {
		int needBytes = Math.max(64, entryCount) * 20;
		if (this.bgScratchAddr == 0L || this.bgScratchCap < needBytes) {
			if (this.bgScratchBuf != null) {
				MemoryUtil.memFree(this.bgScratchBuf);
			}
			int cap = Math.max(1280, needBytes);
			this.bgScratchBuf = MemoryUtil.memAlloc(cap);
			this.bgScratchAddr = MemoryUtil.memAddress(this.bgScratchBuf);
			this.bgScratchCap = cap;
		}
		return this.bgScratchAddr;
	}

	private int getOrCreatePassBindGroup(final WgpuPass pass, final int[] vanillaTexHandles,
		final int[] vanillaSampHandles, final int[] vanillaUboHandles, final int[] vanillaUboOffsets,
		final int[] vanillaUboSizes, final int[] attachedColorTexHandles, final int attachedColorCount) {
		int closeGen = pass.isWorldPass ? WebGpuPackBridge.packCloseGeneration() : 0;
		if (pass.bgGen != this.resizeGen) {
			this.clearBgList(pass.bgCache);
			if (pass.bgDirect != null) {
				Arrays.fill(pass.bgDirect, null);
			}
			pass.lastBg = null;
			pass.bgGen = this.resizeGen;
			pass.bgCloseGen = closeGen;
		} else if (pass.isWorldPass && pass.bgCloseGen != closeGen) {
			List<CachedBindGroup> pruneList = pass.bgCache;
			CachedBindGroup[] direct = pass.bgDirect;
			for (int i = pruneList.size() - 1; i >= 0; i--) {
				CachedBindGroup e = pruneList.get(i);
				if (!this.bindGroupResourcesAlive(pass, e.key)) {
					if (pass.lastBg == e) {
						pass.lastBg = null;
					}
					if (direct != null) {
						int slot = e.hash & WgpuPass.BG_DIRECT_MASK;
						if (direct[slot] == e) {
							direct[slot] = null;
						}
					}
					destroySafe(e.bgHandle);
					int lastIdx = pruneList.size() - 1;
					if (i != lastIdx) {
						pruneList.set(i, pruneList.get(lastIdx));
					}
					pruneList.remove(lastIdx);
				}
			}
			pass.bgCloseGen = closeGen;
		}
		int neededKey = pass.blocks.length * 3 + pass.samplers.length * 2;
		int[] key = this.scratchBgKey;
		if (neededKey > key.length) {
			key = new int[neededKey];
			this.scratchBgKey = key;
		}
		int kn = 0;
		int keyHash = 0x811c9dc5;

		for (int i = 0; i < pass.blocks.length; i++) {
			BlockSlot bs = pass.blocks[i];
			int buf;
			int off = 0;
			int size;
			if (bs.blockKind == BLK_PACK_UBO) {
				buf = this.ringBufHandle;
				size = Math.max(16, pass.uboSize);
			} else {
				int vIdx = vanillaUboIndex(bs.blockKind);
				if (vanillaUboHandles != null && vIdx >= 0 && vIdx < vanillaUboHandles.length && vanillaUboHandles[vIdx] > 0) {
					buf = vanillaUboHandles[vIdx];
					off = !bs.dynamicOffset && vanillaUboOffsets != null && vIdx < vanillaUboOffsets.length
						? vanillaUboOffsets[vIdx] : 0;
					size = vanillaUboSizes != null && vIdx < vanillaUboSizes.length && vanillaUboSizes[vIdx] > 0
						? vanillaUboSizes[vIdx] : 256;
				} else {
					buf = this.dummyUboHandle;
					size = 256;
				}
			}
			key[kn++] = buf;
			key[kn++] = off;
			key[kn++] = size;
			keyHash = (keyHash ^ buf) * 0x01000193;
			keyHash = (keyHash ^ off) * 0x01000193;
			keyHash = (keyHash ^ size) * 0x01000193;
		}

		for (int i = 0; i < pass.samplers.length; i++) {
			SamplerSlot s = pass.samplers[i];
			boolean initial = s.initialView != 0 && this.stageWrites.initial(pass.postStage, s.semanticIndex);
			int view = initial ? s.initialView
				: this.resolveSamplerView(s, vanillaTexHandles, attachedColorTexHandles, attachedColorCount);
			int samp = s.sampBinding < 0 ? 0 : initial && !s.unfilterable ? s.customSamplerHandle
				: this.resolveSamplerHandle(pass, s, vanillaSampHandles);
			key[kn++] = view;
			key[kn++] = samp;
			keyHash = (keyHash ^ view) * 0x01000193;
			keyHash = (keyHash ^ samp) * 0x01000193;
		}

		CachedBindGroup last = pass.lastBg;
		if (last != null && last.hash == keyHash && last.matches(key, kn)) {
			last.lastUsedFrame = this.frameSeq;
			return last.bgHandle;
		}
		CachedBindGroup[] direct = pass.bgDirect;
		int directSlot = keyHash & WgpuPass.BG_DIRECT_MASK;
		if (direct != null) {
			CachedBindGroup fast = direct[directSlot];
			if (fast != null && fast != last && fast.hash == keyHash && fast.matches(key, kn)) {
				fast.lastUsedFrame = this.frameSeq;
				pass.lastBg = fast;
				return fast.bgHandle;
			}
		}
		List<CachedBindGroup> cache = pass.bgCache;
		for (int i = 0, n = cache.size(); i < n; i++) {
			CachedBindGroup e = cache.get(i);
			if (e != last && e.hash == keyHash && e.matches(key, kn)) {
				e.lastUsedFrame = this.frameSeq;
				pass.lastBg = e;
				if (direct != null) {
					direct[directSlot] = e;
				}
				return e.bgHandle;
			}
		}

		int maxEntries = pass.blocks.length + pass.samplers.length * 2;
		long addr = this.ensureBgScratch(maxEntries);
		int entryCount = 0;
		int p = 0;
		for (int i = 0; i < pass.blocks.length; i++) {
			BlockSlot bs = pass.blocks[i];
			int buf = key[p++];
			int off = key[p++];
			int size = key[p++];
			long e = addr + entryCount * 20L;
			MemoryUtil.memPutInt(e, bs.binding);
			MemoryUtil.memPutInt(e + 4L, 0);
			MemoryUtil.memPutInt(e + 8L, buf);
			MemoryUtil.memPutInt(e + 12L, off);
			MemoryUtil.memPutInt(e + 16L, size);
			entryCount++;
		}
		for (int i = 0; i < pass.samplers.length; i++) {
			SamplerSlot s = pass.samplers[i];
			int view = key[p++];
			int samp = key[p++];
			long e = addr + entryCount * 20L;
			MemoryUtil.memPutInt(e, s.texBinding);
			MemoryUtil.memPutInt(e + 4L, 2);
			MemoryUtil.memPutInt(e + 8L, view);
			MemoryUtil.memPutInt(e + 12L, 0);
			MemoryUtil.memPutInt(e + 16L, 0);
			entryCount++;
			if (s.sampBinding >= 0) {
				long es = addr + entryCount * 20L;
				MemoryUtil.memPutInt(es, s.sampBinding);
				MemoryUtil.memPutInt(es + 4L, 3);
				MemoryUtil.memPutInt(es + 8L, samp);
				MemoryUtil.memPutInt(es + 12L, 0);
				MemoryUtil.memPutInt(es + 16L, 0);
				entryCount++;
			}
		}

		int bgHandle = WebGpuPackBridge.createBindGroupMem(pass.bglHandle, addr, entryCount);
		if (direct == null) {
			direct = new CachedBindGroup[WgpuPass.BG_DIRECT_MASK + 1];
			pass.bgDirect = direct;
		}
		if (cache.size() >= 256) {
			int evictIdx = 0;
			int minFrame = cache.get(0).lastUsedFrame;
			for (int i = 1, n = cache.size(); i < n; i++) {
				int f = cache.get(i).lastUsedFrame;
				if (f < minFrame) {
					minFrame = f;
					evictIdx = i;
				}
			}
			CachedBindGroup evicted = cache.get(evictIdx);
			if (pass.lastBg == evicted) {
				pass.lastBg = null;
			}
			int evSlot = evicted.hash & WgpuPass.BG_DIRECT_MASK;
			if (direct[evSlot] == evicted) {
				direct[evSlot] = null;
			}
			destroySafe(evicted.bgHandle);
			CachedBindGroup created = new CachedBindGroup(bgHandle, Arrays.copyOf(key, kn), keyHash, this.frameSeq);
			cache.set(evictIdx, created);
			direct[directSlot] = created;
			pass.lastBg = created;
			return bgHandle;
		}
		CachedBindGroup created = new CachedBindGroup(bgHandle, Arrays.copyOf(key, kn), keyHash, this.frameSeq);
		cache.add(created);
		direct[directSlot] = created;
		pass.lastBg = created;
		return bgHandle;
	}

	private int getOrCreateCopyBg(final int srcView) {
		for (int i = 0, n = this.copyBgCache.size(); i < n; i++) {
			CachedBindGroup e = this.copyBgCache.get(i);
			if (e.key[0] == srcView) {
				e.lastUsedFrame = this.frameSeq;
				return e.bgHandle;
			}
		}
		long addr = this.ensureBgScratch(1);
		MemoryUtil.memPutInt(addr, 0);
		MemoryUtil.memPutInt(addr + 4L, 2);
		MemoryUtil.memPutInt(addr + 8L, srcView);
		MemoryUtil.memPutInt(addr + 12L, 0);
		MemoryUtil.memPutInt(addr + 16L, 0);
		int bg = WebGpuPackBridge.createBindGroupMem(this.copyBgl, addr, 1);
		if (this.copyBgCache.size() >= 16) {
			destroySafe(this.copyBgCache.remove(0).bgHandle);
		}
		this.copyBgCache.add(new CachedBindGroup(bg, new int[] {srcView}, srcView, this.frameSeq));
		return bg;
	}

	private int getOrCreatePrepSceneBg(final int ringBuf, final int colorView, final int depthView) {
		for (int i = 0, n = this.prepSceneBgCache.size(); i < n; i++) {
			CachedBindGroup e = this.prepSceneBgCache.get(i);
			if (e.key[0] == ringBuf && e.key[1] == colorView && e.key[2] == depthView) {
				e.lastUsedFrame = this.frameSeq;
				return e.bgHandle;
			}
		}
		long addr = this.ensureBgScratch(3);
		MemoryUtil.memPutInt(addr, 0);
		MemoryUtil.memPutInt(addr + 4L, 0);
		MemoryUtil.memPutInt(addr + 8L, ringBuf);
		MemoryUtil.memPutInt(addr + 12L, 0);
		MemoryUtil.memPutInt(addr + 16L, 16);
		MemoryUtil.memPutInt(addr + 20L, 1);
		MemoryUtil.memPutInt(addr + 24L, 2);
		MemoryUtil.memPutInt(addr + 28L, colorView);
		MemoryUtil.memPutInt(addr + 32L, 0);
		MemoryUtil.memPutInt(addr + 36L, 0);
		MemoryUtil.memPutInt(addr + 40L, 2);
		MemoryUtil.memPutInt(addr + 44L, 2);
		MemoryUtil.memPutInt(addr + 48L, depthView);
		MemoryUtil.memPutInt(addr + 52L, 0);
		MemoryUtil.memPutInt(addr + 56L, 0);
		int bg = WebGpuPackBridge.createBindGroupMem(this.prepSceneBgl, addr, 3);
		if (this.prepSceneBgCache.size() >= 8) {
			destroySafe(this.prepSceneBgCache.remove(0).bgHandle);
		}
		this.prepSceneBgCache.add(new CachedBindGroup(bg, new int[] {ringBuf, colorView, depthView}, ringBuf ^ colorView ^ depthView, this.frameSeq));
		return bg;
	}

	private int dummyViewForDim(final String dim) {
		if ("3d".equals(dim)) {
			if (this.dummy3dView == 0) {
				this.dummy3dTex = WebGpuPackBridge.createTexture(1, 1, 1, 1, "rgba8unorm", TEX_BINDING | TEX_COPY_DST, "3d", "sp-dummy-3d");
				this.dummy3dView = WebGpuPackBridge.createTextureView(this.dummy3dTex, "3d", "all", 0, 1);
			}
			return this.dummy3dView;
		}
		if ("cube".equals(dim)) {
			if (this.dummyCubeView == 0) {
				this.dummyCubeTex = WebGpuPackBridge.createTexture(1, 1, 6, 1, "rgba8unorm", TEX_BINDING | TEX_COPY_DST, "2d", "sp-dummy-cube");
				this.dummyCubeView = WebGpuPackBridge.createTextureView(this.dummyCubeTex, "cube", "all", 0, 1);
			}
			return this.dummyCubeView;
		}
		if ("2d-array".equals(dim)) {
			if (this.dummyArrayView == 0) {
				this.dummyArrayTex = WebGpuPackBridge.createTexture(1, 1, 1, 1, "rgba8unorm", TEX_BINDING | TEX_COPY_DST, "2d", "sp-dummy-2darr");
				this.dummyArrayView = WebGpuPackBridge.createTextureView(this.dummyArrayTex, "2d-array", "all", 0, 1);
			}
			return this.dummyArrayView;
		}
		return this.blackView;
	}

	private int resolveSamplerView(final SamplerSlot s, final int[] vanillaTexHandles,
		final int[] attachedColorTexHandles, final int attachedColorCount) {
		if (!s.is2d) {
			return this.dummyViewForDim(s.viewDim);
		}
		// Enforce integer texture compatibility first
		if (s.wgslKind == SK_SINT || s.wgslKind == SK_UINT) {
			int wantIntKind = s.wgslKind == SK_SINT ? 1 : 2;
			if (s.semanticKind == K_COLOR && s.semanticIndex >= 0 && s.semanticIndex < this.targets.length) {
				Target t = this.targets[s.semanticIndex];
				if (t != null && t.format.intKind == wantIntKind && t.mainView != 0) {
					int tex = this.readableColorTex(t);
					if (!containsHandle(attachedColorTexHandles, attachedColorCount, tex)) {
						return this.readableColorView(t);
					}
					if (t.altTex != t.mainTex) {
						return tex == t.mainTex ? t.altView : t.mainView;
					}
				}
			}
			return s.wgslKind == SK_SINT ? this.dummySintView : this.dummyUintView;
		}
		if (s.wgslKind == SK_SHADOW) {
			return (this.shadowMode || this.shadowView == 0) ? this.farDepthView : this.shadowView;
		}

		switch (s.semanticKind) {
			case K_ATLAS:
				return (!this.cloudDrawActive && vanillaTexHandles != null && vanillaTexHandles.length > 0 && vanillaTexHandles[0] > 0)
					? vanillaTexHandles[0] : this.whiteView;
			case K_OVERLAY:
				return this.whiteView;
			case K_LIGHTMAP:
				// WebGpuCommandEncoder packs [0]=Sampler0 (albedo/atlas), [1]=Sampler2 (lightmap)
				return vanillaTexHandles != null && vanillaTexHandles.length > 1 && vanillaTexHandles[1] > 0
					? vanillaTexHandles[1] : this.whiteView;
			case K_COLOR: {
				Target t = s.semanticIndex >= 0 && s.semanticIndex < this.targets.length ? this.targets[s.semanticIndex] : null;
				if (t == null || t.mainView == 0 || t.format.intKind != 0) {
					return this.blackView;
				}
				int tex = this.readableColorTex(t);
				if (containsHandle(attachedColorTexHandles, attachedColorCount, tex)) {
					// Avoid WebGPU read+write texture attachment hazard
					if (t.altTex != t.mainTex) {
						return tex == t.mainTex ? t.altView : t.mainView;
					}
					return this.blackView;
				}
				return this.readableColorView(t);
			}
			case K_DEPTH:
				if (s.semanticIndex == 1 && this.opaqueDepthValid && !this.depth1AliasesDepth0 && this.depth1View != 0) {
					return this.depth1View;
				}
				return this.depth0View != 0 ? this.depth0View : this.whiteView;
			case K_SHADOW:
				return (this.shadowMode || this.shadowView == 0) ? this.farDepthView : this.shadowView;
			case K_SHADOW_COLOR: {
				int idx = s.semanticIndex;
				if (!this.shadowMode && idx >= 0 && idx < this.shadowColorView.length
					&& this.shadowColorView[idx] != 0 && this.shadowColorFmts[idx].intKind == 0) {
					return this.shadowColorView[idx];
				}
				return this.whiteView;
			}
			case K_NOISE:
				return this.noiseView != 0 ? this.noiseView : this.whiteView;
			case K_FLAT_NORMAL:
				return this.flatNormalView;
			case K_WHITE:
				return this.whiteView;
			case K_CUSTOM:
				return s.semanticIndex > 0 ? s.semanticIndex : this.blackView;
			case K_BLOCK_ID:
				return this.blockIdView != 0 ? this.blockIdView : this.blackView;
			default:
				return this.blackView;
		}
	}

	private int samplerForCustomView(final int viewHandle) {
		int flags = this.customFlagsByView.getOrDefault(viewHandle, ShaderPackRuntime.CUSTOM_FLAG_BLUR);
		boolean blur = (flags & ShaderPackRuntime.CUSTOM_FLAG_BLUR) != 0;
		boolean clamp = (flags & ShaderPackRuntime.CUSTOM_FLAG_CLAMP) != 0;
		if (blur) {
			return clamp ? this.samplerLinear : this.samplerRepeat;
		}
		return clamp ? this.samplerNearest : this.samplerRepeatNearest;
	}

	private int resolveSamplerHandle(final WgpuPass pass, final SamplerSlot s, final int[] vanillaSampHandles) {
		if (s.wgslKind == SK_SHADOW) {
			int sIdx = s.semanticIndex == 1 ? 1 : 0;
			return this.directives.shadowTexNearest[sIdx] ? this.samplerShadowNearest : this.samplerShadowLinear;
		}
		if (s.wgslKind == SK_SINT || s.wgslKind == SK_UINT || s.unfilterable) {
			return this.samplerNearest;
		}
		switch (s.semanticKind) {
			case K_ATLAS:
				if (pass.terrainLayout && !(this.lodDrawActive && this.lodGrainSampler)) {
					return this.samplerAtlas;
				}
				return vanillaSampHandles != null && vanillaSampHandles.length > 0 && vanillaSampHandles[0] > 0
					? vanillaSampHandles[0] : this.samplerNearest;
			case K_OVERLAY:
				return this.samplerLinear;
			case K_LIGHTMAP:
				return vanillaSampHandles != null && vanillaSampHandles.length > 1 && vanillaSampHandles[1] > 0
					? vanillaSampHandles[1] : this.samplerLinear;
			case K_COLOR: {
				Target t = s.semanticIndex >= 0 && s.semanticIndex < this.targets.length ? this.targets[s.semanticIndex] : null;
				if (t == null || !t.format.filterable) {
					return this.samplerNearest;
				}
				boolean wantMip = t.mipmap && (pass.mipmapMask & (1 << t.index)) != 0;
				if (t.nearest) {
					return wantMip ? this.samplerNearestMip : this.samplerNearest;
				}
				return wantMip ? this.samplerMip : this.samplerLinear;
			}
			case K_SHADOW_COLOR: {
				int idx = s.semanticIndex;
				if (idx < 0 || idx >= this.shadowColorFmts.length || this.shadowColorFmts[idx] == null
					|| !this.shadowColorFmts[idx].filterable) {
					return this.samplerNearest;
				}
				boolean mip = this.shadowColorMips[idx] > 1;
				boolean nearest = this.directives.shadowColorNearest[idx];
				if (nearest) {
					return mip ? this.samplerNearestMip : this.samplerNearest;
				}
				return mip ? this.samplerMip : this.samplerLinear;
			}
			case K_NOISE:
			case K_CUSTOM:
				return s.customSamplerHandle != 0 ? s.customSamplerHandle : this.samplerRepeat;
			case K_DEPTH:
			case K_SHADOW:
				return this.samplerNearest;
			default:
				return this.samplerLinear;
		}
	}

	private int readableColorTex(final Target t) {
		boolean side = this.flipped[t.index];
		if (this.worldFrame && this.midDeferred && (this.translucentReadWriteMask & (1 << t.index)) != 0) {
			return side ? t.mainTex : t.altTex;
		}
		return side ? t.altTex : t.mainTex;
	}

	private int readableColorView(final Target t) {
		boolean side = this.flipped[t.index];
		if (this.worldFrame && this.midDeferred && (this.translucentReadWriteMask & (1 << t.index)) != 0) {
			return side ? t.mainView : t.altView;
		}
		return side ? t.altView : t.mainView;
	}

	private void resolveSamplerSemantics(final SamplerSlot slot, final boolean world, final String stage) {
		String name = slot.name;
		if (world) {
			if ("gtexture".equals(name) || "texture".equals(name) || "tex".equals(name) || "Sampler0".equals(name)) {
				slot.semanticKind = K_ATLAS;
				return;
			}
			if ("Sampler1".equals(name) || "iris_overlay".equals(name)) {
				slot.semanticKind = K_OVERLAY;
				return;
			}
			if ("lightmap".equals(name) || "Sampler2".equals(name)) {
				slot.semanticKind = K_LIGHTMAP;
				return;
			}
			if ("normals".equals(name)) {
				slot.semanticKind = K_FLAT_NORMAL;
				return;
			}
			if ("specular".equals(name)) {
				slot.semanticKind = K_BLACK;
				return;
			}
		}
		if ("iris_BlockIdTable".equals(name)) {
			slot.semanticKind = K_BLOCK_ID;
			slot.customSamplerHandle = this.samplerNearest;
			slot.unfilterable = true;
			return;
		}
		Integer customView = this.customViewBySampler.get(stage + ":" + name);
		boolean inheritComposite = customView == null && "final".equals(stage);
		if (inheritComposite) {
			customView = this.customViewBySampler.get("composite:" + name);
		} else if (customView == null && "shadow".equals(stage)) {
			customView = this.customViewBySampler.get("gbuffers:" + name);
		}
		int color = ShaderPack.colorTargetIndex(name);
		if (customView != null) {
			slot.customSamplerHandle = this.samplerForCustomView(customView);
			if (color < 0 || !(inheritComposite || ShaderPack.isPostTexture(stage))) {
				slot.semanticKind = K_CUSTOM;
				slot.semanticIndex = customView;
				return;
			}
			slot.initialView = customView;
		}
		if (color >= 0) {
			Target t = this.target(color);
			slot.semanticKind = K_COLOR;
			slot.semanticIndex = color;
			slot.unfilterable = !t.format.filterable;
			return;
		}
		int shadowColor = ShaderPack.shadowColorTargetIndex(name);
		if (shadowColor >= 0) {
			this.usedShadowColors[shadowColor] = true;
			WgpuFormat sf = this.resolveFormat(this.directives.shadowColorFormats[shadowColor],
				this.directives.shadowColorMipmap[shadowColor]);
			slot.semanticKind = K_SHADOW_COLOR;
			slot.semanticIndex = shadowColor;
			slot.unfilterable = !sf.filterable;
			return;
		}
		switch (name) {
			case "depthtex0":
			case "gdepthtex":
				if ("gbuffers".equals(stage)) {
					this.needsOpaqueDepth = true;
				}
				slot.semanticKind = K_DEPTH;
				slot.semanticIndex = 0;
				slot.unfilterable = true;
				return;
			case "depthtex1":
			case "depthtex2":
				this.needsOpaqueDepth = true;
				this.needsDepth1 = true;
				slot.semanticKind = K_DEPTH;
				slot.semanticIndex = 1;
				slot.unfilterable = true;
				return;
			case "noisetex":
				slot.semanticKind = K_NOISE;
				slot.customSamplerHandle = this.samplerForCustomView(this.noiseView != 0 ? this.noiseView : this.whiteView);
				return;
			case "shadow":
			case "shadowtex0":
			case "shadowtex0HW":
				slot.semanticKind = K_SHADOW;
				slot.semanticIndex = 0;
				if (slot.wgslKind != SK_SHADOW) {
					slot.unfilterable = true; // depth32float sampled as texture_2d<f32> requires unfilterable-float
				}
				return;
			case "watershadow":
			case "shadowtex1":
			case "shadowtex1HW":
				slot.semanticKind = K_SHADOW;
				slot.semanticIndex = 1;
				if (slot.wgslKind != SK_SHADOW) {
					slot.unfilterable = true;
				}
				return;
			default:
				slot.semanticKind = K_BLACK;
				return;
		}
	}

	private String buildPrimaryPipelineDesc(final WgpuPass pass, final boolean afterDepthPrepass, final int[] constSlotOut) {
		String label = afterDepthPrepass ? (pass.name + "#eq") : pass.name;
		if (!pass.isWorldPass) {
			// Fullscreen post pass: vertex-buffer-less fullscreen triangle, no depth test
			String[] fmts;
			if (pass.isFinal) {
				fmts = new String[] {this.worldMainColorFmt};
			} else {
				int len = Math.min(pass.drawBuffers.length, this.maxColorAttachments);
				fmts = new String[len];
				for (int i = 0; i < len; i++) {
					int idx = pass.drawBuffers[i];
					fmts[i] = (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) ? this.target(idx).format.wgpu : null;
				}
			}
			constSlotOut[0] = -1;
			return this.buildPipelineDescriptorJson(label, pass, "[]", fmts, fmts.length, null, false, "always", "none", false);
		}

		// Terrain / water / shadow world pass: BLOCK (slot 0, stride 28) + CHUNK_DATA_INSTANCED (slot 1, stride 16)
		String buffersJson = buildTerrainVertexBuffersJson(pass.attributes, constSlotOut);
		if (pass.isDepthOnly) {
			return this.buildPipelineDescriptorJson(label + "#depth", pass, buffersJson, EMPTY_STRINGS, 0,
				"depth32float", true, "greater-equal", "back", false);
		}
		if (pass.isShadow) {
			int count = Math.min(pass.drawBuffers.length, this.maxColorAttachments);
			String[] fmts = new String[count];
			int[] compiled = new int[count];
			boolean anyColor = false;
			for (int i = 0; i < count; i++) {
				int idx = pass.drawBuffers[i];
				boolean hasOutput = false;
				if (pass.outputs != null) {
					for (int oi = 0; oi < pass.outputs.length; oi++) {
						if (pass.outputs[oi].location == i) {
							hasOutput = true;
							break;
						}
					}
				}
				if (idx >= 0 && idx < ShaderPack.MAX_SHADOW_COLOR_TARGETS
					&& (hasOutput || this.usedShadowColors[idx] || this.directives.shadowColorFormats[idx] != null)) {
					fmts[i] = this.resolveFormat(this.directives.shadowColorFormats[idx], this.directives.shadowColorMipmap[idx]).wgpu;
					compiled[i] = idx;
					anyColor = true;
				} else {
					compiled[i] = -1;
				}
			}
			pass.compiledShadowDrawBuffers = anyColor ? compiled : EMPTY_INTS;
			return this.buildPipelineDescriptorJson(label, pass, buffersJson, anyColor ? fmts : EMPTY_STRINGS,
				anyColor ? count : 0, "depth32float", true, "less-equal", 1, 1.0F, "none", null);
		}

		int dbLen = Math.min(pass.drawBuffers.length, this.maxColorAttachments);
		boolean marked = this.directScene && pass.marksScene && dbLen < this.maxColorAttachments;
		int total = dbLen + (marked ? 1 : 0);
		String[] fmts = new String[total];
		for (int i = 0; i < dbLen; i++) {
			int idx = pass.drawBuffers[i];
			if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) {
				fmts[i] = (!this.directScene && idx == this.sceneTarget) ? this.worldMainColorFmt : this.target(idx).format.wgpu;
			}
		}
		if (marked) {
			fmts[dbLen] = this.worldMainColorFmt;
		}
		boolean isWater = "gbuffers_water".equals(pass.name);
		boolean depthWrite = !afterDepthPrepass;
		String depthCompare = afterDepthPrepass ? "equal" : "greater-equal";
		return this.buildPipelineDescriptorJson(label, pass, buffersJson, fmts, total,
			"depth32float", depthWrite, depthCompare, "back", isWater);
	}

	private String buildPipelineDescriptorJson(final String label, final WgpuPass pass, final String buffersJson, final String[] colorFmts,
		final int colorCount, final String depthFmt, final boolean depthWrite, final String depthCompare,
		final String cullMode, final boolean defaultAlphaBlend) {
		return this.buildPipelineDescriptorJson(label, pass, buffersJson, colorFmts, colorCount, depthFmt, depthWrite,
			depthCompare, 0, 0.0F, cullMode, defaultAlphaBlend ? ALPHA_BLEND : null);
	}

	private String buildPipelineDescriptorJson(final String label, final WgpuPass pass, final String buffersJson, final String[] colorFmts,
		final int colorCount, final String depthFmt, final boolean depthWrite, final String depthCompare,
		final int depthBias, final float depthSlope, final String cullMode, final String[] defaultBlend) {
		StringBuilder d = new StringBuilder(512);
		d.append("{\"label\":\"").append(label == null ? "pack-pipe" : label.replace("\"", ""))
			.append("\",\"buffers\":").append(buffersJson)
			.append(",\"topology\":\"triangle-list\",\"cull\":\"").append(cullMode).append('"');
		if (depthFmt != null) {
			d.append(",\"depth\":{\"format\":\"").append(depthFmt)
				.append("\",\"write\":").append(depthWrite)
				.append(",\"compare\":\"").append(depthCompare)
				.append("\",\"bias\":").append(depthBias)
				.append(",\"slope\":").append(depthSlope).append('}');
		}
		d.append(",\"targets\":[");
		for (int i = 0; i < colorCount; i++) {
			if (i > 0) {
				d.append(',');
			}
			String fmt = colorFmts[i];
			if (fmt == null) {
				d.append("null");
				continue;
			}
			// Guard against output type mismatch (float vs sint/uint)
			int targetIntKind = formatIntKind(fmt);
			int outIntKind = outputIntKindAt(pass.outputs, i);
			if (outIntKind >= 0 && outIntKind != targetIntKind) {
				d.append("{\"format\":\"").append(fmt).append("\",\"writeMask\":0}");
				continue;
			}
			d.append("{\"format\":\"").append(fmt).append("\",\"writeMask\":15");
			boolean canBlend = targetIntKind == 0 && (!fmt.endsWith("32float") || this.hasFloat32Blendable);
			if (canBlend) {
				String[] blend = resolveTargetBlend(pass, i, defaultBlend);
				if (blend != null) {
					d.append(",\"blend\":{\"color\":{\"srcFactor\":\"").append(blend[0])
						.append("\",\"dstFactor\":\"").append(blend[1])
						.append("\",\"operation\":\"add\"},\"alpha\":{\"srcFactor\":\"").append(blend[2])
						.append("\",\"dstFactor\":\"").append(blend[3])
						.append("\",\"operation\":\"add\"}}");
				}
			}
			d.append('}');
		}
		d.append("]}");
		return d.toString();
	}

	private static String buildTerrainVertexBuffersJson(final AttrSlot[] attrs, final int[] constSlotOut) {
		List<String> slot0 = new ArrayList<>(4);
		List<String> slot1 = new ArrayList<>(2);
		List<String> slot2 = new ArrayList<>(4);
		if (attrs != null) {
			for (int i = 0; i < attrs.length; i++) {
				AttrSlot a = attrs[i];
				switch (a.name) {
					case "iris_Position":
					case "Position":
						slot0.add(attrJson("float32x3", 0, a.location));
						break;
					case "iris_Color":
					case "Color":
						slot0.add(attrJson("unorm8x4", 12, a.location));
						break;
					case "iris_UV0":
					case "UV0":
						slot0.add(attrJson("float32x2", 16, a.location));
						break;
					case "iris_UV2i":
					case "UV2":
						slot0.add(attrJson("sint16x2", 24, a.location));
						break;
					case "iris_ChunkPosition":
					case "ChunkPosition":
						slot1.add(attrJson("sint32x3", 0, a.location));
						break;
					case "iris_ChunkVisibility":
					case "ChunkVisibility":
						slot1.add(attrJson("float32", 12, a.location));
						break;
					default:
						slot2.add(constAttrJson(a.name, a.type, a.location));
						break;
				}
			}
		}
		StringBuilder sb = new StringBuilder(256);
		sb.append('[');
		appendBufferSlot(sb, 28, "vertex", slot0);
		if (!slot1.isEmpty() || !slot2.isEmpty()) {
			sb.append(',');
			if (!slot1.isEmpty()) {
				appendBufferSlot(sb, 16, "instance", slot1);
			} else {
				sb.append("null");
			}
		}
		if (!slot2.isEmpty()) {
			sb.append(',');
			appendBufferSlot(sb, 0, "instance", slot2);
			constSlotOut[0] = 2;
		} else {
			constSlotOut[0] = -1;
		}
		sb.append(']');
		return sb.toString();
	}

	private static String buildMatchedVertexBuffersJson(final AttrSlot[] attrs, final String vanillaLayoutJson,
		final int[] constSlotOut) {
		if (attrs == null || attrs.length == 0) {
			constSlotOut[0] = -1;
			return "[]";
		}
		// Parse vanilla vertex buffer slots & locate semantic attribute bindings
		int posSlot = -1, posOff = -1; String posFmt = "float32x3";
		int colSlot = -1, colOff = -1; String colFmt = "unorm8x4";
		int uv0Slot = -1, uv0Off = -1; String uv0Fmt = "float32x2";
		int uv2Slot = -1, uv2Off = -1; String uv2Fmt = "sint16x2";
		int normSlot = -1, normOff = -1; String normFmt = "snorm8x4";
		int cposSlot = -1, cposOff = -1; String cposFmt = "sint32x3";
		int cvisSlot = -1, cvisOff = -1; String cvisFmt = "float32";

		int[] strides = new int[4];
		String[] stepModes = new String[4];
		int vanillaSlots = 0;

		try {
			JsonArray bufs = JsonParser.parseString(vanillaLayoutJson).getAsJsonArray();
			vanillaSlots = Math.min(bufs.size(), 4);
			for (int s = 0; s < vanillaSlots; s++) {
				JsonElement el = bufs.get(s);
				if (el == null || el.isJsonNull() || !el.isJsonObject()) {
					strides[s] = -1;
					continue;
				}
				JsonObject b = el.getAsJsonObject();
				strides[s] = b.has("arrayStride") ? b.get("arrayStride").getAsInt() : 0;
				stepModes[s] = b.has("stepMode") ? b.get("stepMode").getAsString() : "vertex";
				boolean isInstance = "instance".equals(stepModes[s]);
				if (!b.has("attributes") || !b.get("attributes").isJsonArray()) {
					continue;
				}
				JsonArray vatts = b.getAsJsonArray("attributes");
				for (int i = 0; i < vatts.size(); i++) {
					JsonObject va = vatts.get(i).getAsJsonObject();
					String fmt = getString(va, "format");
					int off = va.has("offset") ? va.get("offset").getAsInt() : 0;
					String sem = getString(va, "name");
					if (fmt == null) {
						continue;
					}
					if (sem != null) {
						switch (sem) {
							case "Position": posSlot = s; posOff = off; posFmt = fmt; continue;
							case "Color": colSlot = s; colOff = off; colFmt = fmt; continue;
							case "UV0": uv0Slot = s; uv0Off = off; uv0Fmt = fmt; continue;
							case "UV2": uv2Slot = s; uv2Off = off; uv2Fmt = fmt; continue;
							case "Normal": normSlot = s; normOff = off; normFmt = fmt; continue;
							case "ChunkPosition": cposSlot = s; cposOff = off; cposFmt = fmt; continue;
							case "ChunkVisibility": cvisSlot = s; cvisOff = off; cvisFmt = fmt; continue;
							default: break;
						}
					}
					if (isInstance) {
						if ("sint32x3".equals(fmt) && cposSlot < 0) {
							cposSlot = s; cposOff = off; cposFmt = fmt;
						} else if ("float32".equals(fmt) && cvisSlot < 0) {
							cvisSlot = s; cvisOff = off; cvisFmt = fmt;
						}
					} else {
						if ("float32x3".equals(fmt) && posSlot < 0) {
							posSlot = s; posOff = off; posFmt = fmt;
						} else if ("unorm8x4".equals(fmt) && colSlot < 0) {
							colSlot = s; colOff = off; colFmt = fmt;
						} else if ("float32x2".equals(fmt) && uv0Slot < 0) {
							uv0Slot = s; uv0Off = off; uv0Fmt = fmt;
						} else if ("sint16x2".equals(fmt)) {
							// Last sint16x2 is always UV2 (lightmap) in both ENTITY (UV1@24, UV2@28) and BLOCK/PARTICLE
							uv2Slot = s; uv2Off = off; uv2Fmt = fmt;
						} else if ("snorm8x4".equals(fmt) && normSlot < 0) {
							normSlot = s; normOff = off; normFmt = fmt;
						}
					}
				}
			}
		} catch (RuntimeException ignored) {
			// Fallback to constant VBO for unmatched attributes
		}

		List<List<String>> perSlot = new ArrayList<>(vanillaSlots + 1);
		for (int s = 0; s < vanillaSlots; s++) {
			perSlot.add(new ArrayList<>(6));
		}
		List<String> constAttrs = new ArrayList<>(4);

		for (int i = 0; i < attrs.length; i++) {
			AttrSlot a = attrs[i];
			int targetSlot = -1;
			int off = 0;
			String fmt = null;
			switch (a.name) {
				case "iris_Position":
				case "Position":
					if (posSlot >= 0) { targetSlot = posSlot; off = posOff; fmt = posFmt; }
					break;
				case "iris_Color":
				case "Color":
					if (colSlot >= 0) { targetSlot = colSlot; off = colOff; fmt = colFmt; }
					break;
				case "iris_UV0":
				case "UV0":
					if (uv0Slot >= 0) { targetSlot = uv0Slot; off = uv0Off; fmt = uv0Fmt; }
					break;
				case "iris_UV2i":
				case "UV2":
					if (uv2Slot >= 0) { targetSlot = uv2Slot; off = uv2Off; fmt = uv2Fmt; }
					break;
				case "iris_Normal":
				case "Normal":
					if (normSlot >= 0) { targetSlot = normSlot; off = normOff; fmt = normFmt; }
					break;
				case "iris_ChunkPosition":
				case "ChunkPosition":
					if (cposSlot >= 0) { targetSlot = cposSlot; off = cposOff; fmt = cposFmt; }
					break;
				case "iris_ChunkVisibility":
				case "ChunkVisibility":
					if (cvisSlot >= 0) { targetSlot = cvisSlot; off = cvisOff; fmt = cvisFmt; }
					break;
				default:
					break;
			}
			if (targetSlot >= 0 && targetSlot < vanillaSlots && strides[targetSlot] >= 0) {
				perSlot.get(targetSlot).add(attrJson(fmt, off, a.location));
			} else {
				constAttrs.add(constAttrJson(a.name, a.type, a.location));
			}
		}

		int lastNonEmpty = -1;
		for (int s = 0; s < vanillaSlots; s++) {
			if (!perSlot.get(s).isEmpty()) {
				lastNonEmpty = s;
			}
		}
		int constSlot = constAttrs.isEmpty() ? -1 : vanillaSlots;
		constSlotOut[0] = constSlot;
		int totalSlots = constSlot >= 0 ? constSlot + 1 : (lastNonEmpty + 1);

		StringBuilder sb = new StringBuilder(256);
		sb.append('[');
		for (int s = 0; s < totalSlots; s++) {
			if (s > 0) {
				sb.append(',');
			}
			if (s == constSlot) {
				appendBufferSlot(sb, 0, "instance", constAttrs);
			} else if (s < vanillaSlots && !perSlot.get(s).isEmpty()) {
				appendBufferSlot(sb, strides[s], stepModes[s] != null ? stepModes[s] : "vertex", perSlot.get(s));
			} else {
				sb.append("null");
			}
		}
		sb.append(']');
		return sb.toString();
	}

	private static void appendBufferSlot(final StringBuilder sb, final int stride, final String stepMode, final List<String> attrs) {
		sb.append("{\"arrayStride\":").append(stride)
			.append(",\"stepMode\":\"").append(stepMode)
			.append("\",\"attributes\":[");
		for (int i = 0, n = attrs.size(); i < n; i++) {
			if (i > 0) {
				sb.append(',');
			}
			sb.append(attrs.get(i));
		}
		sb.append("]}");
	}

	private static String attrJson(final String format, final int offset, final int location) {
		return "{\"format\":\"" + format + "\",\"offset\":" + offset + ",\"shaderLocation\":" + location + "}";
	}

	private static String constAttrJson(final String name, final String type, final int location) {
		switch (name) {
			case "iris_Color":
			case "Color":
				return attrJson("unorm8x4", 44, location);
			case "iris_Normal":
			case "Normal":
				return attrJson("float32x3", 32, location);
			case "at_tangent":
				return attrJson("float32x4", 16, location);
			case "iris_UV2i":
			case "UV2":
				return attrJson("sint16x2", 48, location);
			case "iris_UV2":
				return attrJson("float32x2", 56, location);
			case "iris_ChunkVisibility":
			case "ChunkVisibility":
				return attrJson("float32", 16, location);
			case "iris_ChunkPosition":
			case "ChunkPosition":
				return attrJson("sint32x3", 0, location);
			case "mc_midTexCoord":
			case "iris_UV0":
			case "UV0":
				return attrJson("float32x2", 0, location);
			case "iris_Position":
			case "Position":
				return attrJson("float32x3", 0, location);
			default:
				return attrJson(vertexFormatForGlslType(type), 0, location);
		}
	}

	private static String vertexFormatForGlslType(final String type) {
		if (type == null) {
			return "float32x4";
		}
		switch (type) {
			case "float": return "float32";
			case "vec2": return "float32x2";
			case "vec3": return "float32x3";
			case "vec4": return "float32x4";
			case "int": return "sint32";
			case "ivec2": return "sint32x2";
			case "ivec3": return "sint32x3";
			case "ivec4": return "sint32x4";
			case "uint": return "uint32";
			case "uvec2": return "uint32x2";
			case "uvec3": return "uint32x3";
			case "uvec4": return "uint32x4";
			default: return "float32x4";
		}
	}

	private String prepareTerrainVertexGlsl(String vs) {
		if (vs == null) {
			return "";
		}
		if (vs.contains("GL_ANGLE_multi_draw")) {
			vs = ANGLE_MULTIDRAW_EXT.matcher(vs).replaceAll("");
		}
		if (vs.contains("Web263SectionTable")) {
			vs = SECTION_TABLE_UBO.matcher(vs).replaceAll("");
			vs = vs.replace("gl_DrawID == 0 ? iris_ChunkPosition : web263Rows[gl_DrawID].xyz", "iris_ChunkPosition");
			vs = vs.replace("gl_DrawID == 0 ? iris_ChunkVisibility : intBitsToFloat(web263Rows[gl_DrawID].w)", "iris_ChunkVisibility");
		}
		if (this.instancedTerrain && vs.contains("iris_ChunkSection")) {
			vs = CHUNK_SECTION_UBO.matcher(vs).replaceAll(
				"layout(location = 4) in ivec3 iris_ChunkPosition;\nlayout(location = 5) in float iris_ChunkVisibility;");
		}
		return vs;
	}

	/**
	 * Converts fullscreen post-processing vertex inputs into vertex-buffer-less {@code gl_VertexID}
	 * fullscreen triangle synthesis so {@link WebGpuPackBridge#fullscreenDrawViews} needs zero VBO binds.
	 */
	private static String prepareFullscreenVertexGlsl(final String vs, final boolean isFinal) {
		if (vs == null) {
			return "";
		}
		Matcher m = FS_VS_IN_DECL.matcher(vs);
		StringBuilder rebuilt = new StringBuilder(vs.length() + 160);
		StringBuilder init = new StringBuilder();
		boolean needFsUv = false;
		int from = 0;
		while (m.find()) {
			String type = m.group(1);
			String name = m.group(2);
			rebuilt.append(vs, from, m.start());
			if ("iris_Position".equals(name)) {
				rebuilt.append(type).append(' ').append(name).append(';');
				needFsUv = true;
				init.append("iris_Position = vec3(iris_fsUv, 0.0); ");
			} else if ("iris_UV0".equals(name)) {
				rebuilt.append(type).append(' ').append(name).append(';');
				needFsUv = true;
				init.append("iris_UV0 = iris_fsUv; ");
			} else if ("iris_Color".equals(name)) {
				rebuilt.append("const vec4 iris_Color = vec4(1.0, 1.0, 1.0, 1.0);");
			} else if ("iris_Normal".equals(name)) {
				rebuilt.append("const vec3 iris_Normal = vec3(0.0, 0.0, 1.0);");
			} else if ("iris_UV2".equals(name)) {
				rebuilt.append("const vec2 iris_UV2 = vec2(240.0, 240.0);");
			} else {
				rebuilt.append(type).append(' ').append(name).append(';');
				String z = zeroOf(type);
				if (z != null) {
					init.append(name).append(" = ").append(z).append("; ");
				}
			}
			from = m.end();
		}
		if (from > 0) {
			rebuilt.append(vs, from, vs.length());
		}
		String out = from > 0 ? rebuilt.toString() : vs;
		if (init.length() == 0 && !isFinal) {
			return out;
		}
		Matcher main = MAIN_DECL.matcher(out);
		if (!main.find()) {
			return out;
		}
		String uvLine = needFsUv
			? "vec2 iris_fsUv = gl_VertexID == 1 ? vec2(2.0, 0.0) : gl_VertexID == 2 ? vec2(0.0, 2.0) : vec2(0.0, 0.0); "
			: "";
		// G.blit already flips Y when presenting mainColor to the swapchain, so final.vsh keeps adapt.rs's flip.
		return out.substring(0, main.start()) + "void iris_fsMain()" + out.substring(main.end())
			+ "\nvoid main() { " + uvLine + init + "iris_fsMain(); }\n";
	}

	private static String appendWebGpuClipSpace(final String vs) {
		Matcher m = MAIN_DECL.matcher(vs);
		if (!m.find()) {
			return vs;
		}
		return vs.substring(0, m.start()) + "void iris_clipMain()" + vs.substring(m.end())
			+ "\nvoid main() { iris_clipMain(); gl_Position.y = -gl_Position.y; gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5; }\n";
	}

	private String prepareFragmentGlsl(final String name, final String fs, final int[] drawBuffers,
		final Map<Integer, String> outputs, final Map<Integer, String> outputTypes, final int mipmapMask,
		final boolean applyAlpha, final String alphaDirective, final boolean isShadow, final WgpuPass pass) {
		String frag = fs;
		this.currentPassMipmapMask = mipmapMask;
		if (ShaderPackRuntime.derivativeHoist) {
			GlslDerivativeHoist.Result hoist = GlslDerivativeHoist.rewrite(frag, this::samplerIsSingleLevel);
			frag = hoist.source;
			this.hoistLod0 += hoist.lod0;
			this.hoistHoisted += hoist.hoisted;
			this.hoistKept += hoist.kept;
		}
		boolean own = !"final".equals(name);
		if (own && applyAlpha && outputs != null && outputs.get(0) != null) {
			String out0Type = outputTypes == null ? null : outputTypes.get(0);
			if (out0Type == null || "vec4".equals(out0Type)) {
				if (alphaDirective != null && !alphaDirective.trim().isEmpty()) {
					pass.hasCustomAlphaTest = true;
				}
				frag = alphaTest(frag, outputs.get(0), alphaDirective);
			}
		}
		if (own && !isShadow) {
			frag = this.emulateFixedPoint(frag, drawBuffers, outputs, outputTypes);
		}
		return frag;
	}

	private String emulateFixedPoint(final String fs, final int[] drawBuffers,
		final Map<Integer, String> outputs, final Map<Integer, String> outputTypes) {
		if (outputs == null || drawBuffers == null) {
			return fs;
		}
		StringBuilder tail = new StringBuilder();
		for (int i = 0; i < drawBuffers.length; i++) {
			int idx = drawBuffers[i];
			if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS) {
				continue;
			}
			String out = outputs.get(i);
			String outType = outputTypes == null ? null : outputTypes.get(i);
			if (out == null || isIntegerGlslType(outType)) {
				continue;
			}
			float[] range = ShaderPackRuntime.fixedPointRange(this.directives.formats[idx]);
			if (range == null) {
				continue;
			}
			Target tgt = this.targets[idx];
			WgpuFormat resolved = tgt != null ? tgt.format
				: this.resolveFormat(this.directives.formats[idx], this.directives.mipmap[idx]);
			if (!resolved.isFloatStorage) {
				continue; // Native r16unorm / rgba8snorm via texture-formats-tier1 needs no software clamping
			}
			String lo = range[0] == 0.0F ? "0.0" : "-1.0";
			String steps = Float.toString(range[1]);
			tail.append(' ').append(out).append(" = round(clamp(").append(out).append(", ").append(lo).append(", 1.0) * ")
				.append(steps).append(") / ").append(steps).append(';');
		}
		Matcher m = MAIN_DECL.matcher(fs);
		if (tail.length() == 0 || !m.find()) {
			return fs;
		}
		return fs.substring(0, m.start()) + "void iris_fixedMain()" + fs.substring(m.end())
			+ "\nvoid main() { iris_fixedMain();" + tail + " }\n";
	}

	private boolean samplerIsSingleLevel(final String name) {
		int color = ShaderPack.colorTargetIndex(name);
		if (color >= 0) {
			return !this.directives.mipmap[color] || (this.currentPassMipmapMask & (1 << color)) == 0;
		}
		int shadowColor = ShaderPack.shadowColorTargetIndex(name);
		if (shadowColor >= 0) {
			return !this.directives.shadowColorMipmap[shadowColor];
		}
		switch (name) {
			case "depthtex0":
			case "depthtex1":
			case "depthtex2":
			case "gdepthtex":
			case "noisetex":
			case "shadow":
			case "shadowtex0":
			case "shadowtex1":
			case "watershadow":
			case "shadowtex0HW":
			case "shadowtex1HW":
				return true;
			default:
				return false;
		}
	}

	private boolean wantsDepthPrepass(final WorldProgramGroup g) {
		return ShaderPackRuntime.depthPrepass && g.terrainLayout && !g.isShadow
			&& !"gbuffers_water".equals(g.source.name)
			&& g.fragment != null && g.fragment.length() >= ShaderPackRuntime.prepassMinChars;
	}

	private static String alphaTest(final String fs, final String out0, final String directive) {
		Matcher m = MAIN_DECL.matcher(fs);
		if (!m.find()) {
			return fs;
		}
		if (directive != null && !directive.trim().isEmpty()) {
			String upper = directive.trim().toUpperCase(Locale.ROOT);
			if ("OFF".equals(upper) || "FALSE".equals(upper) || "ALWAYS".equals(upper)) {
				return fs;
			}
			if ("NEVER".equals(upper)) {
				return fs.substring(0, m.start()) + "void iris_alphaMain()" + fs.substring(m.end())
					+ "\nvoid main() { iris_alphaMain(); discard; }\n";
			}
			String[] parts = upper.split("\\s+");
			if (parts.length >= 2) {
				String op;
				switch (parts[0]) {
					case "GREATER": op = "<="; break;
					case "GEQUAL": op = "<"; break;
					case "LESS": op = ">="; break;
					case "LEQUAL": op = ">"; break;
					case "EQUAL": op = "!="; break;
					case "NOTEQUAL": op = "=="; break;
					default: op = null; break;
				}
				if (op != null) {
					try {
						float ref = Float.parseFloat(parts[1]);
						return fs.substring(0, m.start()) + "void iris_alphaMain()" + fs.substring(m.end())
							+ "\nvoid main() { iris_alphaMain(); if (" + out0 + ".a " + op + " " + ref + ") { discard; } }\n";
					} catch (NumberFormatException ignored) {
						// fall through to default dynamic alpha test
					}
				}
			}
		}
		return fs.substring(0, m.start()) + "void iris_alphaMain()" + fs.substring(m.end())
			+ "\nuniform float iris_AlphaTestRef;\n"
			+ "void main() { iris_alphaMain(); if (iris_AlphaTestRef > 0.0 && " + out0 + ".a < iris_AlphaTestRef) { discard; } }\n";
	}

	private static String markScene(final String fs, final int marker) {
		Matcher m = MAIN_DECL.matcher(fs);
		if (!m.find()) {
			return fs;
		}
		return fs.substring(0, m.start()) + "void iris_markMain()" + fs.substring(m.end())
			+ "\nlayout(location = " + marker + ") out vec4 iris_SceneMarker;\n"
			+ "void main() { iris_markMain(); iris_SceneMarker = vec4(0.0); }\n";
	}

	private static void parseBlendDirectives(final WgpuPass pass, final String globalBlend, final Map<Integer, String> bufferBlends) {
		if (globalBlend != null && !globalBlend.trim().isEmpty()) {
			String g = globalBlend.trim();
			if ("off".equalsIgnoreCase(g)) {
				pass.hasCustomBlend = true;
				pass.blendOff = true;
			} else {
				String[] factors = parseBlendFactors(g);
				if (factors != null) {
					pass.hasCustomBlend = true;
					pass.globalBlend = factors;
				}
			}
		}
		if (bufferBlends != null && !bufferBlends.isEmpty()) {
			Map<Integer, String[]> parsed = new HashMap<>();
			for (Map.Entry<Integer, String> e : bufferBlends.entrySet()) {
				String v = e.getValue().trim();
				if ("off".equalsIgnoreCase(v)) {
					parsed.put(e.getKey(), EMPTY_STRINGS);
				} else {
					String[] factors = parseBlendFactors(v);
					if (factors != null) {
						parsed.put(e.getKey(), factors);
					}
				}
			}
			if (!parsed.isEmpty()) {
				pass.hasCustomBlend = true;
				pass.perBufferBlend = parsed;
			}
		}
	}

	private static String[] parseBlendFactors(final String spec) {
		String[] parts = spec.trim().split("\\s+");
		if (parts.length < 2) {
			return null;
		}
		String sRgb = wgpuBlendFactor(parts[0]);
		String dRgb = wgpuBlendFactor(parts[1]);
		if (sRgb == null || dRgb == null) {
			return null;
		}
		String sA = parts.length >= 4 ? wgpuBlendFactor(parts[2]) : sRgb;
		String dA = parts.length >= 4 ? wgpuBlendFactor(parts[3]) : dRgb;
		if (sA == null || dA == null) {
			sA = sRgb;
			dA = dRgb;
		}
		return new String[] {sRgb, dRgb, sA, dA};
	}

	private static String wgpuBlendFactor(final String raw) {
		String s = raw.toUpperCase(Locale.ROOT);
		if (s.startsWith("GL_")) {
			s = s.substring(3);
		}
		switch (s) {
			case "ZERO": return "zero";
			case "ONE": return "one";
			case "SRC_COLOR": return "src";
			case "ONE_MINUS_SRC_COLOR": return "one-minus-src";
			case "SRC_ALPHA": return "src-alpha";
			case "ONE_MINUS_SRC_ALPHA": return "one-minus-src-alpha";
			case "DST_ALPHA": return "dst-alpha";
			case "ONE_MINUS_DST_ALPHA": return "one-minus-dst-alpha";
			case "DST_COLOR": return "dst";
			case "ONE_MINUS_DST_COLOR": return "one-minus-dst";
			case "SRC_ALPHA_SATURATE": return "src-alpha-saturated";
			default: return null;
		}
	}

	private static final String[] ALPHA_BLEND = {"src-alpha", "one-minus-src-alpha", "one", "one-minus-src-alpha"};

	static String[] resolveTargetBlend(final WgpuPass pass, final int attachmentIndex, final String[] defaultBlend) {
		if (pass.marksScene && pass.drawBuffers != null && attachmentIndex >= pass.drawBuffers.length) {
			return null; // Scene marker attachment must always overwrite alpha to 0.0 unblended
		}
		if (!pass.hasCustomBlend) {
			// Match OpenGL/Iris and WebGL2: vanilla blending applies to ALL non-marker float/unorm MRT attachments
			return defaultBlend;
		}
		int colIdx = (pass.drawBuffers != null && attachmentIndex < pass.drawBuffers.length) ? pass.drawBuffers[attachmentIndex] : -1;
		// Per-buffer overrides alone (blend.<pass>.colortexN = off) must inherit defaultBlend on non-overridden buffers
		String[] f = pass.blendOff ? null : (pass.globalBlend != null ? pass.globalBlend : defaultBlend);
		if (pass.perBufferBlend != null && colIdx >= 0) {
			String[] ov = pass.perBufferBlend.get(colIdx);
			if (ov != null) {
				f = ov.length == 0 ? null : ov;
			}
		}
		return f;
	}

	@Override
	public String describe(final String passName, final ShaderUniforms uniforms) {
		if (passName == null) {
			return "no pass";
		}
		int hash = passName.indexOf('#');
		String suffix = hash < 0 ? "" : passName.substring(hash + 1);
		String baseName = hash < 0 ? passName : passName.substring(0, hash);
		List<WgpuPass> all = new ArrayList<>(this.passes);
		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (g.pass != null) {
				WgpuPass p = "depth".equals(suffix) ? g.pass.depthOnly : g.pass;
				if (p != null) {
					all.add(p);
				}
			}
		}
		for (int i = 0, n = all.size(); i < n; i++) {
			WgpuPass p = all.get(i);
			if (!baseName.equals(p.name)) {
				continue;
			}
			StringBuilder b = new StringBuilder();
			b.append("== [WebGPU] ").append(p.name).append(" draw ").append(Arrays.toString(p.drawBuffers))
				.append(" uboSize=").append(p.uboSize).append('\n');
			for (UniformField u : p.fields) {
				float[] v = uniforms == null ? null : uniforms.value(u.name);
				b.append("uniform ").append(u.name).append(" @").append(u.offset).append(" kind=").append(u.kind)
					.append(" = ").append(v == null ? "UNSET" : Arrays.toString(v)).append('\n');
			}
			for (SamplerSlot s : p.samplers) {
				b.append("sampler ").append(s.name).append(" tex@").append(s.texBinding)
					.append(" samp@").append(s.sampBinding).append(" kind=").append(s.wgslKind)
					.append(" sem=").append(s.semanticKind).append(':').append(s.semanticIndex).append('\n');
			}
			b.append("---- vert WGSL ----\n").append(p.vertWgsl)
				.append("\n---- frag WGSL ----\n").append(p.fragWgsl);
			return b.toString();
		}
		return "no pass " + passName;
	}

	@Override
	public long targetBytes() {
		if (this.width <= 0 || this.height <= 0) {
			return 0L;
		}
		long total = (long) this.width * this.height * (this.depth1Tex != 0 ? 8L : 4L); // depthtex0 (+ depthtex1 when referenced)
		if (this.shadowTex != 0 && this.shadowTex != this.farDepthTex && this.shadowRes > 0) {
			total += (long) this.shadowRes * this.shadowRes * 4L;
			for (int i = 0; i < this.shadowColorTex.length; i++) {
				if (this.shadowColorTex[i] != 0 && this.shadowColorFmts[i] != null) {
					long bytes = (long) this.shadowRes * this.shadowRes * this.shadowColorFmts[i].bytesPerPixel;
					total += this.shadowColorMips[i] > 1 ? (bytes * 4L) / 3L : bytes;
				}
			}
		}
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t != null && t.mainTex != 0 && t.width > 0 && t.height > 0) {
				long sides = t.altTex != t.mainTex ? 2L : 1L;
				long bytes = sides * t.width * t.height * t.format.bytesPerPixel;
				total += t.mipLevels > 1 ? (bytes * 4L) / 3L : bytes;
			}
		}
		return total;
	}

	@Override
	public void close() {
		if (this.closed) {
			return;
		}
		this.closed = true;
		this.ready = false;
		this.worldFrame = false;
		this.shadowMode = false;
		this.lodDrawActive = false;
		this.lodGrainSampler = false;
		this.worldGroupsGen++;
		this.hookStateVersion++;
		WebGpuPackBridge.setWorldHook(null);

		if (this.wgslWorkersUsed) {
			wgslReleaseWorkers();
			this.wgslWorkersUsed = false;
		}
		this.wgslState = WGSL_IDLE;
		this.pendingTranslateQueue.clear();
		for (int i = 0, n = this.allJobs.size(); i < n; i++) {
			this.destroyPass(this.allJobs.get(i).pass);
		}
		this.allJobs.clear();
		this.jobsById.clear();
		this.buildSteps.clear();
		this.buildNext = 0;
		this.buildPrograms = null;
		this.worldUniforms = null;

		for (int i = 0, n = this.passes.size(); i < n; i++) {
			this.destroyPass(this.passes.get(i));
		}
		this.passes.clear();

		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (g.pass != null) {
				this.destroyPass(g.pass.depthOnly);
				this.destroyPass(g.pass);
				g.pass = null;
			}
			if (g.pendingMain != null) {
				this.destroyPass(g.pendingMain.pass);
				g.pendingMain = null;
			}
			if (g.pendingDepthOnly != null) {
				this.destroyPass(g.pendingDepthOnly.pass);
				g.pendingDepthOnly = null;
			}
			g.source = null;
			g.fragment = null;
		}
		this.worldGroupsByProgram.clear();
		this.worldGroupsByName.clear();
		this.buildWorldGroups.clear();
		this.terrainPass = null;
		this.terrainSolidPass = null;
		this.terrainCutoutPass = null;
		this.waterPass = null;
		this.shadowPass = null;
		this.shadowSolidPass = null;
		this.shadowCutoutPass = null;

		this.clearBgList(this.copyBgCache);
		this.clearBgList(this.prepSceneBgCache);
		destroySafe(this.copyPipe);
		destroySafe(this.copyBgl);
		destroySafe(this.copyFragMod);
		destroySafe(this.prepScenePipe);
		destroySafe(this.prepSceneBgl);
		destroySafe(this.prepSceneFragMod);
		destroySafe(this.helperVertMod);
		this.copyPipe = 0;
		this.copyBgl = 0;
		this.copyFragMod = 0;
		this.prepScenePipe = 0;
		this.prepSceneBgl = 0;
		this.prepSceneFragMod = 0;
		this.helperVertMod = 0;

		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t != null) {
				destroyTargetTextures(t);
				this.targets[i] = null;
			}
		}
		destroySafe(this.depth0View);
		destroySafe(this.depth0Tex);
		destroySafe(this.depth1View);
		destroySafe(this.depth1Tex);
		this.depth0View = 0;
		this.depth0Tex = 0;
		this.depth1View = 0;
		this.depth1Tex = 0;

		if (this.shadowTex != 0 && this.shadowTex != this.farDepthTex) {
			destroySafe(this.shadowView);
			destroySafe(this.shadowTex);
		}
		this.shadowView = 0;
		this.shadowTex = 0;
		destroySafe(this.farDepthView);
		destroySafe(this.farDepthTex);
		this.farDepthView = 0;
		this.farDepthTex = 0;

		for (int i = 0; i < this.shadowColorTex.length; i++) {
			if (this.shadowColorBaseView[i] != 0 && this.shadowColorBaseView[i] != this.shadowColorView[i]) {
				destroySafe(this.shadowColorBaseView[i]);
			}
			destroySafe(this.shadowColorView[i]);
			destroySafe(this.shadowColorTex[i]);
			this.shadowColorBaseView[i] = 0;
			this.shadowColorView[i] = 0;
			this.shadowColorTex[i] = 0;
		}

		// Wrapper views of vanilla main targets (do NOT destroy mainColorTex / mainDepthTex)
		destroySafe(this.worldMainColorView);
		destroySafe(this.worldMainDepthView);
		this.worldMainColorView = 0;
		this.worldMainDepthView = 0;
		this.worldMainColorTex = 0;
		this.worldMainDepthTex = 0;

		int[] staticHandles = {
			this.whiteView, this.whiteTex, this.blackView, this.blackTex,
			this.flatNormalView, this.flatNormalTex, this.dummySintView, this.dummySintTex,
			this.dummyUintView, this.dummyUintTex, this.dummy3dView, this.dummy3dTex,
			this.dummyCubeView, this.dummyCubeTex, this.dummyArrayView, this.dummyArrayTex,
			this.noiseView, this.noiseTex, this.blockIdView, this.blockIdTex
		};
		for (int h : staticHandles) {
			destroySafe(h);
		}
		this.whiteView = this.whiteTex = this.blackView = this.blackTex = 0;
		this.flatNormalView = this.flatNormalTex = this.dummySintView = this.dummySintTex = 0;
		this.dummyUintView = this.dummyUintTex = this.dummy3dView = this.dummy3dTex = 0;
		this.dummyCubeView = this.dummyCubeTex = this.dummyArrayView = this.dummyArrayTex = 0;
		this.noiseView = this.noiseTex = this.blockIdView = this.blockIdTex = 0;

		for (int i = 0, n = this.customViewHandles.size(); i < n; i++) {
			destroySafe(this.customViewHandles.get(i));
		}
		for (int i = 0, n = this.customTexHandles.size(); i < n; i++) {
			destroySafe(this.customTexHandles.get(i));
		}
		this.customViewHandles.clear();
		this.customTexHandles.clear();
		this.customViewBySampler.clear();
		this.customFlagsByView.clear();

		int[] samplers = {
			this.samplerLinear, this.samplerNearest, this.samplerRepeat, this.samplerRepeatNearest,
			this.samplerMip, this.samplerNearestMip, this.samplerShadowLinear, this.samplerShadowNearest, this.samplerAtlas
		};
		for (int s : samplers) {
			destroySafe(s);
		}
		this.samplerLinear = this.samplerNearest = this.samplerRepeat = this.samplerRepeatNearest = 0;
		this.samplerMip = this.samplerNearestMip = this.samplerShadowLinear = this.samplerShadowNearest = this.samplerAtlas = 0;

		for (int i = 0; i < RING_SLOTS; i++) {
			int[] chain = this.ringChainBufs[i];
			for (int c = 0; c < chain.length; c++) {
				if (chain[c] != 0) {
					destroySafe(chain[c]);
					chain[c] = 0;
				}
			}
		}
		this.ringChunkIdx = 0;
		this.ringBufHandle = 0;
		this.ringSlot = 0;
		destroySafe(this.constVbHandle);
		destroySafe(this.dummyUboHandle);
		this.constVbHandle = 0;
		this.dummyUboHandle = 0;

		if (this.ringCpuBuf != null) {
			MemoryUtil.memFree(this.ringCpuBuf);
			this.ringCpuBuf = null;
			this.ringCpuAddr = 0L;
		}
		if (this.bgScratchBuf != null) {
			MemoryUtil.memFree(this.bgScratchBuf);
			this.bgScratchBuf = null;
			this.bgScratchAddr = 0L;
			this.bgScratchCap = 0;
		}

		this.vanillaRouteCache.clear();
		this.staleColorMainMask = 0;
		this.staleColorAltMask = 0;
		this.staleShadowColorMask = 0;
		this.translucentReadWriteMask = 0;
		this.cachedPassSources = null;
	}

	private void destroyPass(final WgpuPass p) {
		if (p == null) {
			return;
		}
		this.clearBgList(p.bgCache);
		if (p.bgDirect != null) {
			Arrays.fill(p.bgDirect, null);
		}
		p.lastBg = null;
		p.bgGen = -1;
		p.bgCloseGen = -1;
		if (p.uboCacheBuf != null) {
			MemoryUtil.memFree(p.uboCacheBuf);
			p.uboCacheBuf = null;
			p.uboCacheAddr = 0L;
		}
		destroySafe(p.primaryPipeHandle);
		destroySafe(p.afterPrepassPipeHandle);
		for (PipelineVariant pv : p.variants.values()) {
			if (pv != null && pv.pipeHandle > 0) {
				destroySafe(pv.pipeHandle);
			}
		}
		p.variants.clear();
		p.varCacheCount = 0;
		if (p.varRoutes != null) {
			Arrays.fill(p.varRoutes, null);
			Arrays.fill(p.varResults, null);
		}
		destroySafe(p.bglHandle);
		destroySafe(p.vertModHandle);
		destroySafe(p.fragModHandle);
		p.primaryPipeHandle = 0;
		p.afterPrepassPipeHandle = 0;
		p.bglHandle = 0;
		p.vertModHandle = 0;
		p.fragModHandle = 0;
		p.vsGlsl = null;
		p.fsGlsl = null;
		p.vertWgsl = null;
		p.fragWgsl = null;
		p.metaJson = null;
	}

	private void invalidateAllBindGroups() {
		this.clearBgList(this.copyBgCache);
		this.clearBgList(this.prepSceneBgCache);
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			WgpuPass p = this.passes.get(i);
			this.clearBgList(p.bgCache);
			if (p.bgDirect != null) {
				Arrays.fill(p.bgDirect, null);
			}
			p.lastBg = null;
			p.bgGen = -1;
			p.bgCloseGen = -1;
		}
		for (int i = 0, n = this.buildWorldGroups.size(); i < n; i++) {
			WorldProgramGroup g = this.buildWorldGroups.get(i);
			if (g.pass != null) {
				this.clearBgList(g.pass.bgCache);
				if (g.pass.bgDirect != null) {
					Arrays.fill(g.pass.bgDirect, null);
				}
				g.pass.lastBg = null;
				g.pass.bgGen = -1;
				g.pass.bgCloseGen = -1;
				if (g.pass.depthOnly != null) {
					this.clearBgList(g.pass.depthOnly.bgCache);
					if (g.pass.depthOnly.bgDirect != null) {
						Arrays.fill(g.pass.depthOnly.bgDirect, null);
					}
					g.pass.depthOnly.lastBg = null;
					g.pass.depthOnly.bgGen = -1;
					g.pass.depthOnly.bgCloseGen = -1;
				}
			}
		}
	}

	private void clearBgList(final List<CachedBindGroup> list) {
		for (int i = 0, n = list.size(); i < n; i++) {
			destroySafe(list.get(i).bgHandle);
		}
		list.clear();
	}

	private static void destroySafe(final int handle) {
		if (handle > 0) {
			WebGpuPackBridge.destroyHandle(handle);
		}
	}

	private void fail(final String why) {
		this.worldFrame = false;
		this.broken = true;
		this.hookStateVersion++;
		this.log.add(why);
		System.out.println("[shaderpack-wgpu] " + why);
	}

	private static int alignUp(final int value, final int alignment) {
		int a = Math.max(4, alignment);
		return (a & (a - 1)) == 0 ? (value + a - 1) & ~(a - 1) : ((value + a - 1) / a) * a;
	}

	private static boolean containsTarget(final int[] drawBuffers, final int target) {
		if (drawBuffers == null) {
			return false;
		}
		for (int id : drawBuffers) {
			if (id == target) {
				return true;
			}
		}
		return false;
	}

	private static boolean containsHandle(final int[] arr, final int count, final int handle) {
		if (arr == null || handle == 0) {
			return false;
		}
		for (int i = 0; i < count; i++) {
			if (arr[i] == handle) {
				return true;
			}
		}
		return false;
	}

	private static int[] shadowProgramDrawBuffers(final PackPrograms.Program prog) {
		if (prog.outputs == null || prog.outputs.isEmpty() || prog.drawBuffers == null) {
			return EMPTY_INTS;
		}
		return prog.drawBuffers;
	}

	private static int classifyBlockKind(final String name) {
		if (name == null) {
			return BLK_UNKNOWN;
		}
		if ("iris_Globals".equals(name) || "Globals".equals(name)) {
			return BLK_GLOBALS;
		}
		if ("iris_DynamicTransforms".equals(name) || "DynamicTransforms".equals(name)) {
			return BLK_DYNAMIC_TRANSFORMS;
		}
		if ("iris_ChunkSection".equals(name) || "ChunkSection".equals(name)) {
			return BLK_CHUNK_SECTION;
		}
		String lower = name.toLowerCase(Locale.ROOT);
		if (lower.contains("pack") || lower.contains("uniform") || lower.contains("globals_ubo")) {
			return BLK_PACK_UBO;
		}
		return BLK_UNKNOWN;
	}

	private static int vanillaUboIndex(final int blockKind) {
		switch (blockKind) {
			case BLK_GLOBALS: return 0;
			case BLK_DYNAMIC_TRANSFORMS: return 1;
			case BLK_CHUNK_SECTION: return 2;
			default: return -1;
		}
	}

	private static int resolveDynamicBlockOffset(final BlockSlot bs, final int packDynOff,
		final int[] vanillaUboHandles, final int[] vanillaUboOffsets) {
		if (bs.blockKind == BLK_PACK_UBO) {
			return packDynOff;
		}
		int vIdx = vanillaUboIndex(bs.blockKind);
		if (vanillaUboHandles != null && vanillaUboOffsets != null && vIdx >= 0
			&& vIdx < vanillaUboHandles.length && vIdx < vanillaUboOffsets.length
			&& vanillaUboHandles[vIdx] > 0) {
			return Math.max(0, vanillaUboOffsets[vIdx]);
		}
		return 0;
	}

	private static int kindByteSize(final int kind) {
		switch (kind) {
			case ShaderUniforms.KIND_FLOAT:
			case ShaderUniforms.KIND_INT:
			case ShaderUniforms.KIND_UINT:
			case ShaderUniforms.KIND_BOOL:
				return 4;
			case ShaderUniforms.KIND_VEC2:
			case ShaderUniforms.KIND_IVEC2:
				return 8;
			case ShaderUniforms.KIND_VEC3:
			case ShaderUniforms.KIND_IVEC3:
				return 12;
			case ShaderUniforms.KIND_VEC4:
			case ShaderUniforms.KIND_IVEC4:
			case ShaderUniforms.KIND_MAT2:
				return 16;
			case ShaderUniforms.KIND_MAT3:
				return 48;
			case ShaderUniforms.KIND_MAT4:
				return 64;
			default:
				return 4;
		}
	}

	private static int parseSamplerWgslKind(final String kind) {
		if (kind == null) {
			return SK_FLOAT;
		}
		String k = kind.toLowerCase(Locale.ROOT);
		if (k.contains("shadow") || k.contains("depth") || k.contains("comp")) {
			return SK_SHADOW;
		}
		if (k.contains("uint") || k.contains("usampler") || k.equals("u32")) {
			return SK_UINT;
		}
		if (k.contains("sint") || k.contains("_int") || k.equals("int") || k.contains("isampler") || k.equals("i32")) {
			return SK_SINT;
		}
		return SK_FLOAT;
	}

	private static String parseSamplerViewDim(final String kind) {
		if (kind == null) {
			return "2d";
		}
		String k = kind.toLowerCase(Locale.ROOT);
		if (k.startsWith("3d")) {
			return "3d";
		}
		if (k.startsWith("cube")) {
			return "cube";
		}
		if (k.startsWith("2d_array") || k.startsWith("2d-array")) {
			return "2d-array";
		}
		return "2d";
	}

	private static int parseUniformKind(final String type) {
		if (type == null) {
			return 0;
		}
		switch (type.trim()) {
			case "float":
			case "f32":
				return ShaderUniforms.KIND_FLOAT;
			case "vec2":
			case "vec2<f32>":
			case "vec2f":
				return ShaderUniforms.KIND_VEC2;
			case "vec3":
			case "vec3<f32>":
			case "vec3f":
				return ShaderUniforms.KIND_VEC3;
			case "vec4":
			case "vec4<f32>":
			case "vec4f":
				return ShaderUniforms.KIND_VEC4;
			case "int":
			case "i32":
				return ShaderUniforms.KIND_INT;
			case "ivec2":
			case "vec2<i32>":
			case "vec2i":
			case "uvec2":
			case "vec2<u32>":
			case "vec2u":
			case "bvec2":
				return ShaderUniforms.KIND_IVEC2;
			case "ivec3":
			case "vec3<i32>":
			case "vec3i":
			case "uvec3":
			case "vec3<u32>":
			case "vec3u":
			case "bvec3":
				return ShaderUniforms.KIND_IVEC3;
			case "ivec4":
			case "vec4<i32>":
			case "vec4i":
			case "uvec4":
			case "vec4<u32>":
			case "vec4u":
			case "bvec4":
				return ShaderUniforms.KIND_IVEC4;
			case "uint":
			case "u32":
				return ShaderUniforms.KIND_UINT;
			case "bool":
				return ShaderUniforms.KIND_BOOL;
			case "mat2":
			case "mat2x2<f32>":
			case "mat2x2f":
				return ShaderUniforms.KIND_MAT2;
			case "mat3":
			case "mat3x3<f32>":
			case "mat3x3f":
				return ShaderUniforms.KIND_MAT3;
			case "mat4":
			case "mat4x4<f32>":
			case "mat4x4f":
				return ShaderUniforms.KIND_MAT4;
			default:
				return 0;
		}
	}

	private static int parseOutputIntKind(final String type) {
		if (type == null) {
			return 0;
		}
		String t = type.toLowerCase(Locale.ROOT);
		if (t.contains("i32") || t.equals("int") || t.startsWith("ivec") || t.contains("sint")) {
			return 1;
		}
		if (t.contains("u32") || t.equals("uint") || t.startsWith("uvec") || t.contains("uint")) {
			return 2;
		}
		return 0;
	}

	private static int formatIntKind(final String wgpuFormat) {
		if (wgpuFormat.endsWith("sint")) {
			return 1;
		}
		if (wgpuFormat.endsWith("uint")) {
			return 2;
		}
		return 0;
	}

	private static int outputIntKindAt(final OutputSlot[] outputs, final int location) {
		if (outputs == null) {
			return -1;
		}
		for (int i = 0; i < outputs.length; i++) {
			if (outputs[i].location == location) {
				return outputs[i].intKind;
			}
		}
		return -1;
	}

	private static boolean isIntegerGlslType(final String type) {
		return type != null && ("int".equals(type) || "uint".equals(type) || type.startsWith("ivec") || type.startsWith("uvec"));
	}

	private static String zeroOf(final String type) {
		switch (type) {
			case "float": return "0.0";
			case "int": return "0";
			case "uint": return "0u";
			case "vec2":
			case "vec3":
			case "vec4": return type + "(0.0)";
			case "ivec2":
			case "ivec3":
			case "ivec4": return type + "(0)";
			case "uvec2":
			case "uvec3":
			case "uvec4": return type + "(0u)";
			default: return null;
		}
	}

	private static String getString(final JsonObject obj, final String key) {
		if (obj == null || !obj.has(key)) {
			return null;
		}
		JsonElement el = obj.get(key);
		return (el == null || el.isJsonNull()) ? null : el.getAsString();
	}

	private static String firstLines(final String s, final int n) {
		if (s == null) {
			return "";
		}
		String[] lines = s.trim().split("\n");
		StringBuilder b = new StringBuilder();
		for (int i = 0; i < Math.min(n, lines.length); i++) {
			b.append(i > 0 ? " | " : "").append(lines[i].trim());
		}
		return b.toString();
	}
}
