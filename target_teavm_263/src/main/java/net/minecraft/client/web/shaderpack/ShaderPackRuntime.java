// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.opengl.GlApi;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTextureAccess;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.teavm.jso.JSBody;

/** Runs a shader pack's world, shadow, and full-screen passes on WebGL2 in Iris order. */
public final class ShaderPackRuntime implements ShaderPackBackend {
	static final int TEXTURE_2D = 3553;
	static final int FRAMEBUFFER = 36160;
	static final int READ_FRAMEBUFFER = 36008;
	static final int DRAW_FRAMEBUFFER = 36009;
	static final int COLOR_ATTACHMENT0 = 36064;
	static final int DEPTH_ATTACHMENT = 36096;
	static final int TRIANGLES = 4;
	static final int BYTE = 5120;
	static final int UNSIGNED_BYTE = 5121;
	static final int SHORT = 5122;
	static final int UNSIGNED_SHORT = 5123;
	static final int INT = 5124;
	static final int UNSIGNED_INT = 5125;
	static final int FLOAT = 5126;
	static final int HALF_FLOAT = 5131;
	static final int ARRAY_BUFFER = 34962;
	static final int UNIFORM_BUFFER = 35345;
	static final int STATIC_DRAW = 35044;
	static final int VERTEX_SHADER = 35633;
	static final int FRAGMENT_SHADER = 35632;
	static final int COMPILE_STATUS = 35713;
	static final int LINK_STATUS = 35714;
	static final int MIN_FILTER = 10241;
	static final int MAG_FILTER = 10240;
	static final int WRAP_S = 10242;
	static final int WRAP_T = 10243;
	static final int CLAMP_TO_EDGE = 33071;
	static final int REPEAT = 10497;
	static final int LINEAR = 9729;
	static final int NEAREST = 9728;
	static final int NEAREST_MIPMAP_NEAREST = 9984;
	static final int LINEAR_MIPMAP_LINEAR = 9987;
	static final int NEAREST_MIPMAP_LINEAR = 9986;
	static final int TEXTURE0 = 33984;
	static final int ALWAYS = 519;
	static final int DEPTH_COMPONENT32F = 36012;
	static final int DEPTH_COMPONENT = 6402;
	static final int COMPARE_MODE = 34892;
	static final int COMPARE_REF_TO_TEXTURE = 34894;
	static final int COMPARE_FUNC = 34893;
	static final int LEQUAL = 515;
	static final int EQUAL = 514;
	static final int GEQUAL = 518;
	static final int COLOR = 6144;
	static final int DEPTH = 6145;
	static final int FRAMEBUFFER_COMPLETE = 36053;
	static final int BLEND = 3042;
	static final int FUNC_ADD = 32774;
	private static final int ONE = 1;
	private static final int SRC_ALPHA = 770;
	private static final int ONE_MINUS_SRC_ALPHA = 771;
	private static final int[] ALPHA_BLEND_FACTORS = {SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ONE_MINUS_SRC_ALPHA};

	private static final int RGBA = 6408;
	private static final int RED = 6403;
	private static final int RG = 33319;
	private static final int RGB = 6407;
	private static final int RED_INTEGER = 36244;
	private static final int RG_INTEGER = 33320;
	private static final int RGBA_INTEGER = 36249;

	static final int T_FLOAT = 5126;
	static final int T_VEC2 = 35664;
	static final int T_VEC3 = 35665;
	static final int T_VEC4 = 35666;
	static final int T_INT = 5124;
	static final int T_IVEC2 = 35667;
	static final int T_IVEC3 = 35668;
	static final int T_IVEC4 = 35669;
	static final int T_BOOL = 35670;
	static final int T_BVEC2 = 35671;
	static final int T_BVEC3 = 35672;
	static final int T_BVEC4 = 35673;
	static final int T_UINT = 5125;
	static final int T_UVEC2 = 36294;
	static final int T_UVEC3 = 36295;
	static final int T_UVEC4 = 36296;
	static final int T_MAT2 = 35674;
	static final int T_MAT3 = 35675;
	static final int T_MAT4 = 35676;
	static final int T_SAMPLER_2D = 35678;
	static final int T_SAMPLER_2D_SHADOW = 35682;
	static final int T_ISAMPLER_2D = 36298;
	static final int T_USAMPLER_2D = 36306;

	static final int CUSTOM_FLAG_BLUR = 1;
	static final int CUSTOM_FLAG_CLAMP = 2;

	private static final int[] DRAW_BUF_0 = {COLOR_ATTACHMENT0};
	private static final int[] DRAW_BUF_NONE = {0};
	private static final float[] DEPTH_ONE = {1.0F};
	private static final float[] DEPTH_HALF = {0.5F};
	private static final float[] WHITE_CLEAR = {1.0F, 1.0F, 1.0F, 1.0F};
	private static final int[] WHITE_CLEAR_INT = {1, 1, 1, 1};
	private static final float[] IDENTITY_MAT4 = {
		1.0F, 0.0F, 0.0F, 0.0F,
		0.0F, 1.0F, 0.0F, 0.0F,
		0.0F, 0.0F, 1.0F, 0.0F,
		0.0F, 0.0F, 0.0F, 1.0F
	};
	private static final float[] IDENTITY_MAT3 = {
		1.0F, 0.0F, 0.0F,
		0.0F, 1.0F, 0.0F,
		0.0F, 0.0F, 1.0F
	};

	private static final Set<String> PER_DRAW_UNIFORM_NAMES = new HashSet<>(Arrays.asList(
		"renderStage", "iris_AlphaTestRef", "alphaTestRef", "iris_UseDynTextureMat", "entityColor",
		"iris_ColorModulator", "colorModulator", "iris_KeepSky", "iris_DirectScene"
	));

	private static final class Target {
		final int index;
		final Format format;
		int main;
		int alt;
		int width;
		int height;
		boolean mipmap;
		boolean nearest;
		boolean clear = true;
		boolean blendedWrite;
		// False when no full-screen pass writes it and translucents do not copy it: alt is never used.
		boolean needsAlt = true;
		float[] clearColor = {0, 0, 0, 0};
		int[] clearColorInt = {0, 0, 0, 0};

		Target(final int index, final Format format) {
			this.index = index;
			this.format = format;
		}
	}

	static final class Format {
		final String name;
		final int internal;
		final int format;
		final int type;
		// 0 = float/normalized, 1 = signed integer, 2 = unsigned integer
		final int intKind;

		Format(final String name, final int internal, final int format, final int type) {
			this(name, internal, format, type, 0);
		}

		Format(final String name, final int internal, final int format, final int type, final int intKind) {
			this.name = name;
			this.internal = internal;
			this.format = format;
			this.type = type;
			this.intKind = intKind;
		}

		boolean isFloatStorage() {
			return this.type == FLOAT || this.type == HALF_FLOAT || this.internal == 35898;
		}

		boolean isHighPrecision() {
			return this.type == FLOAT || this.type == HALF_FLOAT || this.type == SHORT || this.type == UNSIGNED_SHORT
				|| this.internal == 35898 || this.internal == 32857 || this.intKind != 0;
		}
	}

	static Format format(final String name, final boolean floatTargets, final boolean float32Ok, final boolean mipmap) {
		String n = name == null ? "RGBA8" : name.toUpperCase(Locale.ROOT);
		// RGB*I/UI widened to RGBA*I/UI because 3-channel integer formats are not color-renderable in WebGL2
		switch (n) {
			case "R8I": return new Format(n, 33329, RED_INTEGER, BYTE, 1);
			case "R8UI": return new Format(n, 33330, RED_INTEGER, UNSIGNED_BYTE, 2);
			case "R16I": return new Format(n, 33331, RED_INTEGER, SHORT, 1);
			case "R16UI": return new Format(n, 33332, RED_INTEGER, UNSIGNED_SHORT, 2);
			case "R32I": return new Format(n, 33333, RED_INTEGER, INT, 1);
			case "R32UI": return new Format(n, 33334, RED_INTEGER, UNSIGNED_INT, 2);
			case "RG8I": return new Format(n, 33335, RG_INTEGER, BYTE, 1);
			case "RG8UI": return new Format(n, 33336, RG_INTEGER, UNSIGNED_BYTE, 2);
			case "RG16I": return new Format(n, 33337, RG_INTEGER, SHORT, 1);
			case "RG16UI": return new Format(n, 33338, RG_INTEGER, UNSIGNED_SHORT, 2);
			case "RG32I": return new Format(n, 33339, RG_INTEGER, INT, 1);
			case "RG32UI": return new Format(n, 33340, RG_INTEGER, UNSIGNED_INT, 2);
			case "RGB8I":
			case "RGBA8I": return new Format("RGBA8I", 36238, RGBA_INTEGER, BYTE, 1);
			case "RGB8UI":
			case "RGBA8UI": return new Format("RGBA8UI", 36220, RGBA_INTEGER, UNSIGNED_BYTE, 2);
			case "RGB16I":
			case "RGBA16I": return new Format("RGBA16I", 36232, RGBA_INTEGER, SHORT, 1);
			case "RGB16UI":
			case "RGBA16UI": return new Format("RGBA16UI", 36214, RGBA_INTEGER, UNSIGNED_SHORT, 2);
			case "RGB32I":
			case "RGBA32I": return new Format("RGBA32I", 36226, RGBA_INTEGER, INT, 1);
			case "RGB32UI":
			case "RGBA32UI": return new Format("RGBA32UI", 36208, RGBA_INTEGER, UNSIGNED_INT, 2);
			default: break;
		}

		Format rgba8 = new Format("RGBA8", 32856, RGBA, UNSIGNED_BYTE);
		Format rgba16f = floatTargets ? new Format("RGBA16F", 34842, RGBA, HALF_FLOAT) : rgba8;
		Format exact = floatTargets && nativeNorm ? nativeNormFormat(n) : null;
		if (exact != null) {
			return exact;
		}

		// Only promote non-mipmapped 16-bit UNORM/SNORM targets to 32F on desktop GPUs when BOTH EXT_float_blend and OES_texture_float_linear exist
		if (floatTargets && float32Ok && !mipmap && !ShaderPacks.isLowEndGpu() && fixedPointRange(n) != null && n.contains("16")) {
			if (n.startsWith("RG") && !n.startsWith("RGB")) {
				return new Format("RG32F", 33328, RG, FLOAT);
			}
			if (n.startsWith("R") && !n.startsWith("RG")) {
				return new Format("R32F", 33326, RED, FLOAT);
			}
			return new Format("RGBA32F", 34836, RGBA, FLOAT);
		}

		switch (n) {
			case "R8": return new Format(n, 33321, RED, UNSIGNED_BYTE);
			case "RG8": return new Format(n, 33323, RG, UNSIGNED_BYTE);
			case "RGB8":
			case "RGBA8":
			case "RGBA":
			case "RGB":
				return rgba8;
			case "RGB10_A2": return new Format(n, 32857, RGBA, 33640); // UNSIGNED_INT_2_10_10_10_REV
			case "RGB5_A1": return new Format(n, 32855, RGBA, UNSIGNED_BYTE);
			case "RGBA4": return new Format(n, 32854, RGBA, UNSIGNED_BYTE);
			case "R16F":
			case "R16":
			case "R16_SNORM":
			case "R8_SNORM":
				return floatTargets ? new Format("R16F", 33325, RED, HALF_FLOAT) : rgba8;
			case "RG16F":
			case "RG16":
			case "RG16_SNORM":
			case "RG8_SNORM":
				return floatTargets ? new Format("RG16F", 33327, RG, HALF_FLOAT) : rgba8;
			case "R32F": return floatTargets ? new Format(n, 33326, RED, FLOAT) : rgba8;
			case "RG32F": return floatTargets ? new Format(n, 33328, RG, FLOAT) : rgba8;
			case "RGB32F":
			case "RGBA32F":
				return floatTargets ? new Format("RGBA32F", 34836, RGBA, FLOAT) : rgba8;
			case "R11F_G11F_B10F": return floatTargets ? new Format(n, 35898, RGB, HALF_FLOAT) : rgba8;
			default:
				return rgba16f;
		}
	}

	/** {@code __minecraftTune('packNativeNorm', 0/1)}: use native EXT_render_snorm / EXT_texture_norm16 storage. */
	public static boolean nativeNorm = true;
	// Bit 1: EXT_render_snorm, bit 2: EXT_texture_norm16; -1 = not probed
	private static int normExtensions = -1;

	static int normExtensionFlags() {
		if (normExtensions < 0) {
			normExtensions = enableNormExtensions();
		}
		return normExtensions;
	}

	@JSBody(script = "try { return typeof window.__minecraftWebWeakGpu === 'function' ? !!window.__minecraftWebWeakGpu() : !!window.__minecraftWebWeakGpu; } catch (e) { return false; }")
	public static native boolean isWeakGpu();

	private static Format nativeNormFormat(final String n) {
		int ext = normExtensionFlags();
		boolean snorm = (ext & 1) != 0;
		boolean norm16 = (ext & 2) != 0;
		switch (n) {
			case "R8_SNORM": return snorm ? new Format(n, 36756, RED, BYTE) : null;
			case "RG8_SNORM": return snorm ? new Format(n, 36757, RG, BYTE) : null;
			case "RGB8_SNORM":
			case "RGBA8_SNORM": return snorm ? new Format("RGBA8_SNORM", 36759, RGBA, BYTE) : null;
			case "R16": return norm16 ? new Format(n, 33322, RED, UNSIGNED_SHORT) : null;
			case "RG16": return norm16 ? new Format(n, 33324, RG, UNSIGNED_SHORT) : null;
			case "RGB16":
			case "RGBA16": return norm16 ? new Format("RGBA16", 32859, RGBA, UNSIGNED_SHORT) : null;
			case "R16_SNORM": return snorm && norm16 ? new Format(n, 36760, RED, SHORT) : null;
			case "RG16_SNORM": return snorm && norm16 ? new Format(n, 36761, RG, SHORT) : null;
			case "RGB16_SNORM":
			case "RGBA16_SNORM": return snorm && norm16 ? new Format("RGBA16_SNORM", 36763, RGBA, SHORT) : null;
			default: return null;
		}
	}

	@JSBody(script = "try { var c = document.getElementById('game_frame'); var gl = c && c.getContext('webgl2'); if (!gl) { return 0; }"
		+ " return (gl.getExtension('EXT_render_snorm') ? 1 : 0) | (gl.getExtension('EXT_texture_norm16') ? 2 : 0); } catch (e) { return 0; }")
	private static native int enableNormExtensions();

	static Format format(final String name, final boolean floatTargets, final boolean float32) {
		return format(name, floatTargets, float32 && GlApi.hasFloatLinear(), false);
	}

	/** {min, steps} for fixed-point formats emulated in float storage, or null. */
	static float[] fixedPointRange(final String name) {
		if (name == null) {
			return null;
		}
		switch (name) {
			case "R16":
			case "RG16":
			case "RGB16":
			case "RGBA16":
				return new float[] {0.0F, 65535.0F};
			case "R16_SNORM":
			case "RG16_SNORM":
			case "RGB16_SNORM":
			case "RGBA16_SNORM":
				return new float[] {-1.0F, 32767.0F};
			case "R8_SNORM":
			case "RG8_SNORM":
			case "RGB8_SNORM":
			case "RGBA8_SNORM":
				return new float[] {-1.0F, 127.0F};
			default:
				return null;
		}
	}

	/** Integer textures and 32F without OES_texture_float_linear must use NEAREST filtering. */
	private static boolean filterable(final Target t) {
		return t == null || filterableFormat(t.format);
	}

	private static boolean filterableFormat(final Format f) {
		if (f == null) {
			return true;
		}
		if (f.intKind != 0) {
			return false;
		}
		return f.type != FLOAT || GlApi.hasFloatLinear();
	}

	private static boolean isIntegerGlslType(final String type) {
		return type != null && (type.equals("int") || type.equals("uint") || type.startsWith("ivec") || type.startsWith("uvec"));
	}

	private static boolean hasFloatAlpha(final String type) {
		return type == null || type.equals("vec4");
	}

	private static final Pattern MAIN_DECL = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(void\\s*)?\\)");

	private String emulateFixedPoint(final String fs, final int[] drawBuffers,
		final Map<Integer, String> outputs, final Map<Integer, String> outputTypes) {
		if (outputs == null || !this.floatTargets || drawBuffers == null) {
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
			float[] range = fixedPointRange(this.directives.formats[idx]);
			if (range == null) {
				continue;
			}
			// Skip software fixed-point clamping when the target uses native non-float UNORM/SNORM storage
			Target tgt = this.targets[idx];
			Format resolvedFmt = tgt != null ? tgt.format
				: format(this.directives.formats[idx], this.floatTargets, false, this.directives.mipmap[idx]);
			if (!resolvedFmt.isFloatStorage()) {
				continue;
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

	private static final class FboEntry {
		final int fbo;
		final int depth;
		final int[] colors;

		FboEntry(final int fbo, final int depth, final int[] colors) {
			this.fbo = fbo;
			this.depth = depth;
			this.colors = colors;
		}

		boolean matches(final int[] wantColors, final int count, final int wantDepth) {
			if (this.depth != wantDepth || this.colors.length != count) {
				return false;
			}
			for (int i = 0; i < count; i++) {
				if (this.colors[i] != wantColors[i]) {
					return false;
				}
			}
			return true;
		}
	}

	private static final class ClearBatch {
		final int fbo;
		final int altFbo;
		final Target[] targets;

		ClearBatch(final int fbo, final int altFbo, final Target[] targets) {
			this.fbo = fbo;
			this.altFbo = altFbo;
			this.targets = targets;
		}
	}

	private static final class Pass {
		String name;
		int program;
		int[] drawBuffers;
		boolean isFinal;
		boolean isWorldPass;
		boolean marksScene;
		boolean hasCustomAlphaTest;
		boolean hasDiscard;
		int postStage;
		int outputLocMask;
		float scaleX = 1.0F;
		float scaleY = 1.0F;
		PackExpression enabledExpr;
		int flipMask;
		int flipValue;
		boolean hasCustomBlend;
		boolean blendOff;
		int[] globalBlend; // {srcRgb, dstRgb, srcAlpha, dstAlpha}
		int[][] perBufferBlendByIdx; // colortex idx -> {srcRgb, dstRgb, srcAlpha, dstAlpha}, empty = off
		final List<ShaderUniforms.UniformEntry> uniforms = new ArrayList<>();
		final List<ShaderUniforms.UniformEntry> perDrawUniforms = new ArrayList<>();
		int lastUniformFrame = -1;
		String vertexSource;
		String fragmentSource;
		final List<int[]> samplers = new ArrayList<>(); // {unit, kind, index_or_loc, glType}
		int[][] samplerArray = EMPTY_SAMPLERS;
		final List<FboEntry> fboCache = new ArrayList<>(4);
		int fboGen = -1;
		com.mojang.renderpearl.backend.opengl.GlRenderPipeline lastVanillaPipeline;
		int unboundColorLoc = -1;
		int unboundNormalLoc = -1;
		int uv2iLoc = -1;
		int fallbackLightUnit = -1;
		boolean isDepthOnly;
		int mipmapMask;
		int postOrderIndex = -1;
		int globalsBlock = -1;
		int chunkSectionBlock = -1;
		int dynTransformsBlock = -1;
		int vanillaDynTransformsBlock = -1;
		int sectionTableBlock = -1;
		boolean multiDrawReady;
		int boundGlobalsSlot = -1;
		int boundChunkSectionSlot = -1;
		int boundDynTransformsSlot = -1;
		int boundVanillaDynTransformsSlot = -1;
		int boundAtlasUnit = -1;
		int boundLightUnit = -1;
		Pass depthOnly;
	}

	private static final class WorldProgramGroup {
		final PackPrograms.Program source;
		final String fragment;
		final boolean terrainLayout;
		final boolean isShadow;
		final boolean marksScene;
		boolean submitted;
		Pass terrainPass;
		Pending pendingTerrain;
		Pending pendingDepthOnly;
		// null value = link failed
		final Map<String, Pass> variants = new HashMap<>();
		final Map<String, Pending> pendingVariants = new HashMap<>();

		WorldProgramGroup(final PackPrograms.Program source, final String fragment,
			final boolean terrainLayout, final boolean isShadow, final boolean marksScene) {
			this.source = source;
			this.fragment = fragment;
			this.terrainLayout = terrainLayout;
			this.isShadow = isShadow;
			this.marksScene = marksScene;
		}
	}

	private static final class WorldPipelineBinding {
		final com.mojang.renderpearl.frontend.FrontendRenderPipeline frontend;
		final WorldProgramGroup group;
		final int renderStage;
		final boolean celestial;
		final float alphaTestRef;
		final boolean keepVanillaSampler;
		final boolean useDynTextureMat;
		final int[] layout;
		final String layoutKey;
		final int[] defaultBlend;

		WorldPipelineBinding(final com.mojang.renderpearl.frontend.FrontendRenderPipeline frontend,
			final WorldProgramGroup group, final int renderStage, final boolean celestial, final float alphaTestRef,
			final boolean keepVanillaSampler, final boolean useDynTextureMat, final int[] layout, final int[] defaultBlend) {
			this.frontend = frontend;
			this.group = group;
			this.renderStage = renderStage;
			this.celestial = celestial;
			this.alphaTestRef = alphaTestRef;
			this.keepVanillaSampler = keepVanillaSampler;
			this.useDynTextureMat = useDynTextureMat;
			this.layout = layout;
			this.layoutKey = Arrays.toString(layout);
			this.defaultBlend = defaultBlend;
		}
	}

	private static final int K_COLOR = 0;
	private static final int K_DEPTH = 1;
	private static final int K_NOISE = 2;
	private static final int K_SHADOW = 3;
	private static final int K_BLACK = 5;
	private static final int K_CUSTOM = 6;
	private static final int K_NONE = 7;
	private static final int K_MAIN = 8;
	private static final int K_MAIN_DEPTH = 9;
	private static final int K_ATLAS = 10;
	private static final int K_LIGHTMAP = 11;
	private static final int K_FLAT_NORMAL = 12;
	private static final int K_SHADOW_COLOR = 13;
	private static final int K_BLOCK_ID = 14;

	private final boolean floatTargets;
	private final ShaderPack.Directives directives;
	private final Target[] targets = new Target[ShaderPack.MAX_COLOR_TARGETS];
	private final List<Pass> passes = new ArrayList<>();
	private final List<Integer> customTextures = new ArrayList<>();
	private final Map<String, Integer> customBySampler = new HashMap<>();
	private int[] customFlagsByTex = new int[64];

	private void putCustomFlags(final int texId, final int flags) {
		if (texId < 0) {
			return;
		}
		if (texId >= this.customFlagsByTex.length) {
			int next = Math.max(texId + 1, this.customFlagsByTex.length * 2);
			int oldLen = this.customFlagsByTex.length;
			this.customFlagsByTex = Arrays.copyOf(this.customFlagsByTex, next);
			Arrays.fill(this.customFlagsByTex, oldLen, next, -1);
		}
		this.customFlagsByTex[texId] = flags;
	}

	private int getCustomFlags(final int texId) {
		if (texId >= 0 && texId < this.customFlagsByTex.length) {
			int f = this.customFlagsByTex[texId];
			if (f >= 0) {
				return f;
			}
		}
		return CUSTOM_FLAG_BLUR;
	}

	private void clearCustomFlags() {
		Arrays.fill(this.customFlagsByTex, -1);
	}
	private Pass prep;
	private Pass copy;
	private int depthTex;
	private int noiseTex;
	private int shadowTex;
	private final int[] shadowColorTex = new int[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final Format[] shadowColorFmts = new Format[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final int[][] shadowColorClearInt = new int[ShaderPack.MAX_SHADOW_COLOR_TARGETS][];
	private final boolean[] usedShadowColors = new boolean[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private int[] shadowDrawBuffers = DRAW_BUF_NONE;
	private int whiteTex;
	private int blackTex;
	private int flatNormalTex;
	private int blockIdTex;
	private int maxDrawBuffers = 8;
	private boolean hasIndexedBlend;
	private boolean indexedBlendFuncDirty;
	private static int maxTexUnits = 32;

	private final Map<PackPrograms.Program, WorldProgramGroup> worldGroupsByProgram = new IdentityHashMap<>();
	private final Map<String, WorldProgramGroup> worldGroupsByName = new HashMap<>();
	private Pass terrainPass;
	private Pass terrainSolidPass;
	private Pass terrainCutoutPass;
	private Pass waterPass;
	private Pass shadowPass;
	private Pass shadowSolidPass;
	private Pass shadowCutoutPass;

	private boolean worldFrame;
	private boolean worldRan;
	private boolean cloudDrawActive;
	private String cloudsSetting;
	private boolean cloudsDisabled;
	private boolean prepareRanThisFrame;
	private boolean sceneTargetPrepared;
	private boolean skyBasicRanThisFrame;
	private boolean hasPreparePasses;
	private boolean hasDeferredPasses;
	private int worldMainColor;
	private int worldMainDepth;
	private int savedFbo;

	private boolean worldPipelinesInitialized;
	private com.mojang.renderpearl.frontend.FrontendRenderPipeline solidFrontend;
	private final Set<Object> solidPipelines = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
	private final Set<Object> cutoutPipelines = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
	private final Set<Object> translucentPipelines = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
	private final Map<Object, WorldPipelineBinding> worldPipelineBindings = new IdentityHashMap<>();
	// {globalsSlot, chunkSectionSlot, dynTransformsSlot, atlasUnit, lightUnit} per vanilla GlRenderPipeline
	private final Map<Object, int[]> pipelineInterfaceCache = new IdentityHashMap<>();

	private Pass[] worldPassByFbo = new Pass[64];

	private void putWorldFbo(final int fbo, final Pass p) {
		if (fbo <= 0) {
			return;
		}
		if (fbo >= this.worldPassByFbo.length) {
			this.worldPassByFbo = Arrays.copyOf(this.worldPassByFbo, Math.max(fbo + 1, this.worldPassByFbo.length * 2));
		}
		this.worldPassByFbo[fbo] = p;
	}

	private Pass getWorldFboPass(final int fbo) {
		return fbo > 0 && fbo < this.worldPassByFbo.length ? this.worldPassByFbo[fbo] : null;
	}

	private boolean isOurWorldFbo(final int fbo) {
		return fbo > 0 && fbo < this.worldPassByFbo.length && this.worldPassByFbo[fbo] != null;
	}

	private void removeWorldFbo(final int fbo) {
		if (fbo > 0 && fbo < this.worldPassByFbo.length) {
			this.worldPassByFbo[fbo] = null;
		}
	}

	private void clearWorldFbos() {
		Arrays.fill(this.worldPassByFbo, null);
	}

	private int shadowFbo;
	private int shadowRes;
	private float shadowDist = 160.0F;
	public boolean customShadowResolution;
	private boolean shadowMode;
	private int shadowReturnFbo;
	private int shadowFrames;
	private int shadowBinds;
	private int farDepthTex;
	private int worldWidth;
	private int worldHeight;

	private boolean midDeferred;
	private boolean depthSnapshotted;
	private boolean needsOpaqueDepth;
	private boolean opaqueDepthValid;
	private int midFbo;
	private Pass sceneRedirect;
	private int blitFbo;
	private final int[] blitFboTex = new int[32];
	private final int[] blitFboId = new int[32];
	private int blitFboCount;
	private int depthTexOpaque;
	private boolean directScene;
	private boolean packedSceneTarget;
	private int translucentReadWriteMask;
	private int staleColorMainMask;
	private int staleColorAltMask;
	private int staleShadowColorMask;
	private boolean[] fullScreenWritten;
	/** {@code __minecraftTune('packSharedAlt', 0/1)}: reuse main as alt when no full-screen pass writes a target. */
	public static boolean sharedAlt = true;
	private ShaderUniforms worldUniforms;
	private int worldWrittenTargetsMask;
	private int currentPassMipmapMask;
	// -1 before buildFinish
	private int anyPassMipmapMask = -1;

	private void markColorMipStale(final Target t, final int tex) {
		if (t == null || tex == 0 || !t.mipmap || !filterable(t)) {
			return;
		}
		int bit = 1 << t.index;
		if (tex == t.main) {
			this.staleColorMainMask |= bit;
		} else if (tex == t.alt) {
			this.staleColorAltMask |= bit;
		}
	}

	private boolean consumeColorMipStale(final Target t, final int tex) {
		if (t == null || tex == 0) {
			return false;
		}
		int bit = 1 << t.index;
		if (tex == t.main) {
			if ((this.staleColorMainMask & bit) != 0) {
				this.staleColorMainMask &= ~bit;
				return true;
			}
		} else if (tex == t.alt) {
			if ((this.staleColorAltMask & bit) != 0) {
				this.staleColorAltMask &= ~bit;
				return true;
			}
		}
		return false;
	}

	private void markShadowColorMipStale(final int idx) {
		if (idx >= 0 && idx < ShaderPack.MAX_SHADOW_COLOR_TARGETS) {
			this.staleShadowColorMask |= 1 << idx;
		}
	}

	private boolean consumeShadowColorMipStale(final int idx) {
		if (idx < 0 || idx >= ShaderPack.MAX_SHADOW_COLOR_TARGETS) {
			return false;
		}
		int bit = 1 << idx;
		if ((this.staleShadowColorMask & bit) != 0) {
			this.staleShadowColorMask &= ~bit;
			return true;
		}
		return false;
	}

	private void clearStaleMips() {
		this.staleColorMainMask = 0;
		this.staleColorAltMask = 0;
		this.staleShadowColorMask = 0;
	}

	private int vao;
	private int vbo;
	private int dummySectionTableUbo;
	private int clearFbo;
	private final List<ClearBatch> clearBatches = new ArrayList<>();
	private int samplerLinear;
	private int samplerNearest;
	private int samplerRepeat;
	private int samplerRepeatNearest;
	private int samplerMip;
	private int samplerNearestMip;
	private int samplerShadowLinear;
	private int samplerShadowNearest;
	private int samplerAtlas;
	private int width = -1;
	private int height = -1;
	private int resizeGen;
	private static final int[][] EMPTY_SAMPLERS = new int[0][];
	private static int glStateShadowEpoch;
	private int shadowEpoch = -1;
	private final int[] shadowTexByUnit = new int[32];
	private final int[] shadowSampByUnit = new int[32];
	private int shadowActiveUnit = -1;
	private boolean terrainConstAttribsValid;

	private void invalidateGlShadow() {
		this.shadowEpoch = glStateShadowEpoch;
		Arrays.fill(this.shadowTexByUnit, -1);
		Arrays.fill(this.shadowSampByUnit, -1);
		this.shadowActiveUnit = -1;
		this.terrainConstAttribsValid = false;
	}

	private void syncGlShadow() {
		if (this.shadowEpoch != glStateShadowEpoch) {
			this.invalidateGlShadow();
		}
	}

	private final boolean[] flipped = new boolean[ShaderPack.MAX_COLOR_TARGETS];
	private final ShaderPack.StageWrites stageWrites = new ShaderPack.StageWrites();
	private final int[] scratchColors = new int[8];
	private final int[] scratchInvalidate = new int[8];
	public final List<String> log = new ArrayList<>();
	private boolean broken;
	private int sceneTarget;
	public static int debugPasses = -1;
	public static int debugShow = -1;
	private int copySource;

	private Map<String, CachedPassSource> cachedPassSources;

	@Override
	public void setCustomShadowResolution(final boolean custom) {
		this.customShadowResolution = custom;
	}

	@Override
	public List<String> log() {
		return this.log;
	}

	@Override
	public void setCachedPassSources(final Map<String, CachedPassSource> sources) {
		this.cachedPassSources = sources;
	}

	@Override
	public Map<String, CachedPassSource> exportFinalPassSources() {
		Map<String, CachedPassSource> out = new LinkedHashMap<>();
		for (Pass p : this.passes) {
			if (p != null && p.vertexSource != null && p.fragmentSource != null) {
				out.put("P:" + p.postOrderIndex + ":" + p.name,
					new CachedPassSource(p.vertexSource, p.fragmentSource, p.hasCustomAlphaTest, p.marksScene));
			}
		}
		for (WorldProgramGroup g : this.buildWorldGroups) {
			if (g.terrainPass != null && g.terrainPass.vertexSource != null && g.terrainPass.fragmentSource != null) {
				out.put("W:" + g.source.name,
					new CachedPassSource(g.terrainPass.vertexSource, g.terrainPass.fragmentSource,
						g.terrainPass.hasCustomAlphaTest, g.terrainPass.marksScene));
				Pass dp = g.terrainPass.depthOnly;
				if (dp != null && dp.vertexSource != null && dp.fragmentSource != null) {
					out.put("D:" + g.source.name,
						new CachedPassSource(dp.vertexSource, dp.fragmentSource, dp.hasCustomAlphaTest, dp.marksScene));
				}
			}
			for (Map.Entry<String, Pass> ve : g.variants.entrySet()) {
				Pass vp = ve.getValue();
				if (vp != null && vp.vertexSource != null && vp.fragmentSource != null) {
					out.put("E:" + g.source.name + ":" + ve.getKey(),
						new CachedPassSource(vp.vertexSource, vp.fragmentSource, vp.hasCustomAlphaTest, vp.marksScene));
				}
			}
		}
		return out;
	}

	private static final long WARMUP_FENCE_TIMEOUT_MS = 20000L;
	private static final int WARMUP_SIZE = 4;
	private final List<Pass> warmupQueue = new ArrayList<>();
	private int warmupIndex;
	private int warmupFence;
	private long warmupFenceStartMs;
	private long warmupStartMs;
	private int warmupTimeouts;
	private int warmupErrors;
	private String warmupPendingPassName;
	private int warmupFbo;
	private int warmupUbo;
	private int warmupEntityUbo;
	private int warmupTerrainVao;
	private int warmupEntityVao;
	private int warmupFloatVao;
	private int warmupWorldVbo;
	private int warmupEntityVbo;
	private int warmupMainColor;
	private int warmupDepthTex;
	private int warmupShadowDepthTex;
	private int warmupRgbaReadTex;
	private int warmupFloatReadTex;
	private int warmupIntTex;
	private int warmupUintTex;
	private final int[] warmupColorTex = new int[ShaderPack.MAX_COLOR_TARGETS];
	private final int[] warmupShadowColorTex = new int[ShaderPack.MAX_SHADOW_COLOR_TARGETS];
	private final boolean[] warmupColorOk = new boolean[ShaderPack.MAX_COLOR_TARGETS];

	public ShaderPackRuntime(final ShaderPack.Directives directives) {
		this.directives = directives;
		this.floatTargets = GlApi.hasColorBufferFloat();
		this.shadowDist = Math.max(16.0F, directives.constFloat("shadowDistance", 160.0F));
		this.clearCustomFlags();
	}

	public boolean floatTargets() {
		return this.floatTargets;
	}

	private static final String PREP_VS = "#version 300 es\nlayout(location = 0) in vec3 iris_Position;\nout vec2 uv;\n"
		+ "void main() { uv = iris_Position.xy; gl_Position = vec4(iris_Position.xy * 2.0 - 1.0, 0.0, 1.0); }\n";
	// Converts reversed depth (near = 1) to standard depth (near = 0) while preserving scene alpha;
	// iris_DirectScene == 2 is depth-only (color mask off) and skips sampling iris_SceneColor.
	private static final String PREP_FS = "#version 300 es\nprecision highp float;\nuniform sampler2D iris_SceneColor;\n"
		+ "uniform highp sampler2D iris_SceneDepth;\nin vec2 uv;\nlayout(location = 0) out vec4 color;\n"
		+ "uniform int iris_KeepSky;\nuniform int iris_DirectScene;\n"
		+ "void main() { float d = texture(iris_SceneDepth, uv).r;\n"
		+ "  if (iris_DirectScene == 2) { gl_FragDepth = 1.0 - d; color = vec4(0.0); return; }\n"
		+ "  if (iris_KeepSky == 1 && d == 0.0) { discard; }\n"
		+ "  vec4 c = texture(iris_SceneColor, uv); if (iris_DirectScene == 1 && c.a == 0.0) { discard; }\n"
		+ "  color = c; gl_FragDepth = 1.0 - d; }\n";
	private static final String COPY_FS = "#version 300 es\nprecision highp float;\nuniform sampler2D colortex0;\nin vec2 uv;\n"
		+ "layout(location = 0) out vec4 color;\nvoid main() { color = texture(colortex0, uv); }\n";

	private int compileAfterError(final int type, String source, final String what, String errors) {
		for (int round = 0; round < 10; round++) {
			String fixed = GlslFixer.fix(source, errors);
			if (fixed == null) {
				this.log.add(what + ": " + firstLines(errors, 3));
				return 0;
			}
			source = fixed;
			int shader = GlApi.glCreateShader(type);
			GlApi.glShaderSourceRaw(shader, source);
			GlApi.glCompileShader(shader);
			if (GlApi.glGetShaderi(shader, COMPILE_STATUS) != 0) {
				this.lastSource = source;
				return shader;
			}
			errors = GlApi.glGetShaderInfoLog(shader);
			GlApi.glDeleteShader(shader);
		}
		this.log.add(what + ": still failing after 10 fix-up rounds");
		return 0;
	}

	private static String firstLines(final String s, final int n) {
		String[] lines = s.trim().split("\n");
		StringBuilder b = new StringBuilder();
		for (int i = 0; i < Math.min(n, lines.length); i++) {
			b.append(i > 0 ? " | " : "").append(lines[i].trim());
		}
		return b.toString();
	}

	private String lastSource;
	private String lastVertexSource;
	private String lastFragmentSource;
	private int lastVsShader;
	private int lastFsShader;
	private boolean linkingEntity;
	private int[] entityLocations;
	private int lastUnboundColorLoc = -1;
	private int lastUnboundNormalLoc = -1;
	private int lastUv2iLoc = -1;

	private static boolean isWorldProgramName(final String name) {
		return name.startsWith("gbuffers_") || name.startsWith("shadow");
	}

	private void bindProgramAttributes(final int p, final String what, final boolean entity, final int[] locations) {
		this.lastUnboundColorLoc = -1;
		this.lastUnboundNormalLoc = -1;
		this.lastUv2iLoc = -1;
		if (entity && locations != null) {
			// Bind present attributes to vanilla's SPIR-V locations; bind missing (-1) attributes to
			// unused HIGH slots (15, 14, ...) so the linker NEVER auto-assigns them to VAO slots 0..3.
			String[] names = {"iris_Position", "iris_Color", "iris_UV0", "iris_UV2i", "iris_Normal"};
			boolean[] used = new boolean[16];
			for (int loc : locations) {
				if (loc >= 0 && loc < 16) {
					used[loc] = true;
				}
			}
			int nextHigh = 15;
			for (int i = 0; i < names.length; i++) {
				int loc = locations[i];
				if (loc >= 0 && loc < 16) {
					GlApi.glBindAttribLocation(p, loc, names[i]);
					if (i == 3) {
						this.lastUv2iLoc = loc;
					}
				} else {
					while (nextHigh >= 0 && used[nextHigh]) {
						nextHigh--;
					}
					if (nextHigh >= 0) {
						used[nextHigh] = true;
						GlApi.glBindAttribLocation(p, nextHigh, names[i]);
						if (i == 1) {
							this.lastUnboundColorLoc = nextHigh;
						} else if (i == 3) {
							this.lastUv2iLoc = nextHigh;
						} else if (i == 4) {
							this.lastUnboundNormalLoc = nextHigh;
						}
						nextHigh--;
					}
				}
			}
			while (nextHigh >= 0 && used[nextHigh]) {
				nextHigh--;
			}
			if (nextHigh >= 0) {
				GlApi.glBindAttribLocation(p, nextHigh, "mc_midTexCoord");
			}
		} else if (isWorldProgramName(what)) {
			// Vanilla BLOCK vertex format: Position 0, Color 1, UV0 2, UV2 (ivec2) 3; constant generic attribs 4..7
			GlApi.glBindAttribLocation(p, 0, "iris_Position");
			GlApi.glBindAttribLocation(p, 1, "iris_Color");
			GlApi.glBindAttribLocation(p, 2, "iris_UV0");
			GlApi.glBindAttribLocation(p, 3, "iris_UV2i");
			GlApi.glBindAttribLocation(p, 4, "iris_Normal");
			GlApi.glBindAttribLocation(p, 5, "mc_Entity");
			GlApi.glBindAttribLocation(p, 6, "mc_midTexCoord");
			GlApi.glBindAttribLocation(p, 7, "at_tangent");
			this.lastUv2iLoc = 3;
		} else {
			GlApi.glBindAttribLocation(p, 0, "iris_Position");
			GlApi.glBindAttribLocation(p, 1, "iris_UV0");
			GlApi.glBindAttribLocation(p, 2, "iris_Color");
			GlApi.glBindAttribLocation(p, 3, "iris_Normal");
			GlApi.glBindAttribLocation(p, 4, "iris_UV2");
		}
	}

	private int startLink(final String vs, final String fs, final String what) {
		// Defer synchronous glGetShaderi(COMPILE_STATUS) until finishPass() so KHR_parallel_shader_compile
		// compiles VS & FS concurrently on ANGLE background threads without main-thread stalls.
		int v = GlApi.glCreateShader(VERTEX_SHADER);
		GlApi.glShaderSourceRaw(v, vs);
		GlApi.glCompileShader(v);
		int f = GlApi.glCreateShader(FRAGMENT_SHADER);
		GlApi.glShaderSourceRaw(f, fs);
		GlApi.glCompileShader(f);
		this.lastVertexSource = vs;
		this.lastFragmentSource = fs;
		this.lastVsShader = v;
		this.lastFsShader = f;
		int p = GlApi.glCreateProgram();
		GlApi.glAttachShader(p, v);
		GlApi.glAttachShader(p, f);
		this.bindProgramAttributes(p, what, this.linkingEntity, this.entityLocations);
		GlApi.glLinkProgram(p);
		return p;
	}

	private static final class Pending {
		String name;
		int program;
		int vsShader;
		boolean repaired;
		boolean repairFailed;
		int fsShader;
		boolean linkingEntity;
		int[] entityLocations;
		int[] drawBuffers;
		String vertexSource;
		String fragmentSource;
		PackPrograms.Program source;
		boolean isWorldPass;
		boolean marksScene;
		boolean hasCustomAlphaTest;
		boolean isDepthOnly;
		int postOrderIndex = -1;
		int unboundColorLoc = -1;
		int unboundNormalLoc = -1;
		int uv2iLoc = -1;
	}

	private PackPrograms buildPrograms;
	private boolean buildTerrainValid;
	private final List<Runnable> buildSteps = new ArrayList<>();
	private int buildNext;
	private final List<Pending> pendingPasses = new ArrayList<>();
	private final List<WorldProgramGroup> buildWorldGroups = new ArrayList<>();

	private List<Pending> pendings() {
		List<Pending> all = new ArrayList<>(this.pendingPasses);
		for (WorldProgramGroup g : this.buildWorldGroups) {
			if (g.pendingTerrain != null) {
				all.add(g.pendingTerrain);
			}
			if (g.pendingDepthOnly != null) {
				all.add(g.pendingDepthOnly);
			}
			all.addAll(g.pendingVariants.values());
		}
		return all;
	}

	public int buildStepsDone() {
		return this.buildNext;
	}

	public int buildStepsTotal() {
		return this.buildSteps.size();
	}

	public int linksStarted() {
		return this.pendings().size();
	}

	public int linksDone() {
		int done = 0;
		for (Pending p : this.pendings()) {
			// A program whose repair failed was deleted: there is nothing left to poll.
			if (p.repairFailed || p.program == 0 || GlApi.glProgramDone(p.program)) {
				done++;
			}
		}
		return done;
	}

	public boolean buildStep() {
		if (this.buildNext >= this.buildSteps.size()) {
			return false;
		}
		this.buildSteps.get(this.buildNext++).run();
		return this.buildNext < this.buildSteps.size();
	}

	public boolean buildBegin(final PackPrograms programs, final Map<String, byte[]> customTextureImages, final ImageDecoder decoder) {
		return this.buildBegin(programs, customTextureImages, null, decoder);
	}

	private static final Set<String> SUPPORTED_WORLD_ROLES = new HashSet<>(Arrays.asList(
		"gbuffers_terrain", "gbuffers_terrain_solid", "gbuffers_terrain_cutout", "gbuffers_water",
		"shadow", "shadow_solid", "shadow_cutout",
		"gbuffers_entities", "gbuffers_entities_translucent", "gbuffers_entities_glowing",
		"gbuffers_spidereyes", "gbuffers_armor_glint", "gbuffers_block", "gbuffers_beaconbeam",
		"gbuffers_particles", "gbuffers_weather", "gbuffers_clouds",
		"gbuffers_skybasic", "gbuffers_skytextured"
	));

	@Override
	public boolean buildBegin(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags) {
		return this.buildBegin(programs, customTextureImages, customTextureFlags, ShaderPacks::uploadPng);
	}

	@Override
	public boolean buildBeginStreaming(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags) {
		return this.buildBeginStreaming(programs, customTextureImages, customTextureFlags, ShaderPacks::uploadPng);
	}

	public boolean buildBeginStreaming(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags, final ImageDecoder decoder) {
		return this.initSharedResources(programs, customTextureImages, customTextureFlags, decoder);
	}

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
			if (g == null || g.submitted) {
				return;
			}
			if (g.terrainLayout) {
				g.submitted = true;
				this.submitTerrainGroup(g);
			} else if (entry.worldRole.equals("gbuffers_entities")
				|| (this.buildPrograms != null && g.source == this.buildPrograms.entities)) {
				// Pre-link only the primary entity layout; secondary layouts link lazily on demand
				g.submitted = true;
				this.submitPrimaryEntityLayout(g);
			}
			return;
		}
		PackPrograms.Program p = entry.program;
		if (!p.errors.isEmpty()) {
			this.log.add(p.name + ": " + p.errors.get(0));
			return;
		}
		Pending pd = this.startPostPass(p);
		if (pd != null) {
			pd.postOrderIndex = p.postOrderIndex;
			this.pendingPasses.add(pd);
		}
	}

	private Pending startPostPass(final PackPrograms.Program p) {
		CachedPassSource cached = this.cachedPassSources == null ? null
			: this.cachedPassSources.get("P:" + p.postOrderIndex + ":" + p.name);
		if (cached != null && cached.vertex != null && cached.fragment != null) {
			return this.startCachedPass(p.name, cached, p.drawBuffers, p);
		}
		return this.startPass(p.name, p.vertex, p.fragment, p.drawBuffers, p.outputs, p.outputTypes, p);
	}

	private void submitTerrainGroup(final WorldProgramGroup g) {
		int[] db = g.isShadow ? shadowProgramDrawBuffers(g.source) : g.source.drawBuffers;
		CachedPassSource cached = this.cachedPassSources == null ? null
			: this.cachedPassSources.get("W:" + g.source.name);
		Pending pd;
		if (cached != null && cached.vertex != null && cached.fragment != null && cached.marksScene == g.marksScene) {
			pd = this.startCachedPass(g.source.name, cached, db, g.source);
		} else {
			boolean applyAlpha = g.isShadow || !g.source.name.equals("gbuffers_water") || g.source.alphaTest != null;
			this.alphaTestNext = applyAlpha;
			this.alphaTestDirectiveNext = g.source.alphaTest;
			pd = this.startPass(g.source.name, g.source.vertex, g.fragment, db,
				g.source.outputs, g.source.outputTypes, g.source);
		}
		if (pd != null) {
			pd.isWorldPass = true;
			pd.marksScene = g.marksScene;
			g.pendingTerrain = pd;
			if (this.wantsDepthPrepass(g)) {
				g.pendingDepthOnly = this.startDepthOnlyVariant(g, pd);
			}
		} else {
			this.log.add("world program " + g.source.name + " failed");
		}
	}

	private void submitPrimaryEntityLayout(final WorldProgramGroup g) {
		int[] layout = defaultEntityLayout();
		String key = Arrays.toString(layout);
		if (g.pendingVariants.containsKey(key) || g.variants.containsKey(key)) {
			return;
		}
		try {
			Pending pd = this.startEntityVariant(g, layout);
			if (pd != null) {
				g.pendingVariants.put(key, pd);
			}
		} catch (RuntimeException e) {
			this.log.add(g.source.name + " layout " + key + " failed: " + e);
		}
	}

	public void submitRemainingPrelinkLayouts() {
		if (!this.buildTerrainValid) {
			return;
		}
		WorldProgramGroup entitiesGroup = this.worldGroupsByName.get("gbuffers_entities");
		if (entitiesGroup != null && !entitiesGroup.terrainLayout) {
			entitiesGroup.submitted = true;
			this.submitPrimaryEntityLayout(entitiesGroup);
		}
	}

	private boolean initSharedResources(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags, final ImageDecoder decoder) {
		this.buildPrograms = programs;
		this.cloudsSetting = programs != null && programs.directives != null ? programs.directives.clouds : null;
		this.cloudsDisabled = programs != null && programs.cloudsDisabled;
		this.maxDrawBuffers = Math.min(8, Math.max(4, GlApi.glGetInteger(34852))); // GL_MAX_DRAW_BUFFERS
		maxTexUnits = Math.min(32, Math.max(16, GlApi.glGetInteger(34930))); // GL_MAX_TEXTURE_IMAGE_UNITS
		try {
			GlApi.glDisablei(BLEND, 1);
			this.hasIndexedBlend = true;
		} catch (UnsupportedOperationException e) {
			this.hasIndexedBlend = false;
		}

		this.vao = GlApi.glGenVertexArrays();
		this.vbo = GlApi.glGenBuffers();
		GlStateManager._glBindVertexArray(this.vao);
		GlApi.glBindBuffer(ARRAY_BUFFER, this.vbo);
		GlApi.glBufferData(ARRAY_BUFFER, new float[] {0, 0, 0, 1, 0, 0, 1, 1, 0, 0, 0, 0, 1, 1, 0, 0, 1, 0}, STATIC_DRAW);
		GlApi.glEnableVertexAttribArray(0);
		GlApi.glVertexAttribPointer(0, 3, FLOAT, false, 12, 0L);
		GlApi.glEnableVertexAttribArray(1);
		GlApi.glVertexAttribPointer(1, 2, FLOAT, false, 12, 0L);
		GlStateManager._glBindVertexArray(0);
		this.clearFbo = GlApi.glGenFramebuffers();

		// Pre-bind a valid 16 KB Web263SectionTable UBO so warmup and single-draws before first multi-draw always pass WebGL2 validation
		if (GlApi.terrainMultiDrawAvailable()) {
			this.dummySectionTableUbo = GlApi.glGenBuffers();
			GlApi.glBindBuffer(UNIFORM_BUFFER, this.dummySectionTableUbo);
			GlApi.glBufferData(UNIFORM_BUFFER, 1024L * 16L, STATIC_DRAW);
			GlApi.glBindBuffer(UNIFORM_BUFFER, 0);
			GlApi.glBindBufferRange(UNIFORM_BUFFER, GlApi.sectionTableBinding(), this.dummySectionTableUbo, 0L, 1024L * 16L);
		}

		this.samplerLinear = sampler(LINEAR, LINEAR, CLAMP_TO_EDGE, false);
		this.samplerNearest = sampler(NEAREST, NEAREST, CLAMP_TO_EDGE, false);
		this.samplerRepeat = sampler(LINEAR, LINEAR, REPEAT, false);
		this.samplerRepeatNearest = sampler(NEAREST, NEAREST, REPEAT, false);
		this.samplerMip = sampler(LINEAR_MIPMAP_LINEAR, LINEAR, CLAMP_TO_EDGE, false);
		this.samplerNearestMip = sampler(NEAREST_MIPMAP_NEAREST, NEAREST, CLAMP_TO_EDGE, false);
		this.samplerShadowLinear = sampler(LINEAR, LINEAR, CLAMP_TO_EDGE, true);
		this.samplerShadowNearest = sampler(NEAREST, NEAREST, CLAMP_TO_EDGE, true);
		this.samplerAtlas = sampler(NEAREST_MIPMAP_LINEAR, NEAREST, CLAMP_TO_EDGE, false);

		this.whiteTex = solid(new byte[] {-1, -1, -1, -1});
		this.blackTex = solid(new byte[] {0, 0, 0, 0});
		this.flatNormalTex = solid(new byte[] {(byte) 128, (byte) 128, (byte) 255, (byte) 255});
		this.noiseTex = this.noiseTexture(customTextureImages, customTextureFlags, decoder);
		this.farDepthTex = depthTexture(1, 1);
		this.clearDepth(this.farDepthTex);
		this.shadowTex = this.farDepthTex;

		for (Map.Entry<String, byte[]> e : customTextureImages.entrySet()) {
			if (e.getKey().equals("noisetex")) {
				continue;
			}
			int flags = customTextureFlags != null ? customTextureFlags.getOrDefault(e.getKey(), CUSTOM_FLAG_BLUR) : CUSTOM_FLAG_BLUR;
			int tex = decoder == null ? 0 : decoder.upload(e.getValue(), flags);
			if (tex != 0) {
				this.customBySampler.put(e.getKey(), tex);
				this.putCustomFlags(tex, flags);
				this.customTextures.add(tex);
			}
		}

		this.sceneTarget = programs.sceneTarget;
		Target st = this.target(this.sceneTarget);
		this.target(0);
		this.prep = this.pass("shaderpack_prep", PREP_VS, PREP_FS, new int[] {0});
		this.copy = this.pass("shaderpack_copy", PREP_VS, COPY_FS, new int[] {0});
		if (this.prep == null || this.copy == null) {
			this.log.add("internal programs failed to build");
			return false;
		}

		// block.properties ids per mesher table index (ShaderBlockIds), 3 bytes each, 256 per row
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
		this.blockIdTex = rgbaTexture(256, rows, idBytes);

		// Determine HDR / 16-bit directScene mode BEFORE compiling world programs so all of them get markScene
		this.packedSceneTarget = fixedPointRange(this.directives.formats[this.sceneTarget]) != null;
		boolean terrainValid = programs.terrain != null && programs.terrain.errors.isEmpty() && programs.terrain.drawBuffers != null;
		this.buildTerrainValid = terrainValid;
		this.directScene = this.floatTargets && terrainValid
			&& (st.format.isHighPrecision() || this.packedSceneTarget)
			&& containsTarget(programs.terrain.drawBuffers, this.sceneTarget)
			&& programs.terrain.drawBuffers.length < this.maxDrawBuffers;

		this.buildSteps.clear();
		this.buildNext = 0;
		this.buildWorldGroups.clear();
		this.worldGroupsByProgram.clear();
		this.worldGroupsByName.clear();
		return true;
	}

	public boolean buildBegin(final PackPrograms programs, final Map<String, byte[]> customTextureImages,
		final Map<String, Integer> customTextureFlags, final ImageDecoder decoder) {
		if (!this.initSharedResources(programs, customTextureImages, customTextureFlags, decoder)) {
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
			if (g.terrainLayout) {
				this.buildSteps.add(() -> {
					g.submitted = true;
					this.submitTerrainGroup(g);
				});
			}
		}
		if (this.buildTerrainValid) {
			Map<WorldProgramGroup, Map<String, int[]>> prelinkLayouts = this.collectPrelinkLayouts();
			for (Map.Entry<WorldProgramGroup, Map<String, int[]>> ge : prelinkLayouts.entrySet()) {
				final WorldProgramGroup g = ge.getKey();
				for (Map.Entry<String, int[]> le : ge.getValue().entrySet()) {
					final String key = le.getKey();
					final int[] layout = le.getValue();
					this.buildSteps.add(() -> {
						g.submitted = true;
						if (g.pendingVariants.containsKey(key) || g.variants.containsKey(key)) {
							return;
						}
						try {
							Pending pd = this.startEntityVariant(g, layout);
							if (pd != null) {
								g.pendingVariants.put(key, pd);
							}
						} catch (RuntimeException e) {
							this.log.add(g.source.name + " layout " + key + " failed: " + e);
						}
					});
				}
			}
		}

		for (PackPrograms.Program p : programs.programs) {
			this.buildSteps.add(() -> {
				if (!p.errors.isEmpty()) {
					this.log.add(p.name + ": " + p.errors.get(0));
					return;
				}
				Pending pd = this.startPostPass(p);
				if (pd != null) {
					pd.postOrderIndex = p.postOrderIndex;
					this.pendingPasses.add(pd);
				}
			});
		}
		return true;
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
			&& prog.drawBuffers.length < this.maxDrawBuffers) {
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

	private static int[] shadowProgramDrawBuffers(final PackPrograms.Program prog) {
		if (prog.outputs == null || prog.outputs.isEmpty() || prog.drawBuffers == null) {
			return new int[0];
		}
		return prog.drawBuffers;
	}

	private Map<WorldProgramGroup, Map<String, int[]>> collectPrelinkLayouts() {
		Map<WorldProgramGroup, Map<String, int[]>> out = new IdentityHashMap<>();
		WorldProgramGroup entitiesGroup = this.worldGroupsByName.get("gbuffers_entities");
		if (entitiesGroup != null && !entitiesGroup.terrainLayout) {
			int[] def = defaultEntityLayout();
			Map<String, int[]> map = new LinkedHashMap<>(2);
			map.put(Arrays.toString(def), def);
			out.put(entitiesGroup, map);
		}
		return out;
	}

	private static int[] defaultEntityLayout() {
		try {
			com.mojang.blaze3d.pipeline.RenderPipeline entitySolid = net.minecraft.client.renderer.pipeline.RenderPipelines.entity(
				new net.minecraft.client.renderer.pipeline.RenderPipelines.EntityParameters(
					net.minecraft.client.renderer.pipeline.variant.EntityRenderPipelineVariant.SOLID, null));
			Object compiled = com.mojang.blaze3d.systems.RenderSystem.getCompiledPipelineNullable(
				entitySolid, net.minecraft.client.renderer.RenderPassLayouts.COLOR_DEPTH.subpass(0));
			if (compiled instanceof com.mojang.renderpearl.frontend.FrontendRenderPipeline f) {
				return pipelineLayout(f.backendRenderPipeline(), entitySolid);
			}
		} catch (RuntimeException ignored) {
		}
		return new int[] {0, 1, 2, 4, 5};
	}

	private WorldProgramGroup resolveWorldGroup(final String key) {
		WorldProgramGroup g = this.worldGroupsByName.get(key);
		if (g != null) {
			return g;
		}
		if (key.equals("gbuffers_entities_translucent") || key.equals("gbuffers_spidereyes")
			|| key.equals("gbuffers_armor_glint") || key.equals("gbuffers_block")
			|| key.equals("gbuffers_beaconbeam") || key.equals("gbuffers_entities_glowing")
			|| key.equals("gbuffers_clouds")) {
			return this.worldGroupsByName.get("gbuffers_entities");
		}
		return null;
	}

	private static String classifyWorldPipelineProgram(final com.mojang.blaze3d.pipeline.RenderPipeline rp) {
		net.minecraft.resources.Identifier vs = rp.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.VERTEX);
		if (vs == null) {
			return null;
		}
		String vsPath = vs.getPath();
		String loc = rp.getLocation().getPath();
		if (loc.contains("gui") || loc.contains("oit_") || loc.contains("debug")) {
			return null;
		}
		switch (vsPath) {
			case "core/entity":
				if (loc.contains("eyes")) {
					return "gbuffers_spidereyes";
				}
				if (loc.contains("translucent") || loc.contains("breeze_wind") || loc.contains("banner_pattern") || loc.contains("energy_swirl")) {
					return "gbuffers_entities_translucent";
				}
				return "gbuffers_entities";
			case "core/item":
				if (loc.contains("translucent")) {
					return "gbuffers_entities_translucent";
				}
				return "gbuffers_entities";
			case "core/block":
				return "gbuffers_block";
			case "core/rendertype_beacon_beam":
				return "gbuffers_beaconbeam";
			case "core/glint":
				return "gbuffers_armor_glint";
			case "core/particle":
				return loc.contains("weather") ? "gbuffers_weather" : "gbuffers_particles";
			case "core/sky":
			case "core/stars":
				return "gbuffers_skybasic";
			case "core/position_color":
				return loc.contains("sunrise_sunset") ? "gbuffers_skybasic" : null;
			case "core/position_tex_color":
				return loc.contains("end_sky") ? "gbuffers_skytextured" : null;
			case "core/position_tex":
				return loc.contains("celestial") ? "gbuffers_skytextured" : null;
			case "core/clouds":
				return "gbuffers_clouds";
			default:
				return null;
		}
	}

	private static int classifyRenderStage(final String loc, final String vsPath) {
		switch (vsPath) {
			case "core/block":
			case "core/rendertype_beacon_beam":
				return ShaderUniforms.STAGE_BLOCK_ENTITIES;
			case "core/particle":
				return loc.contains("weather") ? ShaderUniforms.STAGE_RAIN_SNOW : ShaderUniforms.STAGE_PARTICLES;
			case "core/sky":
				return ShaderUniforms.STAGE_SKY;
			case "core/stars":
				return ShaderUniforms.STAGE_STARS;
			case "core/position_color":
				return ShaderUniforms.STAGE_SUNSET;
			case "core/position_tex":
			case "core/position_tex_color":
				return ShaderUniforms.STAGE_SKY;
			case "core/clouds":
				return ShaderUniforms.STAGE_CLOUDS;
			default:
				return ShaderUniforms.STAGE_ENTITIES;
		}
	}

	private static boolean usesDynTextureMatrix(final com.mojang.blaze3d.pipeline.RenderPipeline rp,
		final String vsPath, final String loc) {
		if ("core/glint".equals(vsPath)) {
			return true;
		}
		if (rp != null && rp.getShaderDefines() != null && rp.getShaderDefines().flags().contains("APPLY_TEXTURE_MATRIX")) {
			return true;
		}
		return loc.contains("breeze_wind") || loc.contains("energy_swirl");
	}

	private static float classifyAlphaTestRef(final String loc, final String vsPath) {
		if (loc.contains("solid") || loc.contains("eyes") || loc.contains("beacon_beam")
			|| vsPath.equals("core/sky") || vsPath.equals("core/stars") || vsPath.equals("core/position_color")
			|| vsPath.equals("core/position_tex") || vsPath.equals("core/position_tex_color")) {
			return 0.0F;
		}
		return 0.1F;
	}

	public boolean buildFinish() {
		PackPrograms programs = this.buildPrograms;
		this.buildPrograms = null;

		for (WorldProgramGroup g : this.buildWorldGroups) {
			if (g.pendingTerrain != null) {
				Pending pd = g.pendingTerrain;
				g.pendingTerrain = null;
				String submittedVertex = pd.vertexSource;
				String submittedFragment = pd.fragmentSource;
				g.terrainPass = this.finishPass(pd);
				if (g.terrainPass != null && g.isShadow) {
					remapShadowUniforms(g.terrainPass);
				}
				if (g.pendingDepthOnly != null) {
					Pass main = g.terrainPass;
					boolean fixed = main != null
						&& !(submittedVertex.equals(main.vertexSource) && submittedFragment.equals(main.fragmentSource));
					Pending dp = g.pendingDepthOnly;
					g.pendingDepthOnly = null;
					Pass depthOnly = this.finishDepthOnlyVariant(dp, main, fixed);
					if (main != null) {
						main.depthOnly = depthOnly;
						if (depthOnly != null) {
							this.log.add("world program " + main.name + ": depth pre-pass for opaque terrain ("
								+ main.fragmentSource.length() + " chars of fragment shader)");
						}
					}
				}
			}
			for (Map.Entry<String, Pending> ve : g.pendingVariants.entrySet()) {
				Pass vp = this.finishPass(ve.getValue());
				g.variants.put(ve.getKey(), vp);
				if (vp != null) {
					this.log.add(g.source.name + " linked for attribute layout " + ve.getKey());
				}
			}
			g.pendingVariants.clear();
		}

		WorldProgramGroup terrainGroup = this.worldGroupsByName.get("gbuffers_terrain");
		this.terrainPass = terrainGroup != null ? terrainGroup.terrainPass : null;
		WorldProgramGroup solidGroup = this.worldGroupsByName.get("gbuffers_terrain_solid");
		this.terrainSolidPass = solidGroup != null && solidGroup.terrainPass != null ? solidGroup.terrainPass : this.terrainPass;
		WorldProgramGroup cutoutGroup = this.worldGroupsByName.get("gbuffers_terrain_cutout");
		this.terrainCutoutPass = cutoutGroup != null && cutoutGroup.terrainPass != null ? cutoutGroup.terrainPass : this.terrainPass;
		WorldProgramGroup waterGroup = this.worldGroupsByName.get("gbuffers_water");
		this.waterPass = waterGroup != null ? waterGroup.terrainPass : null;
		WorldProgramGroup shadowGroup = this.worldGroupsByName.get("shadow");
		this.shadowPass = this.terrainPass != null && shadowGroup != null ? shadowGroup.terrainPass : null;
		WorldProgramGroup shadowSolidGroup = this.worldGroupsByName.get("shadow_solid");
		this.shadowSolidPass = this.shadowPass != null && shadowSolidGroup != null && shadowSolidGroup.terrainPass != null
			? shadowSolidGroup.terrainPass : this.shadowPass;
		WorldProgramGroup shadowCutoutGroup = this.worldGroupsByName.get("shadow_cutout");
		this.shadowCutoutPass = this.shadowPass != null && shadowCutoutGroup != null && shadowCutoutGroup.terrainPass != null
			? shadowCutoutGroup.terrainPass : this.shadowPass;

		if (this.terrainPass != null) {
			if (this.directScene) {
				this.log.add("scene buffer colortex" + this.sceneTarget + " is "
					+ this.target(this.sceneTarget).format.name + ": world programs write it directly (HDR/precision preserved)");
			}
			this.log.add("world program " + this.terrainPass.name + " draws terrain into " + Arrays.toString(this.terrainPass.drawBuffers));
		}
		if (this.hoistLod0 + this.hoistHoisted + this.hoistKept > 0) {
			this.log.add("lookups inside branches: " + this.hoistLod0 + " given level 0, " + this.hoistHoisted
				+ " given gradients taken before the branch, " + this.hoistKept + " left as written");
		}

		this.pendingPasses.sort((a, b) -> Integer.compare(a.postOrderIndex, b.postOrderIndex));
		int built = 0;
		for (Pending pd : this.pendingPasses) {
			Pass pass = this.finishPass(pd);
			if (pass == null) {
				continue;
			}
			PackPrograms.Program p = pd.source;
			pass.isFinal = p.name.equals("final");
			for (Map.Entry<Integer, Boolean> fe : p.flips.entrySet()) {
				int fidx = fe.getKey();
				if (fidx >= 0 && fidx < ShaderPack.MAX_COLOR_TARGETS) {
					int bit = 1 << fidx;
					pass.flipMask |= bit;
					if (Boolean.TRUE.equals(fe.getValue())) {
						pass.flipValue |= bit;
					}
				}
			}
			pass.scaleX = p.scaleX > 0.0F && p.scaleX <= 1.0F ? p.scaleX : (p.scale > 0.0F && p.scale <= 1.0F ? p.scale : 1.0F);
			pass.scaleY = p.scaleY > 0.0F && p.scaleY <= 1.0F ? p.scaleY : (p.scale > 0.0F && p.scale <= 1.0F ? p.scale : 1.0F);
			pass.enabledExpr = p.enabledExpr;
			if (p.name.startsWith("prepare")) {
				this.hasPreparePasses = true;
			} else if (p.name.startsWith("deferred")) {
				this.hasDeferredPasses = true;
			}
			this.passes.add(pass);
			built++;
		}
		this.pendingPasses.clear();

		if (this.shadowPass != null) {
			this.setupShadowFramebuffer();
		}

		// WebGL forbids sampling an attached render target; scan linked and lazy translucent passes so sharedAlt stays safe
		Pass translucent = this.waterPass != null ? this.waterPass : this.terrainPass;
		if (translucent != null) {
			this.recordTranslucentReadWrite(translucent);
			for (String tName : new String[] {"gbuffers_entities_translucent", "gbuffers_particles", "gbuffers_weather"}) {
				WorldProgramGroup tg = this.worldGroupsByName.get(tName);
				if (tg != null) {
					if (!tg.variants.isEmpty()) {
						for (Pass vp : tg.variants.values()) {
							if (vp != null) {
								this.recordTranslucentReadWrite(vp);
							}
						}
					} else if (tg.source != null) {
						this.recordTranslucentReadWriteFromSource(tg.source);
					}
				}
			}
			this.sceneRedirect = new Pass();
			this.sceneRedirect.name = "shaderpack_scene";
			this.sceneRedirect.isWorldPass = true;
			this.blitFbo = GlApi.glGenFramebuffers();
		}

		int mipMask = 0;
		for (Pass p : this.passes) {
			mipMask |= p.mipmapMask;
		}
		for (WorldProgramGroup g : this.buildWorldGroups) {
			if (g.source != null) {
				mipMask |= g.source.mipmapMask;
			}
			if (g.terrainPass != null) {
				mipMask |= g.terrainPass.mipmapMask;
			}
			for (Pass vp : g.variants.values()) {
				if (vp != null) {
					mipMask |= vp.mipmapMask;
				}
			}
		}
		this.anyPassMipmapMask = mipMask;

		boolean float32Ok = GlApi.hasFloatBlend() && GlApi.hasFloatLinear();
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t != null) {
				boolean targetWantsMip = this.directives.mipmap[i] && (this.anyPassMipmapMask & (1 << i)) != 0;
				// Refresh Target format before allocation if mipmap usage changed 32F promotion eligibility
				if (t.main == 0) {
					Format wantFmt = format(this.directives.formats[i], this.floatTargets, float32Ok, targetWantsMip);
					if (wantFmt.internal != t.format.internal) {
						t = new Target(i, wantFmt);
						this.targets[i] = t;
					}
				}
				t.mipmap = targetWantsMip && filterable(t);
				t.nearest = this.directives.nearest[i] || !filterable(t);
				Boolean clear = this.directives.clear[i];
				t.clear = clear == null || clear;
				float[] c = this.directives.clearColor[i];
				t.clearColor = c != null ? c.clone() : i == 1 ? new float[] {1, 1, 1, 1} : new float[] {0, 0, 0, 0};
				for (int k = 0; k < 4; k++) {
					t.clearColorInt[k] = (int) t.clearColor[k];
				}
			}
		}
		for (Pass p : this.passes) {
			if (p.hasCustomBlend && p.drawBuffers != null) {
				for (int idx : p.drawBuffers) {
					if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS && this.targets[idx] != null) {
						this.targets[idx].blendedWrite = true;
					}
				}
			}
		}
		this.fullScreenWritten = new boolean[ShaderPack.MAX_COLOR_TARGETS];
		for (Pass p : this.passes) {
			if ("final".equals(p.name) || p.drawBuffers == null || p.drawBuffers.length == 0) {
				continue;
			}
			int sampledMask = 0;
			for (int si = 0, sn = p.samplers.size(); si < sn; si++) {
				int[] smp = p.samplers.get(si);
				if (smp[1] == K_COLOR && smp[2] >= 0 && smp[2] < ShaderPack.MAX_COLOR_TARGETS) {
					sampledMask |= 1 << smp[2];
				}
			}
			boolean partialPass = passHasAnyBlend(p) || p.hasDiscard || p.scaleX < 1.0F || p.scaleY < 1.0F;
			ShaderPack.BufferSize firstBs = null;
			boolean hasFirstBs = false;
			int len = Math.min(p.drawBuffers.length, this.maxDrawBuffers);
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
				boolean sizeMismatch = !WebGpuShaderPackRuntime.sameBufferSize(firstBs, bs);
				if (WebGpuShaderPackRuntime.fullscreenWriteNeedsAlt(idx, slot, sampledMask, p.flipMask, p.flipValue, p.outputLocMask, partialPass || sizeMismatch)) {
					this.fullScreenWritten[idx] = true;
				}
			}
		}
		for (WorldProgramGroup g : this.worldGroupsByProgram.values()) {
			if (g.terrainPass != null) {
				recordSamePassWorldReadWrite(g.terrainPass, this.fullScreenWritten);
			}
			for (Pass vp : g.variants.values()) {
				recordSamePassWorldReadWrite(vp, this.fullScreenWritten);
			}
		}
		for (Target t : this.targets) {
			if (t != null) {
				t.needsAlt = this.needsAlt(t.index);
			}
		}

		this.log.add("built " + built + " of " + programs.programs.size() + " programs; float targets " + this.floatTargets);
		boolean ok = built > 0 || programs.programs.isEmpty();
		if (ok) {
			this.prepareWarmupQueue();
		}
		return ok;
	}

	public Set<String> collectActiveUniformNames() {
		Set<String> names = new HashSet<>();
		this.collectPassUniforms(this.prep, names);
		this.collectPassUniforms(this.copy, names);
		for (Pass p : this.passes) {
			this.collectPassUniforms(p, names);
		}
		for (WorldProgramGroup g : this.worldGroupsByProgram.values()) {
			if (g.terrainPass != null) {
				this.collectPassUniforms(g.terrainPass, names);
				this.collectPassUniforms(g.terrainPass.depthOnly, names);
			}
			for (Pass vp : g.variants.values()) {
				this.collectPassUniforms(vp, names);
			}
		}
		return names;
	}

	private void collectPassUniforms(final Pass p, final Set<String> out) {
		if (p == null) {
			return;
		}
		for (int i = 0, n = p.uniforms.size(); i < n; i++) {
			out.add(p.uniforms.get(i).name);
		}
		if (p.enabledExpr != null) {
			out.addAll(p.enabledExpr.referencedVars());
		}
	}

	private static void recordSamePassWorldReadWrite(final Pass p, final boolean[] needsAltOut) {
		if (p == null || p.drawBuffers == null) {
			return;
		}
		for (int[] smp : p.samplers) {
			if (smp[1] != K_COLOR || smp[2] < 0 || smp[2] >= ShaderPack.MAX_COLOR_TARGETS) {
				continue;
			}
			for (int idx : p.drawBuffers) {
				if (idx == smp[2]) {
					needsAltOut[idx] = true;
				}
			}
		}
	}

	private void recordTranslucentReadWrite(final Pass p) {
		if (p == null || p.drawBuffers == null) {
			return;
		}
		for (int[] smp : p.samplers) {
			if (smp[1] != K_COLOR) {
				continue;
			}
			for (int idx : p.drawBuffers) {
				if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS && idx == smp[2]) {
					this.translucentReadWriteMask |= 1 << idx;
				}
			}
		}
	}

	private void recordTranslucentReadWriteFromSource(final PackPrograms.Program prog) {
		if (prog == null || prog.drawBuffers == null || prog.fragment == null) {
			return;
		}
		String fs = prog.fragment;
		for (int idx : prog.drawBuffers) {
			if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS) {
				continue;
			}
			if (fragmentMentionsColorTarget(fs, idx)) {
				this.translucentReadWriteMask |= 1 << idx;
			}
		}
	}

	private static boolean fragmentMentionsColorTarget(final String fs, final int idx) {
		if (fs.contains("colortex" + idx)) {
			return true;
		}
		switch (idx) {
			case 0: return fs.contains("gcolor");
			case 1: return fs.contains("gdepth");
			case 2: return fs.contains("gnormal");
			case 3: return fs.contains("composite");
			case 4: return fs.contains("gaux1");
			case 5: return fs.contains("gaux2");
			case 6: return fs.contains("gaux3");
			case 7: return fs.contains("gaux4");
			default: return false;
		}
	}

	private static void remapShadowUniforms(final Pass p) {
		for (ShaderUniforms.UniformEntry u : p.uniforms) {
			if (u.name.startsWith("iris_gb")) {
				u.name = "iris_sh" + u.name.substring("iris_gb".length());
				u.slot = null;
				u.lastVersion = -1;
			}
		}
	}

	private void setupShadowFramebuffer() {
		int res = (int) this.directives.constFloat("shadowMapResolution", 2048.0F);
		if (!this.customShadowResolution && ShaderPacks.isLowEndGpu() && res > 1024) {
			res = 1024;
		}
		this.shadowRes = Math.max(256, Math.min(res, Math.min(4096, GlApi.glGetInteger(3379)))); // MAX_TEXTURE_SIZE
		this.shadowTex = depthTexture(this.shadowRes, this.shadowRes);
		this.shadowFbo = GlApi.glGenFramebuffers();
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.shadowFbo);
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, this.shadowTex, 0);

		boolean anyShadowColor = false;
		int[] sdb = this.shadowPass.drawBuffers;
		if (sdb != null && sdb.length > 0) {
			for (int idx : sdb) {
				if (idx >= 0 && idx < ShaderPack.MAX_SHADOW_COLOR_TARGETS
					&& (this.usedShadowColors[idx] || this.directives.shadowColorFormats[idx] != null)) {
					anyShadowColor = true;
					break;
				}
			}
		}
		if (anyShadowColor) {
			int count = Math.min(sdb.length, this.maxDrawBuffers);
			int[] drawBufs = new int[count];
			boolean float32Ok = GlApi.hasFloatBlend() && GlApi.hasFloatLinear();
			for (int i = 0; i < count; i++) {
				int idx = sdb[i];
				if (idx >= 0 && idx < ShaderPack.MAX_SHADOW_COLOR_TARGETS
					&& (this.usedShadowColors[idx] || this.directives.shadowColorFormats[idx] != null)) {
					if (this.shadowColorTex[idx] == 0) {
						Format fmt = format(this.directives.shadowColorFormats[idx], this.floatTargets, float32Ok, this.directives.shadowColorMipmap[idx]);
						this.shadowColorFmts[idx] = fmt;
						float[] c = this.directives.shadowColorClearColor[idx];
						this.shadowColorClearInt[idx] = c != null
							? new int[] {(int) c[0], (int) c[1], (int) c[2], (int) c[3]}
							: WHITE_CLEAR_INT;
						Target tmp = new Target(idx, fmt);
						tmp.nearest = this.directives.shadowColorNearest[idx] || !filterable(tmp);
						this.shadowColorTex[idx] = colorTexture(tmp, this.shadowRes, this.shadowRes,
							this.directives.shadowColorMipmap[idx] && filterableFormat(fmt));
						if (this.directives.shadowColorMipmap[idx] && filterableFormat(fmt)) {
							GlApi.glGenerateMipmap(TEXTURE_2D);
						}
					}
					GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + i, TEXTURE_2D, this.shadowColorTex[idx], 0);
					drawBufs[i] = COLOR_ATTACHMENT0 + i;
				} else {
					drawBufs[i] = 0;
				}
			}
			this.shadowDrawBuffers = drawBufs;
			GlApi.glDrawBuffers(drawBufs);
		} else {
			this.shadowDrawBuffers = DRAW_BUF_NONE;
			GlApi.glDrawBuffers(DRAW_BUF_NONE);
		}
		GlApi.glReadBuffer(0);
		if (GlApi.glCheckFramebufferStatus(FRAMEBUFFER) != FRAMEBUFFER_COMPLETE) {
			this.log.add("shadow map framebuffer incomplete; no shadows");
			if (this.shadowTex != 0 && this.shadowTex != this.farDepthTex) {
				deleteTexture(this.shadowTex);
			}
			if (this.shadowFbo != 0) {
				deleteFramebuffer(this.shadowFbo);
				this.shadowFbo = 0;
			}
			for (int i = 0; i < this.shadowColorTex.length; i++) {
				if (this.shadowColorTex[i] != 0) {
					deleteTexture(this.shadowColorTex[i]);
					this.shadowColorTex[i] = 0;
				}
			}
			this.shadowPass = null;
			this.shadowSolidPass = null;
			this.shadowCutoutPass = null;
			this.shadowTex = this.farDepthTex;
		} else {
			this.clearDepth(this.shadowTex);
			this.shadowDist = Math.max(16.0F, this.directives.constFloat("shadowDistance", 160.0F));
			this.log.add("shadow pass: " + this.shadowRes + "x" + this.shadowRes + " shadow map, distance "
				+ this.shadowDist);
		}
	}

	@JSBody(script = "try { var c = document.getElementById('game_frame'); var gl = c && c.getContext('webgl2'); return gl ? gl.getError() : 0; } catch (e) { return 0; }")
	private static native int rawGlGetError();

	// Warmup-only: drains WebGL2 errors without touching the hot render loop
	private static int drainWarmupGlErrors() {
		int first = 0;
		for (int i = 0; i < 8; i++) {
			int err = rawGlGetError();
			if (err == 0) {
				break;
			}
			if (first == 0) {
				first = err;
			}
		}
		return first;
	}

	// Exact DefaultVertexFormat.BLOCK layout (stride 28): Pos(3f), Color(4ub norm), UV0(2f), UV2(2s int); locs 4..7 disabled
	private int createWarmupTerrainVao() {
		ByteBuffer buf = ByteBuffer.allocate(3 * 28).order(ByteOrder.LITTLE_ENDIAN);
		float[][] pos = {{-1.0F, -1.0F, 0.0F}, {3.0F, -1.0F, 0.0F}, {-1.0F, 3.0F, 0.0F}};
		for (int i = 0; i < 3; i++) {
			buf.putFloat(pos[i][0]).putFloat(pos[i][1]).putFloat(pos[i][2]);
			buf.put((byte) 255).put((byte) 255).put((byte) 255).put((byte) 255);
			buf.putFloat(0.5F).putFloat(0.5F);
			buf.putShort((short) 240).putShort((short) 240);
		}
		buf.flip();
		this.warmupWorldVbo = GlApi.glGenBuffers();
		GlApi.glBindBuffer(ARRAY_BUFFER, this.warmupWorldVbo);
		GlApi.glBufferData(ARRAY_BUFFER, buf, STATIC_DRAW);

		int v = GlApi.glGenVertexArrays();
		GlStateManager._glBindVertexArray(v);
		GlApi.glBindBuffer(ARRAY_BUFFER, this.warmupWorldVbo);
		GlApi.glEnableVertexAttribArray(0);
		GlApi.glVertexAttribPointer(0, 3, FLOAT, false, 28, 0L);
		GlApi.glEnableVertexAttribArray(1);
		GlApi.glVertexAttribPointer(1, 4, UNSIGNED_BYTE, true, 28, 12L);
		GlApi.glEnableVertexAttribArray(2);
		GlApi.glVertexAttribPointer(2, 2, FLOAT, false, 28, 16L);
		GlApi.glEnableVertexAttribArray(3);
		GlApi.glVertexAttribIPointer(3, 2, SHORT, 28, 24L);
		GlStateManager._glBindVertexArray(0);
		return v;
	}

	// Exact DefaultVertexFormat.ENTITY layout (stride 36): Pos(3f), Color(4ub norm), UV0(2f), UV1(2s int), UV2(2s int), Normal(4b norm)
	private int createWarmupEntityVao() {
		ByteBuffer buf = ByteBuffer.allocate(3 * 36).order(ByteOrder.LITTLE_ENDIAN);
		float[][] pos = {{-1.0F, -1.0F, 0.0F}, {3.0F, -1.0F, 0.0F}, {-1.0F, 3.0F, 0.0F}};
		for (int i = 0; i < 3; i++) {
			buf.putFloat(pos[i][0]).putFloat(pos[i][1]).putFloat(pos[i][2]);
			buf.put((byte) 255).put((byte) 255).put((byte) 255).put((byte) 255);
			buf.putFloat(0.5F).putFloat(0.5F);
			buf.putShort((short) 0).putShort((short) 10);
			buf.putShort((short) 240).putShort((short) 240);
			buf.put((byte) 0).put((byte) 127).put((byte) 0).put((byte) 0);
		}
		buf.flip();
		this.warmupEntityVbo = GlApi.glGenBuffers();
		GlApi.glBindBuffer(ARRAY_BUFFER, this.warmupEntityVbo);
		GlApi.glBufferData(ARRAY_BUFFER, buf, STATIC_DRAW);

		int v = GlApi.glGenVertexArrays();
		GlStateManager._glBindVertexArray(v);
		GlApi.glBindBuffer(ARRAY_BUFFER, this.warmupEntityVbo);
		GlApi.glEnableVertexAttribArray(0);
		GlApi.glVertexAttribPointer(0, 3, FLOAT, false, 36, 0L);
		GlApi.glEnableVertexAttribArray(1);
		GlApi.glVertexAttribPointer(1, 4, UNSIGNED_BYTE, true, 36, 12L);
		GlApi.glEnableVertexAttribArray(2);
		GlApi.glVertexAttribPointer(2, 2, FLOAT, false, 36, 16L);
		GlApi.glEnableVertexAttribArray(3);
		GlApi.glVertexAttribIPointer(3, 2, SHORT, 36, 24L);
		GlApi.glEnableVertexAttribArray(4);
		GlApi.glVertexAttribIPointer(4, 2, SHORT, 36, 28L);
		GlApi.glEnableVertexAttribArray(5);
		GlApi.glVertexAttribPointer(5, 4, BYTE, true, 36, 32L);
		GlStateManager._glBindVertexArray(0);
		return v;
	}

	private int createWarmupFallbackFloatVao() {
		int v = GlApi.glGenVertexArrays();
		GlStateManager._glBindVertexArray(v);
		GlApi.glBindBuffer(ARRAY_BUFFER, this.warmupEntityVbo);
		for (int loc = 0; loc < 8; loc++) {
			GlApi.glEnableVertexAttribArray(loc);
			int size = (loc == 0 || loc == 4) ? 3 : (loc == 2 || loc == 6) ? 2 : 4;
			GlApi.glVertexAttribPointer(loc, size, FLOAT, false, 36, 0L);
		}
		GlStateManager._glBindVertexArray(0);
		return v;
	}

	private static int warmupRgba4x4Texture() {
		int tex = GlApi.glGenTextures();
		bindUnit0(tex);
		resetUnpack();
		if (exactStorage) {
			GlApi.glTexStorage2D(TEXTURE_2D, 1, 32856, WARMUP_SIZE, WARMUP_SIZE);
		} else {
			GlApi.glTexImage2D(TEXTURE_2D, 0, 32856, WARMUP_SIZE, WARMUP_SIZE, 0, RGBA, UNSIGNED_BYTE, (ByteBuffer) null);
		}
		GlApi.glTexParameteri(TEXTURE_2D, MIN_FILTER, NEAREST);
		GlApi.glTexParameteri(TEXTURE_2D, MAG_FILTER, NEAREST);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_S, CLAMP_TO_EDGE);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_T, CLAMP_TO_EDGE);
		return tex;
	}

	/** Allocates a separate 4x4 mipmapped read-only opaque-white texture so warmup samplers never feed back or alpha-discard. */
	private int warmupReadTexture(final int internal, final int format, final int type, final boolean isFloat) {
		int tex = GlApi.glGenTextures();
		bindUnit0(tex);
		resetUnpack();
		if (exactStorage) {
			GlApi.glTexStorage2D(TEXTURE_2D, 3, internal, WARMUP_SIZE, WARMUP_SIZE);
		} else {
			GlApi.glTexImage2D(TEXTURE_2D, 0, internal, WARMUP_SIZE, WARMUP_SIZE, 0, format, type, (ByteBuffer) null);
		}
		if (!isFloat) {
			byte[] px = new byte[WARMUP_SIZE * WARMUP_SIZE * 4];
			Arrays.fill(px, (byte) 255);
			GlApi.glPixelStorei(3317, 1); // UNPACK_ALIGNMENT
			GlApi.glTexSubImage2D(TEXTURE_2D, 0, 0, 0, WARMUP_SIZE, WARMUP_SIZE, RGBA, UNSIGNED_BYTE, ByteBuffer.wrap(px));
		} else {
			GlStateManager.current()._disableScissorTest();
			GlStateManager.current()._colorMaskAll(true, true, true, true);
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.clearFbo);
			GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, 0, 0);
			GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, tex, 0);
			GlApi.glDrawBuffers(DRAW_BUF_0);
			GlApi.glClearBufferfv(COLOR, 0, WHITE_CLEAR);
			GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, 0, 0);
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, 0);
		}
		bindUnit0(tex);
		GlApi.glTexParameteri(TEXTURE_2D, MIN_FILTER, LINEAR_MIPMAP_LINEAR);
		GlApi.glTexParameteri(TEXTURE_2D, MAG_FILTER, LINEAR);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_S, CLAMP_TO_EDGE);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_T, CLAMP_TO_EDGE);
		GlApi.glGenerateMipmap(TEXTURE_2D);
		return tex;
	}

	private static void applyWarmupUniforms(final Pass p) {
		for (int i = 0, n = p.uniforms.size(); i < n; i++) {
			ShaderUniforms.UniformEntry u = p.uniforms.get(i);
			if (u.location < 0) {
				continue;
			}
			switch (u.type) {
				case T_MAT4:
					GlApi.glUniformMatrix4fv(u.location, false, IDENTITY_MAT4);
					break;
				case T_MAT3:
					GlApi.glUniformMatrix3fv(u.location, false, IDENTITY_MAT3);
					break;
				case T_FLOAT:
					if (u.name.equals("viewWidth") || u.name.equals("viewHeight")) {
						GlApi.glUniform1f(u.location, (float) WARMUP_SIZE);
					} else if (u.name.equals("aspectRatio")) {
						GlApi.glUniform1f(u.location, 1.0F);
					} else if (u.name.equals("near")) {
						GlApi.glUniform1f(u.location, 0.05F);
					} else if (u.name.equals("far")) {
						GlApi.glUniform1f(u.location, 256.0F);
					}
					break;
				case T_VEC4:
					if (u.name.equals("iris_ColorModulator") || u.name.equals("colorModulator")) {
						GlApi.glUniform4f(u.location, 1.0F, 1.0F, 1.0F, 1.0F);
					}
					break;
				default:
					break;
			}
		}
	}

	private void prepareWarmupQueue() {
		if (this.warmupFence != 0) {
			GlApi.glDeleteFence(this.warmupFence);
			this.warmupFence = 0;
		}
		this.warmupFenceStartMs = 0L;
		this.warmupStartMs = System.currentTimeMillis();
		this.warmupTimeouts = 0;
		this.warmupErrors = 0;
		this.warmupPendingPassName = null;
		this.warmupQueue.clear();
		this.warmupIndex = 0;
		Set<Pass> seen = new LinkedHashSet<>();
		if (this.prep != null && seen.add(this.prep)) {
			this.warmupQueue.add(this.prep);
		}
		if (this.copy != null && seen.add(this.copy)) {
			this.warmupQueue.add(this.copy);
		}
		for (WorldProgramGroup g : this.buildWorldGroups) {
			if (g.terrainPass != null && seen.add(g.terrainPass)) {
				if (g.terrainPass.depthOnly != null && seen.add(g.terrainPass.depthOnly)) {
					this.warmupQueue.add(g.terrainPass.depthOnly);
				}
				this.warmupQueue.add(g.terrainPass);
			}
			for (Pass vp : g.variants.values()) {
				if (vp != null && seen.add(vp)) {
					this.warmupQueue.add(vp);
				}
			}
		}
		for (Pass p : this.passes) {
			if (seen.add(p)) {
				this.warmupQueue.add(p);
			}
		}
		if (this.warmupQueue.isEmpty()) {
			return;
		}
		this.warmupFbo = GlApi.glGenFramebuffers();

		ByteBuffer terrainUbo = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
		terrainUbo.putFloat(12, 1.0F); // iris_ChunkVisibility / iris_GlintAlpha
		terrainUbo.putFloat(32, (float) WARMUP_SIZE); // iris_ScreenSize.x
		terrainUbo.putFloat(36, (float) WARMUP_SIZE); // iris_ScreenSize.y
		this.warmupUbo = GlApi.glGenBuffers();
		GlApi.glBindBuffer(UNIFORM_BUFFER, this.warmupUbo);
		GlApi.glBufferData(UNIFORM_BUFFER, terrainUbo, STATIC_DRAW);

		// Identity ModelViewMat + TextureMat, white ColorModulator
		ByteBuffer entityUbo = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
		entityUbo.putFloat(0, 1.0F).putFloat(20, 1.0F).putFloat(40, 1.0F).putFloat(60, 1.0F);
		entityUbo.putFloat(64, 1.0F).putFloat(84, 1.0F).putFloat(104, 1.0F).putFloat(124, 1.0F);
		entityUbo.putFloat(128, 1.0F).putFloat(132, 1.0F).putFloat(136, 1.0F).putFloat(140, 1.0F);
		this.warmupEntityUbo = GlApi.glGenBuffers();
		GlApi.glBindBuffer(UNIFORM_BUFFER, this.warmupEntityUbo);
		GlApi.glBufferData(UNIFORM_BUFFER, entityUbo, STATIC_DRAW);
		GlApi.glBindBuffer(UNIFORM_BUFFER, 0);

		this.warmupTerrainVao = this.createWarmupTerrainVao();
		this.warmupEntityVao = this.createWarmupEntityVao();
		this.warmupFloatVao = this.createWarmupFallbackFloatVao();
		GlApi.glBindBuffer(ARRAY_BUFFER, 0);

		this.warmupMainColor = warmupRgba4x4Texture();
		this.warmupDepthTex = depthTexture(WARMUP_SIZE, WARMUP_SIZE);
		this.warmupShadowDepthTex = depthTexture(WARMUP_SIZE, WARMUP_SIZE);
		this.clearDepth(this.warmupShadowDepthTex);

		// Separate read-only dummy textures prevent FBO feedback loops
		this.warmupRgbaReadTex = this.warmupReadTexture(32856, RGBA, UNSIGNED_BYTE, false);
		this.warmupFloatReadTex = this.floatTargets ? this.warmupReadTexture(34842, RGBA, HALF_FLOAT, true) : 0;
		this.warmupIntTex = int4x4Texture(36226, RGBA_INTEGER, INT);
		this.warmupUintTex = int4x4Texture(36208, RGBA_INTEGER, UNSIGNED_INT);

		// Probe FBO completeness once per distinct internal format
		Arrays.fill(this.warmupColorOk, false);
		Map<Integer, Boolean> formatCompleteness = new HashMap<>();
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.warmupFbo);
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, 0, 0);
		GlApi.glDrawBuffers(DRAW_BUF_0);
		for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
			Target t = this.targets[i];
			if (t != null) {
				this.warmupColorTex[i] = colorTexture(t, WARMUP_SIZE, WARMUP_SIZE, false);
				Boolean ok = formatCompleteness.get(t.format.internal);
				if (ok == null) {
					GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, this.warmupColorTex[i], 0);
					ok = GlApi.glCheckFramebufferStatus(FRAMEBUFFER) == FRAMEBUFFER_COMPLETE;
					formatCompleteness.put(t.format.internal, ok);
					if (!ok) {
						this.log.add("format " + t.format.name + " failed one-time FBO probe");
					}
				}
				this.warmupColorOk[i] = ok;
			}
		}
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, 0, 0);
		for (int i = 0; i < this.shadowColorFmts.length; i++) {
			Format sf = this.shadowColorFmts[i];
			if (sf != null && this.shadowColorTex[i] != 0) {
				Target tmp = new Target(i, sf);
				tmp.nearest = true;
				this.warmupShadowColorTex[i] = colorTexture(tmp, WARMUP_SIZE, WARMUP_SIZE, false);
			}
		}
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, 0);
		drainWarmupGlErrors();
	}

	public int warmupDone() {
		return this.warmupFence != 0 ? Math.max(0, this.warmupIndex - 1) : this.warmupIndex;
	}

	public int warmupTotal() {
		return this.warmupQueue.size();
	}

	private void finishWarmup() {
		int total = this.warmupQueue.size();
		long elapsed = System.currentTimeMillis() - this.warmupStartMs;
		this.cleanupWarmup();
		if (total > 0) {
			System.out.println("[shaderpack] warmup done: " + total + " passes in " + elapsed
				+ "ms (timeouts=" + this.warmupTimeouts + ", errors=" + this.warmupErrors + ")");
		}
	}

	/** Issues one 4x4 PSO warmup draw paced by a non-blocking fence so ANGLE compiles incrementally. */
	public boolean warmupStep() {
		if (this.warmupFence != 0) {
			boolean signaled = GlApi.glPollFence(this.warmupFence);
			long elapsed = System.currentTimeMillis() - this.warmupFenceStartMs;
			if (!signaled && elapsed < WARMUP_FENCE_TIMEOUT_MS) {
				return true;
			}
			String finishedPass = this.warmupPendingPassName;
			if (!signaled) {
				this.warmupTimeouts++;
				System.out.println("[shaderpack] warmup fence timeout after " + elapsed + "ms on " + finishedPass);
			} else {
				// Fence already signaled: raw gl.getError() returns without blocking FXC compilation
				int glErr = drainWarmupGlErrors();
				if (glErr != 0) {
					this.warmupErrors++;
					String msg = "warmup GL error 0x" + Integer.toHexString(glErr) + " on " + finishedPass;
					this.log.add(msg);
					System.out.println("[shaderpack] " + msg);
				}
			}
			GlApi.glDeleteFence(this.warmupFence);
			this.warmupFence = 0;
			this.warmupFenceStartMs = 0L;
			this.warmupPendingPassName = null;
		}
		if (this.warmupIndex >= this.warmupQueue.size()) {
			this.finishWarmup();
			return false;
		}
		Pass p = this.warmupQueue.get(this.warmupIndex++);
		String passLabel = p.isDepthOnly ? p.name + "#depth" : p.name;
		boolean drew = false;
		try {
			GlStateManager.current()._disableScissorTest();
			GlStateManager.current()._disableCull();
			GlStateManager.current()._disablePolygonOffset();
			this.disableAllBlend();
			GlStateManager.current()._colorMaskAll(!p.isDepthOnly, !p.isDepthOnly, !p.isDepthOnly, !p.isDepthOnly);
			GlStateManager._viewport(0, 0, WARMUP_SIZE, WARMUP_SIZE);

			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.warmupFbo);
			for (int i = 0; i < this.maxDrawBuffers; i++) {
				GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + i, TEXTURE_2D, 0, 0);
			}
			GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, 0, 0);

			boolean isShadow = p.name.startsWith("shadow");
			boolean fboReady = true;
			if (p == this.prep) {
				int stex = this.sceneTarget >= 0 && this.sceneTarget < this.warmupColorTex.length
					&& this.warmupColorTex[this.sceneTarget] != 0 && this.warmupColorOk[this.sceneTarget]
					? this.warmupColorTex[this.sceneTarget] : this.warmupMainColor;
				GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, stex, 0);
				GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, this.warmupDepthTex, 0);
				GlApi.glDrawBuffers(DRAW_BUF_0);
				GlStateManager.current()._enableDepthTest();
				GlStateManager.current()._depthFunc(ALWAYS);
				GlStateManager.current()._depthMask(true);
				GlApi.glClearBufferfv(DEPTH, 0, DEPTH_HALF);
			} else if (p.isFinal || p == this.copy) {
				GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, this.warmupMainColor, 0);
				GlApi.glDrawBuffers(DRAW_BUF_0);
				if (p.isFinal) {
					this.applyBlend(p);
				}
				GlStateManager.current()._disableDepthTest();
				GlStateManager.current()._depthMask(false);
			} else if (isShadow) {
				GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, this.warmupDepthTex, 0);
				int[] sdb = this.shadowPass != null ? this.shadowPass.drawBuffers : p.drawBuffers;
				if (this.shadowDrawBuffers != DRAW_BUF_NONE && sdb != null && sdb.length > 0) {
					int count = Math.min(sdb.length, this.shadowDrawBuffers.length);
					int[] shadowBufs = new int[count];
					for (int i = 0; i < count; i++) {
						if (this.shadowDrawBuffers[i] != 0) {
							int sidx = sdb[i];
							if (sidx >= 0 && sidx < this.warmupShadowColorTex.length && this.warmupShadowColorTex[sidx] != 0) {
								GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + i, TEXTURE_2D, this.warmupShadowColorTex[sidx], 0);
								shadowBufs[i] = COLOR_ATTACHMENT0 + i;
							}
						}
					}
					GlApi.glDrawBuffers(shadowBufs);
				} else {
					GlApi.glDrawBuffers(DRAW_BUF_NONE);
				}
				GlStateManager.current()._enableDepthTest();
				GlStateManager.current()._depthFunc(LEQUAL);
				GlStateManager.current()._depthMask(true);
				GlApi.glClearBufferfv(DEPTH, 0, DEPTH_HALF);
			} else if (p.isDepthOnly) {
				// Exact match for onPipelineBound(depthPass): depth-only FBO, drawBuffers(NONE), colorMask(false), GEQUAL + depthMask(true)
				GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, this.warmupDepthTex, 0);
				GlApi.glDrawBuffers(DRAW_BUF_NONE);
				GlStateManager.current()._enableCull();
				GlStateManager.current()._enableDepthTest();
				GlStateManager.current()._depthFunc(GEQUAL);
				GlStateManager.current()._depthMask(true);
				GlApi.glClearBufferfv(DEPTH, 0, DEPTH_HALF);
			} else {
				int dbLen = p.drawBuffers == null ? 0 : p.drawBuffers.length;
				boolean isTranslucentWorld = p.name.equals("gbuffers_water") || p.name.equals("gbuffers_entities_translucent")
					|| p.name.equals("gbuffers_particles") || p.name.equals("gbuffers_weather");
				// Match real midDeferred draw buffer count for translucent world passes when deferred/prepare runs before them
				boolean isTranslucentMid = (this.hasDeferredPasses || this.hasPreparePasses) && isTranslucentWorld;
				int extra = p.marksScene && !isTranslucentMid && dbLen < this.maxDrawBuffers ? 1 : 0;
				int total = Math.min(dbLen + extra, this.maxDrawBuffers);
				int[] drawBufs = total == 0 ? DRAW_BUF_NONE : new int[total];
				for (int i = 0; i < dbLen && i < this.maxDrawBuffers; i++) {
					int idx = p.drawBuffers[i];
					if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS && this.warmupColorTex[idx] != 0) {
						if (p.isWorldPass && !isTranslucentMid && !this.directScene && idx == this.sceneTarget) {
							// Matches onPipelineBound(): non-directScene writes sceneTarget to RGBA8 mainColor
							GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + i, TEXTURE_2D, this.warmupMainColor, 0);
							drawBufs[i] = COLOR_ATTACHMENT0 + i;
						} else {
							if (!this.warmupColorOk[idx]) {
								fboReady = false;
							}
							GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + i, TEXTURE_2D, this.warmupColorTex[idx], 0);
							drawBufs[i] = COLOR_ATTACHMENT0 + i;
						}
					} else {
						drawBufs[i] = 0;
					}
				}
				if (extra == 1) {
					GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + dbLen, TEXTURE_2D, this.warmupMainColor, 0);
					drawBufs[dbLen] = COLOR_ATTACHMENT0 + dbLen;
				}
				GlApi.glDrawBuffers(drawBufs);
				if (p.isWorldPass) {
					GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, this.warmupDepthTex, 0);
					GlStateManager.current()._enableCull();
					GlStateManager.current()._enableDepthTest();
					GlStateManager.current()._depthMask(true);
					GlApi.glClearBufferfv(DEPTH, 0, DEPTH_HALF);
					if (p.depthOnly != null) {
						// Matches onPipelineBound(afterDepthPass): opaque terrain after depth pre-pass uses EQUAL + depthMask(false)
						GlStateManager.current()._depthFunc(EQUAL);
						GlStateManager.current()._depthMask(false);
					} else {
						// Reversed depth (near = 1, far = 0)
						GlStateManager.current()._depthFunc(GEQUAL);
						GlStateManager.current()._depthMask(true);
					}
					this.applyBlend(p, isTranslucentWorld ? ALPHA_BLEND_FACTORS : null);
				} else {
					this.applyBlend(p);
					GlStateManager.current()._disableDepthTest();
					GlStateManager.current()._depthMask(false);
				}
			}

			if (fboReady) {
				GlStateManager._glUseProgram(p.program);
				applyWarmupUniforms(p);
				int secSlot = this.dummySectionTableUbo != 0 && GlApi.terrainMultiDrawAvailable()
					? GlApi.sectionTableBinding() : -1;
				int ubo = (p.dynTransformsBlock >= 0 || p.vanillaDynTransformsBlock >= 0) && this.warmupEntityUbo != 0
					? this.warmupEntityUbo : this.warmupUbo;
				// Bind dummy UBO to slots 0..3 (never clobbering Web263SectionTable's 16 KB slot)
				for (int b = 0; b < 4; b++) {
					if (b != secSlot) {
						GlApi.glBindBufferRange(UNIFORM_BUFFER, b, ubo, 0L, 4096L);
					}
				}
				if (secSlot >= 0 && p.sectionTableBlock >= 0) {
					GlApi.glBindBufferRange(UNIFORM_BUFFER, secSlot, this.dummySectionTableUbo, 0L, 1024L * 16L);
				}
				if (p.isWorldPass) {
					activeUnit(0);
					forceBind(this.warmupRgbaReadTex);
					GlApi.glBindSampler(0, this.samplerAtlas);
					for (int u = 1; u < 3; u++) {
						activeUnit(u);
						forceBind(this.warmupRgbaReadTex);
						GlApi.glBindSampler(u, this.samplerLinear);
					}
				}
				for (int[] smp : p.samplers) {
					int unit = smp[0];
					if (unit < 0 || smp[1] == K_NONE) {
						continue;
					}
					int kind = smp[1];
					int glType = smp[3];
					int tex;
					int smpObj;
					if (glType == T_ISAMPLER_2D) {
						tex = this.warmupIntTex;
						smpObj = this.samplerNearest;
					} else if (glType == T_USAMPLER_2D) {
						tex = this.warmupUintTex;
						smpObj = this.samplerNearest;
					} else if (glType == T_SAMPLER_2D_SHADOW) {
						tex = this.warmupShadowDepthTex;
						smpObj = this.shadowSamplerFor(smp[2], T_SAMPLER_2D_SHADOW);
					} else if (kind == K_SHADOW || kind == K_DEPTH || kind == K_MAIN_DEPTH) {
						tex = this.warmupShadowDepthTex;
						smpObj = this.samplerNearest;
					} else if (kind == K_COLOR) {
						Target t = smp[2] >= 0 && smp[2] < this.targets.length ? this.targets[smp[2]] : null;
						tex = (t != null && t.format.isFloatStorage() && this.warmupFloatReadTex != 0)
							? this.warmupFloatReadTex : this.warmupRgbaReadTex;
						boolean wantMip = p != this.copy && (p.mipmapMask & (1 << smp[2])) != 0;
						smpObj = this.colorSamplerFor(t, wantMip);
					} else if (kind == K_SHADOW_COLOR) {
						int sIdx = smp[2];
						Format sf = sIdx >= 0 && sIdx < this.shadowColorFmts.length ? this.shadowColorFmts[sIdx] : null;
						tex = (sf != null && sf.isFloatStorage() && this.warmupFloatReadTex != 0)
							? this.warmupFloatReadTex : this.warmupRgbaReadTex;
						smpObj = this.shadowColorSamplerFor(sIdx);
					} else if (kind == K_NOISE) {
						tex = this.noiseTex;
						smpObj = this.customSamplerFor(this.noiseTex);
					} else if (kind == K_CUSTOM) {
						tex = smp[2];
						smpObj = this.customSamplerFor(tex);
					} else if (kind == K_FLAT_NORMAL) {
						tex = this.flatNormalTex;
						smpObj = this.samplerLinear;
					} else {
						tex = this.warmupRgbaReadTex;
						smpObj = this.samplerNearest;
					}
					activeUnit(unit);
					forceBind(tex);
					GlApi.glBindSampler(unit, smpObj);
				}
				if (p.isWorldPass) {
					int worldVao = p.uv2iLoc == 3 ? this.warmupTerrainVao
						: (p.uv2iLoc == 4 ? this.warmupEntityVao : this.warmupFloatVao);
					GlStateManager._glBindVertexArray(worldVao);
					boolean patchedIntSlot = false;
					if (p.uv2iLoc == 3) {
						GlApi.glVertexAttrib4f(4, 0.0F, 1.0F, 0.0F, 0.0F);
						GlApi.glVertexAttrib4f(5, 0.0F, 0.0F, 0.0F, 1.0F);
						GlApi.glVertexAttrib4f(6, 0.0F, 0.0F, 0.0F, 1.0F);
						GlApi.glVertexAttrib4f(7, 1.0F, 0.0F, 0.0F, 1.0F);
					} else if (p.uv2iLoc >= 0 && p.uv2iLoc != 4) {
						if (p.uv2iLoc < 8) {
							GlApi.glBindBuffer(ARRAY_BUFFER, this.warmupEntityVbo);
							GlApi.glVertexAttribIPointer(p.uv2iLoc, 2, SHORT, 36, 28L);
							patchedIntSlot = true;
						} else {
							GlApi.glVertexAttribI4i(p.uv2iLoc, 240, 240, 0, 0);
						}
					}
					if (p.unboundColorLoc >= 0) {
						GlApi.glVertexAttrib4f(p.unboundColorLoc, 1.0F, 1.0F, 1.0F, 1.0F);
					}
					if (p.unboundNormalLoc >= 0) {
						GlApi.glVertexAttrib4f(p.unboundNormalLoc, 0.0F, 1.0F, 0.0F, 0.0F);
					}
					GlApi.glDrawArrays(TRIANGLES, 0, 3);
					if (patchedIntSlot) {
						int size = (p.uv2iLoc == 0 || p.uv2iLoc == 4) ? 3 : (p.uv2iLoc == 2 || p.uv2iLoc == 6) ? 2 : 4;
						GlApi.glBindBuffer(ARRAY_BUFFER, this.warmupEntityVbo);
						GlApi.glVertexAttribPointer(p.uv2iLoc, size, FLOAT, false, 36, 0L);
					}
					drew = true;
				} else {
					GlStateManager._glBindVertexArray(this.vao);
					GlApi.glVertexAttrib4f(2, 1.0F, 1.0F, 1.0F, 1.0F);
					GlApi.glVertexAttrib4f(3, 0.0F, 0.0F, 1.0F, 0.0F);
					GlApi.glVertexAttrib4f(4, 240.0F, 240.0F, 0.0F, 1.0F);
					GlApi.glDrawArrays(TRIANGLES, 0, 6);
					drew = true;
				}
			}
		} catch (RuntimeException e) {
			this.log.add("warmup skipped for " + passLabel + ": " + e.getMessage());
		} finally {
			GlStateManager.current()._colorMaskAll(true, true, true, true);
			this.disableAllBlend();
			GlStateManager.current()._disableCull();
			GlStateManager.current()._disableDepthTest();
			GlStateManager.current()._depthMask(false);
			resyncGlState();
		}
		if (drew) {
			this.warmupFence = GlApi.glCreateFence();
			if (this.warmupFence != 0) {
				this.warmupFenceStartMs = System.currentTimeMillis();
				this.warmupPendingPassName = passLabel;
				return true;
			}
			int glErr = drainWarmupGlErrors();
			if (glErr != 0) {
				this.warmupErrors++;
				String msg = "warmup GL error 0x" + Integer.toHexString(glErr) + " on " + passLabel;
				this.log.add(msg);
				System.out.println("[shaderpack] " + msg);
			}
		}
		if (this.warmupIndex >= this.warmupQueue.size()) {
			this.finishWarmup();
			return false;
		}
		return true;
	}

	private static int int4x4Texture(final int internalFormat, final int format, final int type) {
		int tex = GlApi.glGenTextures();
		bindUnit0(tex);
		resetUnpack();
		if (exactStorage) {
			GlApi.glTexStorage2D(TEXTURE_2D, 1, internalFormat, WARMUP_SIZE, WARMUP_SIZE);
		} else {
			GlApi.glTexImage2D(TEXTURE_2D, 0, internalFormat, WARMUP_SIZE, WARMUP_SIZE, 0, format, type, (ByteBuffer) null);
		}
		GlApi.glTexParameteri(TEXTURE_2D, MIN_FILTER, NEAREST);
		GlApi.glTexParameteri(TEXTURE_2D, MAG_FILTER, NEAREST);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_S, CLAMP_TO_EDGE);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_T, CLAMP_TO_EDGE);
		return tex;
	}

	private void cleanupWarmup() {
		if (this.warmupFence != 0) {
			GlApi.glDeleteFence(this.warmupFence);
			this.warmupFence = 0;
		}
		this.warmupFenceStartMs = 0L;
		this.warmupPendingPassName = null;
		if (this.warmupFbo != 0) {
			deleteFramebuffer(this.warmupFbo);
			this.warmupFbo = 0;
		}
		if (this.warmupUbo != 0) {
			GlApi.glDeleteBuffers(this.warmupUbo);
			this.warmupUbo = 0;
		}
		if (this.warmupEntityUbo != 0) {
			GlApi.glDeleteBuffers(this.warmupEntityUbo);
			this.warmupEntityUbo = 0;
		}
		if (this.warmupTerrainVao != 0) {
			GlApi.glDeleteVertexArrays(this.warmupTerrainVao);
			this.warmupTerrainVao = 0;
		}
		if (this.warmupEntityVao != 0) {
			GlApi.glDeleteVertexArrays(this.warmupEntityVao);
			this.warmupEntityVao = 0;
		}
		if (this.warmupFloatVao != 0) {
			GlApi.glDeleteVertexArrays(this.warmupFloatVao);
			this.warmupFloatVao = 0;
		}
		if (this.warmupWorldVbo != 0) {
			GlApi.glDeleteBuffers(this.warmupWorldVbo);
			this.warmupWorldVbo = 0;
		}
		if (this.warmupEntityVbo != 0) {
			GlApi.glDeleteBuffers(this.warmupEntityVbo);
			this.warmupEntityVbo = 0;
		}
		if (this.warmupMainColor != 0) {
			deleteTexture(this.warmupMainColor);
			this.warmupMainColor = 0;
		}
		if (this.warmupDepthTex != 0) {
			deleteTexture(this.warmupDepthTex);
			this.warmupDepthTex = 0;
		}
		if (this.warmupShadowDepthTex != 0) {
			deleteTexture(this.warmupShadowDepthTex);
			this.warmupShadowDepthTex = 0;
		}
		if (this.warmupRgbaReadTex != 0) {
			deleteTexture(this.warmupRgbaReadTex);
			this.warmupRgbaReadTex = 0;
		}
		if (this.warmupFloatReadTex != 0) {
			deleteTexture(this.warmupFloatReadTex);
			this.warmupFloatReadTex = 0;
		}
		if (this.warmupIntTex != 0) {
			deleteTexture(this.warmupIntTex);
			this.warmupIntTex = 0;
		}
		if (this.warmupUintTex != 0) {
			deleteTexture(this.warmupUintTex);
			this.warmupUintTex = 0;
		}
		for (int i = 0; i < this.warmupColorTex.length; i++) {
			if (this.warmupColorTex[i] != 0) {
				deleteTexture(this.warmupColorTex[i]);
				this.warmupColorTex[i] = 0;
			}
		}
		for (int i = 0; i < this.warmupShadowColorTex.length; i++) {
			if (this.warmupShadowColorTex[i] != 0) {
				deleteTexture(this.warmupShadowColorTex[i]);
				this.warmupShadowColorTex[i] = 0;
			}
		}
		this.warmupQueue.clear();
	}

	/** Decodes a PNG from the pack and uploads it as an RGBA8 texture; 0 on failure. */
	public interface ImageDecoder {
		int upload(byte[] png, int flags);
	}

	private int noiseTexture(final Map<String, byte[]> images, final Map<String, Integer> flagsMap, final ImageDecoder decoder) {
		byte[] png = images.get("noisetex");
		int flags = flagsMap != null ? flagsMap.getOrDefault("noisetex", CUSTOM_FLAG_BLUR) : CUSTOM_FLAG_BLUR;
		if (png != null && decoder != null) {
			int tex = decoder.upload(png, flags);
			if (tex != 0) {
				this.putCustomFlags(tex, flags);
				return tex;
			}
		}
		int size = (int) this.directives.constFloat("noiseTextureResolution", 256.0F);
		size = Math.max(1, Math.min(size, 2048));
		Random random = new Random(0L);
		byte[] data = new byte[size * size * 4];
		for (int i = 0; i < size * size; i++) {
			int v = random.nextInt();
			data[i * 4] = (byte) (v >> 16);
			data[i * 4 + 1] = (byte) (v >> 8);
			data[i * 4 + 2] = (byte) v;
			data[i * 4 + 3] = (byte) 255;
		}
		int tex = rgbaTexture(size, size, data);
		this.putCustomFlags(tex, CUSTOM_FLAG_BLUR);
		return tex;
	}

	static void resetUnpack() {
		GlApi.glBindBuffer(35052, 0); // GL_PIXEL_UNPACK_BUFFER
		GlApi.glPixelStorei(3314, 0); // UNPACK_ROW_LENGTH
		GlApi.glPixelStorei(3315, 0); // UNPACK_SKIP_ROWS
		GlApi.glPixelStorei(3316, 0); // UNPACK_SKIP_PIXELS
		GlApi.glPixelStorei(32878, 0); // UNPACK_IMAGE_HEIGHT
		GlApi.glPixelStorei(32877, 0); // UNPACK_SKIP_IMAGES
	}

	static int rgbaTexture(final int w, final int h, final byte[] data) {
		int tex = GlApi.glGenTextures();
		bindUnit0(tex);
		GlApi.glPixelStorei(3317, 1); // UNPACK_ALIGNMENT
		resetUnpack();
		GlApi.glTexImage2D(TEXTURE_2D, 0, 32856, w, h, 0, RGBA, UNSIGNED_BYTE, ByteBuffer.wrap(data));
		GlApi.glTexParameteri(TEXTURE_2D, MIN_FILTER, LINEAR);
		GlApi.glTexParameteri(TEXTURE_2D, MAG_FILTER, LINEAR);
		return tex;
	}

	private static int solid(final byte[] rgba) {
		return rgbaTexture(1, 1, rgba);
	}

	static void bindUnit0(final int tex) {
		glStateShadowEpoch++;
		activeUnit(0);
		forceBind(tex);
	}

	// Invalidate GlStateManager's cache so recycled GL IDs never hit stale entries
	private static void deleteTexture(final int tex) {
		if (tex != 0) {
			glStateShadowEpoch++;
			GlApi.glDeleteTextures(tex);
			GlStateManager._invalidateDeletedTexture(tex);
		}
	}

	private static void deleteFramebuffer(final int fbo) {
		if (fbo != 0) {
			GlApi.glDeleteFramebuffers(fbo);
			GlStateManager._invalidateDeletedFramebuffer(fbo);
		}
	}

	private static long touchedUnits;

	private static void activeUnit(final int unit) {
		if (unit >= 0 && unit < 12) {
			touchedUnits |= 1L << unit;
			GlStateManager.current()._activeTexture(TEXTURE0 + unit);
		}
		GlApi.glActiveTexture(TEXTURE0 + unit);
	}

	private static void forceBind(final int tex) {
		GlApi.glBindTexture(TEXTURE_2D, tex);
	}

	private static int depthTexture(final int w, final int h) {
		int tex = GlApi.glGenTextures();
		bindUnit0(tex);
		resetUnpack();
		if (exactStorage) {
			GlApi.glTexStorage2D(TEXTURE_2D, 1, DEPTH_COMPONENT32F, w, h);
		} else {
			GlApi.glTexImage2D(TEXTURE_2D, 0, DEPTH_COMPONENT32F, w, h, 0, DEPTH_COMPONENT, FLOAT, (ByteBuffer) null);
		}
		GlApi.glTexParameteri(TEXTURE_2D, MIN_FILTER, NEAREST);
		GlApi.glTexParameteri(TEXTURE_2D, MAG_FILTER, NEAREST);
		return tex;
	}

	private void clearDepth(final int tex) {
		GlStateManager.current()._disableScissorTest();
		GlStateManager._scissorBox(0, 0, 8192, 8192);
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.clearFbo);
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, 0, 0);
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, tex, 0);
		GlStateManager.current()._depthMask(true);
		GlApi.glClearBufferfv(DEPTH, 0, DEPTH_ONE);
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, 0, 0);
	}

	private static int sampler(final int min, final int mag, final int wrap, final boolean compare) {
		int s = GlApi.glGenSamplers();
		GlApi.glSamplerParameteri(s, MIN_FILTER, min);
		GlApi.glSamplerParameteri(s, MAG_FILTER, mag);
		GlApi.glSamplerParameteri(s, WRAP_S, wrap);
		GlApi.glSamplerParameteri(s, WRAP_T, wrap);
		if (compare) {
			GlApi.glSamplerParameteri(s, COMPARE_MODE, COMPARE_REF_TO_TEXTURE);
			GlApi.glSamplerParameteri(s, COMPARE_FUNC, LEQUAL);
		}
		return s;
	}

	private int customSamplerFor(final int texId) {
		int flags = this.getCustomFlags(texId);
		boolean blur = (flags & CUSTOM_FLAG_BLUR) != 0;
		boolean clamp = (flags & CUSTOM_FLAG_CLAMP) != 0;
		if (blur) {
			return clamp ? this.samplerLinear : this.samplerRepeat;
		}
		return clamp ? this.samplerNearest : this.samplerRepeatNearest;
	}

	private int colorSamplerFor(final Target t, final boolean wantMip) {
		if (t == null) {
			return this.samplerLinear;
		}
		if (!filterable(t)) {
			return this.samplerNearest;
		}
		boolean useMip = t.mipmap && wantMip;
		if (t.nearest) {
			return useMip ? this.samplerNearestMip : this.samplerNearest;
		}
		return useMip ? this.samplerMip : this.samplerLinear;
	}

	private int shadowSamplerFor(final int shadowIdx, final int samplerGlType) {
		int sIdx = shadowIdx == 1 ? 1 : 0;
		boolean nearest = this.directives.shadowTexNearest[sIdx];
		if (samplerGlType == T_SAMPLER_2D_SHADOW) {
			return nearest ? this.samplerShadowNearest : this.samplerShadowLinear;
		}
		// WebGL2 / OpenGL ES 3.0 §3.8.13: DEPTH_COMPONENT32F with GL_LINEAR and COMPARE_MODE == NONE
		// is texture-incomplete and samples as (0,0,0,1). Non-comparison shadowtex reads must use NEAREST.
		return this.samplerNearest;
	}

	private int shadowColorSamplerFor(final int idx) {
		if (idx < 0 || idx >= this.shadowColorFmts.length) {
			return this.samplerLinear;
		}
		if (!filterableFormat(this.shadowColorFmts[idx])) {
			return this.samplerNearest;
		}
		boolean mip = this.directives.shadowColorMipmap[idx];
		boolean nearest = this.directives.shadowColorNearest[idx];
		if (nearest) {
			return mip ? this.samplerNearestMip : this.samplerNearest;
		}
		return mip ? this.samplerMip : this.samplerLinear;
	}

	private Pass pass(final String name, final String vs, final String fs, final int[] drawBuffers) {
		Pending pd = this.startPass(name, vs, fs, drawBuffers, null, null, null);
		return pd == null ? null : this.finishPass(pd);
	}

	private boolean alphaTestNext;
	private String alphaTestDirectiveNext;

	/** {@code ?packhoist=0} leaves implicit-derivative lookups in branches as the pack wrote them (see {@link GlslDerivativeHoist}). */
	public static boolean derivativeHoist = true;
	/** {@code ?packpar=1}: repaired programs link in parallel (see {@link #repairStep}). */
	public static boolean parallelRepair = true;
	private int hoistLod0;
	private int hoistHoisted;
	private int hoistKept;

	/**
	 * Whether {@code texture()} on this sampler reads level 0 whatever the derivatives: the
	 * textures this runtime never samples with a mipmap filter. Anything not listed is treated as
	 * mipmapped, which is always safe.
	 */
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

	// Fragment shaders with discard + depth write disable early-Z on ANGLE D3D11; zeroing outputs in
	// a depth-only variant lets the driver DCE shading, then the main pass shades visible pixels at EQUAL.
	/** {@code ?packprepass=0} turns the pre-pass off. */
	public static boolean depthPrepass = true;
	/** {@code ?packprepassmin=N}: skip pre-pass for terrain fragment shaders shorter than this. */
	public static int prepassMinChars = 40000;

	private boolean prepassMode;
	private boolean prepassDone;
	private boolean prepassLogged;
	private boolean lodDrawActive;
	private boolean lodGrainSampler;

	private static final Pattern OUT_DECLARATION = Pattern.compile(
		"(?m)^[ \\t]*(?:layout\\s*\\([^)]*\\)\\s*)?out\\s+(?:(?:highp|mediump|lowp)\\s+)?(\\w+)\\s+(\\w+)\\s*;");

	private boolean wantsDepthPrepass(final WorldProgramGroup g) {
		return depthPrepass && g.terrainLayout && !g.isShadow && !g.source.name.equals("gbuffers_water")
			&& g.fragment != null && g.fragment.length() >= prepassMinChars;
	}

	/** {@code fs} with every output set to zero after its main has run; text is only appended, so line numbers hold. */
	static String depthOnlyFragment(final String fs) {
		Matcher m = MAIN_DECL.matcher(fs);
		if (!m.find()) {
			return fs;
		}
		StringBuilder tail = new StringBuilder();
		Matcher o = OUT_DECLARATION.matcher(fs);
		while (o.find()) {
			String zero = zeroOf(o.group(1));
			if (zero != null) {
				tail.append(' ').append(o.group(2)).append(" = ").append(zero).append(';');
			}
		}
		if (tail.length() == 0) {
			return fs;
		}
		return fs.substring(0, m.start()) + "void iris_depthMain()" + fs.substring(m.end())
			+ "\nvoid main() { iris_depthMain();" + tail + " }\n";
	}

	private static String zeroOf(final String type) {
		switch (type) {
			case "float": return "0.0";
			case "int": return "0";
			case "uint": return "0u";
			case "vec2": case "vec3": case "vec4": return type + "(0.0)";
			case "ivec2": case "ivec3": case "ivec4": return type + "(0)";
			case "uvec2": case "uvec3": case "uvec4": return type + "(0u)";
			default: return null;
		}
	}

	private Pending createPending(final String name, final int program, final int[] drawBuffers,
		final PackPrograms.Program source, final boolean hasCustomAlphaTest, final boolean entity) {
		Pending pd = new Pending();
		pd.name = name;
		pd.program = program;
		pd.vsShader = this.lastVsShader;
		pd.fsShader = this.lastFsShader;
		if (entity) {
			pd.linkingEntity = true;
			pd.entityLocations = this.entityLocations != null ? this.entityLocations.clone() : null;
		}
		pd.drawBuffers = drawBuffers;
		pd.source = source;
		pd.vertexSource = this.lastVertexSource;
		pd.fragmentSource = this.lastFragmentSource;
		pd.hasCustomAlphaTest = hasCustomAlphaTest;
		pd.unboundColorLoc = this.lastUnboundColorLoc;
		pd.unboundNormalLoc = this.lastUnboundNormalLoc;
		pd.uv2iLoc = this.lastUv2iLoc;
		return pd;
	}

	private Pending startDepthOnlyVariant(final WorldProgramGroup g, final Pending mainPd) {
		CachedPassSource cached = this.cachedPassSources == null ? null
			: this.cachedPassSources.get("D:" + g.source.name);
		String depthVert;
		String depthFrag;
		if (cached != null && cached.vertex != null && cached.fragment != null && cached.marksScene == g.marksScene) {
			depthVert = cached.vertex;
			depthFrag = cached.fragment;
		} else {
			// Reuse mainPd's already-hoisted/alpha-tested/fixed-point fragment source directly
			depthVert = mainPd.vertexSource;
			depthFrag = depthOnlyFragment(mainPd.fragmentSource);
		}
		int program = this.startLink(depthVert, depthFrag, mainPd.name);
		if (program == 0) {
			return null;
		}
		Pending pd = this.createPending(mainPd.name, program, mainPd.drawBuffers, mainPd.source, mainPd.hasCustomAlphaTest, false);
		pd.isWorldPass = true;
		pd.marksScene = g.marksScene;
		pd.isDepthOnly = true;
		return pd;
	}

	private void discardPending(final Pending pd) {
		if (pd.vsShader != 0) {
			GlApi.glDeleteShader(pd.vsShader);
			pd.vsShader = 0;
		}
		if (pd.fsShader != 0) {
			GlApi.glDeleteShader(pd.fsShader);
			pd.fsShader = 0;
		}
		// After a failed repair the program is already gone and its id may belong to another program.
		if (!pd.repairFailed && pd.program != 0) {
			GlApi.glDeleteProgram(pd.program);
			pd.program = 0;
		}
	}

	// If main only compiled after GlslFixer repairs, rebuild the depth-only variant from those fixed sources
	private Pass finishDepthOnlyVariant(final Pending pd, final Pass main, final boolean mainFixed) {
		if (pd == null) {
			return null;
		}
		if (main == null) {
			this.discardPending(pd);
			return null;
		}
		Pending use = pd;
		if (mainFixed) {
			this.discardPending(pd);
			boolean savedEntity = this.linkingEntity;
			this.linkingEntity = false;
			int program;
			try {
				program = this.startLink(main.vertexSource, depthOnlyFragment(main.fragmentSource), main.name);
			} finally {
				this.linkingEntity = savedEntity;
			}
			if (program == 0) {
				return null;
			}
			use = this.createPending(pd.name, program, pd.drawBuffers, pd.source, pd.hasCustomAlphaTest, false);
			use.isWorldPass = pd.isWorldPass;
			use.marksScene = pd.marksScene;
			use.isDepthOnly = true;
		}
		Pass p = this.finishPass(use);
		if (p == null) {
			this.log.add(main.name + ": no depth-only variant; drawn without the depth pre-pass");
		}
		return p;
	}

	private Pending startCachedPass(final String name, final CachedPassSource cached, final int[] drawBuffers,
		final PackPrograms.Program source) {
		this.alphaTestNext = false;
		this.alphaTestDirectiveNext = null;
		int program = this.startLink(cached.vertex, cached.fragment, name);
		if (program == 0) {
			return null;
		}
		return this.createPending(name, program, drawBuffers, source, cached.hasCustomAlphaTest, this.linkingEntity);
	}

	private Pending startPass(final String name, final String vs, final String fs, final int[] drawBuffers,
		final Map<Integer, String> outputs, final Map<Integer, String> outputTypes, final PackPrograms.Program source) {
		boolean own = !name.startsWith("shaderpack_") && !name.equals("final");
		String frag = fs;
		this.currentPassMipmapMask = source != null ? source.mipmapMask : 0;
		if (derivativeHoist && !name.startsWith("shaderpack_")) {
			GlslDerivativeHoist.Result hoist = GlslDerivativeHoist.rewrite(frag, this::samplerIsSingleLevel);
			frag = hoist.source;
			this.hoistLod0 += hoist.lod0;
			this.hoistHoisted += hoist.hoisted;
			this.hoistKept += hoist.kept;
		}
		boolean customAlpha = false;
		if (own && this.alphaTestNext && outputs != null && outputs.get(0) != null) {
			String out0Type = outputTypes == null ? null : outputTypes.get(0);
			if (hasFloatAlpha(out0Type)) {
				String dir = this.alphaTestDirectiveNext;
				if (dir != null && !dir.trim().isEmpty()) {
					customAlpha = true;
				}
				frag = alphaTest(frag, outputs.get(0), dir);
			}
		}
		this.alphaTestNext = false;
		this.alphaTestDirectiveNext = null;
		boolean isShadow = name.startsWith("shadow");
		String finalFrag = own && !isShadow ? this.emulateFixedPoint(frag, drawBuffers, outputs, outputTypes) : frag;
		int program = this.startLink(vs, finalFrag, name);
		if (program == 0) {
			return null;
		}
		return this.createPending(name, program, drawBuffers, source, customAlpha, this.linkingEntity);
	}

	private boolean startRepair(final Pending pd, int vs, int fs, final boolean vsOk, final boolean fsOk) {
		String name = pd.name;
		int program = pd.program;
		String vsErr = !vsOk && vs != 0 ? GlApi.glGetShaderInfoLog(vs) : "";
		String fsErr = !fsOk && fs != 0 ? GlApi.glGetShaderInfoLog(fs) : "";
		if (program != 0) {
			GlApi.glDeleteProgram(program);
			pd.program = 0;
		}
		if (!vsOk) {
			if (vs != 0) {
				GlApi.glDeleteShader(vs);
			}
			vs = this.compileAfterError(VERTEX_SHADER, pd.vertexSource, name + ".vsh", vsErr);
			if (vs != 0) {
				pd.vertexSource = this.lastSource;
			}
		}
		if (!fsOk) {
			if (fs != 0) {
				GlApi.glDeleteShader(fs);
			}
			fs = vs == 0 ? 0 : this.compileAfterError(FRAGMENT_SHADER, pd.fragmentSource, name + ".fsh", fsErr);
			if (fs != 0) {
				pd.fragmentSource = this.lastSource;
			}
		}
		if (vs == 0 || fs == 0) {
			if (vs != 0) {
				GlApi.glDeleteShader(vs);
			}
			if (fs != 0) {
				GlApi.glDeleteShader(fs);
			}
			pd.repairFailed = true;
			return false;
		}
		program = GlApi.glCreateProgram();
		GlApi.glAttachShader(program, vs);
		GlApi.glAttachShader(program, fs);
		this.bindProgramAttributes(program, name, pd.linkingEntity, pd.entityLocations);
		pd.unboundColorLoc = this.lastUnboundColorLoc;
		pd.unboundNormalLoc = this.lastUnboundNormalLoc;
		pd.uv2iLoc = this.lastUv2iLoc;
		GlApi.glLinkProgram(program);
		GlApi.glDeleteShader(vs);
		GlApi.glDeleteShader(fs);
		pd.program = program;
		return true;
	}

	private List<Pending> repairList;
	private int repairIndex;

	/** {@code ?packpar=1}: time-sliced (~6 ms) repair and re-link of failed programs; true while work remains. */
	public boolean repairStep() {
		if (this.repairList == null) {
			this.repairList = this.pendings();
			this.repairIndex = 0;
		}
		long until = System.currentTimeMillis() + 6L;
		while (this.repairIndex < this.repairList.size()) {
			Pending pd = this.repairList.get(this.repairIndex++);
			int vs = pd.vsShader;
			int fs = pd.fsShader;
			if (pd.repaired || pd.repairFailed || pd.program == 0 || GlApi.glGetProgrami(pd.program, LINK_STATUS) != 0) {
				continue;
			}
			boolean vsOk = vs != 0 && GlApi.glGetShaderi(vs, COMPILE_STATUS) != 0;
			boolean fsOk = fs != 0 && GlApi.glGetShaderi(fs, COMPILE_STATUS) != 0;
			if (vsOk && fsOk) {
				continue;
			}
			pd.vsShader = 0;
			pd.fsShader = 0;
			if (this.startRepair(pd, vs, fs, vsOk, fsOk)) {
				pd.repaired = true;
			} else {
				pd.repairFailed = true;
			}
			if (System.currentTimeMillis() >= until) {
				break;
			}
		}
		if (this.repairIndex >= this.repairList.size()) {
			this.repairList = null;
			return false;
		}
		return true;
	}

	private Pass finishPass(final Pending pd) {
		String name = pd.name;
		int program = pd.program;
		int[] drawBuffers = pd.drawBuffers == null ? new int[0] : pd.drawBuffers;
		int vs = pd.vsShader;
		int fs = pd.fsShader;
		pd.vsShader = 0;
		pd.fsShader = 0;
		if (pd.repairFailed || program == 0) {
			return null;
		}
		if (pd.repaired && GlApi.glGetProgrami(program, LINK_STATUS) == 0) {
			this.log.add(name + ": link failed: " + firstLines(GlApi.glGetProgramInfoLog(program), 3));
			GlApi.glDeleteProgram(program);
			pd.program = 0;
			return null;
		}
		if (GlApi.glGetProgrami(program, LINK_STATUS) == 0) {
			boolean vsOk = vs != 0 && GlApi.glGetShaderi(vs, COMPILE_STATUS) != 0;
			boolean fsOk = fs != 0 && GlApi.glGetShaderi(fs, COMPILE_STATUS) != 0;
			if (!vsOk || !fsOk) {
				if (!this.startRepair(pd, vs, fs, vsOk, fsOk)) {
					return null;
				}
				program = pd.program;
				if (GlApi.glGetProgrami(program, LINK_STATUS) == 0) {
					this.log.add(name + ": link failed: " + firstLines(GlApi.glGetProgramInfoLog(program), 3));
					GlApi.glDeleteProgram(program);
					pd.program = 0;
					return null;
				}
			} else {
				if (vs != 0) {
					GlApi.glDeleteShader(vs);
				}
				if (fs != 0) {
					GlApi.glDeleteShader(fs);
				}
				this.log.add(name + ": link failed: " + firstLines(GlApi.glGetProgramInfoLog(program), 3));
				GlApi.glDeleteProgram(program);
				pd.program = 0;
				return null;
			}
		} else {
			if (vs != 0) {
				GlApi.glDeleteShader(vs);
			}
			if (fs != 0) {
				GlApi.glDeleteShader(fs);
			}
		}
		Pass pass = new Pass();
		pass.name = name;
		pass.vertexSource = pd.vertexSource;
		pass.fragmentSource = pd.fragmentSource;
		pass.program = program;
		pass.drawBuffers = drawBuffers;
		pass.isWorldPass = pd.isWorldPass;
		pass.marksScene = pd.marksScene;
		pass.hasCustomAlphaTest = pd.hasCustomAlphaTest;
		pass.isDepthOnly = pd.isDepthOnly;
		pass.postOrderIndex = pd.postOrderIndex;
		pass.unboundColorLoc = pd.unboundColorLoc;
		pass.unboundNormalLoc = pd.unboundNormalLoc;
		pass.uv2iLoc = pd.uv2iLoc;
		pass.mipmapMask = pd.source != null ? pd.source.mipmapMask : 0;
		pass.hasDiscard = WebGpuShaderPackRuntime.hasDiscardStatement(pd.fragmentSource);
		pass.outputLocMask = computeOutputLocMask(pd.fragmentSource, pd.source, name);
		if (pd.source != null) {
			parseBlendDirectives(pass, pd.source.blend, pd.source.bufferBlends);
		}

		boolean internal = name.startsWith("shaderpack_");
		boolean isShadow = name.startsWith("shadow");
		if (!internal && !name.equals("final") && !isShadow) {
			for (int idx : drawBuffers) {
				if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) {
					this.target(idx);
				}
			}
		}

		GlStateManager._glUseProgram(program);
		boolean world = isWorldProgramName(name);
		if (world) {
			pass.globalsBlock = GlApi.glGetUniformBlockIndex(program, "iris_Globals");
			pass.chunkSectionBlock = GlApi.glGetUniformBlockIndex(program, "iris_ChunkSection");
			pass.dynTransformsBlock = GlApi.glGetUniformBlockIndex(program, "iris_DynamicTransforms");
			pass.vanillaDynTransformsBlock = GlApi.glGetUniformBlockIndex(program, "DynamicTransforms");
			pass.sectionTableBlock = GlApi.glGetUniformBlockIndex(program, "Web263SectionTable");
			if (pass.sectionTableBlock >= 0 && GlApi.terrainMultiDrawAvailable()) {
				GlApi.glUniformBlockBinding(program, pass.sectionTableBlock, GlApi.sectionTableBinding());
				GlApi.markProgramSectionTableReady(program);
				pass.multiDrawReady = true;
			}
		}
		// World programs share units 0..2 with vanilla's Sampler0/Sampler1/Sampler2
		String stage = ShaderPack.stageOf(name);
		pass.postStage = ShaderPack.postStage(stage);
		int unit = world ? 3 : 0;
		for (Object[] u : GlApi.activeUniforms(program)) {
			String uname = (String) u[0];
			int type = (Integer) u[1];
			if (uname.endsWith("[0]")) {
				uname = uname.substring(0, uname.length() - 3);
			}
			int location = GlApi.glGetUniformLocation(program, uname);
			if (location < 0) {
				continue;
			}
			if (isSampler(type) && world && (uname.equals("gtexture") || uname.equals("texture") || uname.equals("tex") || uname.equals("lightmap"))) {
				boolean atlas = !uname.equals("lightmap");
				pass.samplers.add(new int[] {-1, atlas ? K_ATLAS : K_LIGHTMAP, location, type});
				continue;
			}
			if (isSampler(type)) {
				int[] binding = world && (uname.equals("normals") || uname.equals("specular"))
					? new int[] {uname.equals("normals") ? K_FLAT_NORMAL : K_BLACK, 0}
					: this.samplerBinding(uname, type, internal, stage);
				GlApi.glUniform1i(location, unit);
				pass.samplers.add(binding.length > 2
					? new int[] {unit, binding[0], binding[1], type, binding[2]}
					: new int[] {unit, binding[0], binding[1], type});
				unit++;
				continue;
			}
			ShaderUniforms.UniformEntry entry = new ShaderUniforms.UniformEntry(uname, location, type);
			pass.uniforms.add(entry);
			if (PER_DRAW_UNIFORM_NAMES.contains(uname)) {
				pass.perDrawUniforms.add(entry);
			}
		}
		if (world) {
			// Reserve a dedicated unit for fallback white lightmap when an emissive pipeline omits Sampler2
			pass.fallbackLightUnit = unit < maxTexUnits ? unit : 2;
		}
		if (unit > 16) {
			this.log.add(name + ": uses " + unit + " samplers; WebGL2 guarantees 16");
		}
		pass.samplerArray = pass.samplers.isEmpty() ? EMPTY_SAMPLERS : pass.samplers.toArray(new int[0][]);
		return pass;
	}

	private static String alphaTest(final String fs, final String out0, final String directive) {
		Matcher m = MAIN_DECL.matcher(fs);
		if (!m.find()) {
			return fs;
		}
		if (directive != null && !directive.trim().isEmpty()) {
			String d = directive.trim();
			String upper = d.toUpperCase(Locale.ROOT);
			if (upper.equals("OFF") || upper.equals("FALSE") || upper.equals("ALWAYS")) {
				return fs;
			}
			if (upper.equals("NEVER")) {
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

	private static void parseBlendDirectives(final Pass pass, final String globalBlend, final Map<Integer, String> bufferBlends) {
		if (globalBlend != null && !globalBlend.trim().isEmpty()) {
			String g = globalBlend.trim();
			if (g.equalsIgnoreCase("off")) {
				pass.hasCustomBlend = true;
				pass.blendOff = true;
			} else {
				int[] factors = parseBlendFactors(g);
				if (factors != null) {
					pass.hasCustomBlend = true;
					pass.globalBlend = factors;
				}
			}
		}
		if (bufferBlends != null && !bufferBlends.isEmpty()) {
			int[][] parsed = new int[ShaderPack.MAX_COLOR_TARGETS][];
			boolean any = false;
			for (Map.Entry<Integer, String> e : bufferBlends.entrySet()) {
				int idx = e.getKey();
				if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS) {
					continue;
				}
				String v = e.getValue().trim();
				if (v.equalsIgnoreCase("off")) {
					parsed[idx] = new int[0];
					any = true;
				} else {
					int[] factors = parseBlendFactors(v);
					if (factors != null) {
						parsed[idx] = factors;
						any = true;
					}
				}
			}
			if (any) {
				pass.hasCustomBlend = true;
				pass.perBufferBlendByIdx = parsed;
			}
		}
	}

	private static int[] parseBlendFactors(final String spec) {
		String[] parts = spec.trim().split("\\s+");
		if (parts.length < 2) {
			return null;
		}
		int sRgb = blendFactor(parts[0]);
		int dRgb = blendFactor(parts[1]);
		if (sRgb < 0 || dRgb < 0) {
			return null;
		}
		int sA = parts.length >= 4 ? blendFactor(parts[2]) : sRgb;
		int dA = parts.length >= 4 ? blendFactor(parts[3]) : dRgb;
		if (sA < 0 || dA < 0) {
			sA = sRgb;
			dA = dRgb;
		}
		return new int[] {sRgb, dRgb, sA, dA};
	}

	private static int blendFactor(final String raw) {
		String s = raw.toUpperCase(Locale.ROOT);
		if (s.startsWith("GL_")) {
			s = s.substring(3);
		}
		switch (s) {
			case "ZERO": return 0;
			case "ONE": return 1;
			case "SRC_COLOR": return 768;
			case "ONE_MINUS_SRC_COLOR": return 769;
			case "SRC_ALPHA": return 770;
			case "ONE_MINUS_SRC_ALPHA": return 771;
			case "DST_ALPHA": return 772;
			case "ONE_MINUS_DST_ALPHA": return 773;
			case "DST_COLOR": return 774;
			case "ONE_MINUS_DST_COLOR": return 775;
			case "SRC_ALPHA_SATURATE": return 776;
			default: return -1;
		}
	}

	private void disableAllBlend() {
		GlStateManager.current()._disableBlend(0);
		if (this.hasIndexedBlend) {
			for (int i = 1; i < this.maxDrawBuffers; i++) {
				GlStateManager.current()._disableBlend(i);
			}
		}
	}

	private static int[] extractPipelineBlend(final com.mojang.renderpearl.frontend.FrontendRenderPipeline frontend) {
		if (frontend == null) {
			return null;
		}
		List<com.mojang.renderpearl.api.pipeline.ColorTargetState> states = frontend.colorTargetStates();
		if (states == null || states.isEmpty() || states.get(0) == null) {
			return null;
		}
		java.util.Optional<com.mojang.renderpearl.api.pipeline.BlendFunction> opt = states.get(0).blendFunction();
		if (opt.isEmpty()) {
			return null;
		}
		com.mojang.renderpearl.api.pipeline.BlendFunction bf = opt.get();
		int sRgb = glBlendFactor(bf.color().sourceFactor());
		int dRgb = glBlendFactor(bf.color().destFactor());
		int sA = glBlendFactor(bf.alpha().sourceFactor());
		int dA = glBlendFactor(bf.alpha().destFactor());
		if (sRgb < 0 || dRgb < 0 || sA < 0 || dA < 0) {
			return ALPHA_BLEND_FACTORS;
		}
		return new int[] {sRgb, dRgb, sA, dA};
	}

	private static int glBlendFactor(final com.mojang.renderpearl.api.pipeline.BlendFactor f) {
		if (f == null) {
			return -1;
		}
		switch (f) {
			case ZERO: return 0;
			case ONE: return 1;
			case SRC_COLOR: return 768;
			case ONE_MINUS_SRC_COLOR: return 769;
			case SRC_ALPHA: return 770;
			case ONE_MINUS_SRC_ALPHA: return 771;
			case DST_ALPHA: return 772;
			case ONE_MINUS_DST_ALPHA: return 773;
			case DST_COLOR: return 774;
			case ONE_MINUS_DST_COLOR: return 775;
			case SRC_ALPHA_SATURATE: return 776;
			default: return -1;
		}
	}

	private boolean canBlendTarget(final Target t) {
		return t == null || (t.format.intKind == 0 && (t.format.type != FLOAT || GlApi.hasFloatBlend()));
	}

	private void applyBlend(final Pass p) {
		this.applyBlend(p, null);
	}

	private void applyBlend(final Pass p, final int[] defaultBlend) {
		int[] base = p.hasCustomBlend
			? (p.blendOff ? null : (p.globalBlend != null ? p.globalBlend : defaultBlend))
			: defaultBlend;
		boolean anyOverride = p.hasCustomBlend && p.perBufferBlendByIdx != null;
		if (base == null && !anyOverride) {
			this.disableAllBlend();
			return;
		}
		GlStateManager.current()._blendEquationSeparate(FUNC_ADD, FUNC_ADD);
		int[] db = p.drawBuffers;
		int len = db == null ? 0 : Math.min(db.length, this.maxDrawBuffers);
		if (!this.hasIndexedBlend) {
			int[] f = base;
			boolean off = base == null;
			if (anyOverride && len > 0 && db[0] >= 0 && db[0] < ShaderPack.MAX_COLOR_TARGETS) {
				int[] b0 = p.perBufferBlendByIdx[db[0]];
				if (b0 != null) {
					off = b0.length == 0;
					f = off ? null : b0;
				}
			}
			Target t0 = len > 0 && db[0] >= 0 && db[0] < ShaderPack.MAX_COLOR_TARGETS ? this.targets[db[0]] : null;
			if (!off && f != null && this.canBlendTarget(t0)) {
				GlStateManager.current()._enableBlend(0);
				GlStateManager.current()._blendFuncSeparate(f[0], f[1], f[2], f[3]);
			} else {
				GlStateManager.current()._disableBlend(0);
			}
			return;
		}
		// Keep GlStateManager.BLEND synced with attachment 0 so non-indexed callers and vanilla passthrough draws
		// never see a stale cache after per-buffer overrides.
		int[] f0 = null;
		if (len > 0 && db[0] >= 0 && db[0] < ShaderPack.MAX_COLOR_TARGETS) {
			int col0 = db[0];
			if (this.canBlendTarget(this.targets[col0])) {
				f0 = base;
				if (anyOverride) {
					int[] ov0 = p.perBufferBlendByIdx[col0];
					if (ov0 != null) {
						f0 = ov0.length == 0 ? null : ov0;
					}
				}
			}
		}
		if (f0 != null) {
			GlStateManager.current()._enableBlend(0);
			GlStateManager.current()._blendFuncSeparate(f0[0], f0[1], f0[2], f0[3]);
			if (this.indexedBlendFuncDirty) {
				GlApi.glBlendFuncSeparate(f0[0], f0[1], f0[2], f0[3]);
				this.indexedBlendFuncDirty = false;
			}
		} else {
			GlStateManager.current()._disableBlend(0);
		}
		boolean needPerBufFunc = anyOverride || this.indexedBlendFuncDirty || f0 == null;
		for (int i = 1; i < len; i++) {
			int colIdx = db[i];
			if (colIdx < 0 || colIdx >= ShaderPack.MAX_COLOR_TARGETS) {
				GlStateManager.current()._disableBlend(i);
				continue;
			}
			Target t = this.targets[colIdx];
			if (!this.canBlendTarget(t)) {
				GlStateManager.current()._disableBlend(i);
				continue; // WebGL2 disallows blending on integer or non-blendable float render targets
			}
			int[] f = base;
			if (anyOverride) {
				int[] ov = p.perBufferBlendByIdx[colIdx];
				if (ov != null) {
					f = ov.length == 0 ? null : ov;
				}
			}
			if (f != null) {
				GlStateManager.current()._enableBlend(i);
				if (needPerBufFunc && (f0 == null || f[0] != f0[0] || f[1] != f0[1] || f[2] != f0[2] || f[3] != f0[3])) {
					GlApi.glBlendFuncSeparateiARB(i, f[0], f[1], f[2], f[3]);
					this.indexedBlendFuncDirty = true;
				}
			} else {
				GlStateManager.current()._disableBlend(i);
			}
		}
		for (int i = Math.max(1, len); i < this.maxDrawBuffers; i++) {
			GlStateManager.current()._disableBlend(i);
		}
	}

	// SPIR-V attribute locations for {Position, Color, UV0, UV2, Normal}
	private static int[] pipelineLayout(final Object backend, final com.mojang.blaze3d.pipeline.RenderPipeline rp) {
		int[] out = {-1, -1, -1, -1, -1};
		if (!(backend instanceof com.mojang.renderpearl.backend.opengl.GlRenderPipeline gl)) {
			return new int[] {0, 1, 2, 4, 5};
		}
		int[] offsets = gl.vertexArray().web263Offsets;
		int[] want = {0, 12, 16, 28, 32}; // fallback ENTITY byte offsets
		if (rp != null && !rp.getVertexFormatBindings().isEmpty()) {
			com.mojang.blaze3d.vertex.VertexFormat vf = rp.getVertexFormatBinding(0);
			if (vf != null) {
				String[] names = {"Position", "Color", "UV0", "UV2", "Normal"};
				for (int i = 0; i < names.length; i++) {
					com.mojang.blaze3d.vertex.VertexFormatElement el = vf.getElement(names[i]);
					want[i] = el != null ? el.offset() : -1;
				}
			}
		}
		for (int i = 0; i < want.length; i++) {
			if (want[i] < 0) {
				continue;
			}
			for (int loc = 0; loc < offsets.length; loc++) {
				if (offsets[loc] == want[i]) {
					out[i] = loc;
					break;
				}
			}
		}
		return out;
	}

	private Pending startEntityVariant(final WorldProgramGroup group, final int[] layout) {
		this.entityLocations = layout;
		this.linkingEntity = true;
		try {
			CachedPassSource cached = this.cachedPassSources == null ? null
				: this.cachedPassSources.get("E:" + group.source.name + ":" + Arrays.toString(layout));
			Pending pd;
			if (cached != null && cached.vertex != null && cached.fragment != null && cached.marksScene == group.marksScene) {
				pd = this.startCachedPass(group.source.name, cached, group.source.drawBuffers, group.source);
			} else {
				this.alphaTestNext = true;
				this.alphaTestDirectiveNext = group.source.alphaTest;
				pd = this.startPass(group.source.name, group.source.vertex, group.fragment,
					group.source.drawBuffers, group.source.outputs, group.source.outputTypes, group.source);
			}
			if (pd != null) {
				pd.isWorldPass = true;
				pd.marksScene = group.marksScene;
			}
			return pd;
		} finally {
			this.linkingEntity = false;
		}
	}

	private Pass entityVariant(final WorldProgramGroup group, final int[] layout, final String key) {
		Pass p = group.variants.get(key);
		if (p != null || group.variants.containsKey(key)) {
			return p;
		}
		Pending pd = group.pendingVariants.get(key);
		if (pd == null) {
			pd = this.startEntityVariant(group, layout);
			if (pd == null) {
				group.variants.put(key, null);
				return null;
			}
			group.pendingVariants.put(key, pd);
		}
		if (!GlApi.glProgramDone(pd.program)) {
			return null;
		}
		group.pendingVariants.remove(key);
		p = this.finishPass(pd);
		group.variants.put(key, p);
		if (p != null) {
			if (this.worldUniforms != null) {
				this.worldUniforms.registerPassUniforms(p.uniforms);
			}
			this.log.add(group.source.name + " linked for attribute layout " + key);
		}
		return p;
	}

	private static boolean isSampler(final int type) {
		return type == 35678 || type == 35679 || type == 35680 || type == 35682 || type == 36289 || type == 36292
			|| type == 36293 || (type >= 36298 && type <= 36311);
	}

	private int[] samplerBinding(final String name, final int type, final boolean internal, final String stage) {
		if (internal) {
			if (name.equals("iris_SceneColor")) {
				return new int[] {K_MAIN, 0};
			}
			if (name.equals("iris_SceneDepth")) {
				return new int[] {K_MAIN_DEPTH, 0};
			}
		}
		if (type != T_SAMPLER_2D && type != T_SAMPLER_2D_SHADOW && type != T_ISAMPLER_2D && type != T_USAMPLER_2D) {
			return new int[] {K_NONE, 0};
		}
		if (name.equals("iris_BlockIdTable")) {
			return new int[] {K_BLOCK_ID, 0};
		}
		Integer custom = this.customBySampler.get(stage + ":" + name);
		boolean inheritComposite = custom == null && stage.equals("final");
		if (inheritComposite) {
			custom = this.customBySampler.get("composite:" + name);
		} else if (custom == null && stage.equals("shadow")) {
			custom = this.customBySampler.get("gbuffers:" + name);
		}
		int color = ShaderPack.colorTargetIndex(name);
		if (custom != null && (color < 0 || !(inheritComposite || ShaderPack.isPostTexture(stage)))) {
			return new int[] {K_CUSTOM, custom};
		}
		if (color >= 0) {
			this.target(color);
			return custom == null ? new int[] {K_COLOR, color} : new int[] {K_COLOR, color, custom};
		}
		int shadowColor = ShaderPack.shadowColorTargetIndex(name);
		if (shadowColor >= 0) {
			this.usedShadowColors[shadowColor] = true;
			return new int[] {K_SHADOW_COLOR, shadowColor};
		}
		switch (name) {
			case "depthtex0":
			case "gdepthtex":
				if (stage.equals("gbuffers")) {
					this.needsOpaqueDepth = true;
				}
				return new int[] {K_DEPTH, 0};
			case "depthtex1":
			case "depthtex2":
				this.needsOpaqueDepth = true;
				return new int[] {K_DEPTH, 1};
			case "noisetex":
				return new int[] {K_NOISE, 0};
			case "shadow":
			case "shadowtex0":
			case "shadowtex0HW":
				return new int[] {K_SHADOW, 0};
			case "watershadow":
			case "shadowtex1":
			case "shadowtex1HW":
				return new int[] {K_SHADOW, 1};
			default:
				return new int[] {K_BLACK, 0};
		}
	}

	private Target target(final int index) {
		Target t = this.targets[index];
		if (t == null) {
			boolean float32Ok = GlApi.hasFloatBlend() && GlApi.hasFloatLinear();
			boolean targetWantsMip = this.directives.mipmap[index] && (this.anyPassMipmapMask & (1 << index)) != 0;
			Format fmt = format(this.directives.formats[index], this.floatTargets, float32Ok, targetWantsMip);
			t = new Target(index, fmt);
			t.mipmap = targetWantsMip && filterable(t);
			t.nearest = this.directives.nearest[index] || !filterable(t);
			Boolean clear = this.directives.clear[index];
			t.clear = clear == null || clear;
			float[] c = this.directives.clearColor[index];
			t.clearColor = c != null ? c.clone() : index == 1 ? new float[] {1, 1, 1, 1} : new float[] {0, 0, 0, 0};
			for (int k = 0; k < 4; k++) {
				t.clearColorInt[k] = (int) t.clearColor[k];
			}
			t.needsAlt = this.needsAlt(index);
			this.targets[index] = t;
			if (this.width > 0 && this.height > 0) {
				int tw = this.width;
				int th = this.height;
				ShaderPack.BufferSize bs = this.directives.bufferSizes[index];
				if (bs != null) {
					tw = bs.relative ? Math.max(1, Math.round(this.width * bs.width)) : Math.max(1, Math.round(bs.width));
					th = bs.relative ? Math.max(1, Math.round(this.height * bs.height)) : Math.max(1, Math.round(bs.height));
				}
				t.main = colorTexture(t, tw, th);
				t.alt = altTexture(t, tw, th);
				t.width = tw;
				t.height = th;
				this.clearTargetBothOnResize(t);
			}
		}
		return t;
	}

	// Before buildFinish every target counts as written (pair); after it, only targets that actually require ping-ponging
	private boolean needsAlt(final int index) {
		if (this.fullScreenWritten == null || this.fullScreenWritten[index] || (this.translucentReadWriteMask & (1 << index)) != 0) {
			return true;
		}
		Boolean clear = this.directives.clear[index];
		return clear != null && !clear;
	}

	private static int altTexture(final Target t, final int w, final int h) {
		return sharedAlt && !t.needsAlt ? t.main : colorTexture(t, w, h);
	}

	private static void deleteTargetTextures(final Target t) {
		deleteTexture(t.main);
		if (t.alt != t.main) {
			deleteTexture(t.alt);
		}
	}

	private void ensureSize(final int w, final int h) {
		if (w == this.width && h == this.height) {
			return;
		}
		this.width = w;
		this.height = h;
		this.resizeGen++;
		this.clearStaleMips();
		this.destroyBlitFbos();

		for (ClearBatch batch : this.clearBatches) {
			deleteFramebuffer(batch.fbo);
			if (batch.altFbo != 0) {
				deleteFramebuffer(batch.altFbo);
			}
		}
		this.clearBatches.clear();

		if (this.depthTex != 0) {
			deleteTexture(this.depthTex);
		}
		this.depthTex = depthTexture(w, h);
		if (this.depthTexOpaque != 0) {
			deleteTexture(this.depthTexOpaque);
			this.depthTexOpaque = 0;
		}
		if (this.sceneRedirect != null && this.needsOpaqueDepth) {
			this.depthTexOpaque = depthTexture(w, h);
		}

		Map<Long, List<Target>> clearGroups = new LinkedHashMap<>();
		for (Target t : this.targets) {
			if (t == null) {
				continue;
			}
			if (t.main != 0) {
				deleteTargetTextures(t);
			}
			int tw = w;
			int th = h;
			ShaderPack.BufferSize bs = this.directives.bufferSizes[t.index];
			if (bs != null) {
				tw = bs.relative ? Math.max(1, Math.round(w * bs.width)) : Math.max(1, Math.round(bs.width));
				th = bs.relative ? Math.max(1, Math.round(h * bs.height)) : Math.max(1, Math.round(bs.height));
			}
			t.main = colorTexture(t, tw, th);
			t.alt = altTexture(t, tw, th);
			t.width = tw;
			t.height = th;
			this.clearTargetBothOnResize(t);
			if (t.clear) {
				long dimKey = ((long) tw << 32) | (th & 0xFFFFFFFFL);
				clearGroups.computeIfAbsent(dimKey, k -> new ArrayList<>()).add(t);
			}
		}

		for (List<Target> group : clearGroups.values()) {
			int n = group.size();
			for (int off = 0; off < n; off += this.maxDrawBuffers) {
				int count = Math.min(this.maxDrawBuffers, n - off);
				Target[] batchTargets = new Target[count];
				boolean needAlt = false;
				for (int i = 0; i < count; i++) {
					batchTargets[i] = group.get(off + i);
					needAlt |= batchTargets[i].blendedWrite;
				}
				int mainFbo = this.buildClearBatchFbo(batchTargets, false);
				int altFbo = needAlt ? this.buildClearBatchFbo(batchTargets, true) : 0;
				this.clearBatches.add(new ClearBatch(mainFbo, altFbo, batchTargets));
			}
		}

		this.clearWorldFbos();
		this.invalidateAllPassFbos();
	}

	private int buildClearBatchFbo(final Target[] batchTargets, final boolean useAlt) {
		int fbo = GlApi.glGenFramebuffers();
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, fbo);
		int[] bufs = new int[batchTargets.length];
		for (int i = 0; i < batchTargets.length; i++) {
			Target t = batchTargets[i];
			GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + i, TEXTURE_2D, useAlt ? t.alt : t.main, 0);
			bufs[i] = COLOR_ATTACHMENT0 + i;
		}
		GlApi.glDrawBuffers(bufs);
		return fbo;
	}

	private void invalidateAllPassFbos() {
		for (Pass p : this.passes) {
			this.clearPassFbos(p);
		}
		for (WorldProgramGroup g : this.worldGroupsByProgram.values()) {
			if (g.terrainPass != null) {
				this.clearPassFbos(g.terrainPass);
				if (g.terrainPass.depthOnly != null) {
					this.clearPassFbos(g.terrainPass.depthOnly);
				}
			}
			for (Pass vp : g.variants.values()) {
				if (vp != null) {
					this.clearPassFbos(vp);
				}
			}
		}
		if (this.prep != null) {
			this.clearPassFbos(this.prep);
		}
		if (this.copy != null) {
			this.clearPassFbos(this.copy);
		}
		if (this.sceneRedirect != null) {
			this.clearPassFbos(this.sceneRedirect);
		}
	}

	private void clearPassFbos(final Pass p) {
		for (int i = 0, n = p.fboCache.size(); i < n; i++) {
			int fbo = p.fboCache.get(i).fbo;
			this.removeWorldFbo(fbo);
			deleteFramebuffer(fbo);
		}
		p.fboCache.clear();
		p.fboGen = -1;
	}

	/** {@code __minecraftTune('packStorage', 0/1)}: use immutable {@code glTexStorage2D} for target textures. */
	public static boolean exactStorage = true;

	private static int colorTexture(final Target t, final int w, final int h) {
		return colorTexture(t, w, h, t.mipmap);
	}

	private static int colorTexture(final Target t, final int w, final int h, final boolean mipmapped) {
		int tex = GlApi.glGenTextures();
		bindUnit0(tex);
		resetUnpack();
		int levels = mipmapped ? 32 - Integer.numberOfLeadingZeros(Math.max(w, h)) : 1;
		if (exactStorage) {
			GlApi.glTexStorage2D(TEXTURE_2D, levels, t.format.internal, w, h);
		} else {
			GlApi.glTexImage2D(TEXTURE_2D, 0, t.format.internal, w, h, 0, t.format.format, t.format.type, (ByteBuffer) null);
		}
		int filter = (t.nearest || !filterable(t)) ? NEAREST : LINEAR;
		GlApi.glTexParameteri(TEXTURE_2D, MIN_FILTER, filter);
		GlApi.glTexParameteri(TEXTURE_2D, MAG_FILTER, filter);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_S, CLAMP_TO_EDGE);
		GlApi.glTexParameteri(TEXTURE_2D, WRAP_T, CLAMP_TO_EDGE);
		return tex;
	}

	private void clearTargetBothOnResize(final Target t) {
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.clearFbo);
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, 0, 0);
		GlApi.glDrawBuffers(DRAW_BUF_0);
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, t.main, 0);
		clearBufferSlot(0, t);
		if (t.alt != t.main) {
			GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, t.alt, 0);
			clearBufferSlot(0, t);
		}
		GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, 0, 0);
	}

	private static void clearBufferSlot(final int slot, final Target t) {
		if (t.format.intKind == 1) {
			GlApi.glClearBufferiv(COLOR, slot, t.clearColorInt);
		} else if (t.format.intKind == 2) {
			GlApi.glClearBufferuiv(COLOR, slot, t.clearColorInt);
		} else {
			GlApi.glClearBufferfv(COLOR, slot, t.clearColor);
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
				if (t0.format.intKind != 0) {
					t0.clearColorInt[0] = (int) fog[0];
					t0.clearColorInt[1] = (int) fog[1];
					t0.clearColorInt[2] = (int) fog[2];
					t0.clearColorInt[3] = 1;
				}
			}
		}
		for (int b = 0, bn = this.clearBatches.size(); b < bn; b++) {
			ClearBatch batch = this.clearBatches.get(b);
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, batch.fbo);
			Target[] ts = batch.targets;
			for (int i = 0; i < ts.length; i++) {
				Target t = ts[i];
				if (t.index != this.sceneTarget || includeSceneTarget) {
					clearBufferSlot(i, t);
					if (t.mipmap && filterable(t)) {
						this.worldWrittenTargetsMask |= 1 << t.index;
					}
				}
			}
			if (batch.altFbo != 0) {
				GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, batch.altFbo);
				for (int i = 0; i < ts.length; i++) {
					Target t = ts[i];
					if (t.blendedWrite && (t.index != this.sceneTarget || includeSceneTarget)) {
						clearBufferSlot(i, t);
						if (t.mipmap && filterable(t) && t.alt != 0) {
							this.markColorMipStale(t, t.alt);
						}
					}
				}
			}
		}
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
			if (t != null && t.mipmap && filterable(t)) {
				int tex = this.flipped[i] ? t.alt : t.main;
				if (tex != 0) {
					this.markColorMipStale(t, tex);
				}
			}
		}
	}

	@Override
	public void render(final GpuTexture mainColor, final GpuTexture mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		if (GlTextureAccess.isGlTexture(mainColor) && GlTextureAccess.isGlTexture(mainDepth)) {
			this.render(GlTextureAccess.glId(mainColor), GlTextureAccess.glId(mainDepth), w, h, uniforms);
		}
	}

	public void render(final int mainColor, final int mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		if (this.broken) {
			return;
		}
		try {
			this.renderUnchecked(mainColor, mainDepth, w, h, uniforms);
		} catch (RuntimeException e) {
			this.broken = true;
			this.log.add("render failed: " + e);
			System.out.println("[shaderpack] render failed, turning the pack off for this session: " + e);
		} finally {
			resyncGlState();
		}
	}

	public boolean broken() {
		return this.broken;
	}

	private void renderUnchecked(final int mainColor, final int mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		this.worldFrame = false;
		this.lodDrawActive = false;
		this.lodGrainSampler = false;
		this.cloudDrawActive = false;
		ShaderPacks.atlasSampler = 0;
		uniforms.setRenderStage(ShaderUniforms.STAGE_NONE);
		boolean mid = this.midDeferred && this.width == w && this.height == h;
		boolean snapped = this.depthSnapshotted && this.width == w && this.height == h;
		this.midDeferred = false;
		this.depthSnapshotted = false;
		this.opaqueDepthValid = mid || snapped;

		this.disableAllBlend();
		GlStateManager.current()._disableCull();
		GlStateManager.current()._disableScissorTest();
		GlStateManager.current()._disablePolygonOffset();
		GlStateManager.current()._colorMaskAll(true, true, true, true);
		this.ensureSize(w, h);
		this.flushWorldWrittenMips();

		GlStateManager._glBindVertexArray(this.vao);
		GlApi.glVertexAttrib4f(2, 1.0F, 1.0F, 1.0F, 1.0F);
		GlApi.glVertexAttrib4f(3, 0.0F, 0.0F, 1.0F, 0.0F);
		GlApi.glVertexAttrib4f(4, 240.0F, 240.0F, 0.0F, 1.0F);
		this.invalidateGlShadow();

		if (mid) {
			// Deferred already ran before translucents: update depthtex0 with translucents (keeping opaque depth in depthTexOpaque when used)
			if (this.needsOpaqueDepth && this.depthTexOpaque == 0 && w > 0 && h > 0) {
				this.depthTexOpaque = depthTexture(w, h);
			}
			if (this.depthTexOpaque != 0) {
				int opaque = this.depthTex;
				this.depthTex = this.depthTexOpaque;
				this.depthTexOpaque = opaque;
			} else {
				this.opaqueDepthValid = false;
			}
			Target t0 = this.target(this.sceneTarget);
			uniforms.setKeepSky(0.0F);
			uniforms.setDirectScene(2.0F);
			GlStateManager.current()._colorMaskAll(false, false, false, false);
			GlStateManager.current()._enableDepthTest();
			GlStateManager.current()._depthFunc(ALWAYS);
			GlStateManager.current()._depthMask(true);
			this.scratchColors[0] = this.flipped[t0.index] ? t0.alt : t0.main;
			this.attach(this.prep, this.scratchColors, 1, this.depthTex);
			GlApi.glClearBufferfv(DEPTH, 0, DEPTH_ONE);
			this.draw(this.prep, mainColor, mainDepth, uniforms, w, h);
			uniforms.setDirectScene(0.0F);
			GlStateManager.current()._disableDepthTest();
			GlStateManager.current()._depthMask(false);
			GlStateManager.current()._colorMaskAll(true, true, true, true);
		} else {
			this.clearsAndDeferred(mainColor, mainDepth, w, h, uniforms);
		}

		int passIndex = 0;
		boolean finalRan = false;
		for (int i = 0, n = this.passes.size(); i < n; i++) {
			Pass p = this.passes.get(i);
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
			if (p.isFinal && debugShow >= 0) {
				continue;
			}
			if (p.isFinal) {
				this.applyBlend(p);
				this.scratchColors[0] = mainColor;
				this.attach(p, this.scratchColors, 1, 0);
				if (GlApi.canInvalidatePresentedColor() && !passHasAnyBlend(p) && !p.hasDiscard
					&& p.scaleX >= 1.0F && p.scaleY >= 1.0F && (p.outputLocMask & 1) != 0) {
					GlApi.glInvalidateFramebuffer(DRAW_FRAMEBUFFER, COLOR_ATTACHMENT0);
				}
				this.draw(p, mainColor, mainDepth, uniforms, w, h);
				if (p.hasCustomBlend) {
					this.disableAllBlend();
				}
				finalRan = true;
				continue;
			}
			this.runPass(p, mainColor, mainDepth, uniforms, w, h);
		}
		if (!finalRan) {
			int show = debugShow >= 0 && debugShow < ShaderPack.MAX_COLOR_TARGETS && this.targets[debugShow] != null
				? debugShow : this.sceneTarget;
			this.copySource = show;
			this.disableAllBlend();
			this.scratchColors[0] = mainColor;
			this.attach(this.copy, this.scratchColors, 1, 0);
			if (GlApi.canInvalidatePresentedColor()) {
				GlApi.glInvalidateFramebuffer(DRAW_FRAMEBUFFER, COLOR_ATTACHMENT0);
			}
			this.draw(this.copy, mainColor, mainDepth, uniforms, w, h);
		}

		// Persistent buffers (!clear) start the next frame in main; cached FBOs are keyed by texture ID so no invalidation needed
		for (Target t : this.targets) {
			if (t != null && !t.clear && this.flipped[t.index]) {
				int swap = t.main;
				t.main = t.alt;
				t.alt = swap;
				if (t.main != t.alt) {
					int bit = 1 << t.index;
					boolean mainStale = (this.staleColorMainMask & bit) != 0;
					boolean altStale = (this.staleColorAltMask & bit) != 0;
					if (mainStale != altStale) {
						this.staleColorMainMask ^= bit;
						this.staleColorAltMask ^= bit;
					}
				}
			}
		}
		this.prepareRanThisFrame = false;
	}

	private void clearsAndDeferred(final int mainColor, final int mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		if (!this.prepareRanThisFrame) {
			this.clearTargetsForFrame(uniforms, this.hasPreparePasses);
			Arrays.fill(this.flipped, false);
			this.stageWrites.reset();
			this.sceneTargetPrepared = false;
			for (int i = 0, n = this.passes.size(); i < n; i++) {
				Pass p = this.passes.get(i);
				if (p.name.startsWith("prepare")) {
					if (p.enabledExpr != null && !uniforms.evalEnabled(p.enabledExpr)) {
						continue;
					}
					this.runPass(p, mainColor, mainDepth, uniforms, w, h);
					for (int idx : p.drawBuffers) {
						if (idx == this.sceneTarget) {
							this.sceneTargetPrepared = true;
						}
					}
				}
			}
		}

		Target t0 = this.target(this.sceneTarget);
		if (t0.main == 0) {
			t0.main = colorTexture(t0, w, h);
			t0.alt = altTexture(t0, w, h);
			t0.width = w;
			t0.height = h;
		}
		boolean direct = this.directScene && this.worldRan;
		int sceneTex = this.flipped[t0.index] ? t0.alt : t0.main;
		this.disableAllBlend();
		GlStateManager.current()._enableDepthTest();
		GlStateManager.current()._depthFunc(ALWAYS);
		GlStateManager.current()._depthMask(true);
		this.scratchColors[0] = sceneTex;
		this.attach(this.prep, this.scratchColors, 1, this.depthTex);
		GlApi.glClearBufferfv(DEPTH, 0, DEPTH_ONE);

		if (direct) {
			// Direct HDR/16-bit scene: write standard depth for every pixel first, then copy ONLY non-world vanilla pixels
			uniforms.setKeepSky(0.0F);
			uniforms.setDirectScene(2.0F);
			GlStateManager.current()._colorMaskAll(false, false, false, false);
			this.draw(this.prep, mainColor, mainDepth, uniforms, w, h);
			GlStateManager.current()._colorMaskAll(true, true, true, true);
			GlStateManager.current()._depthMask(false);
			boolean keepSky = this.sceneTargetPrepared || this.skyBasicRanThisFrame || this.packedSceneTarget;
			uniforms.setKeepSky(keepSky ? 1.0F : 0.0F);
			uniforms.setDirectScene(1.0F);
			this.draw(this.prep, mainColor, mainDepth, uniforms, w, h);
			uniforms.setDirectScene(0.0F);
		} else {
			uniforms.setKeepSky(this.sceneTargetPrepared ? 1.0F : 0.0F);
			uniforms.setDirectScene(0.0F);
			this.draw(this.prep, mainColor, mainDepth, uniforms, w, h);
		}
		GlStateManager.current()._disableDepthTest();
		GlStateManager.current()._depthMask(false);

		if (t0.mipmap && filterable(t0)) {
			this.markColorMipStale(t0, sceneTex);
		}

		for (int i = 0, n = this.passes.size(); i < n; i++) {
			Pass p = this.passes.get(i);
			if (p.name.startsWith("deferred")) {
				if (p.enabledExpr != null && !uniforms.evalEnabled(p.enabledExpr)) {
					continue;
				}
				this.runPass(p, mainColor, mainDepth, uniforms, w, h);
			}
		}
	}

	public boolean hasWorldProgram() {
		return this.terrainPass != null && !this.broken;
	}

	public boolean worldRan() {
		return this.worldRan;
	}

	@Override
	public void beginWorld(final GpuTexture mainColor, final GpuTexture mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		if (GlTextureAccess.isGlTexture(mainColor) && GlTextureAccess.isGlTexture(mainDepth)) {
			this.beginWorld(GlTextureAccess.glId(mainColor), GlTextureAccess.glId(mainDepth), w, h, uniforms);
		}
	}

	public void beginWorld(final int mainColor, final int mainDepth, final int w, final int h, final ShaderUniforms uniforms) {
		this.worldFrame = false;
		this.worldRan = false;
		this.prepareRanThisFrame = false;
		this.sceneTargetPrepared = false;
		this.skyBasicRanThisFrame = false;
		this.depthSnapshotted = false;
		this.opaqueDepthValid = false;
		this.prepassMode = false;
		this.prepassDone = false;
		this.lodDrawActive = false;
		this.lodGrainSampler = false;
		this.worldWrittenTargetsMask = 0;
		if (this.terrainPass == null || this.broken) {
			return;
		}
		try {
			this.invalidateGlShadow();
			this.disableAllBlend();
			GlStateManager.current()._disableCull();
			GlStateManager.current()._disableScissorTest();
			GlStateManager.current()._disablePolygonOffset();
			GlStateManager.current()._colorMaskAll(true, true, true, true);
			this.ensureSize(w, h);
			this.clearTargetsForFrame(uniforms, this.directScene || this.hasPreparePasses);
			Arrays.fill(this.flipped, false);
			this.stageWrites.reset();

			if (this.hasPreparePasses) {
				GlStateManager._glBindVertexArray(this.vao);
				GlApi.glVertexAttrib4f(2, 1.0F, 1.0F, 1.0F, 1.0F);
				GlApi.glVertexAttrib4f(3, 0.0F, 0.0F, 1.0F, 0.0F);
				GlApi.glVertexAttrib4f(4, 240.0F, 240.0F, 0.0F, 1.0F);
				for (int i = 0, n = this.passes.size(); i < n; i++) {
					Pass p = this.passes.get(i);
					if (p.name.startsWith("prepare")) {
						if (p.enabledExpr != null && !uniforms.evalEnabled(p.enabledExpr)) {
							continue;
						}
						this.runPass(p, mainColor, mainDepth, uniforms, w, h);
						for (int idx : p.drawBuffers) {
							if (idx == this.sceneTarget) {
								this.sceneTargetPrepared = true;
							}
						}
					}
				}
			}
			this.prepareRanThisFrame = true;
			this.worldMainColor = mainColor;
			this.worldMainDepth = mainDepth;
			this.worldWidth = w;
			this.worldHeight = h;
			this.shadowMode = false;
			this.worldUniforms = uniforms;
			this.worldFrame = true;
		} catch (RuntimeException e) {
			this.broken = true;
			this.log.add("world setup failed: " + e);
		} finally {
			resyncGlState();
		}
	}

	// Called after the "Main" RenderPass closes, before executeOutline / executeSeeThrough
	public void endWorldPass() {
		if (!this.worldFrame) {
			return;
		}
		this.worldFrame = false;
		this.lodDrawActive = false;
		this.lodGrainSampler = false;
		this.cloudDrawActive = false;
		ShaderPacks.atlasSampler = 0;
		int bound = GlStateManager.current().getFrameBuffer(DRAW_FRAMEBUFFER);
		if (this.isOurWorldFbo(bound)) {
			int ret = this.midDeferred && this.midFbo != 0 ? this.midFbo : this.savedFbo;
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, ret);
			GlApi.glDrawBuffers(DRAW_BUF_0);
		}
	}

	private void initWorldPipelines() {
		this.worldPipelinesInitialized = true;
		this.solidPipelines.clear();
		this.cutoutPipelines.clear();
		this.translucentPipelines.clear();
		this.worldPipelineBindings.clear();
		com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass colorDepthSubpass =
			net.minecraft.client.renderer.RenderPassLayouts.COLOR_DEPTH.subpass(0);

		for (net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant variant
				: net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant.values()) {
			Set<Object> dst = variant == net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant.SOLID
				? this.solidPipelines
				: variant == net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant.CUTOUT
					? this.cutoutPipelines : this.translucentPipelines;
			for (int mask = 0; mask < 16; mask++) {
				com.mojang.blaze3d.pipeline.RenderPipeline rp = net.minecraft.client.renderer.pipeline.RenderPipelines.terrain(
					new net.minecraft.client.renderer.pipeline.RenderPipelines.TerrainParameters(
						variant, (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, false, null, (mask & 8) != 0));
				Object compiled = com.mojang.blaze3d.systems.RenderSystem.getCompiledPipelineNullable(rp, colorDepthSubpass);
				if (compiled instanceof com.mojang.renderpearl.frontend.FrontendRenderPipeline sf) {
					if (this.solidFrontend == null
							&& variant == net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant.SOLID) {
						this.solidFrontend = sf;
					}
					dst.add(sf.backendRenderPipeline());
				}
			}
		}

		List<com.mojang.blaze3d.pipeline.PipelineCache.Key> keys = new ArrayList<>();
		net.minecraft.client.renderer.pipeline.RenderPipelines.staticPipelinesToPrecompile().forEach(keys::add);
		net.minecraft.client.renderer.state.OptionsRenderState opts = new net.minecraft.client.renderer.state.OptionsRenderState();
		net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
		if (mc != null && mc.options != null) {
			mc.options.extractRenderState(opts);
		}
		boolean multiDraw = com.mojang.blaze3d.systems.RenderSystem.isMultidrawIndirectAvailable();
		net.minecraft.client.renderer.pipeline.RenderPipelines.dynamicPipelinesToPrecompile(
			new net.minecraft.client.renderer.ShaderManager.PipelineCompilationContext(opts, multiDraw)).forEach(keys::add);
		if (opts.improvedTransparency) {
			net.minecraft.client.renderer.state.OptionsRenderState nonOitOpts = new net.minecraft.client.renderer.state.OptionsRenderState();
			if (mc != null && mc.options != null) {
				mc.options.extractRenderState(nonOitOpts);
			}
			nonOitOpts.improvedTransparency = false;
			net.minecraft.client.renderer.pipeline.RenderPipelines.dynamicPipelinesToPrecompile(
				new net.minecraft.client.renderer.ShaderManager.PipelineCompilationContext(nonOitOpts, multiDraw)).forEach(keys::add);
		}

		int covered = 0;
		for (int i = 0, n = keys.size(); i < n; i++) {
			com.mojang.blaze3d.pipeline.PipelineCache.Key pk = keys.get(i);
			com.mojang.blaze3d.pipeline.RenderPipeline rp = pk.pipeline();
			String key = classifyWorldPipelineProgram(rp);
			if (key == null) {
				continue;
			}
			WorldProgramGroup group = this.resolveWorldGroup(key);
			if (group == null || group.terrainLayout) {
				continue;
			}
			Object compiled = com.mojang.blaze3d.systems.RenderSystem.getCompiledPipelineNullable(rp, pk.subpass());
			if (!(compiled instanceof com.mojang.renderpearl.frontend.FrontendRenderPipeline f)) {
				continue;
			}
			Object be = f.backendRenderPipeline();
			if (this.worldPipelineBindings.containsKey(be)) {
				continue;
			}
			int[] layout = pipelineLayout(be, rp);
			if (layout[0] < 0) {
				continue; // vertex-less pipeline (e.g., core/clouds): let vanilla draw it
			}
			String vsPath = rp.getShaders().get(com.mojang.renderpearl.api.pipeline.ShaderType.VERTEX).getPath();
			String loc = rp.getLocation().getPath();
			int stage = classifyRenderStage(loc, vsPath);
			boolean celestial = loc.contains("celestial");
			float alphaRef = classifyAlphaTestRef(loc, vsPath);
			boolean keepVanillaSampler = !vsPath.equals("core/block");
			boolean useDynTextureMat = usesDynTextureMatrix(rp, vsPath, loc);
			int[] defaultBlend = extractPipelineBlend(f);
			this.worldPipelineBindings.put(be, new WorldPipelineBinding(f, group, stage, celestial, alphaRef, keepVanillaSampler, useDynTextureMat, layout, defaultBlend));
			covered++;
		}
		if (covered > 0) {
			this.log.add("world programs cover " + covered + " vanilla entity/block/sky/particle pipelines");
		}
	}

	private boolean isSolidTerrain(final Object pipeline) {
		return this.solidPipelines.contains(pipeline);
	}

	private boolean isCutoutTerrain(final Object pipeline) {
		return this.cutoutPipelines.contains(pipeline);
	}

	private boolean isTranslucentTerrain(final Object pipeline) {
		return this.translucentPipelines.contains(pipeline);
	}

	public boolean isCurrentWorldProgramMultiDrawReady() {
		if (!this.worldFrame || this.broken || !GlApi.terrainMultiDrawAvailable()) {
			return false;
		}
		if (this.shadowMode) {
			Pass s = this.shadowSolidPass != null ? this.shadowSolidPass : this.shadowPass;
			Pass c = this.shadowCutoutPass != null ? this.shadowCutoutPass : this.shadowPass;
			return s != null && s.multiDrawReady && (c == null || c.multiDrawReady);
		}
		if (this.prepassMode) {
			Pass s = this.terrainSolidPass != null ? this.terrainSolidPass.depthOnly : null;
			Pass c = this.terrainCutoutPass != null ? this.terrainCutoutPass.depthOnly : null;
			return s != null && s.multiDrawReady && (c == null || c.multiDrawReady);
		}
		if (this.midDeferred) {
			Pass w = this.waterPass != null ? this.waterPass : this.terrainPass;
			return w != null && w.multiDrawReady;
		}
		Pass s = this.terrainSolidPass != null ? this.terrainSolidPass : this.terrainPass;
		Pass c = this.terrainCutoutPass != null ? this.terrainCutoutPass : this.terrainPass;
		Pass w = this.waterPass != null ? this.waterPass : this.terrainPass;
		return s != null && s.multiDrawReady && (c == null || c.multiDrawReady) && (w == null || w.multiDrawReady);
	}

	@Override
	public void onPipelineBound(final Object pipeline) {
		if (pipeline instanceof com.mojang.renderpearl.backend.opengl.GlRenderPipeline gl) {
			this.onPipelineBound(gl);
		}
	}

	public void onPipelineBound(final com.mojang.renderpearl.backend.opengl.GlRenderPipeline pipeline) {
		if (!this.worldFrame || this.terrainPass == null) {
			return;
		}
		if (!this.worldPipelinesInitialized) {
			this.initWorldPipelines();
		}
		if (this.shadowMode) {
			this.bindShadow(pipeline);
			return;
		}

		int bound = GlStateManager.current().getFrameBuffer(DRAW_FRAMEBUFFER);
		Pass current = this.getWorldFboPass(bound);

		Pass want = null;
		com.mojang.renderpearl.frontend.FrontendRenderPipeline frontend = null;
		int stage = ShaderUniforms.STAGE_NONE;
		float alphaRef = 0.0F;
		boolean keepVanillaSampler = false;
		boolean useDynTextureMat = false;
		int[] defaultBlend = null;

		boolean opaqueTerrain = false;
		if (this.isSolidTerrain(pipeline)) {
			want = this.terrainSolidPass;
			stage = ShaderUniforms.STAGE_TERRAIN_SOLID;
			alphaRef = 0.0F;
			opaqueTerrain = true;
		} else if (this.isCutoutTerrain(pipeline)) {
			want = this.terrainCutoutPass;
			stage = ShaderUniforms.STAGE_TERRAIN_CUTOUT;
			alphaRef = 0.1F;
			opaqueTerrain = true;
		} else if (this.isTranslucentTerrain(pipeline)) {
			want = this.waterPass != null ? this.waterPass : this.terrainPass;
			stage = ShaderUniforms.STAGE_TERRAIN_TRANSLUCENT;
			alphaRef = 0.0F;
			defaultBlend = ALPHA_BLEND_FACTORS;
		} else {
			WorldPipelineBinding binding = this.worldPipelineBindings.get(pipeline);
			if (binding != null) {
				if (this.cloudDrawActive) {
					WorldProgramGroup cloudGroup = this.resolveWorldGroup("gbuffers_clouds");
					want = cloudGroup != null ? this.entityVariant(cloudGroup, binding.layout, binding.layoutKey) : null;
					frontend = binding.frontend;
					stage = ShaderUniforms.STAGE_CLOUDS;
					defaultBlend = ALPHA_BLEND_FACTORS;
					alphaRef = 0.01F;
					keepVanillaSampler = true;
				} else {
					want = this.entityVariant(binding.group, binding.layout, binding.layoutKey);
					frontend = binding.frontend;
					stage = binding.renderStage;
					defaultBlend = binding.defaultBlend;
					if (binding.celestial) {
						String passLbl = ShaderPacks.currentPassLabel;
						if ("Moon".equals(passLbl)) {
							stage = ShaderUniforms.STAGE_MOON;
						} else if ("End flash".equals(passLbl)) {
							stage = ShaderUniforms.STAGE_SKY;
						} else {
							stage = ShaderUniforms.STAGE_SUN;
						}
					}
					alphaRef = binding.alphaTestRef;
					keepVanillaSampler = binding.keepVanillaSampler;
					useDynTextureMat = binding.useDynTextureMat;
					if (want != null && (stage == ShaderUniforms.STAGE_SKY || stage == ShaderUniforms.STAGE_SUNSET)) {
						this.skyBasicRanThisFrame = true;
					}
				}
			}
		}

		if (want == null) {
			ShaderPacks.atlasSampler = 0;
			if (this.midDeferred) {
				// After deferred, vanilla draws (clouds, weather, particles, ...) land in the scene buffer
				this.worldWrittenTargetsMask |= 1 << this.sceneTarget;
				if (current != this.sceneRedirect && (current != null || (bound == this.midFbo && bound != 0))) {
					Target t0 = this.targets[this.sceneTarget];
					this.scratchColors[0] = this.flipped[t0.index] ? t0.alt : t0.main;
					this.attach(this.sceneRedirect, this.scratchColors, 1, this.worldMainDepth);
				}
				return;
			}
			if (current != null) {
				GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.savedFbo);
				GlApi.glDrawBuffers(DRAW_BUF_0);
			}
			return;
		}

		// Depth pre-pass: the program that runs is a variant of `want`; targets and blending stay those of `want`.
		// WebLOD / Distant Horizons draws did not run in the vanilla pre-pass, so bypass depthPass/afterDepthPass.
		boolean depthPass = !this.lodDrawActive && opaqueTerrain && this.prepassMode && want.depthOnly != null;
		boolean afterDepthPass = !this.lodDrawActive && opaqueTerrain && this.prepassDone && !this.prepassMode && want.depthOnly != null;
		Pass run = depthPass ? want.depthOnly : want;

		try {
			if (run.lastVanillaPipeline != pipeline) {
				this.bindWorldInterface(run, pipeline, frontend);
				run.lastVanillaPipeline = pipeline;
			}
			if (current == null) {
				this.savedFbo = bound;
			}
			if (depthPass) {
				// Depth-only FBO (drawBuffers=NONE, colorMask=false): matches warmupStep() and avoids unneeded RTV bindings
				this.attach(run, this.scratchColors, 0, this.worldMainDepth);
				GlStateManager.current()._colorMaskAll(false, false, false, false);
			} else {
				boolean marked = this.directScene && want.marksScene && !this.midDeferred
					&& want.drawBuffers.length < this.maxDrawBuffers;
				int dbLen = want.drawBuffers.length;
				int count = dbLen + (marked ? 1 : 0);
				for (int i = 0; i < dbLen; i++) {
					int idx = want.drawBuffers[i];
					if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS) {
						this.scratchColors[i] = 0;
					} else {
						Target t = this.targets[idx];
						boolean side = this.flipped[idx];
						int tex = this.midDeferred ? (side ? t.alt : t.main)
							: idx == this.sceneTarget && !this.directScene ? this.worldMainColor
							: (side ? t.alt : t.main);
						this.scratchColors[i] = tex;
						if (tex != this.worldMainColor && t.mipmap) {
							this.worldWrittenTargetsMask |= 1 << idx;
						}
					}
				}
				if (marked) {
					this.scratchColors[dbLen] = this.worldMainColor;
				}
				this.attach(want, this.scratchColors, count, this.worldMainDepth);
				GlStateManager.current()._colorMaskAll(true, true, true, true);
				this.applyBlend(want, defaultBlend);
			}
			this.worldUniforms.setRenderStage(stage);
			if (!want.hasCustomAlphaTest) {
				this.worldUniforms.setAlphaTestRef(alphaRef);
			}
			this.worldUniforms.setUseDynTextureMat(useDynTextureMat);
			this.useWorldProgram(run, keepVanillaSampler);
			if (afterDepthPass) {
				// Depth is already final: shade only the fragment the pre-pass kept. The next
				// pipeline bind puts the pipeline's own depth state back.
				GlStateManager.current()._depthFunc(EQUAL);
				GlStateManager.current()._depthMask(false);
			}
			this.worldRan = true;
		} catch (RuntimeException e) {
			this.worldFrame = false;
			this.broken = true;
			this.log.add("world program failed: " + e);
			System.out.println("[shaderpack] world program failed, turning the pack off: " + e);
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.savedFbo);
			GlApi.glDrawBuffers(DRAW_BUF_0);
		}
	}

	private void useWorldProgram(final Pass pass, final boolean keepVanillaSampler) {
		this.syncGlShadow();
		// Vanilla draws may change activeTexture among units 0..2 between pipeline binds
		this.shadowActiveUnit = -1;
		GlStateManager._glUseProgram(pass.program);
		if (pass.unboundColorLoc >= 0) {
			GlApi.glVertexAttrib4f(pass.unboundColorLoc, 1.0F, 1.0F, 1.0F, 1.0F);
			if (pass.unboundColorLoc >= 4 && pass.unboundColorLoc <= 7) {
				this.terrainConstAttribsValid = false;
			}
		}
		if (pass.unboundNormalLoc >= 0) {
			GlApi.glVertexAttrib4f(pass.unboundNormalLoc, 0.0F, 1.0F, 0.0F, 0.0F);
			if (pass.unboundNormalLoc >= 4 && pass.unboundNormalLoc <= 7) {
				this.terrainConstAttribsValid = false;
			}
		}
		if (!keepVanillaSampler && !this.terrainConstAttribsValid) {
			// Constant attributes the terrain BLOCK format lacks: up normal, block id 0, midTexCoord, tangent
			GlApi.glVertexAttrib4f(4, 0.0F, 1.0F, 0.0F, 0.0F);
			GlApi.glVertexAttrib4f(5, 0.0F, 0.0F, 0.0F, 1.0F);
			GlApi.glVertexAttrib4f(6, 0.0F, 0.0F, 0.0F, 1.0F);
			GlApi.glVertexAttrib4f(7, 1.0F, 0.0F, 0.0F, 1.0F);
			this.terrainConstAttribsValid = true;
		}
		boolean switchedUnit = false;
		int[][] smps = pass.samplerArray;
		for (int i = 0, n = smps.length; i < n; i++) {
			int[] smp = smps[i];
			if (smp[1] == K_ATLAS) {
				if (this.cloudDrawActive && smp[0] >= 0) {
					switchedUnit |= this.bindWorldUnit(smp[0], this.whiteTex, this.samplerNearest, false);
					ShaderPacks.atlasSampler = 0;
				} else if (keepVanillaSampler || (this.lodDrawActive && this.lodGrainSampler)) {
					if (smp[0] >= 0 && ((this.lodDrawActive && this.lodGrainSampler)
						|| (smp[0] < 32 && this.shadowSampByUnit[smp[0]] == this.samplerAtlas))) {
						GlApi.glBindSampler(smp[0], 0);
						if (smp[0] < 32) {
							this.shadowSampByUnit[smp[0]] = 0;
						}
					}
					ShaderPacks.atlasSampler = 0;
				} else if (smp[0] >= 0) {
					touchedUnits |= 1L << smp[0];
					GlApi.glBindSampler(smp[0], this.samplerAtlas);
					if (smp[0] < 32) {
						this.shadowSampByUnit[smp[0]] = this.samplerAtlas;
					}
					ShaderPacks.atlasUnit = smp[0];
					ShaderPacks.atlasSampler = this.samplerAtlas;
				}
				continue;
			}
			if (smp[1] == K_LIGHTMAP) {
				if (smp[0] == pass.fallbackLightUnit && pass.fallbackLightUnit >= 0) {
					// Emissive pipeline with no Sampler2: bind fullbright white texture
					switchedUnit |= this.bindWorldUnit(smp[0], this.whiteTex, this.samplerNearest, false);
				}
				continue;
			}
			int tex = this.worldSamplerTexture(smp);
			int samplerObj;
			boolean needMips = false;
			switch (smp[1]) {
				case K_COLOR: {
					Target t = this.targets[smp[2]];
					boolean wantMip = (pass.mipmapMask & (1 << smp[2])) != 0;
					samplerObj = this.colorSamplerFor(t, wantMip);
					if (t != null && t.mipmap && wantMip && filterable(t)) {
						needMips = this.consumeColorMipStale(t, tex);
					}
					break;
				}
				case K_SHADOW:
					samplerObj = this.shadowSamplerFor(smp[2], smp[3]);
					break;
				case K_SHADOW_COLOR: {
					int sIdx = smp[2];
					samplerObj = this.shadowColorSamplerFor(sIdx);
					if (sIdx >= 0 && sIdx < this.shadowColorFmts.length
						&& this.directives.shadowColorMipmap[sIdx] && filterableFormat(this.shadowColorFmts[sIdx])) {
						needMips = this.consumeShadowColorMipStale(sIdx);
					}
					break;
				}
				case K_NOISE:
				case K_CUSTOM:
					samplerObj = this.customSamplerFor(tex);
					break;
				case K_DEPTH:
				case K_BLOCK_ID:
					samplerObj = this.samplerNearest;
					break;
				default:
					samplerObj = this.samplerLinear;
					break;
			}
			switchedUnit |= this.bindWorldUnit(smp[0], tex, samplerObj, needMips);
		}
		if (switchedUnit) {
			GlStateManager.current()._activeTexture(TEXTURE0);
			GlApi.glActiveTexture(TEXTURE0);
			this.shadowActiveUnit = 0;
		}
		int fid = this.worldUniforms.frameId();
		if (pass.lastUniformFrame != fid) {
			pass.lastUniformFrame = fid;
			this.worldUniforms.apply(pass.uniforms);
		} else {
			this.worldUniforms.applyPerDraw(pass.perDrawUniforms);
		}
	}

	private boolean bindWorldUnit(final int unit, final int tex, final int samplerObj, final boolean generateMips) {
		if (unit < 0) {
			return false;
		}
		boolean canShadow = unit >= 3 && unit < 32;
		boolean texDiff = !canShadow || this.shadowTexByUnit[unit] != tex;
		boolean sampDiff = !canShadow || this.shadowSampByUnit[unit] != samplerObj;
		if (!texDiff && !sampDiff && !generateMips) {
			return false;
		}
		boolean switched = false;
		if (texDiff || generateMips) {
			if (this.shadowActiveUnit != unit) {
				activeUnit(unit);
				this.shadowActiveUnit = unit;
			}
			switched = unit != 0;
			if (texDiff) {
				GlApi.glBindTexture(TEXTURE_2D, tex);
				if (unit < 12) {
					GlStateManager.current()._bindTexture(tex);
				}
				if (unit < 32) {
					this.shadowTexByUnit[unit] = tex;
				}
			}
			if (generateMips) {
				GlApi.glGenerateMipmap(TEXTURE_2D);
			}
		}
		if (sampDiff) {
			GlApi.glBindSampler(unit, samplerObj);
			if (unit < 32) {
				this.shadowSampByUnit[unit] = samplerObj;
			}
		}
		return switched;
	}

	public boolean beforeTranslucent() {
		if (!this.worldFrame || !this.worldRan || this.midDeferred || this.depthSnapshotted || this.broken || this.shadowMode
			|| this.sceneRedirect == null || debugPasses >= 0) {
			return false;
		}
		if (!this.hasDeferredPasses && !this.hasPreparePasses) {
			if (!this.needsOpaqueDepth) {
				return false;
			}
			int w = this.worldWidth;
			int h = this.worldHeight;
			if (this.depthTexOpaque == 0 && w > 0 && h > 0) {
				this.depthTexOpaque = depthTexture(w, h);
			}
			if (this.depthTexOpaque == 0) {
				return false;
			}
			int bound = GlStateManager.current().getFrameBuffer(DRAW_FRAMEBUFFER);
			boolean ours = this.isOurWorldFbo(bound);
			int ret = ours ? this.savedFbo : bound;
			try {
				this.invalidateGlShadow();
				this.disableAllBlend();
				GlStateManager.current()._disableCull();
				GlStateManager.current()._disableScissorTest();
				GlStateManager.current()._disablePolygonOffset();
				GlStateManager._glBindVertexArray(this.vao);
				Target t0 = this.target(this.sceneTarget);
				this.worldUniforms.setKeepSky(0.0F);
				this.worldUniforms.setDirectScene(2.0F);
				GlStateManager.current()._colorMaskAll(false, false, false, false);
				GlStateManager.current()._enableDepthTest();
				GlStateManager.current()._depthFunc(ALWAYS);
				GlStateManager.current()._depthMask(true);
				this.scratchColors[0] = this.flipped[t0.index] ? t0.alt : t0.main;
				this.attach(this.prep, this.scratchColors, 1, this.depthTexOpaque);
				GlApi.glClearBufferfv(DEPTH, 0, DEPTH_ONE);
				this.draw(this.prep, this.worldMainColor, this.worldMainDepth, this.worldUniforms, w, h);
				this.worldUniforms.setDirectScene(0.0F);
				GlStateManager.current()._disableDepthTest();
				GlStateManager.current()._depthMask(false);
				GlStateManager.current()._colorMaskAll(true, true, true, true);
				this.depthSnapshotted = true;
				this.opaqueDepthValid = true;
			} catch (RuntimeException e) {
				this.fail("opaque depth snapshot before translucents failed: " + e);
			} finally {
				GlStateManager.current()._disableDepthTest();
				GlStateManager.current()._depthMask(false);
				GlStateManager.current()._colorMaskAll(true, true, true, true);
				resyncGlState();
				GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, ret);
				GlApi.glDrawBuffers(DRAW_BUF_0);
				GlStateManager._viewport(0, 0, w, h);
			}
			return true;
		}
		int bound = GlStateManager.current().getFrameBuffer(DRAW_FRAMEBUFFER);
		boolean ours = this.isOurWorldFbo(bound);
		int ret = ours ? this.savedFbo : bound;
		int w = this.worldWidth;
		int h = this.worldHeight;
		try {
			this.invalidateGlShadow();
			this.disableAllBlend();
			GlStateManager.current()._disableCull();
			GlStateManager.current()._disableScissorTest();
			GlStateManager.current()._disablePolygonOffset();
			GlStateManager.current()._colorMaskAll(true, true, true, true);
			this.flushWorldWrittenMips();
			this.worldUniforms.setRenderStage(ShaderUniforms.STAGE_NONE);
			GlStateManager._glBindVertexArray(this.vao);
			GlApi.glVertexAttrib4f(2, 1.0F, 1.0F, 1.0F, 1.0F);
			GlApi.glVertexAttrib4f(3, 0.0F, 0.0F, 1.0F, 0.0F);
			GlApi.glVertexAttrib4f(4, 240.0F, 240.0F, 0.0F, 1.0F);
			this.clearsAndDeferred(this.worldMainColor, this.worldMainDepth, w, h, this.worldUniforms);
			for (int m = this.translucentReadWriteMask; m != 0; ) {
				int idx = Integer.numberOfTrailingZeros(m);
				m &= m - 1;
				Target t = this.targets[idx];
				boolean side = this.flipped[idx];
				int src = side ? t.alt : t.main;
				int dst = side ? t.main : t.alt;
				this.blit(src, dst, t.width, t.height);
				if (t.mipmap && filterable(t)) {
					this.markColorMipStale(t, dst);
				}
			}
			this.midDeferred = true;
			this.midFbo = ret;
			if (this.midFrames++ == 0) {
				System.out.println("[shaderpack] deferred runs before translucent terrain; translucent copies mask=0x"
					+ Integer.toHexString(this.translucentReadWriteMask));
			}
		} catch (RuntimeException e) {
			this.fail("deferred before translucents failed: " + e);
		} finally {
			resyncGlState();
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, ret);
			GlApi.glDrawBuffers(DRAW_BUF_0);
			GlStateManager._viewport(0, 0, w, h);
		}
		return true;
	}

	private int midFrames;

	private int getOrCreateBlitFbo(final int tex) {
		if (tex == 0) {
			return 0;
		}
		for (int i = 0, n = this.blitFboCount; i < n; i++) {
			if (this.blitFboTex[i] == tex) {
				return this.blitFboId[i];
			}
		}
		if (this.blitFboCount >= this.blitFboTex.length) {
			return 0;
		}
		int fbo = GlApi.glGenFramebuffers();
		if (fbo == 0) {
			return 0;
		}
		GlStateManager.current()._glBindFramebuffer(36160, fbo);
		GlApi.glFramebufferTexture2D(36160, COLOR_ATTACHMENT0, TEXTURE_2D, tex, 0);
		GlApi.glReadBuffer(COLOR_ATTACHMENT0);
		GlApi.glDrawBuffers(DRAW_BUF_0);
		int idx = this.blitFboCount++;
		this.blitFboTex[idx] = tex;
		this.blitFboId[idx] = fbo;
		return fbo;
	}

	private void destroyBlitFbos() {
		for (int i = 0, n = this.blitFboCount; i < n; i++) {
			deleteFramebuffer(this.blitFboId[i]);
			this.blitFboId[i] = 0;
			this.blitFboTex[i] = 0;
		}
		this.blitFboCount = 0;
	}

	private void blit(final int from, final int to, final int w, final int h) {
		int readFbo = this.getOrCreateBlitFbo(from);
		int drawFbo = this.getOrCreateBlitFbo(to);
		if (readFbo != 0 && drawFbo != 0) {
			GlStateManager.current()._glBindFramebuffer(READ_FRAMEBUFFER, readFbo);
			GlStateManager.current()._glBindFramebuffer(DRAW_FRAMEBUFFER, drawFbo);
			GlApi.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, 16384, NEAREST);
			GlStateManager.current()._glBindFramebuffer(READ_FRAMEBUFFER, 0);
			return;
		}
		GlStateManager.current()._glBindFramebuffer(READ_FRAMEBUFFER, this.blitFbo);
		GlApi.glFramebufferTexture2D(READ_FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, from, 0);
		GlApi.glReadBuffer(COLOR_ATTACHMENT0);
		GlStateManager.current()._glBindFramebuffer(DRAW_FRAMEBUFFER, this.clearFbo);
		GlApi.glFramebufferTexture2D(DRAW_FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, 0, 0);
		GlApi.glFramebufferTexture2D(DRAW_FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, to, 0);
		GlApi.glDrawBuffers(DRAW_BUF_0);
		GlApi.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, 16384, NEAREST);
		GlApi.glFramebufferTexture2D(DRAW_FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, 0, 0);
		GlApi.glFramebufferTexture2D(READ_FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, 0, 0);
		GlStateManager.current()._glBindFramebuffer(READ_FRAMEBUFFER, 0);
	}

	public int shadowResolution() {
		return this.shadowRes;
	}

	public boolean isShadowMode() {
		return this.shadowMode;
	}

	public float shadowDistance() {
		return this.shadowDist;
	}

	public boolean hasShadowPass() {
		return this.shadowPass != null && this.terrainPass != null && !this.broken;
	}

	public boolean beginDepthPrepass() {
		this.prepassMode = false;
		this.prepassDone = false;
		if (!depthPrepass || !this.worldFrame || this.broken || this.shadowMode || this.midDeferred || debugPasses >= 0) {
			return false;
		}
		Pass solid = this.terrainSolidPass;
		Pass cutout = this.terrainCutoutPass;
		if (solid == null || cutout == null || solid.depthOnly == null || cutout.depthOnly == null) {
			return false;
		}
		if (!this.prepassLogged) {
			this.prepassLogged = true;
			System.out.println("[shaderpack] depth pre-pass on for opaque terrain");
		}
		this.prepassMode = true;
		return true;
	}

	public void endDepthPrepass() {
		if (this.prepassMode) {
			this.prepassMode = false;
			this.prepassDone = true;
		}
	}

	public void endOpaqueTerrain() {
		this.prepassMode = false;
		this.prepassDone = false;
	}

	public static int shadowInterval = 1;
	/** Per-frame effective shadow interval (equals {@link #shadowInterval} on desktop or adaptive 1..4 on low-end GPUs). */
	static int effectiveShadowInterval = 1;
	private int shadowAge;
	private boolean shadowValid;
	private boolean shadowReuse;

	public boolean reuseShadowThisFrame() {
		int interval = effectiveShadowInterval;
		this.shadowReuse = this.shadowPass != null && this.shadowValid && interval > 1 && ++this.shadowAge < interval;
		return this.shadowReuse;
	}

	public boolean beginShadow() {
		if (!this.worldFrame || this.shadowPass == null || this.broken || this.shadowReuse) {
			return false;
		}
		try {
			int bound = GlStateManager.current().getFrameBuffer(DRAW_FRAMEBUFFER);
			boolean ours = this.isOurWorldFbo(bound);
			this.shadowReturnFbo = ours ? this.savedFbo : bound;
			// Disable scissor before full-map clear so the 1px rim is guaranteed cleared to 1.0 (unshadowed).
			GlStateManager.current()._disableScissorTest();
			GlStateManager._viewport(0, 0, this.shadowRes, this.shadowRes);
			GlStateManager._scissorBox(0, 0, this.shadowRes, this.shadowRes);
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.shadowFbo);
			GlApi.glDrawBuffers(this.shadowDrawBuffers);
			GlStateManager.current()._depthMask(true);
			GlApi.glClearBufferfv(DEPTH, 0, DEPTH_ONE);
			if (this.shadowDrawBuffers != DRAW_BUF_NONE && this.shadowPass.drawBuffers != null) {
				GlStateManager.current()._colorMaskAll(true, true, true, true);
				for (int i = 0; i < this.shadowDrawBuffers.length; i++) {
					if (this.shadowDrawBuffers[i] == 0) {
						continue;
					}
					int idx = this.shadowPass.drawBuffers[i];
					Boolean clear = this.directives.shadowColorClear[idx];
					if (clear == null || clear) {
						Format sf = this.shadowColorFmts[idx];
						if (sf != null && sf.intKind == 1) {
							int[] ci = this.shadowColorClearInt[idx];
							GlApi.glClearBufferiv(COLOR, i, ci != null ? ci : WHITE_CLEAR_INT);
						} else if (sf != null && sf.intKind == 2) {
							int[] ci = this.shadowColorClearInt[idx];
							GlApi.glClearBufferuiv(COLOR, i, ci != null ? ci : WHITE_CLEAR_INT);
						} else {
							float[] c = this.directives.shadowColorClearColor[idx];
							GlApi.glClearBufferfv(COLOR, i, c != null ? c : WHITE_CLEAR);
						}
					}
				}
			}
			this.shadowMode = true;
			return true;
		} catch (RuntimeException e) {
			this.fail("shadow setup failed: " + e);
			return false;
		}
	}

	public void endShadow() {
		if (!this.shadowMode) {
			return;
		}
		this.shadowMode = false;
		this.shadowValid = true;
		this.shadowAge = 0;
		// Mark mipmapped shadowcolor targets stale so glGenerateMipmap runs lazily before first sample.
		// Note: WebGL2 ES 3.0 forbids glGenerateMipmap on DEPTH_COMPONENT32F (GL_INVALID_OPERATION),
		// so shadowTexMipmap is intentionally not mipmapped on shadowTex.
		for (int i = 0; i < this.shadowColorTex.length; i++) {
			int stex = this.shadowColorTex[i];
			if (stex != 0 && this.directives.shadowColorMipmap[i] && filterableFormat(this.shadowColorFmts[i])) {
				this.markShadowColorMipStale(i);
			}
		}
		if (this.worldUniforms != null) {
			this.worldUniforms.commitShadow();
		}
		if (++this.shadowFrames == 60) {
			System.out.println("[shaderpack] shadow pass: " + this.shadowBinds + " terrain pipeline binds in 60 frames");
		}
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.shadowReturnFbo);
		GlApi.glDrawBuffers(DRAW_BUF_0);
		GlStateManager.current()._disablePolygonOffset();
		GlStateManager.current()._polygonOffset(0.0F, 0.0F);
		GlStateManager.current()._disableScissorTest();
		GlStateManager._viewport(0, 0, this.worldWidth, this.worldHeight);
		GlStateManager._scissorBox(0, 0, this.worldWidth, this.worldHeight);
	}

	@Override
	public void setLodDrawState(final boolean active, final boolean grainSampler) {
		this.lodDrawActive = active;
		this.lodGrainSampler = active && grainSampler;
	}

	@Override
	public void setCloudDrawState(final boolean active) {
		this.cloudDrawActive = active;
	}

	@Override
	public String cloudsSetting() {
		return this.cloudsSetting;
	}

	@Override
	public boolean isCloudsDisabled() {
		return this.cloudsDisabled;
	}

	private void bindShadow(final com.mojang.renderpearl.backend.opengl.GlRenderPipeline pipeline) {
		if (this.lodDrawActive) {
			return;
		}
		boolean solid = this.isSolidTerrain(pipeline);
		boolean cutout = this.isCutoutTerrain(pipeline);
		if (!solid && !cutout) {
			return;
		}
		Pass sp = solid ? this.shadowSolidPass : this.shadowCutoutPass;
		if (sp == null) {
			return;
		}
		try {
			if (sp.lastVanillaPipeline != pipeline) {
				this.bindWorldInterface(sp, pipeline, null);
				sp.lastVanillaPipeline = pipeline;
			}
			// shadowFbo, shadowDrawBuffers, and shadowRes viewport were already set once in beginShadow();
			// avoid re-calling glDrawBuffers across SOLID->CUTOUT layer switches to skip ANGLE FBO re-validation.
			GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, this.shadowFbo);
			if (this.shadowRes > 2) {
				GlStateManager.current()._enableScissorTest();
				GlStateManager._scissorBox(1, 1, this.shadowRes - 2, this.shadowRes - 2);
			} else {
				GlStateManager._scissorBox(0, 0, this.shadowRes, this.shadowRes);
			}
			GlStateManager.current()._enableDepthTest();
			GlStateManager.current()._depthFunc(LEQUAL);
			GlStateManager.current()._depthMask(true);
			GlStateManager.current()._disableCull();
			GlStateManager.current()._enablePolygonOffset();
			GlStateManager.current()._polygonOffset(1.0F, 1.0F);
			this.worldUniforms.setRenderStage(solid ? ShaderUniforms.STAGE_TERRAIN_SOLID : ShaderUniforms.STAGE_TERRAIN_CUTOUT);
			if (!sp.hasCustomAlphaTest) {
				this.worldUniforms.setAlphaTestRef(solid ? 0.0F : 0.1F);
			}
			this.useWorldProgram(sp, false);
			this.shadowBinds++;
		} catch (RuntimeException e) {
			this.shadowPass = null;
			this.shadowSolidPass = null;
			this.shadowCutoutPass = null;
			this.log.add("shadow program failed: " + e);
			System.out.println("[shaderpack] shadow program failed, shadows off: " + e);
			this.endShadow();
		}
	}

	private void fail(final String why) {
		this.worldFrame = false;
		this.broken = true;
		this.log.add(why);
		System.out.println("[shaderpack] " + why);
	}

	private int worldSamplerTexture(final int[] smp) {
		switch (smp[1]) {
			case K_COLOR: {
				Target t = this.targets[smp[2]];
				boolean side = this.flipped[t.index];
				if (!this.midDeferred) {
					// Reflect post-prepare* flip polarity so world programs read prepare* LUTs!
					return side ? t.alt : t.main;
				}
				return ((this.translucentReadWriteMask & (1 << t.index)) != 0) == side ? t.main : t.alt;
			}
			case K_NOISE:
				return this.noiseTex;
			case K_DEPTH:
				return this.midDeferred ? this.depthTex : (this.opaqueDepthValid && this.depthTexOpaque != 0 ? this.depthTexOpaque : this.farDepthTex);
			case K_SHADOW:
				return this.shadowMode ? this.farDepthTex : this.shadowTex;
			case K_SHADOW_COLOR: {
				int idx = smp[2];
				int tex = !this.shadowMode && idx >= 0 && idx < this.shadowColorTex.length ? this.shadowColorTex[idx] : 0;
				return tex != 0 ? tex : this.whiteTex;
			}
			case K_FLAT_NORMAL:
				return this.flatNormalTex;
			case K_CUSTOM:
				return smp[2];
			case K_BLOCK_ID:
				return this.blockIdTex != 0 ? this.blockIdTex : this.blackTex;
			default:
				return this.blackTex;
		}
	}

	@Override
	public void refreshBlockIds() {
		if (this.broken) {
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
		int oldTex = this.blockIdTex;
		this.blockIdTex = rgbaTexture(256, rows, idBytes);
		if (oldTex != 0) {
			deleteTexture(oldTex);
		}
		resyncGlState();
	}

	private static Object backend(final com.mojang.blaze3d.pipeline.RenderPipeline pipeline,
		final com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass subpass) {
		Object compiled = com.mojang.blaze3d.systems.RenderSystem.getCompiledPipelineNullable(pipeline, subpass);
		return compiled instanceof com.mojang.renderpearl.frontend.FrontendRenderPipeline f ? f.backendRenderPipeline() : null;
	}

	private static int uboSlot(final Map<String, Integer> indices, final com.mojang.renderpearl.backend.opengl.GlProgram vanilla, final String name) {
		int index = indices.getOrDefault(name, -1);
		com.mojang.renderpearl.backend.opengl.Uniform u = index < 0 ? null : vanilla.getUniform(index);
		return u instanceof com.mojang.renderpearl.backend.opengl.Uniform.Ubo ubo ? ubo.blockBinding() : -1;
	}

	private static int samplerSlot(final Map<String, Integer> indices, final com.mojang.renderpearl.backend.opengl.GlProgram vanilla, final String name) {
		int index = indices.getOrDefault(name, -1);
		com.mojang.renderpearl.backend.opengl.Uniform u = index < 0 ? null : vanilla.getUniform(index);
		return u instanceof com.mojang.renderpearl.backend.opengl.Uniform.Sampler s ? s.samplerIndex() : -1;
	}

	private int[] resolvePipelineInterface(final com.mojang.renderpearl.backend.opengl.GlRenderPipeline pipeline,
		final com.mojang.renderpearl.frontend.FrontendRenderPipeline frontend) {
		int[] cached = this.pipelineInterfaceCache.get(pipeline);
		if (cached != null) {
			return cached;
		}
		com.mojang.renderpearl.frontend.FrontendRenderPipeline f = frontend != null ? frontend : this.solidFrontend;
		if (f == null) {
			com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass colorDepthSubpass =
				net.minecraft.client.renderer.RenderPassLayouts.COLOR_DEPTH.subpass(0);
			for (int mask = 0; mask < 16 && f == null; mask++) {
				com.mojang.blaze3d.pipeline.RenderPipeline rp = net.minecraft.client.renderer.pipeline.RenderPipelines.terrain(
					new net.minecraft.client.renderer.pipeline.RenderPipelines.TerrainParameters(
						net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant.SOLID,
						(mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, false, null, (mask & 8) != 0));
				Object compiled = com.mojang.blaze3d.systems.RenderSystem.getCompiledPipelineNullable(rp, colorDepthSubpass);
				if (compiled instanceof com.mojang.renderpearl.frontend.FrontendRenderPipeline sf) {
					this.solidFrontend = sf;
					f = sf;
				}
			}
		}
		if (f == null) {
			throw new IllegalStateException("world pipeline is not a frontend pipeline");
		}
		com.mojang.renderpearl.backend.opengl.GlProgram vanilla = pipeline.program();
		Map<String, Integer> indices = f.uniformIndices();
		int[] slots = new int[] {
			uboSlot(indices, vanilla, "Globals"),
			uboSlot(indices, vanilla, "ChunkSection"),
			uboSlot(indices, vanilla, "DynamicTransforms"),
			samplerSlot(indices, vanilla, "Sampler0"),
			samplerSlot(indices, vanilla, "Sampler2")
		};
		this.pipelineInterfaceCache.put(pipeline, slots);
		return slots;
	}

	private void bindWorldInterface(final Pass pass, final com.mojang.renderpearl.backend.opengl.GlRenderPipeline pipeline,
		final com.mojang.renderpearl.frontend.FrontendRenderPipeline frontend) {
		int[] slots = this.resolvePipelineInterface(pipeline, frontend);
		int program = pass.program;
		if (pass.globalsBlock >= 0 && slots[0] >= 0 && pass.boundGlobalsSlot != slots[0]) {
			GlApi.glUniformBlockBinding(program, pass.globalsBlock, slots[0]);
			pass.boundGlobalsSlot = slots[0];
		}
		if (pass.chunkSectionBlock >= 0 && slots[1] >= 0 && pass.boundChunkSectionSlot != slots[1]) {
			GlApi.glUniformBlockBinding(program, pass.chunkSectionBlock, slots[1]);
			pass.boundChunkSectionSlot = slots[1];
		}
		if (pass.dynTransformsBlock >= 0 && slots[2] >= 0 && pass.boundDynTransformsSlot != slots[2]) {
			GlApi.glUniformBlockBinding(program, pass.dynTransformsBlock, slots[2]);
			pass.boundDynTransformsSlot = slots[2];
		}
		if (pass.vanillaDynTransformsBlock >= 0 && slots[2] >= 0 && pass.boundVanillaDynTransformsSlot != slots[2]) {
			GlApi.glUniformBlockBinding(program, pass.vanillaDynTransformsBlock, slots[2]);
			pass.boundVanillaDynTransformsSlot = slots[2];
		}
		int atlasUnit = slots[3];
		int lightUnit = slots[4] >= 0 ? slots[4] : pass.fallbackLightUnit;
		if (atlasUnit == pass.boundAtlasUnit && lightUnit == pass.boundLightUnit) {
			return;
		}
		boolean used = false;
		for (int i = 0, n = pass.samplers.size(); i < n; i++) {
			int[] smp = pass.samplers.get(i);
			if (smp[1] == K_ATLAS && atlasUnit >= 0 && smp[0] != atlasUnit) {
				if (!used) {
					GlStateManager._glUseProgram(program);
					used = true;
				}
				GlApi.glUniform1i(smp[2], atlasUnit);
				smp[0] = atlasUnit;
			} else if (smp[1] == K_LIGHTMAP && lightUnit >= 0 && smp[0] != lightUnit) {
				if (!used) {
					GlStateManager._glUseProgram(program);
					used = true;
				}
				GlApi.glUniform1i(smp[2], lightUnit);
				smp[0] = lightUnit;
			}
		}
		pass.boundAtlasUnit = atlasUnit;
		pass.boundLightUnit = lightUnit;
	}

	static int computeOutputLocMask(final String fragSrc, final PackPrograms.Program source, final String passName) {
		int mask = 0;
		if (source != null && source.outputs != null && !source.outputs.isEmpty()) {
			for (Integer loc : source.outputs.keySet()) {
				if (loc != null && loc >= 0 && loc < 8) {
					mask |= 1 << loc;
				}
			}
			if (mask != 0) {
				return mask;
			}
		}
		if (fragSrc != null) {
			int idx = 0;
			int n = fragSrc.length();
			while ((idx = fragSrc.indexOf("location", idx)) >= 0) {
				int p = idx + 8;
				while (p < n && (fragSrc.charAt(p) == ' ' || fragSrc.charAt(p) == '\t')) {
					p++;
				}
				if (p < n && fragSrc.charAt(p) == '=') {
					p++;
					while (p < n && (fragSrc.charAt(p) == ' ' || fragSrc.charAt(p) == '\t')) {
						p++;
					}
					if (p < n && fragSrc.charAt(p) >= '0' && fragSrc.charAt(p) <= '7') {
						int loc = fragSrc.charAt(p) - '0';
						int close = fragSrc.indexOf(')', p);
						if (close > p && close + 1 < n) {
							int q = close + 1;
							while (q < n && (fragSrc.charAt(q) == ' ' || fragSrc.charAt(q) == '\t' || fragSrc.charAt(q) == '\r' || fragSrc.charAt(q) == '\n')) {
								q++;
							}
							if (q + 3 < n && fragSrc.regionMatches(q, "out", 0, 3) && (fragSrc.charAt(q + 3) == ' ' || fragSrc.charAt(q + 3) == '\t')) {
								mask |= 1 << loc;
							}
						}
					}
				}
				idx += 8;
			}
			if (mask == 0 && "final".equals(passName) && fragSrc.contains("out ")) {
				mask = 1;
			}
		}
		return mask;
	}

	private static boolean passHasAnyBlend(final Pass p) {
		return p.hasCustomBlend && (!p.blendOff || p.perBufferBlendByIdx != null);
	}

	private void runPass(final Pass p, final int mainColor, final int mainDepth, final ShaderUniforms uniforms, final int w, final int h) {
		int[] db = p.drawBuffers;
		int len = db == null ? 0 : Math.min(db.length, this.maxDrawBuffers);
		int baseW = w;
		int baseH = h;
		boolean foundBase = false;
		for (int i = 0; i < len; i++) {
			int idx = db[i];
			if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS) {
				this.scratchColors[i] = 0;
			} else {
				Target t = this.targets[idx];
				this.scratchColors[i] = this.flipped[t.index] ? t.main : t.alt;
				if (!foundBase && t.width > 0 && t.height > 0) {
					baseW = t.width;
					baseH = t.height;
					foundBase = true;
				}
			}
		}
		this.applyBlend(p);
		this.attach(p, this.scratchColors, len, 0);
		int vw = Math.max(1, Math.round(baseW * p.scaleX));
		int vh = Math.max(1, Math.round(baseH * p.scaleY));
		if (!passHasAnyBlend(p) && !p.hasDiscard && p.scaleX >= 1.0F && p.scaleY >= 1.0F) {
			int invCount = 0;
			int outMask = p.outputLocMask;
			for (int i = 0; i < len; i++) {
				if (this.scratchColors[i] == 0 || (outMask & (1 << i)) == 0) {
					continue;
				}
				int idx = db[i];
				if (idx >= 0 && idx < ShaderPack.MAX_COLOR_TARGETS) {
					Target t = this.targets[idx];
					if (t != null && t.width == vw && t.height == vh) {
						this.scratchInvalidate[invCount++] = COLOR_ATTACHMENT0 + i;
					}
				}
			}
			if (invCount > 0) {
				GlApi.glInvalidateFramebuffer(DRAW_FRAMEBUFFER, this.scratchInvalidate, invCount);
			}
		}
		this.draw(p, mainColor, mainDepth, uniforms, vw, vh);
		if (p.hasCustomBlend) {
			this.disableAllBlend();
		}
		for (int i = 0; i < len; i++) {
			int idx = db[i];
			if (idx < 0 || idx >= ShaderPack.MAX_COLOR_TARGETS) {
				continue;
			}
			Target t = this.targets[idx];
			int writtenTex = this.scratchColors[i];
			int bit = 1 << idx;
			this.stageWrites.publish(p.postStage, bit, i, p.outputLocMask, p.flipMask, p.flipValue);
			if (t.alt != t.main && ((p.flipMask & bit) == 0 || (p.flipValue & bit) != 0)) {
				this.flipped[idx] = !this.flipped[idx];
			}
			// Mark the ACTUALLY WRITTEN texture stale (correct even when flip == false!)
			if (t.mipmap && filterable(t) && writtenTex != 0) {
				this.markColorMipStale(t, writtenTex);
			}
		}
	}

	public String describe(final String passName, final ShaderUniforms uniforms) {
		List<Pass> all = new ArrayList<>(this.passes);
		int hash = passName.indexOf('#');
		String suffix = hash < 0 ? "" : passName.substring(hash + 1);
		String baseName = hash < 0 ? passName : passName.substring(0, hash);
		for (WorldProgramGroup g : this.worldGroupsByProgram.values()) {
			if (g.terrainPass != null) {
				Pass tp = suffix.equals("depth") ? g.terrainPass.depthOnly : g.terrainPass;
				if (tp != null) {
					all.add(tp);
				}
			}
			for (Pass vp : g.variants.values()) {
				if (vp != null) {
					all.add(vp);
				}
			}
		}
		for (Pass p : all) {
			if (!p.name.equals(baseName)) {
				continue;
			}
			StringBuilder b = new StringBuilder();
			b.append("== ").append(p.name).append(" draw ").append(Arrays.toString(p.drawBuffers)).append('\n');
			for (ShaderUniforms.UniformEntry u : p.uniforms) {
				float[] v = uniforms.value(u.name);
				b.append("uniform ").append(u.name).append(" type ").append(u.type).append(" = ")
					.append(v == null ? "UNSET" : Arrays.toString(v)).append('\n');
			}
			for (int[] smp : p.samplers) {
				b.append("sampler unit ").append(smp[0]).append(" kind ").append(smp[1])
					.append(" index ").append(smp[2]).append(" type ").append(smp[3]).append('\n');
			}
			b.append("---- vertex ----\n").append(p.vertexSource).append("\n---- fragment ----\n").append(p.fragmentSource);
			return b.toString();
		}
		return "no pass " + passName;
	}

	private int attach(final Pass p, final int[] colors, final int count, final int depth) {
		if (p.fboGen != this.resizeGen) {
			this.clearPassFbos(p);
			p.fboGen = this.resizeGen;
		}
		List<FboEntry> cache = p.fboCache;
		for (int i = 0, n = cache.size(); i < n; i++) {
			FboEntry e = cache.get(i);
			if (e.matches(colors, count, depth)) {
				GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, e.fbo);
				return e.fbo;
			}
		}
		int fbo = GlApi.glGenFramebuffers();
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, fbo);
		int[] copyColors = new int[count];
		int[] bufs = count == 0 ? DRAW_BUF_NONE : new int[count];
		for (int i = 0; i < count; i++) {
			int tex = colors[i];
			copyColors[i] = tex;
			if (tex != 0) {
				GlApi.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT0 + i, TEXTURE_2D, tex, 0);
				bufs[i] = COLOR_ATTACHMENT0 + i;
			} else {
				bufs[i] = 0; // GL_NONE
			}
		}
		if (depth != 0) {
			GlApi.glFramebufferTexture2D(FRAMEBUFFER, DEPTH_ATTACHMENT, TEXTURE_2D, depth, 0);
		}
		GlApi.glDrawBuffers(bufs);
		// Formats were probed once at pack load (prepareWarmupQueue); skip synchronous glCheckFramebufferStatus IPC stalls.
		cache.add(new FboEntry(fbo, depth, copyColors));
		if (p.isWorldPass) {
			this.putWorldFbo(fbo, p);
		}
		return fbo;
	}

	private void draw(final Pass p, final int mainColor, final int mainDepth, final ShaderUniforms uniforms, final int vw, final int vh) {
		this.syncGlShadow();
		GlStateManager._viewport(0, 0, vw, vh);
		GlStateManager._glUseProgram(p.program);
		int[][] smps = p.samplerArray;
		for (int i = 0, n = smps.length; i < n; i++) {
			int[] s = smps[i];
			int unit = s[0];
			int tex;
			int samplerObj = this.samplerLinear;
			boolean mips = false;
			switch (s[1]) {
				case K_COLOR: {
					if (s.length > 4 && this.stageWrites.initial(p.postStage, s[2])) {
						tex = s[4];
						samplerObj = this.customSamplerFor(tex);
						break;
					}
					Target t = this.targets[p == this.copy ? this.copySource : s[2]];
					tex = this.flipped[t.index] ? t.alt : t.main;
					boolean wantMip = p != this.copy && (p.mipmapMask & (1 << t.index)) != 0;
					samplerObj = this.colorSamplerFor(t, wantMip);
					if (t.mipmap && wantMip && filterable(t)) {
						mips = this.consumeColorMipStale(t, tex);
					}
					break;
				}
				case K_DEPTH:
					tex = s[2] == 1 && this.opaqueDepthValid && this.depthTexOpaque != 0 ? this.depthTexOpaque : this.depthTex;
					samplerObj = this.samplerNearest;
					break;
				case K_MAIN:
					tex = mainColor;
					samplerObj = this.samplerNearest;
					break;
				case K_MAIN_DEPTH:
					tex = mainDepth;
					samplerObj = this.samplerNearest;
					break;
				case K_NOISE:
					tex = this.noiseTex;
					samplerObj = this.customSamplerFor(tex);
					break;
				case K_SHADOW:
					tex = this.shadowTex;
					samplerObj = this.shadowSamplerFor(s[2], s[3]);
					break;
				case K_SHADOW_COLOR: {
					int idx = s[2];
					int stex = idx >= 0 && idx < this.shadowColorTex.length ? this.shadowColorTex[idx] : 0;
					tex = stex != 0 ? stex : this.whiteTex;
					samplerObj = this.shadowColorSamplerFor(idx);
					if (stex != 0 && idx >= 0 && idx < this.shadowColorFmts.length
						&& this.directives.shadowColorMipmap[idx] && filterableFormat(this.shadowColorFmts[idx])) {
						mips = this.consumeShadowColorMipStale(idx);
					}
					break;
				}
				case K_FLAT_NORMAL:
					tex = this.flatNormalTex;
					break;
				case K_CUSTOM:
					tex = s[2];
					samplerObj = this.customSamplerFor(tex);
					break;
				case K_BLOCK_ID:
					tex = this.blockIdTex != 0 ? this.blockIdTex : this.blackTex;
					samplerObj = this.samplerNearest;
					break;
				case K_NONE:
					tex = 0;
					break;
				default:
					tex = this.blackTex;
					break;
			}
			boolean inRange = unit >= 0 && unit < 32;
			boolean texDiff = s[1] != K_NONE && (!inRange || this.shadowTexByUnit[unit] != tex);
			boolean sampDiff = !inRange || this.shadowSampByUnit[unit] != samplerObj;
			if (texDiff || mips) {
				if (this.shadowActiveUnit != unit) {
					activeUnit(unit);
					this.shadowActiveUnit = unit;
				}
				if (texDiff) {
					forceBind(tex);
					if (inRange) {
						this.shadowTexByUnit[unit] = tex;
					}
				}
				if (mips) {
					GlApi.glGenerateMipmap(TEXTURE_2D);
				}
			}
			if (sampDiff) {
				GlApi.glBindSampler(unit, samplerObj);
				if (inRange) {
					this.shadowSampByUnit[unit] = samplerObj;
				}
			}
		}
		int fid = uniforms.frameId();
		if (p.lastUniformFrame != fid) {
			p.lastUniformFrame = fid;
			uniforms.apply(p.uniforms);
		} else {
			uniforms.applyPerDraw(p.perDrawUniforms);
		}
		GlApi.glDrawArrays(TRIANGLES, 0, 6);
	}

	// Resyncs only vanilla texture units (< 12) tracked by GlStateManager; pack-only units 12..31 are left alone
	public static void resyncGlState() {
		glStateShadowEpoch++;
		GlApi.invalidateDrawStateShadow();
		GlStateManager._glBindVertexArray(0);
		long touched = touchedUnits;
		touchedUnits = 0L;
		int limit = Math.min(12, maxTexUnits);
		for (int unit = 0; unit < limit; unit++) {
			if (((touched >>> unit) & 1L) == 0L) {
				continue;
			}
			GlApi.glBindSampler(unit, 0);
			GlStateManager.current()._activeTexture(TEXTURE0 + unit);
			GlApi.glActiveTexture(TEXTURE0 + unit);
			GlStateManager.current()._bindTexture(0);
			GlApi.glBindTexture(TEXTURE_2D, 0);
		}
		GlStateManager.current()._activeTexture(TEXTURE0);
		GlApi.glActiveTexture(TEXTURE0);
		GlStateManager.current()._glBindFramebuffer(FRAMEBUFFER, 0);
		GlStateManager.current()._disablePolygonOffset();
		GlStateManager.current()._polygonOffset(0.0F, 0.0F);
		GlStateManager.current()._depthFunc(LEQUAL);
	}

	private boolean closed;

	public void close() {
		if (this.closed) {
			return;
		}
		this.closed = true;
		this.lodDrawActive = false;
		this.lodGrainSampler = false;
		this.cleanupWarmup();
		for (Pending p : this.pendings()) {
			this.discardPending(p);
		}
		this.pendingPasses.clear();
		for (WorldProgramGroup g : this.worldGroupsByProgram.values()) {
			g.pendingTerrain = null;
			g.pendingDepthOnly = null;
			g.pendingVariants.clear();
			if (g.terrainPass != null) {
				this.clearPassFbos(g.terrainPass);
				GlApi.glDeleteProgram(g.terrainPass.program);
				if (g.terrainPass.depthOnly != null) {
					this.clearPassFbos(g.terrainPass.depthOnly);
					GlApi.glDeleteProgram(g.terrainPass.depthOnly.program);
					g.terrainPass.depthOnly = null;
				}
				g.terrainPass = null;
			}
			for (Pass vp : g.variants.values()) {
				if (vp != null) {
					this.clearPassFbos(vp);
					GlApi.glDeleteProgram(vp.program);
				}
			}
			g.variants.clear();
		}
		this.worldGroupsByProgram.clear();
		this.worldGroupsByName.clear();
		this.buildWorldGroups.clear();

		for (Pass p : this.passes) {
			this.clearPassFbos(p);
			GlApi.glDeleteProgram(p.program);
		}
		this.passes.clear();

		for (Pass p : new Pass[] {this.prep, this.copy}) {
			if (p != null) {
				this.clearPassFbos(p);
				GlApi.glDeleteProgram(p.program);
			}
		}
		this.prep = null;
		this.copy = null;

		for (ClearBatch batch : this.clearBatches) {
			deleteFramebuffer(batch.fbo);
			if (batch.altFbo != 0) {
				deleteFramebuffer(batch.altFbo);
			}
		}
		this.clearBatches.clear();

		if (this.shadowFbo != 0) {
			deleteFramebuffer(this.shadowFbo);
			this.shadowFbo = 0;
		}
		if (this.shadowTex != 0 && this.shadowTex != this.farDepthTex) {
			deleteTexture(this.shadowTex);
		}
		this.shadowTex = 0;
		for (int i = 0; i < this.shadowColorTex.length; i++) {
			if (this.shadowColorTex[i] != 0) {
				deleteTexture(this.shadowColorTex[i]);
				this.shadowColorTex[i] = 0;
			}
		}
		for (Target t : this.targets) {
			if (t != null && t.main != 0) {
				deleteTargetTextures(t);
				t.main = 0;
				t.alt = 0;
			}
		}
		for (int tex : new int[] {this.depthTex, this.noiseTex, this.farDepthTex, this.whiteTex, this.blackTex, this.flatNormalTex, this.blockIdTex}) {
			deleteTexture(tex);
		}
		this.depthTex = 0;
		this.noiseTex = 0;
		this.farDepthTex = 0;
		this.whiteTex = 0;
		this.blackTex = 0;
		this.flatNormalTex = 0;
		this.blockIdTex = 0;

		for (int tex : this.customTextures) {
			deleteTexture(tex);
		}
		this.customTextures.clear();
		this.customBySampler.clear();
		this.clearCustomFlags();
		ShaderPacks.atlasSampler = 0;

		for (int s : new int[] {
			this.samplerLinear, this.samplerNearest, this.samplerRepeat, this.samplerRepeatNearest,
			this.samplerMip, this.samplerNearestMip, this.samplerShadowLinear, this.samplerShadowNearest, this.samplerAtlas
		}) {
			if (s != 0) {
				GlApi.glDeleteSamplers(s);
			}
		}
		this.samplerLinear = 0;
		this.samplerNearest = 0;
		this.samplerRepeat = 0;
		this.samplerRepeatNearest = 0;
		this.samplerMip = 0;
		this.samplerNearestMip = 0;
		this.samplerShadowLinear = 0;
		this.samplerShadowNearest = 0;
		this.samplerAtlas = 0;
		if (this.clearFbo != 0) {
			deleteFramebuffer(this.clearFbo);
			this.clearFbo = 0;
		}
		if (this.sceneRedirect != null) {
			this.clearPassFbos(this.sceneRedirect);
			this.sceneRedirect = null;
		}
		this.destroyBlitFbos();
		if (this.blitFbo != 0) {
			deleteFramebuffer(this.blitFbo);
			this.blitFbo = 0;
		}
		if (this.depthTexOpaque != 0) {
			deleteTexture(this.depthTexOpaque);
			this.depthTexOpaque = 0;
		}
		if (this.dummySectionTableUbo != 0) {
			GlApi.glDeleteBuffers(this.dummySectionTableUbo);
			this.dummySectionTableUbo = 0;
		}
		if (this.vao != 0) {
			GlApi.glDeleteVertexArrays(this.vao);
			GlApi.glDeleteBuffers(this.vbo);
			this.vao = 0;
			this.vbo = 0;
		}
		this.clearWorldFbos();
		this.worldPipelineBindings.clear();
		this.pipelineInterfaceCache.clear();
		this.clearStaleMips();
		this.translucentReadWriteMask = 0;
		this.buildSteps.clear();
		if (this.repairList != null) {
			this.repairList.clear();
			this.repairList = null;
		}
		this.buildPrograms = null;
		this.cachedPassSources = null;
	}

	public long targetBytes() {
		if (this.width <= 0 || this.height <= 0) {
			return 0L;
		}
		long total = (long) this.width * this.height * 4L;
		if (this.depthTexOpaque != 0) {
			total += (long) this.width * this.height * 4L;
		}
		for (Target t : this.targets) {
			if (t != null && t.width > 0 && t.height > 0) {
				int bpp = bytesPerPixel(t.format);
				total += (t.alt != t.main ? 2L : 1L) * t.width * t.height * bpp;
			}
		}
		return total;
	}

	private static int bytesPerPixel(final Format f) {
		int channels = (f.format == RED || f.format == RED_INTEGER) ? 1
			: (f.format == RG || f.format == RG_INTEGER) ? 2
			: (f.format == RGB) ? 3 : 4;
		if (f.internal == 35898 || f.internal == 32857) {
			return 4; // R11F_G11F_B10F, RGB10_A2
		}
		if (f.type == FLOAT || f.type == INT || f.type == UNSIGNED_INT) {
			return channels * 4;
		}
		if (f.type == HALF_FLOAT || f.type == SHORT || f.type == UNSIGNED_SHORT) {
			return channels * 2;
		}
		return channels;
	}
}
