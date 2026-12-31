// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.renderpearl.backend.opengl;

import com.mojang.blaze3d.webgl.GlslEs;
import com.mojang.blaze3d.webgl.WebGL2RenderingContext;
import com.mojang.blaze3d.webgl.WebGLDrawBuffersIndexed;
import com.mojang.blaze3d.webgl.WebGLQueryObject;
import com.mojang.blaze3d.webgl.WebGLSampler;
import com.mojang.blaze3d.webgl.WebGLSync;
import com.mojang.blaze3d.webgl.WebGLVertexArrayObject;
import com.mojang.renderpearl.backend.browser.RenderPearlGlslEs;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSObject;
import org.teavm.jso.core.JSString;
import org.teavm.jso.typedarrays.Int8Array;
import org.teavm.jso.typedarrays.Uint8Array;
import org.teavm.jso.typedarrays.ArrayBufferView;
import org.teavm.jso.typedarrays.Int16Array;
import org.teavm.jso.typedarrays.Uint16Array;
import org.teavm.jso.typedarrays.Int32Array;
import org.teavm.jso.typedarrays.Uint32Array;
import org.teavm.jso.typedarrays.Float32Array;
import org.teavm.jso.webgl.WebGLBuffer;
import org.teavm.jso.webgl.WebGLActiveInfo;
import org.teavm.jso.webgl.WebGLFramebuffer;
import org.teavm.jso.webgl.WebGLProgram;
import org.teavm.jso.webgl.WebGLShader;
import org.teavm.jso.webgl.WebGLTexture;
import org.teavm.jso.webgl.WebGLUniformLocation;

public final class GlApi {
	private static WebGL2RenderingContext gl;
	private static WebGLDrawBuffersIndexed drawBuffersIndexed;
	private static boolean colorBufferFloat;
	private static boolean floatBlend;
	private static boolean floatLinear;
	private static boolean parallelCompile;
	public static boolean captureMode;

	private static final class IntFreeList {
		int[] ids = new int[32];
		int size;

		void push(final int id) {
			if (size == ids.length) {
				ids = java.util.Arrays.copyOf(ids, ids.length * 2);
			}
			ids[size++] = id;
		}

		int pop() {
			return ids[--size];
		}

		void clear() {
			size = 0;
		}
	}

	private static final List<WebGLBuffer> buffers = newTable();
	private static final IntFreeList freeBuffers = new IntFreeList();
	private static final List<WebGLTexture> textures = newTable();
	private static final IntFreeList freeTextures = new IntFreeList();
	private static final List<WebGLProgram> programs = newTable();
	private static final IntFreeList freePrograms = new IntFreeList();
	private static final List<WebGLShader> shaders = newTable();
	private static final IntFreeList freeShaders = new IntFreeList();
	private static int[] shaderTypes = new int[64];
	private static final List<WebGLFramebuffer> framebuffers = newTable();
	private static final IntFreeList freeFramebuffers = new IntFreeList();
	private static final List<WebGLVertexArrayObject> vertexArrays = newTable();
	private static final IntFreeList freeVertexArrays = new IntFreeList();
	private static final List<WebGLSampler> samplers = newTable();
	private static final IntFreeList freeSamplers = new IntFreeList();
	private static final List<WebGLQueryObject> queries = newTable();
	private static final IntFreeList freeQueries = new IntFreeList();
	private static final List<JSObject> fences = newTable();
	private static final IntFreeList freeFences = new IntFreeList();
	private static final List<WebGLSync> syncs = newTable();
	private static final IntFreeList freeSyncs = new IntFreeList();

	private static void setShaderType(final int shader, final int type) {
		if (shader <= 0) {
			return;
		}
		if (shader >= shaderTypes.length) {
			shaderTypes = java.util.Arrays.copyOf(shaderTypes, Math.max(shader + 1, shaderTypes.length * 2));
		}
		shaderTypes[shader] = type;
	}

	private static int shaderTypeOf(final int shader) {
		return shader > 0 && shader < shaderTypes.length ? shaderTypes[shader] : 0;
	}

	private static final int SLOT_ARRAY_BUFFER = 0;
	private static final int SLOT_ELEMENT_ARRAY_BUFFER = 1;
	private static final int SLOT_UNIFORM_BUFFER = 2;
	private static final int SLOT_COPY_READ_BUFFER = 3;
	private static final int SLOT_COPY_WRITE_BUFFER = 4;
	private static final int SLOT_PIXEL_PACK_BUFFER = 5;
	private static final int SLOT_PIXEL_UNPACK_BUFFER = 6;
	private static final int SLOT_TRANSFORM_FEEDBACK_BUFFER = 7;
	private static final int FIXED_TARGET_SLOTS = 8;
	private static final int TARGET_SLOTS = 16;
	private static final int[] targetKey = new int[TARGET_SLOTS];
	private static final int[] targetBoundBuffer = new int[TARGET_SLOTS];
	private static final MappedRange[] targetMapped = new MappedRange[TARGET_SLOTS];
	private static int targetCount = FIXED_TARGET_SLOTS;

	private static int targetSlot(final int target) {
		switch (target) {
			case 34962: return SLOT_ARRAY_BUFFER;
			case 34963: return SLOT_ELEMENT_ARRAY_BUFFER;
			case 35345: return SLOT_UNIFORM_BUFFER;
			case 36662: return SLOT_COPY_READ_BUFFER;
			case 36663: return SLOT_COPY_WRITE_BUFFER;
			case 35051: return SLOT_PIXEL_PACK_BUFFER;
			case 35052: return SLOT_PIXEL_UNPACK_BUFFER;
			case 35982: return SLOT_TRANSFORM_FEEDBACK_BUFFER;
			default: break;
		}
		for (int i = FIXED_TARGET_SLOTS; i < targetCount; i++) {
			if (targetKey[i] == target) {
				return i;
			}
		}
		if (targetCount == TARGET_SLOTS) {
			throw new IllegalStateException("GlApi: more than " + TARGET_SLOTS + " distinct GL buffer targets seen; grow TARGET_SLOTS");
		}
		targetKey[targetCount] = target;
		return targetCount++;
	}

	private static int targetSlotOrMinusOne(final int target) {
		switch (target) {
			case 34962: return SLOT_ARRAY_BUFFER;
			case 34963: return SLOT_ELEMENT_ARRAY_BUFFER;
			case 35345: return SLOT_UNIFORM_BUFFER;
			case 36662: return SLOT_COPY_READ_BUFFER;
			case 36663: return SLOT_COPY_WRITE_BUFFER;
			case 35051: return SLOT_PIXEL_PACK_BUFFER;
			case 35052: return SLOT_PIXEL_UNPACK_BUFFER;
			case 35982: return SLOT_TRANSFORM_FEEDBACK_BUFFER;
			default: break;
		}
		for (int i = FIXED_TARGET_SLOTS; i < targetCount; i++) {
			if (targetKey[i] == target) {
				return i;
			}
		}
		return -1;
	}

	private static boolean bindFilter = true;
	static int churnBindSkipped;
	private static int[] elementBufferByVao = filledArray(64);
	private static int[][] divisorByVao = new int[64][];
	private static final int[] samplerByUnit = filledArray(32);
	private static final int[] scissorShadow = { -1, -1, -1, -1 };
	private static final int[] viewportShadow = { -1, -1, -1, -1 };
	private static double clearDepthShadow = Double.NaN;
	private static boolean clearColorKnown;
	private static int clearColorRBits;
	private static int clearColorGBits;
	private static int clearColorBBits;
	private static int clearColorABits;
	private static final int UBO_SLOTS = 16;
	private static final int[] uboBuf = filledArray(UBO_SLOTS);
	private static final int[] uboOff = new int[UBO_SLOTS];
	private static final int[] uboLen = new int[UBO_SLOTS];
	private static int currentProgram = -1;
	private static int unpackRowLengthShadow = -1;
	private static int unpackSkipPixelsShadow = -1;
	private static int unpackSkipRowsShadow = -1;
	private static int unpackAlignmentShadow = -1;
	private static int packAlignmentShadow = -1;
	private static int unpackImageHeightShadow = -1;
	private static int depthFuncShadow = -1;
	private static int depthMaskShadow = -1;
	private static int colorMaskShadow = -1;
	private static int blendSrcRgbShadow = -1;
	private static int blendDstRgbShadow = -1;
	private static int blendSrcAlphaShadow = -1;
	private static int blendDstAlphaShadow = -1;
	private static int blendEqRgbShadow = -1;
	private static int blendEqAlphaShadow = -1;
	private static boolean polygonOffsetKnown;
	private static int polygonOffsetFactorBits;
	private static int polygonOffsetUnitsBits;
	private static int capKnownMask;
	private static int capEnabledMask;
	private static boolean loggedMissingDrawBuffersIndexed;

	private static int capBit(final int cap) {
		switch (cap) {
			case 3042: return 1;  // GL_BLEND
			case 2884: return 2;  // GL_CULL_FACE
			case 2929: return 4;  // GL_DEPTH_TEST
			case 3089: return 8;  // GL_SCISSOR_TEST
			case 32823: return 16; // GL_POLYGON_OFFSET_FILL
			default: return 0;
		}
	}

	/** Invalidates shadowed raster/blend/depth/cap state (e.g. after external FBO or shaderpack resets). */
	public static void invalidateDrawStateShadow() {
		depthFuncShadow = -1;
		depthMaskShadow = -1;
		colorMaskShadow = -1;
		blendSrcRgbShadow = -1;
		blendDstRgbShadow = -1;
		blendSrcAlphaShadow = -1;
		blendDstAlphaShadow = -1;
		blendEqRgbShadow = -1;
		blendEqAlphaShadow = -1;
		polygonOffsetKnown = false;
		polygonOffsetFactorBits = 0;
		polygonOffsetUnitsBits = 0;
		capKnownMask = 0;
		capEnabledMask = 0;
	}

	private static int[] filledArray(final int n) {
		int[] a = new int[n];
		java.util.Arrays.fill(a, -1);
		return a;
	}

	private static int elementBufferOf(final int vao) {
		return vao < elementBufferByVao.length ? elementBufferByVao[vao] : -1;
	}

	private static void setElementBufferOf(final int vao, final int buffer) {
		if (vao >= elementBufferByVao.length) {
			int old = elementBufferByVao.length;
			elementBufferByVao = java.util.Arrays.copyOf(elementBufferByVao, Math.max(vao + 1, old * 2));
			java.util.Arrays.fill(elementBufferByVao, old, elementBufferByVao.length, -1);
		}
		elementBufferByVao[vao] = buffer;
	}

	private static boolean sameRect(final int[] shadow, final int x, final int y, final int w, final int h) {
		if (bindFilter && shadow[0] == x && shadow[1] == y && shadow[2] == w && shadow[3] == h) {
			churnBindSkipped++;
			return true;
		}
		shadow[0] = x;
		shadow[1] = y;
		shadow[2] = w;
		shadow[3] = h;
		return false;
	}

	private static int boundBuffer(final int target) {
		int slot = targetSlotOrMinusOne(target);
		return slot < 0 ? 0 : targetBoundBuffer[slot];
	}

	private static final List<List<WebGLUniformLocation>> uniformLocationList = new ArrayList<>();

	private GlApi() {
	}

	private static <T extends JSObject> void clearTable(final List<T> table) {
		table.clear();
		table.add(null);
	}

	public static void init(final WebGL2RenderingContext context) {
		gl = context;
		bindFilter = !"false".equals(System.getProperty("web263.glBindFilter"));
		clearTable(buffers);
		freeBuffers.clear();
		clearTable(textures);
		freeTextures.clear();
		clearTable(programs);
		freePrograms.clear();
		clearTable(shaders);
		freeShaders.clear();
		java.util.Arrays.fill(shaderTypes, 0);
		clearTable(framebuffers);
		freeFramebuffers.clear();
		clearTable(vertexArrays);
		freeVertexArrays.clear();
		clearTable(samplers);
		freeSamplers.clear();
		clearTable(queries);
		freeQueries.clear();
		clearTable(fences);
		freeFences.clear();
		clearTable(twinPrograms);
		uniformLocationList.clear();
		clearTable(syncs);
		freeSyncs.clear();
		for (int i = 0; i < targetMapped.length; i++) {
			MappedRange m = targetMapped[i];
			if (m != null && m.nmapPoolAddr != 0L) {
				org.lwjgl.system.MemoryUtil.nmemFree(m.nmapPoolAddr);
				m.nmapPoolAddr = 0L;
				m.nmapPoolCap = 0;
				m.nmapCachedView = null;
			}
		}
		for (int i = 0; i < bufferShadows.length; i++) {
			if (bufferShadows[i] != null) {
				org.lwjgl.system.MemoryUtil.memFree(bufferShadows[i]);
				bufferShadows[i] = null;
			}
			if (i < bufferLastViews.length) {
				bufferLastViews[i] = null;
			}
		}
		resetStateCaches();
		markEngineStd140(context);
		JSObject extension = context.getExtension(JSString.valueOf("OES_draw_buffers_indexed"));
		drawBuffersIndexed = extension == null ? null : extension.cast();
		colorBufferFloat = context.getExtension(JSString.valueOf("EXT_color_buffer_float")) != null;
		floatBlend = context.getExtension(JSString.valueOf("EXT_float_blend")) != null;
		floatLinear = context.getExtension(JSString.valueOf("OES_texture_float_linear")) != null;
		parallelCompile = context.getExtension(JSString.valueOf("KHR_parallel_shader_compile")) != null;
		multiDrawProbed = false;
		multiDrawAvailable = false;
		sectionTableBinding = -1;
		sectionTableBuffer = 0;
		java.util.Arrays.fill(twinState, TWIN_NONE);
		// WebGL has no base vertex: translucent terrain goes up with absolute indices (tune "terrainAbsTranslucent").
		// Only here, so the WebGPU back end, which has one, keeps the original index data.
		net.minecraft.client.renderer.chunk.SectionRenderDispatcher.web263AbsoluteTranslucent = true;
	}

	// Terrain multi-draw (WEBGL_multi_draw; tune "terrainMultiDraw"). A terrain program
	// gets a twin: the same fragment shader, and a vertex shader that reads the section origin from a
	// table row per draw (GlslEs.withSectionTable). One multiDrawElementsWEBGL call on the twin then
	// replaces a bindBufferRange + drawElements pair per section. The engine's own programs and shader
	// text are not touched; while the switch is on (the default) a terrain program's twin is started as
	// soon as the program links (terrainTwinsAtLink), so the shader warm-up records it and a world never
	// waits on it; a twin that does not link is never used: the caller keeps drawing section by section.
	private static final byte TWIN_NONE = 0;
	private static final byte TWIN_LINKING = 1;
	private static final byte TWIN_READY = 2;
	private static final byte TWIN_FAILED = 3;
	private static final byte TWIN_SELF_READY = 4;
	private static boolean multiDrawProbed;
	private static boolean multiDrawAvailable;
	private static int sectionTableBinding = -1;
	private static int sectionTableBuffer;
	private static int sectionTableRing;
	private static final int SECTION_TABLE_RING = 512 * 1024;
	private static final int SECTION_TABLE_BYTES = GlslEs.SECTION_TABLE_ROWS * 16;
	private static byte[] twinState = new byte[64];
	// A table like programs: TeaVM's WasmGC back end emits invalid code for Java arrays of JS-object types.
	private static final List<WebGLProgram> twinPrograms = newTable();
	private static long multiDrawOffsets;
	private static int multiDrawOffsetsCapacity;
	private static String[] shaderTerrainVertexSource = new String[64];
	private static int[] programVertexShader = new int[64];
	private static String[] programTerrainVertexSource = new String[64];
	/** Start each terrain program's twin as soon as the program links (on while terrainMultiDraw is on). */
	public static boolean terrainTwinsAtLink = true;

	private static void probeMultiDraw() {
		if (!multiDrawProbed && gl != null) {
			multiDrawProbed = true;
			sectionTableBinding = (int)jsNumber(gl.getParameter(35375)) - 1;
			multiDrawAvailable = org.lwjgl.system.MemoryUtil.LINEAR && sectionTableBinding >= UBO_SLOTS
				&& (int)jsNumber(gl.getParameter(35376)) >= SECTION_TABLE_BYTES && jsMultiDrawExtension(gl);
		}
	}

	public static boolean terrainMultiDrawAvailable() {
		if (gl == null) {
			return false;
		}
		probeMultiDraw();
		return multiDrawAvailable;
	}

	public static int sectionTableBinding() {
		if (gl == null) {
			return -1;
		}
		probeMultiDraw();
		return sectionTableBinding;
	}

	public static void markProgramSectionTableReady(final int program) {
		if (program <= 0) {
			return;
		}
		if (gl != null) {
			probeMultiDraw();
		}
		if (program >= twinState.length) {
			twinState = java.util.Arrays.copyOf(twinState, Math.max(program + 1, twinState.length * 2));
		}
		twinState[program] = TWIN_SELF_READY;
	}

	private static void setShaderTerrainVertexSource(final int shader, final String source) {
		if (shader <= 0) {
			return;
		}
		if (source == null) {
			if (shader < shaderTerrainVertexSource.length) {
				shaderTerrainVertexSource[shader] = null;
			}
			return;
		}
		if (shader >= shaderTerrainVertexSource.length) {
			shaderTerrainVertexSource = java.util.Arrays.copyOf(shaderTerrainVertexSource, Math.max(shader + 1, shaderTerrainVertexSource.length * 2));
		}
		shaderTerrainVertexSource[shader] = source;
	}

	private static void setProgramVertexShader(final int program, final int shader) {
		if (program <= 0) {
			return;
		}
		if (program >= programVertexShader.length) {
			programVertexShader = java.util.Arrays.copyOf(programVertexShader, Math.max(program + 1, programVertexShader.length * 2));
		}
		programVertexShader[program] = shader;
	}

	private static void setProgramTerrainVertexSource(final int program, final String source) {
		if (program <= 0) {
			return;
		}
		if (source == null) {
			if (program < programTerrainVertexSource.length) {
				programTerrainVertexSource[program] = null;
			}
			return;
		}
		if (program >= programTerrainVertexSource.length) {
			programTerrainVertexSource = java.util.Arrays.copyOf(programTerrainVertexSource, Math.max(program + 1, programTerrainVertexSource.length * 2));
		}
		programTerrainVertexSource[program] = source;
	}

	@JSBody(params = {"gl"}, script =
		"var ext = gl.getExtension('WEBGL_multi_draw'); gl.__web263MultiDraw = ext; return !!ext && typeof ext.multiDrawElementsWEBGL === 'function';")
	private static native boolean jsMultiDrawExtension(WebGL2RenderingContext gl);

	@JSBody(params = {"gl", "mode", "counts", "type", "offsets", "drawcount"}, script =
		"var m = globalThis.__teavmMemory.buffer; if (gl.__web263I32Buffer !== m || !gl.__web263I32) { gl.__web263I32Buffer = m; gl.__web263I32 = new Int32Array(m); }"
		+ " gl.__web263MultiDraw.multiDrawElementsWEBGL(mode, gl.__web263I32, counts >>> 2, type, gl.__web263I32, offsets >>> 2, drawcount);")
	private static native void jsMultiDrawElements(WebGL2RenderingContext gl, int mode, int counts, int type, int offsets, int drawcount);

	@JSBody(params = {"gl", "program"}, script =
		"var s = gl.getAttachedShaders(program) || [];"
		+ " for (var i = 0; i < s.length; i++) { if (gl.getShaderParameter(s[i], gl.SHADER_TYPE) === gl.VERTEX_SHADER) { return gl.getShaderSource(s[i]); } }"
		+ " return null;")
	private static native String jsVertexSource(WebGL2RenderingContext gl, WebGLProgram program);

	/** Compiles {@code vertexSource} and links it with the fragment shader of {@code program}; null if that has none. */
	@JSBody(params = {"gl", "program", "vertexSource"}, script =
		"var s = gl.getAttachedShaders(program) || [], fs = null;"
		+ " for (var i = 0; i < s.length; i++) { if (gl.getShaderParameter(s[i], gl.SHADER_TYPE) === gl.FRAGMENT_SHADER) { fs = s[i]; } }"
		+ " if (!fs) { return null; }"
		+ " var vs = gl.createShader(gl.VERTEX_SHADER); gl.shaderSource(vs, vertexSource); gl.compileShader(vs);"
		+ " var twin = gl.createProgram(); gl.attachShader(twin, vs); gl.attachShader(twin, fs); gl.linkProgram(twin); gl.deleteShader(vs);"
		+ " return twin;")
	private static native WebGLProgram jsLinkTwin(WebGL2RenderingContext gl, WebGLProgram program, String vertexSource);

	/**
	 * A linked twin gets the block bindings and sampler units of its original, and its table block the
	 * table's binding point. Returns "" when the twin can be used, otherwise why not.
	 */
	@JSBody(params = {"gl", "program", "twin", "current", "tableBlock", "tableBinding"}, script =
		"if (!gl.getProgramParameter(twin, gl.LINK_STATUS)) {"
		+ "  var log = 'link: ' + gl.getProgramInfoLog(twin), sh = gl.getAttachedShaders(twin) || [];"
		+ "  for (var k = 0; k < sh.length; k++) { if (!gl.getShaderParameter(sh[k], gl.COMPILE_STATUS)) { log += ' | shader: ' + gl.getShaderInfoLog(sh[k]); } }"
		+ "  return log; }"
		+ " var table = false, n = gl.getProgramParameter(twin, gl.ACTIVE_UNIFORM_BLOCKS);"
		+ " for (var i = 0; i < n; i++) {"
		+ "  var name = gl.getActiveUniformBlockName(twin, i);"
		+ "  if (name === tableBlock) { gl.uniformBlockBinding(twin, i, tableBinding); table = true; continue; }"
		+ "  var j = gl.getUniformBlockIndex(program, name);"
		+ "  if (j === gl.INVALID_INDEX) { return 'block ' + name + ' is not in the original program'; }"
		+ "  gl.uniformBlockBinding(twin, i, gl.getActiveUniformBlockParameter(program, j, gl.UNIFORM_BLOCK_BINDING)); }"
		+ " if (!table) { return 'no table block'; }"
		+ " var problem = '', m = gl.getProgramParameter(twin, gl.ACTIVE_UNIFORMS);"
		+ " gl.useProgram(twin);"
		+ " for (var u = 0; u < m && !problem; u++) {"
		+ "  var info = gl.getActiveUniform(twin, u), from = info ? gl.getUniformLocation(program, info.name) : null, to = info ? gl.getUniformLocation(twin, info.name) : null;"
		+ "  if (!from || !to) { continue; }"
		+ "  var t = info.type;"
		+ "  if (t === gl.SAMPLER_2D || t === gl.SAMPLER_3D || t === gl.SAMPLER_CUBE || t === gl.SAMPLER_2D_SHADOW || t === gl.SAMPLER_2D_ARRAY"
		+ "    || t === gl.INT_SAMPLER_2D || t === gl.UNSIGNED_INT_SAMPLER_2D) { gl.uniform1i(to, gl.getUniform(program, from)); }"
		+ "  else { problem = 'uniform ' + info.name + ' is not a sampler'; } }"
		+ " gl.useProgram(current);"
		+ " return problem;")
	private static native String jsFinishTwin(WebGL2RenderingContext gl, WebGLProgram program, WebGLProgram twin, WebGLProgram current,
		String tableBlock, int tableBinding);

	/**
	 * True when draws of {@code program} (a terrain pipeline's GL program) may go out as
	 * uploadTerrainSectionRows + RenderPass.multiDrawIndexed. The first call for a program starts
	 * building its twin; until that is linked, and for good if it is not, the answer is false.
	 */
	public static boolean terrainBatchReady(final int program) {
		if (gl == null || program <= 0 || program >= programs.size()) {
			return false;
		}
		if (!multiDrawProbed) {
			probeMultiDraw();
		}
		if (!multiDrawAvailable) {
			return false;
		}
		if (program >= twinState.length) {
			twinState = java.util.Arrays.copyOf(twinState, Math.max(program + 1, twinState.length * 2));
		}
		while (twinPrograms.size() <= program) {
			twinPrograms.add(null);
		}
		byte state = twinState[program];
		if (state == TWIN_SELF_READY) {
			return true;
		}
		if (state == TWIN_NONE) {
			String vertex = program < programTerrainVertexSource.length ? programTerrainVertexSource[program] : null;
			if (vertex == null && program < programVertexShader.length) {
				int vs = programVertexShader[program];
				if (vs > 0 && vs < shaderTerrainVertexSource.length) {
					vertex = shaderTerrainVertexSource[vs];
				}
			}
			if (vertex == null) {
				twinState[program] = TWIN_FAILED;
				return false;
			}
			WebGLProgram original = programs.get(program);
			String withTable = original == null ? null : GlslEs.withSectionTable(vertex);
			WebGLProgram twin = withTable == null ? null : jsLinkTwin(gl, original, withTable);
			twinPrograms.set(program, twin);
			twinState[program] = twin == null ? TWIN_FAILED : TWIN_LINKING;
			setProgramTerrainVertexSource(program, null);
			return false;
		}
		if (state == TWIN_LINKING) {
			WebGLProgram twin = twinPrograms.get(program);
			if (parallelCompile && jsNumber(gl.getProgramParameter(twin, 37297)) == 0) {
				return false;
			}
			String problem = jsFinishTwin(gl, programs.get(program), twin, currentProgram > 0 ? programs.get(currentProgram) : null,
				GlslEs.SECTION_TABLE_BLOCK, sectionTableBinding);
			if (problem.isEmpty()) {
				state = TWIN_READY;
			} else {
				state = TWIN_FAILED;
				gl.deleteProgram(twin);
				twinPrograms.set(program, null);
				System.out.println("[26.3-web] terrain multi-draw is off for program " + program + ": " + problem);
			}
			twinState[program] = state;
		}
		return state == TWIN_READY;
	}

	/** -1 when multi-draw was looked for and cannot be used here (no extension, too few uniform buffer bindings), else 0. */
	public static int terrainBatchUnavailable() {
		return multiDrawProbed && !multiDrawAvailable ? -1 : 0;
	}

	/**
	 * Uploads {@code rows} 16-byte table rows (ivec3 section origin, float visibility bits) from linear
	 * memory and binds them as the section table of the next multi-draw. Row i belongs to draw i.
	 */
	public static void uploadTerrainSectionRows(final long address, final int rows) {
		if (!multiDrawProbed) {
			probeMultiDraw();
		}
		int bytes = rows * 16;
		if (bytes <= 0) {
			return;
		}
		int offset = (sectionTableRing + 255) & ~255;
		if (offset + bytes > SECTION_TABLE_RING) {
			offset = 0;
		}
		if (sectionTableBuffer == 0) {
			sectionTableBuffer = glGenBuffers();
			glBindBuffer(35345, sectionTableBuffer);
			glBufferData(35345, (long)(SECTION_TABLE_RING + SECTION_TABLE_BYTES), 35048);
			offset = 0;
		} else {
			glBindBuffer(35345, sectionTableBuffer);
		}
		jsBufferSubDataLinear(gl, 35345, offset, (int)address, bytes);
		glBindBufferRange(35345, sectionTableBinding, sectionTableBuffer, offset, SECTION_TABLE_BYTES);
		sectionTableRing = offset + bytes;
	}

	public static void resetStateCaches() {
		loggedMissingDrawBuffersIndexed = false;
		targetCount = FIXED_TARGET_SLOTS;
		java.util.Arrays.fill(targetKey, 0);
		java.util.Arrays.fill(targetBoundBuffer, 0);
		for (int i = 0; i < targetMapped.length; i++) {
			MappedRange m = targetMapped[i];
			if (m != null) {
				if (m.nmapPoolAddr != 0L) {
					org.lwjgl.system.MemoryUtil.nmemFree(m.nmapPoolAddr);
				}
				targetMapped[i] = null;
			}
		}
		java.util.Arrays.fill(elementBufferByVao, -1);
		java.util.Arrays.fill(divisorByVao, null);
		java.util.Arrays.fill(samplerByUnit, -1);
		java.util.Arrays.fill(scissorShadow, -1);
		java.util.Arrays.fill(viewportShadow, -1);
		clearDepthShadow = Double.NaN;
		clearColorKnown = false;
		clearColorRBits = 0;
		clearColorGBits = 0;
		clearColorBBits = 0;
		clearColorABits = 0;
		java.util.Arrays.fill(uboBuf, -1);
		java.util.Arrays.fill(uboOff, 0);
		java.util.Arrays.fill(uboLen, 0);
		currentProgram = -1;
		currentVertexArray = 0;
		java.util.Arrays.fill(vertexArrayAttribs, null);
		java.util.Arrays.fill(appliedBaseVertex, 0);
		attrib4fValidMask = 0;
		attribI4iValidMask = 0;
		activeUnit = 0;
		java.util.Arrays.fill(boundTexture2D, 0);
		java.util.Arrays.fill(boundTextureCube, 0);
		java.util.Arrays.fill(baseLevelByTexture, -1);
		java.util.Arrays.fill(maxLevelByTexture, -1);
		drawFramebuffer = 0;
		readFramebuffer = 0;
		java.util.Arrays.fill(drawBuffersByFramebuffer, null);
		unpackRowLengthShadow = -1;
		unpackSkipPixelsShadow = -1;
		unpackSkipRowsShadow = -1;
		unpackAlignmentShadow = -1;
		packAlignmentShadow = -1;
		unpackImageHeightShadow = -1;
		invalidateDrawStateShadow();
		java.util.Arrays.fill(bufferSizes, 0);
		java.util.Arrays.fill(shadowValidEnd, 0);
		java.util.Arrays.fill(bufferWriteGen, 0);
		java.util.Arrays.fill(bufferDirtyHi, 0);
		java.util.Arrays.fill(bufferUploadedGen, 0);
		java.util.Arrays.fill(utbOnlyBuffer, false);
		java.util.Arrays.fill(nonUtbBuffer, false);
		java.util.Arrays.fill(texBufSource, 0);
		java.util.Arrays.fill(texBufGen, 0);
		java.util.Arrays.fill(texBufFmt, 0);
		java.util.Arrays.fill(texBufSize, 0);
		java.util.Arrays.fill(texBufW, 0);
		java.util.Arrays.fill(texBufH, 0);
		cachedMaxTextureSize = 0;
		java.util.Arrays.fill(elementBuffers, false);
		java.util.Arrays.fill(bufferUsedInVao, false);
		java.util.Arrays.fill(shaderTerrainVertexSource, null);
		java.util.Arrays.fill(programVertexShader, 0);
		java.util.Arrays.fill(programTerrainVertexSource, null);
	}

	@JSBody(params = "gl", script = "gl.__engineStd140 = true; if (gl.__rawBindBufferRange) { gl.bindBufferRange = gl.__rawBindBufferRange; }")
	private static native void markEngineStd140(WebGL2RenderingContext gl);

	public static boolean ready() {
		return gl != null;
	}

	public static boolean hasColorBufferFloat() {
		return colorBufferFloat;
	}

	public static boolean hasFloatBlend() {
		return floatBlend;
	}

	public static boolean hasFloatLinear() {
		return floatLinear;
	}

	public static boolean hasParallelCompile() {
		return parallelCompile;
	}

	public static boolean glProgramDone(int program) {
		if (program <= 0 || program >= programs.size()) {
			return true;
		}
		WebGLProgram p = programs.get(program);
		if (p == null) {
			return true;
		}
		return !parallelCompile || jsNumber(gl.getProgramParameter(p, 37297)) != 0;
	}

	private static <T extends JSObject> List<T> newTable() {
		List<T> t = new ArrayList<>();
		t.add(null);
		return t;
	}

	private static <T extends JSObject> int register(final List<T> table, final IntFreeList free, final T obj) {
		while (free.size > 0) {
			int id = free.pop();
			if (id > 0 && id < table.size() && table.get(id) == null) {
				table.set(id, obj);
				return id;
			}
		}
		table.add(obj);
		return table.size() - 1;
	}

	private static <T extends JSObject> T release(final List<T> table, final IntFreeList free, final int id) {
		if (id <= 0 || id >= table.size()) {
			return null;
		}
		T obj = table.get(id);
		if (obj != null) {
			table.set(id, null);
			free.push(id);
		}
		return obj;
	}

	private static byte[] toArray(final ByteBuffer data) {
		byte[] out = new byte[data.remaining()];
		data.duplicate().get(out);
		return out;
	}

	public static boolean zeroCopyUploads = "true".equals(System.getProperty("eagler.gl.zeroCopyUploads"));

	@org.teavm.jso.JSBody(params = { "a", "off", "len" },
		script = "return a.subarray ? a.subarray(off, off + len) : null;")
	private static native Int8Array viewOf(@org.teavm.jso.JSByRef(optional = true) byte[] a, int off, int len);

	@org.teavm.jso.JSBody(params = { "a", "off", "len" },
		script = "return a.buffer ? new Uint8Array(a.buffer, a.byteOffset + off, len) : null;")
	private static native Uint8Array pixelViewOf(@org.teavm.jso.JSByRef(optional = true) byte[] a, int off, int len);

	private static Int8Array copyToJs(final ByteBuffer data) {
		long address = org.lwjgl.system.MemoryUtil.memLinearAddress(data);
		if (address >= 0) {
			churnViewUploads++;
			return linearView((int)address, data.remaining());
		}
		if (zeroCopyUploads && data.hasArray()) {
			Int8Array view = viewOf(data.array(), data.arrayOffset() + data.position(), data.remaining());
			if (view != null) {
				churnViewUploads++;
				return view;
			}
		}
		churnCopyUploads++;
		byte[] src = toArray(data);
		Int8Array arr = Int8Array.create(src.length);
		arr.set(src);
		return arr;
	}

	@JSBody(params = {"gl", "target", "dstOffset", "srcAddress", "length"}, script =
		"var m = globalThis.__teavmMemory.buffer;"
		+ " if (gl.__web263U8Buffer !== m) { gl.__web263U8Buffer = m; gl.__web263U8 = new Uint8Array(m); gl.__web263I8 = null; gl.__web263U16 = null; gl.__web263I16 = null; gl.__web263U32 = null; gl.__web263I32 = null; gl.__web263F32 = null; }"
		+ " gl.bufferSubData(target, dstOffset, gl.__web263U8, srcAddress >>> 0, length);")
	private static native void jsBufferSubDataLinear(WebGL2RenderingContext gl, int target, int dstOffset, int srcAddress, int length);

	@JSBody(params = {"gl", "target", "srcAddress", "length", "usage"}, script =
		"var m = globalThis.__teavmMemory.buffer;"
		+ " if (gl.__web263U8Buffer !== m) { gl.__web263U8Buffer = m; gl.__web263U8 = new Uint8Array(m); gl.__web263I8 = null; gl.__web263U16 = null; gl.__web263I16 = null; gl.__web263U32 = null; gl.__web263I32 = null; gl.__web263F32 = null; }"
		+ " gl.bufferData(target, gl.__web263U8, usage, srcAddress >>> 0, length);")
	private static native void jsBufferDataLinear(WebGL2RenderingContext gl, int target, int srcAddress, int length, int usage);

	@JSBody(params = {"gl", "target", "srcOffset", "dstAddress", "length"}, script =
		"var m = globalThis.__teavmMemory.buffer;"
		+ " if (gl.__web263U8Buffer !== m) { gl.__web263U8Buffer = m; gl.__web263U8 = new Uint8Array(m); gl.__web263I8 = null; gl.__web263U16 = null; gl.__web263I16 = null; gl.__web263U32 = null; gl.__web263I32 = null; gl.__web263F32 = null; }"
		+ " gl.getBufferSubData(target, srcOffset, gl.__web263U8, dstAddress >>> 0, length);")
	private static native void jsGetBufferSubDataLinear(WebGL2RenderingContext gl, int target, int srcOffset, int dstAddress, int length);

	@JSBody(params = {"gl", "x", "y", "w", "h", "format", "type", "dstAddress"}, script =
		"var m = globalThis.__teavmMemory.buffer;"
		+ " if (gl.__web263U8Buffer !== m) { gl.__web263U8Buffer = m; gl.__web263U8 = new Uint8Array(m); gl.__web263I8 = null; gl.__web263U16 = null; gl.__web263I16 = null; gl.__web263U32 = null; gl.__web263I32 = null; gl.__web263F32 = null; }"
		+ " gl.readPixels(x, y, w, h, format, type, gl.__web263U8, dstAddress >>> 0);")
	private static native void jsReadPixelsLinear(WebGL2RenderingContext gl, int x, int y, int w, int h, int format, int type, int dstAddress);

	private static void bufferSubData(final int target, final int dstOffset, final ByteBuffer data) {
		int len = data.remaining();
		if (len <= 0) {
			return;
		}
		long address = org.lwjgl.system.MemoryUtil.memLinearAddress(data);
		if (address >= 0L) {
			churnViewUploads++;
			jsBufferSubDataLinear(gl, target, dstOffset, (int)address, len);
			return;
		}
		gl.bufferSubData(target, dstOffset, copyToJs(data));
	}

	@org.teavm.jso.JSBody(params = {"address", "length"}, script =
		"return new Int8Array(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native Int8Array linearView(int address, int length);

	@org.teavm.jso.JSBody(params = {"address", "length"}, script =
		"return new Uint8Array(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native Uint8Array linearUint8View(int address, int length);

	@org.teavm.jso.JSBody(params = {"address", "length"}, script =
		"return new Int16Array(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native ArrayBufferView linearInt16View(int address, int length);

	@org.teavm.jso.JSBody(params = {"address", "length"}, script =
		"return new Uint16Array(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native ArrayBufferView linearUint16View(int address, int length);

	@org.teavm.jso.JSBody(params = {"address", "length"}, script =
		"return new Int32Array(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native ArrayBufferView linearInt32View(int address, int length);

	@org.teavm.jso.JSBody(params = {"address", "length"}, script =
		"return new Uint32Array(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native ArrayBufferView linearUint32View(int address, int length);

	@org.teavm.jso.JSBody(params = {"address", "length"}, script =
		"return new Float32Array(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native ArrayBufferView linearFloat32View(int address, int length);

	private static ArrayBufferView copyToJsPixels(final ByteBuffer data, final int type) {
		long address = org.lwjgl.system.MemoryUtil.memLinearAddress(data);
		if (address >= 0) {
			int rem = data.remaining();
			ArrayBufferView view = switch (type) {
				case 5121 -> linearUint8View((int)address, rem);
				case 5120 -> linearView((int)address, rem);
				case 5122 -> (address & 1L) == 0L ? linearInt16View((int)address, rem / 2) : null;
				case 5123, 5131, 33635, 32819, 32820 -> (address & 1L) == 0L ? linearUint16View((int)address, rem / 2) : null;
				case 5124 -> (address & 3L) == 0L ? linearInt32View((int)address, rem / 4) : null;
				case 5125, 33640, 34042, 35899, 35902 -> (address & 3L) == 0L ? linearUint32View((int)address, rem / 4) : null;
				case 5126 -> (address & 3L) == 0L ? linearFloat32View((int)address, rem / 4) : null;
				default -> throw unsupported("client-memory pixel transfer with GL type 0x" + Integer.toHexString(type));
			};
			if (view != null) {
				churnViewUploads++;
				return view;
			}
		}
		if (type != 5121) {
			churnCopyUploads++;
			Int8Array bytes = Int8Array.create(data.remaining());
			bytes.set(toArray(data));
			return switch (type) {
				case 5120 -> bytes;
				case 5122 -> Int16Array.create(bytes.getBuffer(), 0, data.remaining() / 2);
				case 5123, 5131, 33635, 32819, 32820 -> Uint16Array.create(bytes.getBuffer(), 0, data.remaining() / 2);
				case 5124 -> Int32Array.create(bytes.getBuffer(), 0, data.remaining() / 4);
				case 5125, 33640, 34042, 35899, 35902 -> new Uint32Array(bytes.getBuffer(), 0, data.remaining() / 4);
				case 5126 -> Float32Array.create(bytes.getBuffer(), 0, data.remaining() / 4);
				default -> throw unsupported("client-memory pixel transfer with GL type 0x" + Integer.toHexString(type));
			};
		}
		if (zeroCopyUploads && data.hasArray()) {
			Uint8Array view = pixelViewOf(data.array(), data.arrayOffset() + data.position(), data.remaining());
			if (view != null) {
				churnViewUploads++;
				return view;
			}
		}
		churnCopyUploads++;
		byte[] src = toArray(data);
		Uint8Array arr = Uint8Array.create(src.length);
		arr.set(src);
		return arr;
	}

	private static void copyFromJs(final Int8Array src, final ByteBuffer dst) {
		int n = dst.remaining();
		int pos = dst.position();
		for (int i = 0; i < n; i++) {
			dst.put(pos + i, src.get(i));
		}
	}

	public static boolean legacyChurn;

	static Object churnSink;

	static int churnBindBuffer;
	static int churnMapRange;
	static int churnNMapRange;
	static int churnShadowReused;
	static int churnShadowGrown;
	static int churnUniform1i;
	static int churnAttribMinted;
	static int churnAttribReused;
	static int churnBaseVertexApplied;
	static int churnViewUploads;
	static int churnCopyUploads;

	public static int[] churnCounters() {
		return new int[] { churnBindBuffer, churnMapRange, churnNMapRange, churnShadowReused, churnShadowGrown,
			churnUniform1i, churnAttribMinted, churnAttribReused, churnBaseVertexApplied, churnViewUploads, churnCopyUploads };
	}

	private static UnsupportedOperationException unsupported(final String what) {
		return new UnsupportedOperationException(what + " is not available on WebGL2; this path must stay disabled via GlCompat");
	}

	static boolean DEBUG_GL_ERRORS = false;

	private static void probe(final String what) {
		if (DEBUG_GL_ERRORS) {
			int err = gl.getError();
			if (err != 0) {
				System.out.println("[GlApi] GL error 0x" + Integer.toHexString(err) + " after " + what);
			}
		}
	}

	public static void glEnable(int cap) {
		if (cap == 34895 || cap == 34370) {
			return;
		}
		int bit = capBit(cap);
		if (bit != 0) {
			if (bindFilter && (capKnownMask & bit) != 0 && (capEnabledMask & bit) != 0) {
				churnBindSkipped++;
				return;
			}
			capKnownMask |= bit;
			capEnabledMask |= bit;
		}
		gl.enable(cap);
	}
	public static void glDisable(int cap) {
		int bit = capBit(cap);
		if (bit != 0) {
			if (bindFilter && (capKnownMask & bit) != 0 && (capEnabledMask & bit) == 0) {
				churnBindSkipped++;
				return;
			}
			capKnownMask |= bit;
			capEnabledMask &= ~bit;
		}
		gl.disable(cap);
	}
	public static int glGetError() { return DEBUG_GL_ERRORS ? gl.getError() : 0; }
	public static float glGetFloat(int pname) { return (float)jsNumber(gl.getParameter(pname)); }
	public static int glGetInteger(int pname) {
		if (pname == 35883) { // GL_MAX_TEXTURE_BUFFER_SIZE (emulated via 2D texture in WebGL2)
			int maxTex = cachedMaxTextureSize;
			if (maxTex <= 0) {
				maxTex = (int)jsNumber(gl.getParameter(3379));
				cachedMaxTextureSize = maxTex;
			}
			long dim = Math.max(1024, maxTex);
			return (int)Math.min(dim * dim, 67_108_864L);
		}
		if (pname == 33512) { // GL_MAX_LABEL_LENGTH
			return 256;
		}
		return (int)jsNumber(gl.getParameter(pname));
	}
	public static void glGetIntegerv(int pname, int[] values) {
		JSObject value = gl.getParameter(pname);
		int length = parameterLength(value);
		if (length < 0) throw unsupported("non-numeric glGetIntegerv result");
		if (values.length < length) throw new IllegalArgumentException("glGetIntegerv destination too small");
		for (int i = 0; i < length; i++) values[i] = (int)parameterNumber(value, i);
	}
	public static void glGetFloatv(int pname, float[] values) {
		JSObject value = gl.getParameter(pname);
		int length = parameterLength(value);
		if (length < 0) throw unsupported("non-numeric glGetFloatv result");
		if (values.length < length) throw new IllegalArgumentException("glGetFloatv destination too small");
		for (int i = 0; i < length; i++) values[i] = (float)parameterNumber(value, i);
	}
	public static long glGetInteger64(int pname) {
		if (pname == 36392) {
			return 0L;
		}
		return (long)jsNumber(gl.getParameter(pname));
	}
	public static String glGetString(int name) {
		if (gl == null) {
			return "";
		}
		JSObject value = gl.getParameter(name);
		return value == null ? "" : value.<JSString>cast().stringValue();
	}
	public static void glPixelStorei(int pname, int param) {
		switch (pname) {
			case 3314 -> {
				if (bindFilter && unpackRowLengthShadow == param) {
					churnBindSkipped++;
					return;
				}
				unpackRowLengthShadow = param;
			}
			case 3315 -> {
				if (bindFilter && unpackSkipRowsShadow == param) {
					churnBindSkipped++;
					return;
				}
				unpackSkipRowsShadow = param;
			}
			case 3316 -> {
				if (bindFilter && unpackSkipPixelsShadow == param) {
					churnBindSkipped++;
					return;
				}
				unpackSkipPixelsShadow = param;
			}
			case 3317 -> {
				if (bindFilter && unpackAlignmentShadow == param) {
					churnBindSkipped++;
					return;
				}
				unpackAlignmentShadow = param;
			}
			case 3333 -> {
				if (bindFilter && packAlignmentShadow == param) {
					churnBindSkipped++;
					return;
				}
				packAlignmentShadow = param;
			}
			case 32878 -> {
				if (bindFilter && unpackImageHeightShadow == param) {
					churnBindSkipped++;
					return;
				}
				unpackImageHeightShadow = param;
			}
			default -> { }
		}
		gl.pixelStorei(pname, param);
	}
	public static void glFinish() { gl.finish(); }
	public static void glViewport(int x, int y, int w, int h) { if (!sameRect(viewportShadow, x, y, w, h)) { gl.viewport(x, y, w, h); } }
	public static void glScissor(int x, int y, int w, int h) { if (!sameRect(scissorShadow, x, y, w, h)) { gl.scissor(x, y, w, h); } }
	public static void glClear(int mask) { gl.clear(mask); }
	public static void glClearColor(float r, float g, float b, float a) {
		int rb = Float.floatToRawIntBits(r);
		int gb = Float.floatToRawIntBits(g);
		int bb = Float.floatToRawIntBits(b);
		int ab = Float.floatToRawIntBits(a);
		if (bindFilter && clearColorKnown && clearColorRBits == rb && clearColorGBits == gb
				&& clearColorBBits == bb && clearColorABits == ab) {
			churnBindSkipped++;
			return;
		}
		clearColorKnown = true;
		clearColorRBits = rb;
		clearColorGBits = gb;
		clearColorBBits = bb;
		clearColorABits = ab;
		gl.clearColor(r, g, b, a);
	}
	public static void glClearDepth(double depth) {
		if (bindFilter && depth == clearDepthShadow) {
			churnBindSkipped++;
			return;
		}
		clearDepthShadow = depth;
		gl.clearDepth((float)depth);
	}
	public static void glClearStencil(int s) {
		gl.clearStencil(s);
	}
	public static void glStencilMask(int mask) {
		gl.stencilMask(mask);
	}
	public static void glStencilMaskSeparate(int face, int mask) {
		gl.stencilMaskSeparate(face, mask);
	}
	public static void glStencilFuncSeparate(int face, int func, int ref, int mask) {
		gl.stencilFuncSeparate(face, func, ref, mask);
	}
	public static void glStencilOpSeparate(int face, int sfail, int dpfail, int dppass) {
		gl.stencilOpSeparate(face, sfail, dpfail, dppass);
	}
	public static void glClearBufferfv(int buffer, int drawbuffer, FloatBuffer value) {
		int n = value.remaining();
		int pos = value.position();
		if (n == 4) {
			jsClearBufferfv4(gl, buffer, drawbuffer, value.get(pos), value.get(pos + 1), value.get(pos + 2), value.get(pos + 3));
		} else if (n == 1) {
			jsClearBufferfv1(gl, buffer, drawbuffer, value.get(pos));
		} else {
			float[] v = new float[n];
			for (int i = 0; i < v.length; i++) {
				v[i] = value.get(pos + i);
			}
			gl.clearBufferfv(buffer, drawbuffer, v);
		}
	}
	public static void glClearBufferfv(int buffer, int drawbuffer, float[] value) {
		if (value.length == 4) {
			jsClearBufferfv4(gl, buffer, drawbuffer, value[0], value[1], value[2], value[3]);
		} else if (value.length == 1) {
			jsClearBufferfv1(gl, buffer, drawbuffer, value[0]);
		} else {
			gl.clearBufferfv(buffer, drawbuffer, value);
		}
		if (DEBUG_GL_ERRORS) probe("glClearBufferfv(buffer=" + buffer + ", drawbuffer=" + drawbuffer + ", n=" + value.length + ")");
	}
	public static void glClearBufferiv(int buffer, int drawbuffer, int[] value) {
		int required = buffer == 6144 ? 4 : buffer == 6146 ? 1 : 0;
		if (required == 0) throw unsupported("integer clear buffer 0x" + Integer.toHexString(buffer));
		if (value.length < required) throw new IllegalArgumentException("integer clear value too small");
		if (required == 4) {
			jsClearBufferiv4(gl, buffer, drawbuffer, value[0], value[1], value[2], value[3]);
		} else {
			jsClearBufferiv1(gl, buffer, drawbuffer, value[0]);
		}
		if (DEBUG_GL_ERRORS) probe("glClearBufferiv(buffer=" + buffer + ", drawbuffer=" + drawbuffer + ")");
	}
	public static void glClearBufferuiv(int buffer, int drawbuffer, int[] value) {
		if (buffer != 6144) throw unsupported("unsigned integer clear buffer 0x" + Integer.toHexString(buffer));
		if (value.length < 4) throw new IllegalArgumentException("integer clear value too small");
		jsClearBufferuiv4(gl, buffer, drawbuffer, value[0], value[1], value[2], value[3]);
		if (DEBUG_GL_ERRORS) probe("glClearBufferuiv(buffer=" + buffer + ", drawbuffer=" + drawbuffer + ")");
	}
	@JSBody(params = {"gl", "buffer", "drawbuffer", "v0", "v1", "v2", "v3"}, script =
		"var a = gl.__cbf4 || (gl.__cbf4 = new Float32Array(4)); a[0] = v0; a[1] = v1; a[2] = v2; a[3] = v3; gl.clearBufferfv(buffer, drawbuffer, a);")
	private static native void jsClearBufferfv4(WebGL2RenderingContext gl, int buffer, int drawbuffer, float v0, float v1, float v2, float v3);
	@JSBody(params = {"gl", "buffer", "drawbuffer", "v0"}, script =
		"var a = gl.__cbf1 || (gl.__cbf1 = new Float32Array(1)); a[0] = v0; gl.clearBufferfv(buffer, drawbuffer, a);")
	private static native void jsClearBufferfv1(WebGL2RenderingContext gl, int buffer, int drawbuffer, float v0);
	@JSBody(params = {"gl", "buffer", "drawbuffer", "v0", "v1", "v2", "v3"}, script =
		"var a = gl.__cbi4 || (gl.__cbi4 = new Int32Array(4)); a[0] = v0; a[1] = v1; a[2] = v2; a[3] = v3; gl.clearBufferiv(buffer, drawbuffer, a);")
	private static native void jsClearBufferiv4(WebGL2RenderingContext gl, int buffer, int drawbuffer, int v0, int v1, int v2, int v3);
	@JSBody(params = {"gl", "buffer", "drawbuffer", "v0"}, script =
		"var a = gl.__cbi1 || (gl.__cbi1 = new Int32Array(1)); a[0] = v0; gl.clearBufferiv(buffer, drawbuffer, a);")
	private static native void jsClearBufferiv1(WebGL2RenderingContext gl, int buffer, int drawbuffer, int v0);
	@JSBody(params = {"gl", "buffer", "drawbuffer", "v0", "v1", "v2", "v3"}, script =
		"var a = gl.__cbu4 || (gl.__cbu4 = new Uint32Array(4)); a[0] = v0 >>> 0; a[1] = v1 >>> 0; a[2] = v2 >>> 0; a[3] = v3 >>> 0; gl.clearBufferuiv(buffer, drawbuffer, a);")
	private static native void jsClearBufferuiv4(WebGL2RenderingContext gl, int buffer, int drawbuffer, int v0, int v1, int v2, int v3);
	public static void glDepthFunc(int func) {
		if (bindFilter && depthFuncShadow == func) {
			churnBindSkipped++;
			return;
		}
		depthFuncShadow = func;
		gl.depthFunc(func);
	}
	public static void glDepthMask(boolean flag) {
		int v = flag ? 1 : 0;
		if (bindFilter && depthMaskShadow == v) {
			churnBindSkipped++;
			return;
		}
		depthMaskShadow = v;
		gl.depthMask(flag);
	}
	public static void glColorMask(boolean r, boolean g, boolean b, boolean a) {
		int mask = (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
		if (bindFilter && colorMaskShadow == mask) {
			churnBindSkipped++;
			return;
		}
		colorMaskShadow = mask;
		gl.colorMask(r, g, b, a);
	}
	private static void warnMissingDrawBuffersIndexed(final String op, final int index) {
		if (!loggedMissingDrawBuffersIndexed) {
			loggedMissingDrawBuffersIndexed = true;
			System.out.println("[GlApi] OES_draw_buffers_indexed unavailable; ignoring indexed " + op + " for attachment " + index);
		}
	}
	public static void glColorMaski(int index, boolean r, boolean g, boolean b, boolean a) {
		// Indexed attachment masks diverge from global glColorMask; invalidate uniform shadow.
		colorMaskShadow = -1;
		if (drawBuffersIndexed != null) {
			drawBuffersIndexed.colorMaskiOES(index, r, g, b, a);
		} else if (index == 0) {
			gl.colorMask(r, g, b, a);
		} else {
			warnMissingDrawBuffersIndexed("colorMask", index);
		}
	}
	public static void glEnablei(int cap, int index) {
		int bit = capBit(cap);
		if (bit != 0) {
			capKnownMask &= ~bit;
		}
		if (drawBuffersIndexed != null) {
			drawBuffersIndexed.enableiOES(cap, index);
		} else if (index == 0) {
			gl.enable(cap);
		} else {
			warnMissingDrawBuffersIndexed("enable", index);
		}
	}
	public static void glDisablei(int cap, int index) {
		int bit = capBit(cap);
		if (bit != 0) {
			capKnownMask &= ~bit;
		}
		if (drawBuffersIndexed != null) {
			drawBuffersIndexed.disableiOES(cap, index);
		} else if (index == 0) {
			gl.disable(cap);
		} else {
			warnMissingDrawBuffersIndexed("disable", index);
		}
	}
	public static void glBlendEquationSeparate(int modeRGB, int modeAlpha) {
		if (bindFilter && blendEqRgbShadow == modeRGB && blendEqAlphaShadow == modeAlpha) {
			churnBindSkipped++;
			return;
		}
		blendEqRgbShadow = modeRGB;
		blendEqAlphaShadow = modeAlpha;
		gl.blendEquationSeparate(modeRGB, modeAlpha);
	}
	public static void glBlendFuncSeparate(int srcRGB, int dstRGB, int srcAlpha, int dstAlpha) {
		if (bindFilter && blendSrcRgbShadow == srcRGB && blendDstRgbShadow == dstRGB
			&& blendSrcAlphaShadow == srcAlpha && blendDstAlphaShadow == dstAlpha) {
			churnBindSkipped++;
			return;
		}
		blendSrcRgbShadow = srcRGB;
		blendDstRgbShadow = dstRGB;
		blendSrcAlphaShadow = srcAlpha;
		blendDstAlphaShadow = dstAlpha;
		gl.blendFuncSeparate(srcRGB, dstRGB, srcAlpha, dstAlpha);
	}
	public static void glBlendFuncSeparateiARB(int index, int srcRGB, int dstRGB, int srcAlpha, int dstAlpha) {
		// Indexed attachment blend factors diverge from global glBlendFuncSeparate; invalidate uniform shadow.
		blendSrcRgbShadow = -1;
		if (drawBuffersIndexed != null) {
			drawBuffersIndexed.blendFuncSeparateiOES(index, srcRGB, dstRGB, srcAlpha, dstAlpha);
		} else if (index == 0) {
			gl.blendFuncSeparate(srcRGB, dstRGB, srcAlpha, dstAlpha);
		} else {
			warnMissingDrawBuffersIndexed("blendFuncSeparate", index);
		}
	}
	public static void glLogicOp(int op) { throw unsupported("glLogicOp"); }
	public static void glPolygonMode(int face, int mode) {
		if (mode != 6914) {
			throw unsupported("glPolygonMode(GL_LINE/GL_POINT)");
		}
	}
	public static void glPolygonOffset(float factor, float units) {
		int fb = Float.floatToRawIntBits(factor);
		int ub = Float.floatToRawIntBits(units);
		if (bindFilter && polygonOffsetKnown && polygonOffsetFactorBits == fb && polygonOffsetUnitsBits == ub) {
			churnBindSkipped++;
			return;
		}
		polygonOffsetKnown = true;
		polygonOffsetFactorBits = fb;
		polygonOffsetUnitsBits = ub;
		gl.polygonOffset(factor, units);
	}

	public static int glGenBuffers() { return register(buffers, freeBuffers, gl.createBuffer()); }

	public static void glDeleteBuffers(int buffer) {
		if (buffer != 0) {
			WebGLBuffer obj = release(buffers, freeBuffers, buffer);
			if (obj != null) {
				gl.deleteBuffer(obj);
			}
			if (buffer < bufferShadows.length) {
				org.lwjgl.system.MemoryUtil.memFree(bufferShadows[buffer]);
				bufferShadows[buffer] = null;
			}
			if (buffer < bufferLastViews.length) {
				bufferLastViews[buffer] = null;
			}
			invalidateShadow(buffer);
			if (buffer < elementBuffers.length) {
				elementBuffers[buffer] = false;
			}
			if (buffer < bufferSizes.length) {
				bufferSizes[buffer] = 0;
			}
			if (buffer < utbOnlyBuffer.length) {
				utbOnlyBuffer[buffer] = false;
			}
			if (buffer < nonUtbBuffer.length) {
				nonUtbBuffer[buffer] = false;
			}
			for (int i = 0; i < targetCount; i++) {
				if (targetBoundBuffer[i] == buffer) {
					targetBoundBuffer[i] = 0;
				}
			}
			for (int i = 0; i < UBO_SLOTS; i++) {
				if (uboBuf[i] == buffer) {
					uboBuf[i] = -1;
				}
			}
			if (isBufferUsedInVao(buffer)) {
				bufferUsedInVao[buffer] = false;
				for (int i = 0; i < elementBufferByVao.length; i++) {
					if (elementBufferByVao[i] == buffer) {
						elementBufferByVao[i] = i == currentVertexArray ? 0 : -1;
					}
				}
				for (int v = 0; v < vertexArrayAttribs.length; v++) {
					Attrib[] attribs = vertexArrayAttribs[v];
					if (attribs == null) {
						continue;
					}
					for (int j = 0; j < attribs.length; j++) {
						Attrib a = attribs[j];
						if (a != null && a.set && a.buffer == buffer) {
							a.buffer = -1;
						}
					}
				}
			}
		}
	}
	private static int glBufTarget(final int target) {
		// WebGL2 has no GL_TEXTURE_BUFFER (35882) or GL_DRAW_INDIRECT_BUFFER (36671) buffer targets.
		return (target == 35882 || target == 36671) ? 36663 : target;
	}
	public static void glBindBuffer(int target, int buffer) {
		target = glBufTarget(target);
		if (buffer > 0 && target != 36662 && target != 36663) {
			markNonUtb(buffer);
		}
		int slot = targetSlot(target);
		if (target == 34963) {
			if (buffer > 0) {
				markBufferUsedInVao(buffer);
			}
			if (bindFilter && elementBufferOf(currentVertexArray) == buffer) {
				churnBindSkipped++;
				targetBoundBuffer[slot] = buffer;
				return;
			}
			setElementBufferOf(currentVertexArray, buffer);
		} else if (bindFilter && targetBoundBuffer[slot] == buffer) {
			churnBindSkipped++;
			return;
		}
		targetBoundBuffer[slot] = buffer;
		if (target == 34963) {
			markElementBuffer(buffer);
		}
		churnBindBuffer++;
		if (legacyChurn) {
			churnSink = Integer.valueOf(target);
			churnSink = Integer.valueOf(buffer);
		}
		gl.bindBuffer(target, buffer == 0 ? null : buffers.get(buffer));
	}
	private static void invalidateUboSlots(final int buffer) {
		if (buffer == 0) {
			return;
		}
		for (int i = 0; i < UBO_SLOTS; i++) {
			if (uboBuf[i] == buffer) {
				uboBuf[i] = -1;
			}
		}
	}
	public static void glBindBufferRange(int target, int index, int buffer, long offset, long size) {
		if (buffer > 0) {
			markNonUtb(buffer);
		}
		int bindOffset = (int)offset;
		int bindSize = (int)size;
		if (target == 35345 && buffer != 0 && bindSize > 0 && (bindSize & 15) != 0) {
			int padded = (bindSize + 15) & ~15;
			int total = buffer > 0 && buffer < bufferSizes.length ? bufferSizes[buffer] : 0;
			if (total > bindOffset) {
				int avail = total - bindOffset;
				if (avail >= bindSize) {
					bindSize = Math.min(padded, avail);
				}
			}
		}
		if (target == 35345 && index >= 0 && index < UBO_SLOTS) {
			if (bindFilter && uboBuf[index] == buffer && uboOff[index] == bindOffset && uboLen[index] == bindSize) {
				churnBindSkipped++;
				return;
			}
			uboBuf[index] = buffer;
			uboOff[index] = bindOffset;
			uboLen[index] = bindSize;
		}
		gl.bindBufferRange(target, index, buffer == 0 ? null : buffers.get(buffer), bindOffset, bindSize);
		targetBoundBuffer[targetSlot(target)] = buffer;
		if (DEBUG_GL_ERRORS) probe("glBindBufferRange(index=" + index + ", offset=" + bindOffset + ", size=" + bindSize + ")");
	}
	public static void glBindBufferBase(int target, int index, int buffer) {
		if (target != 35345) throw unsupported("glBindBufferBase target 0x" + Integer.toHexString(target));
		if (buffer > 0) {
			markNonUtb(buffer);
		}
		if (index >= 0 && index < UBO_SLOTS) {
			if (bindFilter && uboBuf[index] == buffer && uboOff[index] == 0 && uboLen[index] == -1
				&& targetBoundBuffer[SLOT_UNIFORM_BUFFER] == buffer) {
				churnBindSkipped++;
				return;
			}
			uboBuf[index] = buffer;
			uboOff[index] = 0;
			uboLen[index] = -1;
		}
		WebGLBuffer object = buffer == 0 ? null : buffers.get(buffer);
		gl.bindBufferBase(target, index, object);
		targetBoundBuffer[SLOT_UNIFORM_BUFFER] = buffer;
	}
	public static void glBufferData(int target, long size, int usage) {
		target = glBufTarget(target);
		int buffer = boundBuffer(target);
		int allocSize = (int)size;
		if (target == 35345 && allocSize > 0 && (allocSize & 15) != 0) {
			allocSize = (allocSize + 15) & ~15;
		}
		setBufferSize(buffer, allocSize);
		invalidateShadow(buffer);
		invalidateUboSlots(buffer);
		gl.bufferData(target, allocSize, usage);
	}
	public static void glBufferData(int target, ByteBuffer data, int usage) {
		target = glBufTarget(target);
		int buffer = boundBuffer(target);
		int len = data.remaining();
		invalidateShadow(buffer);
		invalidateUboSlots(buffer);
		if (target == 35345 && len > 0 && (len & 15) != 0) {
			int padded = (len + 15) & ~15;
			setBufferSize(buffer, padded);
			gl.bufferData(target, padded, usage);
			bufferSubData(target, 0, data);
			return;
		}
		setBufferSize(buffer, len);
		if (len <= 0) {
			gl.bufferData(target, 0, usage);
			return;
		}
		long address = org.lwjgl.system.MemoryUtil.memLinearAddress(data);
		if (address >= 0L) {
			churnViewUploads++;
			jsBufferDataLinear(gl, target, (int)address, len, usage);
			return;
		}
		gl.bufferData(target, copyToJs(data), usage);
	}
	public static void glBufferData(int target, float[] data, int usage) {
		target = glBufTarget(target);
		int size = Math.multiplyExact(data.length, Float.BYTES);
		Float32Array values = Float32Array.create(data.length);
		for (int i = 0; i < data.length; i++) values.set(i, data[i]);
		int buffer = boundBuffer(target);
		invalidateShadow(buffer);
		invalidateUboSlots(buffer);
		if (target == 35345 && size > 0 && (size & 15) != 0) {
			int padded = (size + 15) & ~15;
			setBufferSize(buffer, padded);
			gl.bufferData(target, padded, usage);
			gl.bufferSubData(target, 0, values);
			return;
		}
		setBufferSize(buffer, size);
		gl.bufferData(target, values, usage);
	}
	public static void glBufferSubData(int target, long offset, ByteBuffer data) {
		target = glBufTarget(target);
		int buffer = boundBuffer(target);
		flushUtbShadowToGl(buffer);
		invalidateShadow(buffer);
		bufferSubData(target, (int)offset, data);
	}

	private static int[] shadowValidEnd = new int[64];
	private static int[] bufferSizes = new int[64];
	private static int[] bufferWriteGen = new int[64];
	// The dirty prefix includes every mapped write since this buffer's last texture upload.
	private static int[] bufferUploadedGen = new int[64];
	private static int[] bufferDirtyHi = new int[64];
	private static boolean[] utbOnlyBuffer = new boolean[64];
	private static boolean[] nonUtbBuffer = new boolean[64];
	private static int nextBufferWriteGen = 1;

	private static void setBufferDirtyHi(final int buffer, final int end) {
		if (buffer <= 0) {
			return;
		}
		bufferDirtyHi[buffer] = Math.max(bufferDirtyHi[buffer], end);
	}

	private static boolean isUtbOnly(final int buffer) {
		return buffer > 0 && buffer < utbOnlyBuffer.length && utbOnlyBuffer[buffer];
	}

	private static boolean isNonUtb(final int buffer) {
		return buffer > 0 && buffer < nonUtbBuffer.length && nonUtbBuffer[buffer];
	}

	private static void markUtbOnly(final int buffer) {
		if (buffer <= 0 || isNonUtb(buffer)) {
			return;
		}
		if (buffer >= utbOnlyBuffer.length) {
			utbOnlyBuffer = java.util.Arrays.copyOf(utbOnlyBuffer, Math.max(buffer + 1, utbOnlyBuffer.length * 2));
		}
		utbOnlyBuffer[buffer] = true;
	}

	private static void flushUtbShadowToGl(final int buffer) {
		if (!isUtbOnly(buffer)) {
			return;
		}
		utbOnlyBuffer[buffer] = false;
		ByteBuffer shadow = buffer < bufferShadows.length ? bufferShadows[buffer] : null;
		int valid = buffer < shadowValidEnd.length ? shadowValidEnd[buffer] : 0;
		if (shadow != null && valid > 0 && buffer < buffers.size() && buffers.get(buffer) != null) {
			int restore = boundBuffer(36663);
			if (restore != buffer) {
				gl.bindBuffer(36663, buffers.get(buffer));
			}
			long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(shadow);
			if (addr >= 0L) {
				churnViewUploads++;
				jsBufferSubDataLinear(gl, 36663, 0, (int) addr, valid);
			} else {
				ByteBuffer slice = shadow.duplicate();
				slice.position(0).limit(valid);
				bufferSubData(36663, 0, slice);
			}
			if (restore != buffer) {
				gl.bindBuffer(36663, restore == 0 ? null : buffers.get(restore));
			}
		}
	}

	private static void markNonUtb(final int buffer) {
		if (buffer <= 0) {
			return;
		}
		if (isUtbOnly(buffer)) {
			flushUtbShadowToGl(buffer);
		}
		if (buffer >= nonUtbBuffer.length) {
			nonUtbBuffer = java.util.Arrays.copyOf(nonUtbBuffer, Math.max(buffer + 1, nonUtbBuffer.length * 2));
		}
		nonUtbBuffer[buffer] = true;
	}

	private static void bumpBufferWriteGen(final int buffer) {
		if (buffer <= 0) {
			return;
		}
		if (buffer >= bufferWriteGen.length) {
			int cap = Math.max(buffer + 1, bufferWriteGen.length * 2);
			bufferWriteGen = java.util.Arrays.copyOf(bufferWriteGen, cap);
			bufferUploadedGen = java.util.Arrays.copyOf(bufferUploadedGen, cap);
			bufferDirtyHi = java.util.Arrays.copyOf(bufferDirtyHi, cap);
		}
		bufferWriteGen[buffer] = ++nextBufferWriteGen;
	}

	private static void setBufferSize(final int buffer, final int size) {
		if (buffer >= bufferSizes.length) {
			bufferSizes = java.util.Arrays.copyOf(bufferSizes, Math.max(buffer + 1, bufferSizes.length * 2));
		}
		bufferSizes[buffer] = size;
	}
	static int churnShadowServedCopies;

	private static void invalidateShadow(final int buffer) {
		if (buffer >= 0 && buffer < shadowValidEnd.length) {
			shadowValidEnd[buffer] = 0;
		}
		if (buffer >= 0 && buffer < bufferDirtyHi.length) {
			bufferUploadedGen[buffer] = 0;
			bufferDirtyHi[buffer] = 0;
		}
		if (buffer >= 0 && buffer < utbOnlyBuffer.length) {
			utbOnlyBuffer[buffer] = false;
		}
		bumpBufferWriteGen(buffer);
	}

	private static void markShadowValid(final int buffer, final long end) {
		if (buffer >= shadowValidEnd.length) {
			shadowValidEnd = java.util.Arrays.copyOf(shadowValidEnd, Math.max(buffer + 1, shadowValidEnd.length * 2));
		}
		shadowValidEnd[buffer] = (int)end;
	}
	public static void glCopyBufferSubData(int readTarget, int writeTarget, long readOffset, long writeOffset, long size) {
		readTarget = glBufTarget(readTarget);
		writeTarget = glBufTarget(writeTarget);
		int srcBuf = boundBuffer(readTarget);
		int dstBuf = boundBuffer(writeTarget);
		markNonUtb(srcBuf);
		markNonUtb(dstBuf);
		invalidateShadow(dstBuf);
		if (isElementBuffer(srcBuf) != isElementBuffer(dstBuf)) {
			ByteBuffer shadow = srcBuf < bufferShadows.length ? bufferShadows[srcBuf] : null;
			if (shadow != null && srcBuf < shadowValidEnd.length && readOffset + size <= shadowValidEnd[srcBuf]) {
				churnShadowServedCopies++;
				long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(shadow);
				if (addr >= 0L) {
					if (size > 0L) {
						churnViewUploads++;
						jsBufferSubDataLinear(gl, writeTarget, (int) writeOffset, (int) (addr + readOffset), (int) size);
					}
					return;
				}
				bufferSubData(writeTarget, (int)writeOffset,
					shadow.duplicate().position((int)readOffset).limit((int)(readOffset + size)));
				return;
			}
			Int8Array bounce = Int8Array.create((int)size);
			gl.getBufferSubData(readTarget, (int)readOffset, bounce);
			gl.bufferSubData(writeTarget, (int)writeOffset, bounce);
			return;
		}
		gl.copyBufferSubData(readTarget, writeTarget, (int)readOffset, (int)writeOffset, (int)size);
	}

	private static boolean[] elementBuffers = new boolean[64];
	private static boolean[] bufferUsedInVao = new boolean[64];

	private static void markBufferUsedInVao(final int buffer) {
		if (buffer <= 0) {
			return;
		}
		if (buffer >= bufferUsedInVao.length) {
			bufferUsedInVao = java.util.Arrays.copyOf(bufferUsedInVao, Math.max(buffer + 1, bufferUsedInVao.length * 2));
		}
		bufferUsedInVao[buffer] = true;
	}

	private static boolean isBufferUsedInVao(final int buffer) {
		return buffer > 0 && buffer < bufferUsedInVao.length && bufferUsedInVao[buffer];
	}

	private static void markElementBuffer(final int buffer) {
		if (buffer == 0) {
			return;
		}
		if (buffer >= elementBuffers.length) {
			elementBuffers = java.util.Arrays.copyOf(elementBuffers, Math.max(buffer + 1, elementBuffers.length * 2));
		}
		elementBuffers[buffer] = true;
	}

	private static boolean isElementBuffer(final int buffer) {
		return buffer > 0 && buffer < elementBuffers.length && elementBuffers[buffer];
	}

	private static final int MAX_NMAP_POOL_BYTES = 2 * 1024 * 1024;

	private static final class MappedRange {
		ByteBuffer shadow;
		long offset;
		int length;
		int access;
		long fakeAddr;
		boolean live;
		long nmapPoolAddr;
		int nmapPoolCap;
		ByteBuffer nmapCachedView;
	}

	private static MappedRange rangeFor(final int target) {
		int slot = targetSlot(target);
		MappedRange m = targetMapped[slot];
		if (m == null) {
			m = new MappedRange();
			targetMapped[slot] = m;
		}
		return m;
	}

	private static ByteBuffer[] bufferShadows = new ByteBuffer[64];
	private static ByteBuffer[] bufferLastViews = new ByteBuffer[64];
	private static int[] bufferLastViewOff = new int[64];
	private static int[] bufferLastViewLen = new int[64];

	private static ByteBuffer shadowFor(final int buffer, final int offset, final int length) {
		if (legacyChurn) {
			churnSink = new byte[length];
		}
		if (buffer >= bufferShadows.length) {
			int cap = Math.max(buffer + 1, bufferShadows.length * 2);
			bufferShadows = java.util.Arrays.copyOf(bufferShadows, cap);
			bufferLastViews = java.util.Arrays.copyOf(bufferLastViews, cap);
			bufferLastViewOff = java.util.Arrays.copyOf(bufferLastViewOff, cap);
			bufferLastViewLen = java.util.Arrays.copyOf(bufferLastViewLen, cap);
		}
		ByteBuffer pool = bufferShadows[buffer];
		if (pool == null || pool.capacity() < offset + length) {
			ByteBuffer grown = org.lwjgl.system.MemoryUtil.memCalloc(1, offset + length);
			if (pool != null) {
				grown.put(pool.duplicate().clear()).clear();
				org.lwjgl.system.MemoryUtil.memFree(pool);
			}
			pool = grown;
			bufferShadows[buffer] = pool;
			bufferLastViews[buffer] = null;
			churnShadowGrown++;
		} else {
			churnShadowReused++;
		}
		ByteBuffer cached = bufferLastViews[buffer];
		if (cached != null) {
			if (bufferLastViewOff[buffer] == offset && bufferLastViewLen[buffer] == length) {
				cached.clear();
				return cached;
			}
			long poolAddr = org.lwjgl.system.MemoryUtil.memLinearAddress(pool);
			if (poolAddr >= 0L && org.lwjgl.system.MemoryUtil.memRetargetByteBuffer(cached, poolAddr + offset, length)) {
				bufferLastViewOff[buffer] = offset;
				bufferLastViewLen[buffer] = length;
				return cached;
			}
		}
		long poolAddr = org.lwjgl.system.MemoryUtil.memLinearAddress(pool);
		ByteBuffer view = poolAddr >= 0L
			? org.lwjgl.system.MemoryUtil.memByteBuffer(poolAddr + offset, length)
			: pool.duplicate().position(offset).limit(offset + length).slice().order(java.nio.ByteOrder.LITTLE_ENDIAN);
		bufferLastViews[buffer] = view;
		bufferLastViewOff[buffer] = offset;
		bufferLastViewLen[buffer] = length;
		return view;
	}

	public static ByteBuffer glMapBufferRange(int target, long offset, long length, int access) {
		target = glBufTarget(target);
		MappedRange m = rangeFor(target);
		int buffer = boundBuffer(target);
		int len = (int) length;
		ByteBuffer shadow = shadowFor(buffer, (int) offset, len);
		if ((access & 0x1) != 0) {
			if (isUtbOnly(buffer)) {
				flushUtbShadowToGl(buffer);
			}
			long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(shadow);
			if (addr >= 0L && len > 0) {
				jsGetBufferSubDataLinear(gl, target, (int) offset, (int) addr, len);
			} else if (len > 0) {
				Int8Array tmp = Int8Array.create(len);
				gl.getBufferSubData(target, (int) offset, tmp);
				copyFromJs(tmp, shadow.duplicate());
			}
		}
		m.shadow = shadow;
		m.offset = offset;
		m.length = len;
		m.access = access;
		m.fakeAddr = 0L;
		m.live = true;
		churnMapRange++;
		if ((access & 0x2) != 0) {
			org.lwjgl.system.MemoryUtil.sliceWatch = shadow;
			org.lwjgl.system.MemoryUtil.sliceLo = Integer.MAX_VALUE;
			org.lwjgl.system.MemoryUtil.sliceHi = 0;
		}
		return shadow;
	}

	public static boolean glUnmapBuffer(int target) {
		target = glBufTarget(target);
		int slot = targetSlotOrMinusOne(target);
		MappedRange m = slot < 0 ? null : targetMapped[slot];
		if (m == null || !m.live) {
			return false;
		}
		m.live = false;
		if ((m.access & 0x2) != 0) {
			int buffer = boundBuffer(target);
			if (m.fakeAddr != 0L && org.lwjgl.system.MemoryUtil.LINEAR) {
				int len = m.length;
				if (len > 0) {
					if (isUtbOnly(buffer)) {
						flushUtbShadowToGl(buffer);
					}
					churnViewUploads++;
					jsBufferSubDataLinear(gl, target, (int) m.offset, (int) m.fakeAddr, len);
				}
				invalidateShadow(buffer);
			} else {
				ByteBuffer flush = m.shadow;
				int prevPos = flush.position();
				int prevLim = flush.limit();
				flush.clear();
				if (org.lwjgl.system.MemoryUtil.sliceWatch == m.shadow) {
					org.lwjgl.system.MemoryUtil.sliceWatch = null;
					if (org.lwjgl.system.MemoryUtil.sliceHi > org.lwjgl.system.MemoryUtil.sliceLo) {
						flush.position(org.lwjgl.system.MemoryUtil.sliceLo).limit(org.lwjgl.system.MemoryUtil.sliceHi);
					}
				}
				int lo = flush.position(), hi = flush.limit();
				int valid = buffer > 0 && buffer < shadowValidEnd.length ? shadowValidEnd[buffer] : 0;
				int start = (int) m.offset + lo;
				int end = (int) m.offset + hi;
				boolean contiguous = m.fakeAddr == 0L && start <= valid;
				if (!contiguous || !isUtbOnly(buffer)) {
					flushUtbShadowToGl(buffer);
					bufferSubData(target, start, flush);
				}
				if (m.fakeAddr == 0L) {
					bumpBufferWriteGen(buffer);
					setBufferDirtyHi(buffer, end);
					if (contiguous) {
						markShadowValid(buffer, Math.max(valid, end));
					}
				} else {
					invalidateShadow(buffer);
				}
				flush.limit(prevLim).position(prevPos);
			}
		}
		if (m.fakeAddr != 0L) {
			if (m.fakeAddr == m.nmapPoolAddr) {
				if (m.nmapPoolCap > MAX_NMAP_POOL_BYTES) {
					org.lwjgl.system.MemoryUtil.nmemFree(m.nmapPoolAddr);
					m.nmapPoolAddr = 0L;
					m.nmapPoolCap = 0;
					m.nmapCachedView = null;
				}
			} else {
				org.lwjgl.system.MemoryUtil.nmemFree(m.fakeAddr);
			}
			m.fakeAddr = 0L;
		}
		m.shadow = null;
		return true;
	}

	public static void glFlushMappedBufferRange(int target, long offset, long length) {
		target = glBufTarget(target);
		int slot = targetSlotOrMinusOne(target);
		MappedRange m = slot < 0 ? null : targetMapped[slot];
		if (m != null && m.live) {
			int len = (int) length;
			if (len > 0) {
				flushUtbShadowToGl(boundBuffer(target));
				long baseAddr = m.fakeAddr != 0L && org.lwjgl.system.MemoryUtil.LINEAR
					? m.fakeAddr
					: org.lwjgl.system.MemoryUtil.memLinearBase(m.shadow);
				if (baseAddr >= 0L) {
					churnViewUploads++;
					jsBufferSubDataLinear(gl, target, (int) (m.offset + offset), (int) (baseAddr + offset), len);
				} else {
					ByteBuffer flush = m.shadow.duplicate();
					flush.position((int) offset).limit((int) (offset + length));
					bufferSubData(target, (int) (m.offset + offset), flush);
				}
				invalidateShadow(boundBuffer(target));
			}
		}
	}

	public static long nglMapBufferRange(int target, long offset, long length, int access) {
		target = glBufTarget(target);
		MappedRange m = rangeFor(target);
		int len = (int) length;
		long addr;
		if (m.nmapPoolAddr != 0L && m.nmapPoolCap >= len) {
			addr = m.nmapPoolAddr;
			churnShadowReused++;
		} else {
			if (m.nmapPoolAddr != 0L) {
				org.lwjgl.system.MemoryUtil.nmemFree(m.nmapPoolAddr);
				m.nmapPoolAddr = 0L;
				m.nmapPoolCap = 0;
			}
			int cap = Math.max(1, len);
			addr = org.lwjgl.system.MemoryUtil.nmemAlloc(cap);
			m.nmapPoolAddr = addr;
			m.nmapPoolCap = cap;
			churnShadowGrown++;
		}
		ByteBuffer shadow = m.nmapCachedView;
		if (org.lwjgl.system.MemoryUtil.LINEAR) {
			if (shadow == null || !org.lwjgl.system.MemoryUtil.memRetargetByteBuffer(shadow, addr, len)) {
				shadow = org.lwjgl.system.MemoryUtil.memByteBuffer(addr, len);
				m.nmapCachedView = shadow;
			}
			if ((access & 0x1) != 0 && len > 0) {
				jsGetBufferSubDataLinear(gl, target, (int) offset, (int) addr, len);
			}
		} else {
			shadow = org.lwjgl.system.MemoryUtil.memByteBuffer(addr, len);
			if ((access & 0x1) != 0 && len > 0) {
				Int8Array tmp = Int8Array.create(len);
				gl.getBufferSubData(target, (int) offset, tmp);
				copyFromJs(tmp, shadow.duplicate());
			}
		}
		m.shadow = shadow;
		m.offset = offset;
		m.length = len;
		m.access = access;
		m.fakeAddr = addr;
		m.live = true;
		churnNMapRange++;
		return addr;
	}
	public static void glBufferStorage(int target, long size, int flags) { throw unsupported("glBufferStorage"); }
	public static void glBufferStorage(int target, ByteBuffer data, int flags) { throw unsupported("glBufferStorage"); }

	public static int glCreateBuffers() { throw unsupported("DSA"); }
	public static int glCreateFramebuffers() { throw unsupported("DSA"); }
	public static void glNamedBufferData(int buffer, long size, int usage) { throw unsupported("DSA"); }
	public static void glNamedBufferData(int buffer, ByteBuffer data, int usage) { throw unsupported("DSA"); }
	public static void glNamedBufferStorage(int buffer, long size, int flags) { throw unsupported("DSA"); }
	public static void glNamedBufferStorage(int buffer, ByteBuffer data, int flags) { throw unsupported("DSA"); }
	public static void glNamedBufferSubData(int buffer, long offset, ByteBuffer data) { throw unsupported("DSA"); }
	public static ByteBuffer glMapNamedBufferRange(int buffer, long offset, long length, int access) { throw unsupported("DSA"); }
	public static boolean glUnmapNamedBuffer(int buffer) { throw unsupported("DSA"); }
	public static void glFlushMappedNamedBufferRange(int buffer, long offset, long length) { throw unsupported("DSA"); }
	public static void glCopyNamedBufferSubData(int readBuffer, int writeBuffer, long readOffset, long writeOffset, long size) { throw unsupported("DSA"); }
	public static void glNamedFramebufferTexture(int framebuffer, int attachment, int texture, int level) { throw unsupported("DSA"); }
	public static void glBlitNamedFramebuffer(int readFramebuffer, int drawFramebuffer, int srcX0, int srcY0, int srcX1, int srcY1, int dstX0, int dstY0, int dstX1, int dstY1, int mask, int filter) { throw unsupported("DSA"); }

	public static int glGenTextures() {
		int texture = register(textures, freeTextures, gl.createTexture());
		forgetMipRange(texture);
		forgetTexBuf(texture);
		return texture;
	}
	public static void glDeleteTextures(int texture) {
		if (texture != 0) {
			WebGLTexture obj = release(textures, freeTextures, texture);
			if (obj != null) {
				gl.deleteTexture(obj);
			}
			forgetMipRange(texture);
			forgetTexBuf(texture);
			for (int i = 0; i < boundTexture2D.length; i++) {
				if (boundTexture2D[i] == texture) {
					boundTexture2D[i] = 0;
				}
				if (boundTextureCube[i] == texture) {
					boundTextureCube[i] = 0;
				}
			}
		}
	}
	public static void glBindTexture(int target, int texture) {
		int glTarget = target == 35882 ? 3553 : target;
		if (activeUnit >= 0 && activeUnit < TEXTURE_UNITS) {
			if (glTarget == 3553) {
				if (bindFilter && boundTexture2D[activeUnit] == texture) {
					churnBindSkipped++;
					return;
				}
				boundTexture2D[activeUnit] = texture;
			} else if (glTarget == 34067) {
				if (bindFilter && boundTextureCube[activeUnit] == texture) {
					churnBindSkipped++;
					return;
				}
				boundTextureCube[activeUnit] = texture;
			}
		}
		gl.bindTexture(glTarget, texture == 0 ? null : textures.get(texture));
	}
	public static void glActiveTexture(int texture) {
		int unit = texture - 33984;
		if (bindFilter && activeUnit == unit) {
			churnBindSkipped++;
			return;
		}
		activeUnit = unit;
		gl.activeTexture(texture);
	}
	public static int activeTextureUnit() {
		return activeUnit;
	}
	public static void glTexParameteri(int target, int pname, int param) {
		if ((pname == 33084 || pname == 33085) && sameMipRange(target, pname, param)) {
			return;
		}
		gl.texParameteri(target, pname, param);
	}

	private static final int TEXTURE_UNITS = 32;
	private static int activeUnit;
	private static final int[] boundTexture2D = new int[TEXTURE_UNITS];
	private static final int[] boundTextureCube = new int[TEXTURE_UNITS];
	private static int[] baseLevelByTexture = filledArray(256);
	private static int[] maxLevelByTexture = filledArray(256);

	private static void forgetMipRange(final int texture) {
		if (texture >= 0 && texture < baseLevelByTexture.length) {
			baseLevelByTexture[texture] = -1;
			maxLevelByTexture[texture] = -1;
		}
	}

	private static boolean sameMipRange(final int target, final int pname, final int param) {
		if (activeUnit < 0 || activeUnit >= TEXTURE_UNITS) {
			return false;
		}
		int texture = target == 3553 ? boundTexture2D[activeUnit] : target == 34067 ? boundTextureCube[activeUnit] : 0;
		if (texture <= 0) {
			return false;
		}
		if (texture >= baseLevelByTexture.length) {
			int old = baseLevelByTexture.length;
			int grown = Math.max(texture + 1, old * 2);
			baseLevelByTexture = java.util.Arrays.copyOf(baseLevelByTexture, grown);
			maxLevelByTexture = java.util.Arrays.copyOf(maxLevelByTexture, grown);
			java.util.Arrays.fill(baseLevelByTexture, old, grown, -1);
			java.util.Arrays.fill(maxLevelByTexture, old, grown, -1);
		}
		int[] shadow = pname == 33084 ? baseLevelByTexture : maxLevelByTexture;
		if (bindFilter && shadow[texture] == param) {
			churnBindSkipped++;
			return true;
		}
		shadow[texture] = param;
		return false;
	}
	public static void glTexParameterf(int target, int pname, float param) { gl.texParameterf(target, pname, param); }
	private static void checkSamplerParameter(int pname) {
		switch (pname) {
			case 10240, 10241, 10242, 10243, 32882, 33082, 33083, 34892, 34893, 34046 -> { }
			default -> throw unsupported("sampler parameter 0x" + Integer.toHexString(pname));
		}
	}
	public static void glTexParameteriv(int target, int pname, int[] values) {
		if (pname != 33084 && pname != 33085) checkSamplerParameter(pname);
		if (values.length == 0) throw new IllegalArgumentException("texture parameter value missing");
		if ((pname == 33084 || pname == 33085) && sameMipRange(target, pname, values[0])) {
			return;
		}
		gl.texParameteri(target, pname, values[0]);
	}
	public static int glGetTexParameteri(int target, int pname) {
		JSObject value = gl.getTexParameter(target, pname);
		if (parameterLength(value) != 1) throw unsupported("non-scalar glGetTexParameteri result");
		return (int)parameterNumber(value, 0);
	}
	public static void glGenerateMipmap(int target) { gl.generateMipmap(target); }
	public static void glCopyTexImage2D(int target, int level, int internalformat, int x, int y, int width, int height, int border) {
		gl.copyTexImage2D(target, level, internalformat, x, y, width, height, border);
	}
	public static void glCopyTexSubImage2D(int target, int level, int xoffset, int yoffset, int x, int y, int width, int height) {
		gl.copyTexSubImage2D(target, level, xoffset, yoffset, x, y, width, height);
	}
	public static int glGetTexLevelParameteri(int target, int level, int pname) {
		if (target == 32868 && pname == 4096) {
			return proxyProbeWidth <= glGetInteger(3379) ? proxyProbeWidth : 0;
		}
		throw unsupported("glGetTexLevelParameteri");
	}
	private static int proxyProbeWidth;

	@JSBody(params = {"gl", "target", "levels", "internalFormat", "width", "height"}, script =
		"gl.texStorage2D(target, levels, internalFormat, width, height);")
	private static native void jsTexStorage2D(WebGL2RenderingContext gl, int target, int levels, int internalFormat, int width, int height);

	public static void glTexStorage2D(int target, int levels, int internalFormat, int width, int height) {
		if (target == 3553 && activeUnit >= 0 && activeUnit < TEXTURE_UNITS) {
			forgetTexBuf(boundTexture2D[activeUnit]);
		}
		jsTexStorage2D(gl, target, levels, internalFormat, width, height);
		if (DEBUG_GL_ERRORS) probe("glTexStorage2D(" + width + "x" + height + ", levels=" + levels + ", internal=" + internalFormat + ")");
	}

	@JSBody(params = {"gl", "target", "level", "internalformat", "width", "height", "border", "format", "type", "srcAddress"}, script =
		"var m = globalThis.__teavmMemory.buffer;"
		+ " if (gl.__web263U8Buffer !== m) { gl.__web263U8Buffer = m; gl.__web263U8 = new Uint8Array(m); gl.__web263I8 = null; gl.__web263U16 = null; gl.__web263I16 = null; gl.__web263U32 = null; gl.__web263I32 = null; gl.__web263F32 = null; }"
		+ " var v, off = srcAddress >>> 0;"
		+ " if (type === 5121) { v = gl.__web263U8; }"
		+ " else if (type === 5120) { v = gl.__web263I8 || (gl.__web263I8 = new Int8Array(m)); }"
		+ " else if (type === 5122) { v = gl.__web263I16 || (gl.__web263I16 = new Int16Array(m)); off >>>= 1; }"
		+ " else if (type === 5123 || type === 5131 || type === 33635 || type === 32819 || type === 32820) { v = gl.__web263U16 || (gl.__web263U16 = new Uint16Array(m)); off >>>= 1; }"
		+ " else if (type === 5124) { v = gl.__web263I32 || (gl.__web263I32 = new Int32Array(m)); off >>>= 2; }"
		+ " else if (type === 5125 || type === 33640 || type === 34042 || type === 35899 || type === 35902) { v = gl.__web263U32 || (gl.__web263U32 = new Uint32Array(m)); off >>>= 2; }"
		+ " else if (type === 5126) { v = gl.__web263F32 || (gl.__web263F32 = new Float32Array(m)); off >>>= 2; }"
		+ " else { return false; }"
		+ " gl.texImage2D(target, level, internalformat, width, height, border, format, type, v, off);"
		+ " return true;")
	private static native boolean jsTexImage2DLinear(WebGL2RenderingContext gl, int target, int level, int internalformat, int width, int height, int border, int format, int type, int srcAddress);

	@JSBody(params = {"gl", "target", "level", "xoffset", "yoffset", "width", "height", "format", "type", "srcAddress"}, script =
		"var m = globalThis.__teavmMemory.buffer;"
		+ " if (gl.__web263U8Buffer !== m) { gl.__web263U8Buffer = m; gl.__web263U8 = new Uint8Array(m); gl.__web263I8 = null; gl.__web263U16 = null; gl.__web263I16 = null; gl.__web263U32 = null; gl.__web263I32 = null; gl.__web263F32 = null; }"
		+ " var v, off = srcAddress >>> 0;"
		+ " if (type === 5121) { v = gl.__web263U8; }"
		+ " else if (type === 5120) { v = gl.__web263I8 || (gl.__web263I8 = new Int8Array(m)); }"
		+ " else if (type === 5122) { v = gl.__web263I16 || (gl.__web263I16 = new Int16Array(m)); off >>>= 1; }"
		+ " else if (type === 5123 || type === 5131 || type === 33635 || type === 32819 || type === 32820) { v = gl.__web263U16 || (gl.__web263U16 = new Uint16Array(m)); off >>>= 1; }"
		+ " else if (type === 5124) { v = gl.__web263I32 || (gl.__web263I32 = new Int32Array(m)); off >>>= 2; }"
		+ " else if (type === 5125 || type === 33640 || type === 34042 || type === 35899 || type === 35902) { v = gl.__web263U32 || (gl.__web263U32 = new Uint32Array(m)); off >>>= 2; }"
		+ " else if (type === 5126) { v = gl.__web263F32 || (gl.__web263F32 = new Float32Array(m)); off >>>= 2; }"
		+ " else { return false; }"
		+ " gl.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, v, off);"
		+ " return true;")
	private static native boolean jsTexSubImage2DLinear(WebGL2RenderingContext gl, int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, int srcAddress);

	private static boolean isAlignedForGlType(final long address, final int type) {
		return switch (type) {
			case 5121, 5120 -> true;
			case 5122, 5123, 5131, 33635, 32819, 32820 -> (address & 1L) == 0L;
			case 5124, 5125, 5126, 33640, 34042, 35899, 35902 -> (address & 3L) == 0L;
			default -> false;
		};
	}

	public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, ByteBuffer pixels) {
		if (target == 32868) {
			proxyProbeWidth = width;
			return;
		}
		if (target == 3553 && activeUnit >= 0 && activeUnit < TEXTURE_UNITS) {
			forgetTexBuf(boundTexture2D[activeUnit]);
		}
		if (pixels != null) {
			long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(pixels);
			if (addr >= 0L && isAlignedForGlType(addr, type)
				&& jsTexImage2DLinear(gl, target, level, internalformat, width, height, border, format, type, (int) addr)) {
				churnViewUploads++;
				if (DEBUG_GL_ERRORS) probe("glTexImage2D(" + width + "x" + height + ", internal=" + internalformat + ", format=" + format + ", type=" + type + ")");
				return;
			}
		}
		gl.texImage2D(target, level, internalformat, width, height, border, format, type, pixels == null ? null : copyToJsPixels(pixels, type));
		if (DEBUG_GL_ERRORS) probe("glTexImage2D(" + width + "x" + height + ", internal=" + internalformat + ", format=" + format + ", type=" + type + ")");
	}
	public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, IntBuffer pixels) {
		throw unsupported("glTexImage2D(IntBuffer)");
	}
	@JSBody(params = {"gl", "target", "level", "internalformat", "width", "height", "depth", "border", "format", "type", "srcAddress"}, script =
		"var m = globalThis.__teavmMemory.buffer;"
		+ " if (gl.__web263U8Buffer !== m) { gl.__web263U8Buffer = m; gl.__web263U8 = new Uint8Array(m); gl.__web263I8 = null; gl.__web263U16 = null; gl.__web263I16 = null; gl.__web263U32 = null; gl.__web263I32 = null; gl.__web263F32 = null; }"
		+ " var v, off = srcAddress >>> 0;"
		+ " if (type === 5121) { v = gl.__web263U8; }"
		+ " else if (type === 5120) { v = gl.__web263I8 || (gl.__web263I8 = new Int8Array(m)); }"
		+ " else if (type === 5122) { v = gl.__web263I16 || (gl.__web263I16 = new Int16Array(m)); off >>>= 1; }"
		+ " else if (type === 5123 || type === 5131 || type === 33635 || type === 32819 || type === 32820) { v = gl.__web263U16 || (gl.__web263U16 = new Uint16Array(m)); off >>>= 1; }"
		+ " else if (type === 5124) { v = gl.__web263I32 || (gl.__web263I32 = new Int32Array(m)); off >>>= 2; }"
		+ " else if (type === 5125 || type === 33640 || type === 34042 || type === 35899 || type === 35902) { v = gl.__web263U32 || (gl.__web263U32 = new Uint32Array(m)); off >>>= 2; }"
		+ " else if (type === 5126) { v = gl.__web263F32 || (gl.__web263F32 = new Float32Array(m)); off >>>= 2; }"
		+ " else { return false; }"
		+ " gl.texImage3D(target, level, internalformat, width, height, depth, border, format, type, v, off);"
		+ " return true;")
	private static native boolean jsTexImage3DLinear(WebGL2RenderingContext gl, int target, int level, int internalformat, int width, int height, int depth, int border, int format, int type, int srcAddress);

	public static void glTexImage3D(int target, int level, int internalformat, int width, int height, int depth, int border, int format, int type, ByteBuffer pixels) {
		if (pixels != null) {
			long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(pixels);
			if (addr >= 0L && isAlignedForGlType(addr, type)
				&& jsTexImage3DLinear(gl, target, level, internalformat, width, height, depth, border, format, type, (int) addr)) {
				churnViewUploads++;
				return;
			}
		}
		gl.texImage3D(target, level, internalformat, width, height, depth, border, format, type, pixels == null ? null : copyToJsPixels(pixels, type));
	}
	public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, ByteBuffer pixels) {
		if (pixels != null) {
			long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(pixels);
			if (addr >= 0L && isAlignedForGlType(addr, type)
				&& jsTexSubImage2DLinear(gl, target, level, xoffset, yoffset, width, height, format, type, (int) addr)) {
				churnViewUploads++;
				if (DEBUG_GL_ERRORS) probe("glTexSubImage2D(ByteBuffer)");
				return;
			}
		}
		gl.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, copyToJsPixels(pixels, type));
		if (DEBUG_GL_ERRORS) probe("glTexSubImage2D(ByteBuffer)");
	}
	public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, long pixels) {
		if (boundBuffer(35052) == 0) {
			throw unsupported("glTexSubImage2D(client pointer) without a bound GL_PIXEL_UNPACK_BUFFER");
		}
		gl.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, (int)pixels);
		if (DEBUG_GL_ERRORS) probe("glTexSubImage2D(unpack buffer offset " + pixels + ")");
	}
	public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, IntBuffer pixels) {
		throw unsupported("glTexSubImage2D(IntBuffer)");
	}

	private static int cachedMaxTextureSize;
	private static int[] texBufSource = new int[64];
	private static int[] texBufGen = new int[64];
	private static int[] texBufFmt = new int[64];
	private static int[] texBufSize = new int[64];
	private static int[] texBufW = new int[64];
	private static int[] texBufH = new int[64];

	private static void forgetTexBuf(final int texture) {
		if (texture > 0 && texture < texBufSource.length) {
			texBufSource[texture] = 0;
			texBufW[texture] = 0;
			texBufH[texture] = 0;
		}
	}

	private static void ensureTexBufCap(final int texture) {
		if (texture >= texBufSource.length) {
			int cap = Math.max(texture + 1, texBufSource.length * 2);
			texBufSource = java.util.Arrays.copyOf(texBufSource, cap);
			texBufGen = java.util.Arrays.copyOf(texBufGen, cap);
			texBufFmt = java.util.Arrays.copyOf(texBufFmt, cap);
			texBufSize = java.util.Arrays.copyOf(texBufSize, cap);
			texBufW = java.util.Arrays.copyOf(texBufW, cap);
			texBufH = java.util.Arrays.copyOf(texBufH, cap);
		}
	}

	@JSBody(params = {"dst", "src"}, script = "dst.set(src, 0);")
	private static native void jsCopyI8(Int8Array dst, Int8Array src);

	@JSBody(params = {"bytes", "glType"}, script =
		"var buf = bytes.buffer, off = bytes.byteOffset, len = bytes.byteLength;"
		+ " if (glType === 5120) return bytes;"
		+ " if (glType === 5121) return new Uint8Array(buf, off, len);"
		+ " if (glType === 5124) return new Int32Array(buf, off, len >>> 2);"
		+ " if (glType === 5125) return new Uint32Array(buf, off, len >>> 2);"
		+ " if (glType === 5126) return new Float32Array(buf, off, len >>> 2);"
		+ " return bytes;")
	private static native ArrayBufferView jsViewForTexBufType(Int8Array bytes, int glType);

	public static void glTexBuffer(int target, int internalformat, int buffer) {
		if (target != 35882) {
			throw unsupported("texture buffer target 0x" + Integer.toHexString(target));
		}
		int bytesPerTexel;
		int extFmt;
		int glType;
		switch (internalformat) {
			case 33329: // GL_R8I
				bytesPerTexel = 1; extFmt = 36244; glType = 5120; break;
			case 33330: // GL_R8UI
				bytesPerTexel = 1; extFmt = 36244; glType = 5121; break;
			case 33333: // GL_R32I
				bytesPerTexel = 4; extFmt = 36244; glType = 5124; break;
			case 33334: // GL_R32UI
				bytesPerTexel = 4; extFmt = 36244; glType = 5125; break;
			case 33326: // GL_R32F
				bytesPerTexel = 4; extFmt = 6403; glType = 5126; break;
			case 36208: // GL_RGBA32UI
				bytesPerTexel = 16; extFmt = 36249; glType = 5125; break;
			case 36209: // GL_RGBA32I
				bytesPerTexel = 16; extFmt = 36249; glType = 5124; break;
			case 34836: // GL_RGBA32F
				bytesPerTexel = 16; extFmt = 6408; glType = 5126; break;
			default:
				throw unsupported("texture buffer format 0x" + Integer.toHexString(internalformat));
		}
		int size = buffer < bufferSizes.length ? bufferSizes[buffer] : 0;
		if (size <= 0) {
			throw new IllegalStateException("Texture buffer has no storage");
		}
		int tex = (activeUnit >= 0 && activeUnit < TEXTURE_UNITS) ? boundTexture2D[activeUnit] : 0;
		if (activeUnit >= 0 && activeUnit < TEXTURE_UNITS) {
			// Emulated GL_TEXTURE_BUFFER uses GL_TEXTURE_2D (often integer RGBA32UI); unbind any
			// stale GL sampler object on this unit so LINEAR filtering cannot make it incomplete.
			glBindSampler(activeUnit, 0);
		}
		int gen = (buffer > 0 && buffer < bufferWriteGen.length) ? bufferWriteGen[buffer] : 0;
		if (tex > 0 && tex < texBufSource.length
			&& texBufSource[tex] == buffer
			&& texBufGen[tex] == gen
			&& texBufFmt[tex] == internalformat
			&& texBufSize[tex] == size) {
			churnBindSkipped++;
			return;
		}

		int maxWidth = cachedMaxTextureSize;
		if (maxWidth <= 0) {
			maxWidth = glGetInteger(3379);
			cachedMaxTextureSize = maxWidth;
		}
		int texelCount = Math.max(1, (size + bytesPerTexel - 1) / bytesPerTexel);
		int width = Math.min(texelCount, maxWidth);
		int height = (texelCount + width - 1) / width;
		if (height > maxWidth) {
			throw unsupported("texture buffer larger than WebGL2 2D texture capacity");
		}

		int restorePbo = boundBuffer(35052);
		if (restorePbo != 0) {
			gl.bindBuffer(35052, null);
		}
		glPixelStorei(3314, 0);
		glPixelStorei(3315, 0);
		glPixelStorei(3316, 0);
		glPixelStorei(3317, 1);

		boolean sameDims = tex > 0 && tex < texBufW.length
			&& texBufW[tex] == width
			&& texBufH[tex] == height
			&& texBufFmt[tex] == internalformat;
		if (!sameDims) {
			gl.texParameteri(3553, 10241, 9728);
			gl.texParameteri(3553, 10240, 9728);
			gl.texParameteri(3553, 10242, 33071);
			gl.texParameteri(3553, 10243, 33071);
		}

		boolean uploaded = false;
		if (buffer > 0) {
			markUtbOnly(buffer);
		}
		ByteBuffer shadow = buffer < bufferShadows.length ? bufferShadows[buffer] : null;
		int validEnd = buffer < shadowValidEnd.length ? shadowValidEnd[buffer] : 0;
		int dirtyHi = (buffer > 0 && buffer < bufferDirtyHi.length) ? bufferDirtyHi[buffer] : 0;
		// Other textures can reference older generations of the same buffer. Only the exact
		// baseline has a tail known to be unchanged by the accumulated writes.
		boolean sameBaseline = sameDims && texBufSource[tex] == buffer && texBufSize[tex] == size
			&& bufferUploadedGen[buffer] != 0 && texBufGen[tex] == bufferUploadedGen[buffer];
		int uploadBytes = sameBaseline && dirtyHi > 0 && dirtyHi < size ? dirtyHi : size;
		int uploadTexels = (uploadBytes + bytesPerTexel - 1) / bytesPerTexel;
		if (uploadTexels > texelCount) {
			uploadTexels = texelCount;
		}
		int neededShadowBytes = uploadTexels * bytesPerTexel;
		if (shadow != null && validEnd >= neededShadowBytes && shadow.capacity() >= neededShadowBytes) {
			long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(shadow);
			if (addr >= 0L && isAlignedForGlType(addr, glType)) {
				int fullRows = uploadTexels / width;
				int rem = uploadTexels - fullRows * width;
				if (!sameDims && (uploadTexels < texelCount || rem != 0)) {
					gl.texImage2D(3553, 0, internalformat, width, height, 0, extFmt, glType, (org.teavm.jso.typedarrays.ArrayBufferView) null);
				}
				if (uploadTexels == texelCount && rem == 0) {
					uploaded = sameDims
						? jsTexSubImage2DLinear(gl, 3553, 0, 0, 0, width, height, extFmt, glType, (int) addr)
						: jsTexImage2DLinear(gl, 3553, 0, internalformat, width, height, 0, extFmt, glType, (int) addr);
				} else {
					boolean ok = fullRows == 0 || jsTexSubImage2DLinear(gl, 3553, 0, 0, 0, width, fullRows, extFmt, glType, (int) addr);
					if (ok && rem != 0) {
						ok = jsTexSubImage2DLinear(gl, 3553, 0, 0, fullRows, rem, 1, extFmt, glType, (int) (addr + (long) fullRows * (long) width * (long) bytesPerTexel));
					}
					uploaded = ok;
				}
				if (uploaded) {
					churnViewUploads++;
				}
			}
		}

		if (!uploaded) {
			// The WebGL buffer can lag behind a prefix kept exclusively in the CPU shadow.
			flushUtbShadowToGl(buffer);
			markUtbOnly(buffer);
			Int8Array source = Int8Array.create(size);
			int restore = boundBuffer(36662);
			gl.bindBuffer(36662, buffers.get(buffer));
			gl.getBufferSubData(36662, 0, source);
			gl.bindBuffer(36662, restore == 0 ? null : buffers.get(restore));
			int paddedBytes = width * height * bytesPerTexel;
			Int8Array pixels = source;
			if (paddedBytes != size) {
				pixels = Int8Array.create(paddedBytes);
				jsCopyI8(pixels, source);
			}
			gl.texImage2D(3553, 0, internalformat, width, height, 0, extFmt, glType, jsViewForTexBufType(pixels, glType));
		}

		if (restorePbo != 0) {
			gl.bindBuffer(35052, buffers.get(restorePbo));
		}

		if (tex > 0) {
			ensureTexBufCap(tex);
			texBufSource[tex] = buffer;
			texBufGen[tex] = gen;
			bufferUploadedGen[buffer] = gen;
			bufferDirtyHi[buffer] = 0;
			texBufFmt[tex] = internalformat;
			texBufSize[tex] = size;
			texBufW[tex] = width;
			texBufH[tex] = height;
		}
	}
	public static void glReadPixels(int x, int y, int width, int height, int format, int type, ByteBuffer pixels) {
		if (type != 5121) {
			throw unsupported("glReadPixels into client memory with GL type 0x" + Integer.toHexString(type));
		}
		long addr = org.lwjgl.system.MemoryUtil.memLinearAddress(pixels);
		if (addr >= 0L) {
			jsReadPixelsLinear(gl, x, y, width, height, format, type, (int) addr);
			return;
		}
		Uint8Array tmp = Uint8Array.create(pixels.remaining());
		gl.readPixels(x, y, width, height, format, type, tmp);
		copyFromJs(Int8Array.create(tmp.getBuffer()), pixels);
	}
	public static void glReadPixels(int x, int y, int width, int height, int format, int type, float[] pixels) {
		if (type != 5126 || !colorBufferFloat) throw unsupported("floating-point readPixels without GL_FLOAT and EXT_color_buffer_float");
		Float32Array values = Float32Array.create(pixels.length);
		for (int i = 0; i < pixels.length; i++) values.set(i, pixels[i]);
		gl.readPixels(x, y, width, height, format, type, values);
		for (int i = 0; i < pixels.length; i++) pixels[i] = values.get(i);
	}
	public static void glReadPixels(int x, int y, int width, int height, int format, int type, long pixels) {
		if (boundBuffer(35051) == 0) {
			throw unsupported("glReadPixels(client pointer) without a bound GL_PIXEL_PACK_BUFFER");
		}
		gl.readPixels(x, y, width, height, format, type, (int)pixels);
		if (DEBUG_GL_ERRORS) probe("glReadPixels(pack buffer offset " + pixels + ")");
	}
	public static int glGenSamplers() { return register(samplers, freeSamplers, gl.createSampler()); }
	public static void glDeleteSamplers(int sampler) {
		if (sampler != 0) {
			WebGLSampler obj = release(samplers, freeSamplers, sampler);
			if (obj != null) {
				gl.deleteSampler(obj);
			}
			for (int i = 0; i < samplerByUnit.length; i++) {
				if (samplerByUnit[i] == sampler) {
					samplerByUnit[i] = -1;
				}
			}
		}
	}
	public static void glBindSampler(int unit, int sampler) {
		if (unit >= 0 && unit < samplerByUnit.length) {
			if (bindFilter && samplerByUnit[unit] == sampler) {
				churnBindSkipped++;
				return;
			}
			samplerByUnit[unit] = sampler;
		}
		gl.bindSampler(unit, sampler == 0 ? null : samplers.get(sampler));
	}
	public static void glSamplerParameteri(int sampler, int pname, int param) { gl.samplerParameteri(samplers.get(sampler), pname, param); }
	public static void glSamplerParameteriv(int sampler, int pname, int[] values) {
		checkSamplerParameter(pname);
		if (values.length == 0) throw new IllegalArgumentException("sampler parameter value missing");
		gl.samplerParameteri(samplers.get(sampler), pname, values[0]);
	}
	public static void glSamplerParameterf(int sampler, int pname, float param) { gl.samplerParameterf(samplers.get(sampler), pname, param); }

	public static int glGenFramebuffers() {
		int framebuffer = register(framebuffers, freeFramebuffers, gl.createFramebuffer());
		forgetDrawBuffers(framebuffer);
		return framebuffer;
	}
	public static void glDeleteFramebuffers(int framebuffer) {
		if (framebuffer != 0) {
			WebGLFramebuffer fb = release(framebuffers, freeFramebuffers, framebuffer);
			if (fb != null) {
				gl.deleteFramebuffer(fb);
			}
			forgetDrawBuffers(framebuffer);
			if (drawFramebuffer == framebuffer) {
				drawFramebuffer = 0;
			}
			if (readFramebuffer == framebuffer) {
				readFramebuffer = 0;
			}
		}
	}
	public static void glBindFramebuffer(int target, int framebuffer) {
		if (target == 36160) {
			if (bindFilter && drawFramebuffer == framebuffer && readFramebuffer == framebuffer) {
				churnBindSkipped++;
				return;
			}
			drawFramebuffer = framebuffer;
			readFramebuffer = framebuffer;
		} else if (target == 36009) {
			if (bindFilter && drawFramebuffer == framebuffer) {
				churnBindSkipped++;
				return;
			}
			drawFramebuffer = framebuffer;
		} else if (target == 36008) {
			if (bindFilter && readFramebuffer == framebuffer) {
				churnBindSkipped++;
				return;
			}
			readFramebuffer = framebuffer;
		}
		gl.bindFramebuffer(target, framebuffer == 0 ? null : framebuffers.get(framebuffer));
	}

	public static int getFramebufferBinding(int target) {
		if (target == 36008) {
			return readFramebuffer;
		}
		return target == 36009 || target == 36160 ? drawFramebuffer : 0;
	}

	private static int drawFramebuffer;
	private static int readFramebuffer;
	private static int[][] drawBuffersByFramebuffer = new int[64][];

	private static void forgetDrawBuffers(final int framebuffer) {
		if (framebuffer >= 0 && framebuffer < drawBuffersByFramebuffer.length) {
			drawBuffersByFramebuffer[framebuffer] = null;
		}
	}

	private static boolean sameDrawBuffers(final int[] bufs) {
		int fb = drawFramebuffer;
		if (fb < 0) {
			return false;
		}
		if (fb >= drawBuffersByFramebuffer.length) {
			drawBuffersByFramebuffer = java.util.Arrays.copyOf(drawBuffersByFramebuffer, Math.max(fb + 1, drawBuffersByFramebuffer.length * 2));
		}
		int[] shadow = drawBuffersByFramebuffer[fb];
		if (bindFilter && shadow != null && java.util.Arrays.equals(shadow, bufs)) {
			churnBindSkipped++;
			return true;
		}
		if (shadow != null && shadow.length == bufs.length) {
			System.arraycopy(bufs, 0, shadow, 0, bufs.length);
		} else {
			drawBuffersByFramebuffer[fb] = bufs.clone();
		}
		return false;
	}
	public static int glCheckFramebufferStatus(int target) { return gl.checkFramebufferStatus(target); }
	public static void glReadBuffer(int mode) { gl.readBuffer(mode); }
	public static void glFramebufferTexture2D(int target, int attachment, int textarget, int texture, int level) {
		gl.framebufferTexture2D(target, attachment, textarget, texture == 0 ? null : textures.get(texture), level);
	}
	@JSBody(params = {
		"gl", "tex", "copyW", "copyH", "destY", "needClear",
		"prevProg", "prevVao", "prevTex0", "prevActiveUnit", "prevSampler0",
		"prevBlend", "prevCull", "prevDepth", "prevScissor", "prevColorMask"
	}, script =
		"var p = gl.__mcPresent;"
		+ " if (!p) {"
		+ "   if (gl.__mcPresentFailed) return false;"
		+ "   var vs = gl.createShader(35633);"
		+ "   gl.shaderSource(vs, '#version 300 es\\nvoid main(){gl_Position=vec4(gl_VertexID==1?3.0:-1.0,gl_VertexID==2?3.0:-1.0,0.0,1.0);}');"
		+ "   gl.compileShader(vs);"
		+ "   var fs = gl.createShader(35632);"
		+ "   gl.shaderSource(fs, '#version 300 es\\nprecision mediump float;uniform highp sampler2D uTex;uniform ivec2 uOff;out vec4 oCol;void main(){oCol=texelFetch(uTex,ivec2(gl_FragCoord.xy)-uOff,0);}');"
		+ "   gl.compileShader(fs);"
		+ "   var prog = gl.createProgram();"
		+ "   gl.attachShader(prog, vs); gl.attachShader(prog, fs); gl.linkProgram(prog);"
		+ "   var ok = gl.getProgramParameter(prog, 35714);"
		+ "   gl.deleteShader(vs); gl.deleteShader(fs);"
		+ "   if (!ok) { gl.deleteProgram(prog); gl.__mcPresentFailed = true; return false; }"
		+ "   gl.useProgram(prog);"
		+ "   gl.uniform1i(gl.getUniformLocation(prog, 'uTex'), 0);"
		+ "   p = gl.__mcPresent = { prog: prog, uOff: gl.getUniformLocation(prog, 'uOff'), vao: gl.createVertexArray() };"
		+ " }"
		+ " gl.bindFramebuffer(36160, null);"
		+ " gl.disable(3042); gl.disable(2884); gl.disable(2929); gl.disable(3089);"
		+ " if (prevColorMask !== 15) { gl.colorMask(true, true, true, true); }"
		+ " if (needClear) { gl.clearColor(0, 0, 0, 1); gl.clear(16384); }"
		+ " gl.viewport(0, destY, copyW, copyH);"
		+ " gl.useProgram(p.prog);"
		+ " gl.uniform2i(p.uOff, 0, destY);"
		+ " gl.bindVertexArray(p.vao);"
		+ " gl.activeTexture(33984);"
		+ " if (prevSampler0) gl.bindSampler(0, null);"
		+ " gl.bindTexture(3553, tex);"
		+ " gl.drawArrays(4, 0, 3);"
		+ " gl.bindTexture(3553, prevTex0);"
		+ " if (prevSampler0) gl.bindSampler(0, prevSampler0);"
		+ " if (prevActiveUnit !== 0) gl.activeTexture(33984 + prevActiveUnit);"
		+ " gl.bindVertexArray(prevVao);"
		+ " gl.useProgram(prevProg);"
		+ " if (prevColorMask >= 0 && prevColorMask !== 15) {"
		+ "   gl.colorMask((prevColorMask & 1) !== 0, (prevColorMask & 2) !== 0, (prevColorMask & 4) !== 0, (prevColorMask & 8) !== 0);"
		+ " }"
		+ " if (prevBlend) gl.enable(3042);"
		+ " if (prevCull) gl.enable(2884);"
		+ " if (prevDepth) gl.enable(2929);"
		+ " if (prevScissor) gl.enable(3089);"
		+ " return true;")
	private static native boolean jsPresentColorTexture(
		WebGL2RenderingContext gl, WebGLTexture tex, int copyW, int copyH, int destY, boolean needClear,
		WebGLProgram prevProg, WebGLVertexArrayObject prevVao, WebGLTexture prevTex0, int prevActiveUnit, WebGLSampler prevSampler0,
		boolean prevBlend, boolean prevCull, boolean prevDepth, boolean prevScissor, int prevColorMask);

	/**
	 * Presents an offscreen color texture directly onto the default canvas backbuffer via a
	 * vertexless fullscreen triangle ({@code texelFetch}), avoiding Chromium/ANGLE
	 * {@code glBlitFramebuffer} default-backbuffer {@code ClearIfComposited} feedback-loop errors.
	 */
	public static boolean presentColorTextureToDefault(
			final int colorTexId, final int copyW, final int copyH, final int destY, final int swapW, final int swapH) {
		if (gl == null || colorTexId <= 0 || colorTexId >= textures.size() || copyW <= 0 || copyH <= 0) {
			return false;
		}
		WebGLTexture tex = textures.get(colorTexId);
		if (tex == null) {
			return false;
		}
		WebGLProgram prevProg = (currentProgram > 0 && currentProgram < programs.size()) ? programs.get(currentProgram) : null;
		WebGLVertexArrayObject prevVao = (currentVertexArray > 0 && currentVertexArray < vertexArrays.size()) ? vertexArrays.get(currentVertexArray) : null;
		int prevTex0Id = boundTexture2D[0];
		WebGLTexture prevTex0 = (prevTex0Id > 0 && prevTex0Id < textures.size()) ? textures.get(prevTex0Id) : null;
		int prevAct = (activeUnit >= 0 && activeUnit < TEXTURE_UNITS) ? activeUnit : 0;
		int prevSamp0Id = samplerByUnit[0];
		WebGLSampler prevSamp0 = (prevSamp0Id > 0 && prevSamp0Id < samplers.size()) ? samplers.get(prevSamp0Id) : null;
		boolean prevBlend = (capKnownMask & 1) != 0 && (capEnabledMask & 1) != 0;
		boolean prevCull = (capKnownMask & 2) != 0 && (capEnabledMask & 2) != 0;
		boolean prevDepth = (capKnownMask & 4) != 0 && (capEnabledMask & 4) != 0;
		boolean prevScissor = (capKnownMask & 8) != 0 && (capEnabledMask & 8) != 0;
		int prevColorMask = colorMaskShadow;
		boolean needClear = destY > 0 || copyW < swapW || copyH < swapH;
		boolean ok = jsPresentColorTexture(
			gl, tex, copyW, copyH, destY, needClear,
			prevProg, prevVao, prevTex0, prevAct, prevSamp0,
			prevBlend, prevCull, prevDepth, prevScissor, prevColorMask);
		if (!ok) {
			return false;
		}
		if (prevColorMask < 0) {
			colorMaskShadow = 15;
		}
		readFramebuffer = 0;
		drawFramebuffer = 0;
		viewportShadow[0] = 0;
		viewportShadow[1] = destY;
		viewportShadow[2] = copyW;
		viewportShadow[3] = copyH;
		if (currentProgram < 0) currentProgram = 0;
		if (currentVertexArray < 0) currentVertexArray = 0;
		if (boundTexture2D[0] < 0) boundTexture2D[0] = 0;
		if (activeUnit < 0 || activeUnit >= TEXTURE_UNITS) activeUnit = 0;
		// Any cap whose state was previously unknown was left disabled after draw.
		int unknownCaps = (~capKnownMask) & 15;
		if (unknownCaps != 0) {
			capKnownMask |= unknownCaps;
			capEnabledMask &= ~unknownCaps;
		}
		if (needClear) {
			clearColorKnown = true;
			clearColorRBits = 0;
			clearColorGBits = 0;
			clearColorBBits = 0;
			clearColorABits = 0x3F800000;
		}
		return true;
	}

	private static boolean loggedSameFboBlit;

	public static void glBlitFramebuffer(int srcX0, int srcY0, int srcX1, int srcY1, int dstX0, int dstY0, int dstX1, int dstY1, int mask, int filter) {
		WebGLFramebuffer rf = (readFramebuffer > 0 && readFramebuffer < framebuffers.size()) ? framebuffers.get(readFramebuffer) : null;
		WebGLFramebuffer df = (drawFramebuffer > 0 && drawFramebuffer < framebuffers.size()) ? framebuffers.get(drawFramebuffer) : null;
		if (rf == df) {
			if (!loggedSameFboBlit) {
				loggedSameFboBlit = true;
				System.err.println("[gl] skipped glBlitFramebuffer feedback loop (readFbo=" + readFramebuffer + ", drawFbo=" + drawFramebuffer + ")");
			}
			return;
		}
		if (df == null && (mask & 16384) != 0) {
			// Work around Chromium 158 WebGL2 ClearIfComposited leaving DrawingBuffer's internal
			// FBO bound to READ_FRAMEBUFFER after compositor swap/screenshot capture (feedback loop).
			int scissorBit = capBit(3089);
			boolean scissorWasKnown = (capKnownMask & scissorBit) != 0;
			boolean restoreScissor = !scissorWasKnown || (capEnabledMask & scissorBit) != 0;
			int prevColorMask = colorMaskShadow;
			boolean restoreColorMask = prevColorMask != 15;
			if (restoreScissor) {
				gl.disable(3089);
			}
			if (restoreColorMask) {
				gl.colorMask(true, true, true, true);
			}
			gl.bindFramebuffer(36160, null);
			gl.clear(16384);
			gl.bindFramebuffer(36008, rf);
			gl.bindFramebuffer(36009, null);
			if (restoreColorMask) {
				if (prevColorMask >= 0) {
					gl.colorMask((prevColorMask & 1) != 0, (prevColorMask & 2) != 0, (prevColorMask & 4) != 0, (prevColorMask & 8) != 0);
				} else {
					colorMaskShadow = 15;
				}
			}
			if (restoreScissor) {
				if (scissorWasKnown) {
					gl.enable(3089);
				} else {
					capKnownMask |= scissorBit;
					capEnabledMask &= ~scissorBit;
				}
			}
		}
		gl.blitFramebuffer(srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask, filter);
		if (DEBUG_GL_ERRORS) probe("glBlitFramebuffer(" + srcX0 + "," + srcY0 + "," + srcX1 + "," + srcY1 + " -> " + dstX0 + "," + dstY0 + "," + dstX1 + "," + dstY1 + ")");
	}
	@JSBody(params = {"gl", "target", "attachment"}, script =
		"var a = gl.__inv1 || (gl.__inv1 = [0]); a[0] = attachment; gl.invalidateFramebuffer(target, a);")
	private static native void jsInvalidateFramebuffer1(WebGL2RenderingContext gl, int target, int attachment);
	@JSBody(params = {"gl", "target", "n", "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7"}, script =
		"var m = gl.__inv || (gl.__inv = {}); var a = m[n] || (m[n] = new Array(n));"
		+ " if (n > 0) a[0] = a0; if (n > 1) a[1] = a1; if (n > 2) a[2] = a2; if (n > 3) a[3] = a3;"
		+ " if (n > 4) a[4] = a4; if (n > 5) a[5] = a5; if (n > 6) a[6] = a6; if (n > 7) a[7] = a7;"
		+ " gl.invalidateFramebuffer(target, a);")
	private static native void jsInvalidateFramebufferN(WebGL2RenderingContext gl, int target, int n,
		int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7);
	public static void glInvalidateFramebuffer(int target, int attachment) {
		if (!bindFilter) {
			return;
		}
		jsInvalidateFramebuffer1(gl, target, attachment);
	}
	public static void glInvalidateFramebuffer(int target, int[] attachments, int count) {
		if (!bindFilter || attachments == null || count <= 0) {
			return;
		}
		int n = Math.min(count, Math.min(attachments.length, 8));
		if (n == 1) {
			jsInvalidateFramebuffer1(gl, target, attachments[0]);
		} else if (n > 1) {
			jsInvalidateFramebufferN(
				gl, target, n,
				attachments[0], attachments[1], n > 2 ? attachments[2] : 0, n > 3 ? attachments[3] : 0,
				n > 4 ? attachments[4] : 0, n > 5 ? attachments[5] : 0, n > 6 ? attachments[6] : 0, n > 7 ? attachments[7] : 0
			);
		}
	}
	public static void glInvalidateDrawDepth() {
		if (bindFilter && drawFramebuffer != 0) {
			glInvalidateFramebuffer(36009, 36096);
		}
	}
	public static boolean canInvalidatePresentedColor() {
		return bindFilter && !captureMode;
	}
	@JSBody(params = {"gl", "b0"}, script =
		"var a = gl.__db1 || (gl.__db1 = [0]); a[0] = b0; gl.drawBuffers(a);")
	private static native void jsDrawBuffers1(WebGL2RenderingContext gl, int b0);
	@JSBody(params = {"gl", "n", "b0", "b1", "b2", "b3", "b4", "b5", "b6", "b7"}, script =
		"var m = gl.__db || (gl.__db = {}); var a = m[n] || (m[n] = new Array(n));"
		+ " if (n > 0) a[0] = b0; if (n > 1) a[1] = b1; if (n > 2) a[2] = b2; if (n > 3) a[3] = b3;"
		+ " if (n > 4) a[4] = b4; if (n > 5) a[5] = b5; if (n > 6) a[6] = b6; if (n > 7) a[7] = b7;"
		+ " gl.drawBuffers(a);")
	private static native void jsDrawBuffersN(WebGL2RenderingContext gl, int n, int b0, int b1, int b2, int b3, int b4, int b5, int b6, int b7);
	private static void submitDrawBuffers(final int[] bufs) {
		int n = bufs.length;
		if (n == 1) {
			jsDrawBuffers1(gl, bufs[0]);
		} else if (n <= 8) {
			jsDrawBuffersN(
				gl, n,
				n > 0 ? bufs[0] : 0, n > 1 ? bufs[1] : 0, n > 2 ? bufs[2] : 0, n > 3 ? bufs[3] : 0,
				n > 4 ? bufs[4] : 0, n > 5 ? bufs[5] : 0, n > 6 ? bufs[6] : 0, n > 7 ? bufs[7] : 0
			);
		} else {
			gl.drawBuffers(bufs);
		}
	}
	private static final int[] oneDrawBuffer = new int[1];
	public static void glDrawBuffer(int buf) { if (legacyChurn) { churnSink = new int[]{buf}; } oneDrawBuffer[0] = buf; if (!sameDrawBuffers(oneDrawBuffer)) { jsDrawBuffers1(gl, buf); } }
	public static void glDrawBuffers(int[] bufs) { if (!sameDrawBuffers(bufs)) { submitDrawBuffers(bufs); } }
	public static void glDrawBuffers(int buf) { if (legacyChurn) { churnSink = new int[]{buf}; } oneDrawBuffer[0] = buf; if (!sameDrawBuffers(oneDrawBuffer)) { jsDrawBuffers1(gl, buf); } }

	public static int glCreateShader(int type) {
		int shader = register(shaders, freeShaders, gl.createShader(type));
		setShaderType(shader, type);
		setShaderTerrainVertexSource(shader, null);
		return shader;
	}
	public static void glDeleteShader(int shader) {
		if (shader != 0) {
			WebGLShader obj = release(shaders, freeShaders, shader);
			if (obj != null) {
				gl.deleteShader(obj);
			}
			setShaderType(shader, 0);
			setShaderTerrainVertexSource(shader, null);
		}
	}
	public static void glShaderSource(int shader, CharSequence source) {
		String src = source.toString();
		if (src.replace("/*#moj_import", "").contains("#moj_import")) {
			throw new IllegalStateException("glShaderSource: unresolved #moj_import in shader " + shader + "; resolve imports before calling glShaderSource");
		}
		boolean fragment = shaderTypeOf(shader) == 35632;
		String translated = RenderPearlGlslEs.translate(src, fragment);
		if (!fragment && translated.contains("ChunkPosition")) {
			setShaderTerrainVertexSource(shader, translated);
		} else {
			setShaderTerrainVertexSource(shader, null);
		}
		gl.shaderSource(shaders.get(shader), JSString.valueOf(translated));
	}
	private static String shaderSourceStrings(int count, long strings, long lengths) {
		if (count < 0) throw new IllegalArgumentException("negative shader source count");
		if (count == 0) return "";
		Math.multiplyExact(count, Long.BYTES);
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		for (int i = 0; i < count; i++) {
			long pointer = org.lwjgl.system.MemoryUtil.memGetLong(strings + 8L * i);
			int length = lengths == 0 ? -1 : org.lwjgl.system.MemoryUtil.memGetInt(lengths + 4L * i);
			if (length < 0) {
				for (int j = 0; ; j++) {
					byte value = org.lwjgl.system.MemoryUtil.memGetByte(pointer + j);
					if (value == 0) break;
					bytes.write(value);
				}
			} else if (length > 0) {
				byte[] part = new byte[length];
				org.lwjgl.system.MemoryUtil.memCopy(pointer, part, 0, length);
				bytes.write(part, 0, length);
			}
		}
		return bytes.toString(StandardCharsets.UTF_8);
	}
	public static void nglShaderSource(int shader, int count, long strings, long lengths) {
		glShaderSource(shader, shaderSourceStrings(count, strings, lengths));
	}
	public static void glCompileShader(int shader) { gl.compileShader(shaders.get(shader)); }
	public static int glGetShaderi(int shader, int pname) { return (int)jsNumber(gl.getShaderParameter(shaders.get(shader), pname)); }
	public static String glGetShaderInfoLog(int shader) { return gl.getShaderInfoLog(shaders.get(shader)).stringValue(); }
	public static String glGetShaderInfoLog(int shader, int maxLength) { return glGetShaderInfoLog(shader); }
	public static int glCreateProgram() {
		int program = register(programs, freePrograms, gl.createProgram());
		setProgramVertexShader(program, 0);
		setProgramTerrainVertexSource(program, null);
		return program;
	}
	public static void glDeleteProgram(int program) {
		if (program != 0) {
			if (currentProgram == program) {
				currentProgram = -1;
			}
			WebGLProgram obj = release(programs, freePrograms, program);
			if (obj != null) {
				gl.deleteProgram(obj);
			}
			setProgramVertexShader(program, 0);
			setProgramTerrainVertexSource(program, null);
			if (program < twinState.length && twinState[program] != TWIN_NONE) {
				WebGLProgram twin = program < twinPrograms.size() ? twinPrograms.get(program) : null;
				if (twin != null) {
					gl.deleteProgram(twin);
					twinPrograms.set(program, null);
				}
				twinState[program] = TWIN_NONE;
			}
			if (program < uniformLocationList.size()) {
				uniformLocationList.set(program, null);
			}
		}
	}
	public static void glAttachShader(int program, int shader) {
		if (shaderTypeOf(shader) == 35633) {
			setProgramVertexShader(program, shader);
			String vs = shader > 0 && shader < shaderTerrainVertexSource.length ? shaderTerrainVertexSource[shader] : null;
			setProgramTerrainVertexSource(program, vs);
		}
		gl.attachShader(programs.get(program), shaders.get(shader));
	}
	public static void glDetachShader(int program, int shader) {
		if (program > 0 && program < programVertexShader.length && programVertexShader[program] == shader) {
			programVertexShader[program] = 0;
			setProgramTerrainVertexSource(program, null);
		}
		gl.detachShader(programs.get(program), shaders.get(shader));
	}
	public static void glLinkProgram(int program) {
		gl.linkProgram(programs.get(program));
		if (terrainTwinsAtLink) {
			boolean hasTerrainVs = program > 0 && program < programTerrainVertexSource.length && programTerrainVertexSource[program] != null;
			if (!hasTerrainVs && program > 0 && program < programVertexShader.length) {
				int vs = programVertexShader[program];
				hasTerrainVs = vs > 0 && vs < shaderTerrainVertexSource.length && shaderTerrainVertexSource[vs] != null;
			}
			if (hasTerrainVs) {
				terrainBatchReady(program);
			}
		}
	}
	public static void glUseProgram(int program) {
		if (bindFilter && currentProgram == program) {
			churnBindSkipped++;
			return;
		}
		currentProgram = program;
		gl.useProgram(program == 0 ? null : programs.get(program));
	}
	public static int glGetProgrami(int program, int pname) { return (int)jsNumber(gl.getProgramParameter(programs.get(program), pname)); }
	public static void glGetProgramiv(int program, int pname, int[] values) {
		if (values.length == 0) throw new IllegalArgumentException("program parameter destination missing");
		JSObject value = gl.getProgramParameter(programs.get(program), pname);
		if (parameterLength(value) != 1) throw unsupported("non-scalar glGetProgramiv result");
		values[0] = (int)parameterNumber(value, 0);
	}
	public static String glGetProgramInfoLog(int program) { return gl.getProgramInfoLog(programs.get(program)).stringValue(); }
	public static String glGetProgramInfoLog(int program, int maxLength) { return glGetProgramInfoLog(program); }
	public static void glBindAttribLocation(int program, int index, CharSequence name) { gl.bindAttribLocation(programs.get(program), index, JSString.valueOf(name.toString())); }
	public static int glGetAttribLocation(int program, CharSequence name) { return gl.getAttribLocation(programs.get(program), JSString.valueOf(name.toString())); }
	public static void glShaderSourceRaw(int shader, String source) {
		setShaderTerrainVertexSource(shader, null);
		gl.shaderSource(shaders.get(shader), JSString.valueOf(source));
	}

	public static List<Object[]> activeUniforms(int program) {
		List<Object[]> out = new ArrayList<>();
		int count = (int) jsNumber(gl.getProgramParameter(programs.get(program), 35718));
		for (int i = 0; i < count; i++) {
			WebGLActiveInfo info = gl.getActiveUniform(programs.get(program), i);
			if (info != null) {
				out.add(new Object[] {info.getName(), info.getType()});
			}
		}
		return out;
	}

	public static String glGetActiveUniform(int program, int index, int maxLength, IntBuffer size, IntBuffer type) {
		if (maxLength < 0 || !size.hasRemaining() || !type.hasRemaining()) throw new IllegalArgumentException("invalid active uniform destination");
		WebGLActiveInfo info = gl.getActiveUniform(programs.get(program), index);
		if (info == null) throw new IllegalArgumentException("invalid active uniform index");
		size.put(size.position(), info.getSize());
		type.put(type.position(), info.getType());
		String name = info.getName();
		return name.substring(0, Math.min(name.length(), Math.max(0, maxLength - 1)));
	}
	public static int glGetUniformLocation(int program, CharSequence name) {
		WebGLUniformLocation loc = gl.getUniformLocation(programs.get(program), JSString.valueOf(name.toString()));
		if (loc == null) {
			return -1;
		}
		while (uniformLocationList.size() <= program) {
			uniformLocationList.add(null);
		}
		List<WebGLUniformLocation> list = uniformLocationList.get(program);
		if (list == null) {
			list = new ArrayList<>();
			uniformLocationList.set(program, list);
		}
		list.add(loc);
		return (program << 16) | (list.size() - 1);
	}
	private static WebGLUniformLocation uniformLocation(int location) {
		return uniformLocationList.get(location >> 16).get(location & 0xFFFF);
	}
	public static void glUniform1f(int location, float v0) { if (location >= 0) gl.uniform1f(uniformLocation(location), v0); }
	public static void glUniform2f(int location, float v0, float v1) { if (location >= 0) gl.uniform2f(uniformLocation(location), v0, v1); }
	public static void glUniform2i(int location, int v0, int v1) { if (location >= 0) gl.uniform2i(uniformLocation(location), v0, v1); }
	public static void glUniform3f(int location, float v0, float v1, float v2) { if (location >= 0) gl.uniform3f(uniformLocation(location), v0, v1, v2); }
	public static void glUniform3i(int location, int v0, int v1, int v2) { if (location >= 0) gl.uniform3i(uniformLocation(location), v0, v1, v2); }
	public static void glUniform4f(int location, float v0, float v1, float v2, float v3) { if (location >= 0) gl.uniform4f(uniformLocation(location), v0, v1, v2, v3); }
	public static void glUniform4i(int location, int v0, int v1, int v2, int v3) { if (location >= 0) gl.uniform4i(uniformLocation(location), v0, v1, v2, v3); }
	public static void glUniform1ui(int location, int v0) { if (location >= 0) jsUniform1ui(gl, uniformLocation(location), v0); }
	public static void glUniform2ui(int location, int v0, int v1) { if (location >= 0) jsUniform2ui(gl, uniformLocation(location), v0, v1); }
	public static void glUniform3ui(int location, int v0, int v1, int v2) { if (location >= 0) jsUniform3ui(gl, uniformLocation(location), v0, v1, v2); }
	public static void glUniform4ui(int location, int v0, int v1, int v2, int v3) { if (location >= 0) jsUniform4ui(gl, uniformLocation(location), v0, v1, v2, v3); }
	@JSBody(params = {"gl", "loc", "v0"}, script = "gl.uniform1ui(loc, v0 >>> 0);")
	private static native void jsUniform1ui(WebGL2RenderingContext gl, WebGLUniformLocation loc, int v0);
	@JSBody(params = {"gl", "loc", "v0", "v1"}, script = "gl.uniform2ui(loc, v0 >>> 0, v1 >>> 0);")
	private static native void jsUniform2ui(WebGL2RenderingContext gl, WebGLUniformLocation loc, int v0, int v1);
	@JSBody(params = {"gl", "loc", "v0", "v1", "v2"}, script = "gl.uniform3ui(loc, v0 >>> 0, v1 >>> 0, v2 >>> 0);")
	private static native void jsUniform3ui(WebGL2RenderingContext gl, WebGLUniformLocation loc, int v0, int v1, int v2);
	@JSBody(params = {"gl", "loc", "v0", "v1", "v2", "v3"}, script = "gl.uniform4ui(loc, v0 >>> 0, v1 >>> 0, v2 >>> 0, v3 >>> 0);")
	private static native void jsUniform4ui(WebGL2RenderingContext gl, WebGLUniformLocation loc, int v0, int v1, int v2, int v3);
	private static void checkMatrixTranspose(boolean transpose) {
		if (transpose) throw unsupported("transposed uniform matrices");
	}
	private static float[] matrixValues(FloatBuffer value, int elements) {
		float[] copy = new float[value.remaining() / elements * elements];
		for (int i = 0; i < copy.length; i++) copy[i] = value.get(value.position() + i);
		return copy;
	}
	private static float[] matrixValues(float[] value, int elements) {
		return value.length % elements == 0 ? value : java.util.Arrays.copyOf(value, value.length / elements * elements);
	}
	@JSBody(params = {"gl", "loc", "m0", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8"}, script =
		"var a = gl.__m3 || (gl.__m3 = new Float32Array(9));"
		+ " a[0]=m0; a[1]=m1; a[2]=m2; a[3]=m3; a[4]=m4; a[5]=m5; a[6]=m6; a[7]=m7; a[8]=m8;"
		+ " gl.uniformMatrix3fv(loc, false, a);")
	private static native void jsUniformMatrix3fv(WebGL2RenderingContext gl, WebGLUniformLocation loc,
		float m0, float m1, float m2, float m3, float m4, float m5, float m6, float m7, float m8);
	@JSBody(params = {"gl", "loc", "m0", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9", "m10", "m11", "m12", "m13", "m14", "m15"}, script =
		"var a = gl.__m4 || (gl.__m4 = new Float32Array(16));"
		+ " a[0]=m0; a[1]=m1; a[2]=m2; a[3]=m3; a[4]=m4; a[5]=m5; a[6]=m6; a[7]=m7;"
		+ " a[8]=m8; a[9]=m9; a[10]=m10; a[11]=m11; a[12]=m12; a[13]=m13; a[14]=m14; a[15]=m15;"
		+ " gl.uniformMatrix4fv(loc, false, a);")
	private static native void jsUniformMatrix4fv(WebGL2RenderingContext gl, WebGLUniformLocation loc,
		float m0, float m1, float m2, float m3, float m4, float m5, float m6, float m7,
		float m8, float m9, float m10, float m11, float m12, float m13, float m14, float m15);
	public static void glUniformMatrix3fv(int location, boolean transpose, FloatBuffer value) {
		checkMatrixTranspose(transpose);
		int rem = value.remaining();
		if (location < 0 || rem < 9) return;
		if (rem < 18) {
			int p = value.position();
			jsUniformMatrix3fv(gl, uniformLocation(location),
				value.get(p), value.get(p + 1), value.get(p + 2),
				value.get(p + 3), value.get(p + 4), value.get(p + 5),
				value.get(p + 6), value.get(p + 7), value.get(p + 8));
		} else {
			gl.uniformMatrix3fv(uniformLocation(location), false, matrixValues(value, 9));
		}
	}
	public static void glUniformMatrix3fv(int location, boolean transpose, float[] value) {
		checkMatrixTranspose(transpose);
		if (location < 0 || value.length < 9) return;
		if (value.length < 18) {
			jsUniformMatrix3fv(gl, uniformLocation(location),
				value[0], value[1], value[2],
				value[3], value[4], value[5],
				value[6], value[7], value[8]);
		} else {
			gl.uniformMatrix3fv(uniformLocation(location), false, matrixValues(value, 9));
		}
	}
	public static void glUniformMatrix4fv(int location, boolean transpose, FloatBuffer value) {
		checkMatrixTranspose(transpose);
		int rem = value.remaining();
		if (location < 0 || rem < 16) return;
		if (rem < 32) {
			int p = value.position();
			jsUniformMatrix4fv(gl, uniformLocation(location),
				value.get(p), value.get(p + 1), value.get(p + 2), value.get(p + 3),
				value.get(p + 4), value.get(p + 5), value.get(p + 6), value.get(p + 7),
				value.get(p + 8), value.get(p + 9), value.get(p + 10), value.get(p + 11),
				value.get(p + 12), value.get(p + 13), value.get(p + 14), value.get(p + 15));
		} else {
			gl.uniformMatrix4fv(uniformLocation(location), false, matrixValues(value, 16));
		}
	}
	public static void glUniformMatrix4fv(int location, boolean transpose, float[] value) {
		checkMatrixTranspose(transpose);
		if (location < 0 || value.length < 16) return;
		if (value.length < 32) {
			jsUniformMatrix4fv(gl, uniformLocation(location),
				value[0], value[1], value[2], value[3],
				value[4], value[5], value[6], value[7],
				value[8], value[9], value[10], value[11],
				value[12], value[13], value[14], value[15]);
		} else {
			gl.uniformMatrix4fv(uniformLocation(location), false, matrixValues(value, 16));
		}
	}
	public static void glUniform1i(int location, int v0) {
		if (location >= 0) {
			churnUniform1i++;
			gl.uniform1i(uniformLocationList.get(location >> 16).get(location & 0xFFFF), v0);
		}
	}
	public static int glGetUniformBlockIndex(int program, CharSequence name) {
		double index = gl.getUniformBlockIndex(programs.get(program), JSString.valueOf(name.toString()));
		return index > Integer.MAX_VALUE ? -1 : (int)index;
	}
	public static void glUniformBlockBinding(int program, int uniformBlockIndex, int uniformBlockBinding) {
		gl.uniformBlockBinding(programs.get(program), uniformBlockIndex, uniformBlockBinding);
		if (DEBUG_GL_ERRORS) probe("glUniformBlockBinding(" + uniformBlockIndex + ", " + uniformBlockBinding + ")");
	}
	public static String glGetActiveUniformBlockName(int program, int uniformBlockIndex) { return gl.getActiveUniformBlockName(programs.get(program), uniformBlockIndex).stringValue(); }

	private static final class Attrib {
		int size;
		int type;
		boolean normalized;
		int stride;
		long pointer;
		boolean integer;
		int buffer;
		int divisor;
		int appliedBase;
		boolean set;
	}

	private static int currentVertexArray;

	private static final int MAX_ATTRIBS = 16;
	private static final float[] attrib4fCache = new float[MAX_ATTRIBS * 4];
	private static int attrib4fValidMask;
	private static final int[] attribI4iCache = new int[MAX_ATTRIBS * 4];
	private static int attribI4iValidMask;
	private static Attrib[][] vertexArrayAttribs = new Attrib[64][];
	private static int[] appliedBaseVertex = new int[64];

	private static Attrib[] attribsFor(final int vertexArray, final boolean create) {
		if (vertexArray >= vertexArrayAttribs.length) {
			if (!create) {
				return null;
			}
			int grown = Math.max(vertexArray + 1, vertexArrayAttribs.length * 2);
			vertexArrayAttribs = java.util.Arrays.copyOf(vertexArrayAttribs, grown);
			appliedBaseVertex = java.util.Arrays.copyOf(appliedBaseVertex, grown);
		}
		Attrib[] a = vertexArrayAttribs[vertexArray];
		if (a == null && create) {
			a = new Attrib[MAX_ATTRIBS];
			vertexArrayAttribs[vertexArray] = a;
		}
		return a;
	}

	public static int glGenVertexArrays() {
		int vao = register(vertexArrays, freeVertexArrays, gl.createVertexArray());
		setElementBufferOf(vao, 0);
		return vao;
	}
	public static void glDeleteVertexArrays(int array) {
		if (array != 0) {
			WebGLVertexArrayObject obj = release(vertexArrays, freeVertexArrays, array);
			if (obj != null) {
				gl.deleteVertexArray(obj);
			}
			if (currentVertexArray == array) {
				currentVertexArray = 0;
				int eb0 = elementBufferOf(0);
				targetBoundBuffer[SLOT_ELEMENT_ARRAY_BUFFER] = eb0 < 0 ? 0 : eb0;
			}
			if (array < elementBufferByVao.length) {
				elementBufferByVao[array] = -1;
			}
			if (array < divisorByVao.length) {
				divisorByVao[array] = null;
			}
			if (array < vertexArrayAttribs.length) {
				vertexArrayAttribs[array] = null;
			}
			if (array < appliedBaseVertex.length) {
				appliedBaseVertex[array] = 0;
			}
		}
	}
	public static void glBindVertexArray(int array) {
		if (bindFilter && currentVertexArray == array) {
			churnBindSkipped++;
			return;
		}
		currentVertexArray = array;
		int eb = elementBufferOf(array);
		targetBoundBuffer[SLOT_ELEMENT_ARRAY_BUFFER] = eb < 0 ? 0 : eb;
		gl.bindVertexArray(array == 0 ? null : vertexArrays.get(array));
	}
	@JSBody(params = {"gl", "index", "x", "y", "z", "w"}, script = "gl.vertexAttribI4i(index, x, y, z, w);")
	private static native void jsVertexAttribI4i(WebGL2RenderingContext gl, int index, int x, int y, int z, int w);

	public static void glEnableVertexAttribArray(int index) { gl.enableVertexAttribArray(index); }
	public static void glVertexAttrib4f(int index, float x, float y, float z, float w) {
		if (index >= 0 && index < MAX_ATTRIBS) {
			int bit = 1 << index;
			int base = index << 2;
			if (bindFilter && (attrib4fValidMask & bit) != 0
					&& Float.floatToRawIntBits(attrib4fCache[base]) == Float.floatToRawIntBits(x)
					&& Float.floatToRawIntBits(attrib4fCache[base + 1]) == Float.floatToRawIntBits(y)
					&& Float.floatToRawIntBits(attrib4fCache[base + 2]) == Float.floatToRawIntBits(z)
					&& Float.floatToRawIntBits(attrib4fCache[base + 3]) == Float.floatToRawIntBits(w)) {
				churnBindSkipped++;
				return;
			}
			attrib4fValidMask |= bit;
			attribI4iValidMask &= ~bit;
			attrib4fCache[base] = x;
			attrib4fCache[base + 1] = y;
			attrib4fCache[base + 2] = z;
			attrib4fCache[base + 3] = w;
		}
		gl.vertexAttrib4f(index, x, y, z, w);
	}
	public static void glVertexAttribI4i(int index, int x, int y, int z, int w) {
		if (index >= 0 && index < MAX_ATTRIBS) {
			int bit = 1 << index;
			int base = index << 2;
			if (bindFilter && (attribI4iValidMask & bit) != 0
					&& attribI4iCache[base] == x && attribI4iCache[base + 1] == y
					&& attribI4iCache[base + 2] == z && attribI4iCache[base + 3] == w) {
				churnBindSkipped++;
				return;
			}
			attribI4iValidMask |= bit;
			attrib4fValidMask &= ~bit;
			attribI4iCache[base] = x;
			attribI4iCache[base + 1] = y;
			attribI4iCache[base + 2] = z;
			attribI4iCache[base + 3] = w;
		}
		jsVertexAttribI4i(gl, index, x, y, z, w);
	}
	public static void glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, long pointer) {
		if (recordAttrib(index, size, type, normalized, stride, pointer, false)) {
			return;
		}
		gl.vertexAttribPointer(index, size, type, normalized, stride, (int)pointer);
	}
	public static void glVertexAttribIPointer(int index, int size, int type, int stride, long pointer) {
		if (recordAttrib(index, size, type, false, stride, pointer, true)) {
			return;
		}
		gl.vertexAttribIPointer(index, size, type, stride, (int)pointer);
	}
	public static void glVertexAttribDivisor(int index, int divisor) {
		boolean redundant = false;
		if (index >= 0 && index < MAX_ATTRIBS) {
			int vao = currentVertexArray;
			if (vao >= divisorByVao.length) {
				divisorByVao = java.util.Arrays.copyOf(divisorByVao, Math.max(vao + 1, divisorByVao.length * 2));
			}
			int[] shadow = divisorByVao[vao];
			if (shadow == null) {
				shadow = filledArray(MAX_ATTRIBS);
				divisorByVao[vao] = shadow;
			}
			redundant = bindFilter && shadow[index] == divisor;
			shadow[index] = divisor;
		}
		Attrib[] attribs = attribsFor(currentVertexArray, false);
		Attrib a = attribs == null || index >= MAX_ATTRIBS ? null : attribs[index];
		if (a != null) {
			a.divisor = divisor;
		}
		if (redundant) {
			churnBindSkipped++;
			return;
		}
		gl.vertexAttribDivisor(index, divisor);
	}

	private static boolean recordAttrib(final int index, final int size, final int type, final boolean normalized,
			final int stride, final long pointer, final boolean integer) {
		if (index < 0 || index >= MAX_ATTRIBS) {
			throw new IllegalStateException("GlApi: attribute index " + index + " exceeds MAX_ATTRIBS " + MAX_ATTRIBS);
		}
		int boundArray = boundBuffer(34962);
		if (boundArray > 0) {
			markBufferUsedInVao(boundArray);
		}
		Attrib[] attribs = attribsFor(currentVertexArray, true);
		Attrib a = attribs[index];
		if (a == null) {
			a = new Attrib();
			attribs[index] = a;
			churnAttribMinted++;
		} else {
			int applied = currentVertexArray < appliedBaseVertex.length ? appliedBaseVertex[currentVertexArray] : 0;
			if (bindFilter && a.set && a.appliedBase == 0 && (a.divisor != 0 || applied == 0)
					&& a.size == size && a.type == type && a.normalized == normalized
					&& a.stride == stride && a.pointer == pointer && a.integer == integer
					&& a.buffer == boundArray) {
				churnBindSkipped++;
				return true;
			}
			churnAttribReused++;
			if (legacyChurn) {
				churnSink = new Attrib();
			}
		}
		a.size = size;
		a.type = type;
		a.normalized = normalized;
		a.stride = stride;
		a.pointer = pointer;
		a.integer = integer;
		a.buffer = boundArray;
		a.appliedBase = 0;
		a.set = true;
		appliedBaseVertex[currentVertexArray] = 0;
		return false;
	}

	private static void applyBaseVertex(final int baseVertex) {
		int applied = currentVertexArray < appliedBaseVertex.length ? appliedBaseVertex[currentVertexArray] : 0;
		if (applied == baseVertex) {
			return;
		}
		Attrib[] attribs = attribsFor(currentVertexArray, false);
		if (attribs == null) {
			throw new IllegalStateException("baseVertex " + baseVertex + " on vertex array " + currentVertexArray + " with no recorded attributes");
		}
		int restoreBuffer = boundBuffer(34962);
		churnBaseVertexApplied++;
		int arrayBinding = bindFilter ? restoreBuffer : -1;
		for (int index = 0; index < MAX_ATTRIBS; index++) {
			Attrib a = attribs[index];
			if (a == null || !a.set || a.divisor != 0) {
				continue;
			}
			if (a.stride == 0) {
				throw unsupported("baseVertex on a tightly packed attribute (stride 0)");
			}
			int offset = (int)(a.pointer + (long)baseVertex * a.stride);
			if (a.buffer != arrayBinding) {
				gl.bindBuffer(34962, a.buffer == 0 ? null : buffers.get(a.buffer));
				arrayBinding = bindFilter ? a.buffer : -1;
			} else {
				churnBindSkipped++;
			}
			if (a.integer) {
				gl.vertexAttribIPointer(index, a.size, a.type, a.stride, offset);
			} else {
				gl.vertexAttribPointer(index, a.size, a.type, a.normalized, a.stride, offset);
			}
			a.appliedBase = baseVertex;
		}
		if (arrayBinding != restoreBuffer) {
			gl.bindBuffer(34962, restoreBuffer == 0 ? null : buffers.get(restoreBuffer));
		}
		appliedBaseVertex[currentVertexArray] = baseVertex;
	}

	public static void glDrawArrays(int mode, int first, int count) { gl.drawArrays(mode, first, count); }
	public static void glDrawArraysInstanced(int mode, int first, int count, int primcount) { gl.drawArraysInstanced(mode, first, count, primcount); }
	public static void glDrawElements(int mode, int count, int type, long indices) { gl.drawElements(mode, count, type, (int)indices); }
	public static void glDrawElementsInstancedBaseVertex(int mode, int count, int type, long indices, int primcount, int basevertex) {
		applyBaseVertex(basevertex);
		if (primcount == 1) {
			gl.drawElements(mode, count, type, (int)indices);
		} else {
			gl.drawElementsInstanced(mode, count, type, (int)indices, primcount);
		}
		if (DEBUG_GL_ERRORS) probe("glDrawElementsInstanced(count=" + count + ", baseVertex=" + basevertex + ")");
	}
	public static void nglMultiDrawArrays(int mode, long first, long count, int drawcount) {
		for (int i = 0; i < drawcount; i++) {
			gl.drawArrays(
				mode,
				org.lwjgl.system.MemoryUtil.memGetInt(first + 4L * i),
				org.lwjgl.system.MemoryUtil.memGetInt(count + 4L * i)
			);
		}
	}
	public static void nglMultiDrawElementsBaseVertex(int mode, long count, int type, long indices, int drawcount, long basevertex) {
		if (drawcount <= 0) {
			return;
		}
		// The terrain batch: either the currently bound program natively reads the section table
		// (marked via markProgramSectionTableReady, e.g. a shader pack world program), or its twin
		// reads row i of the section table for draw i.
		byte state = currentProgram > 0 && currentProgram < twinState.length ? twinState[currentProgram] : TWIN_NONE;
		boolean selfReady = state == TWIN_SELF_READY && multiDrawAvailable;
		WebGLProgram twin = state == TWIN_READY && currentProgram < twinPrograms.size() ? twinPrograms.get(currentProgram) : null;
		if ((selfReady || twin != null) && drawcount > 0 && count < (1L << 40) && indices < (1L << 40) && basevertex < (1L << 40) && (count & 3L) == 0) {
			int base = org.lwjgl.system.MemoryUtil.memGetInt(basevertex);
			boolean sameBase = true;
			for (int i = 1; i < drawcount && sameBase; i++) {
				sameBase = org.lwjgl.system.MemoryUtil.memGetInt(basevertex + 4L * i) == base;
			}
			if (sameBase) {
				if (multiDrawOffsetsCapacity < drawcount) {
					if (multiDrawOffsets != 0L) {
						org.lwjgl.system.MemoryUtil.nmemFree(multiDrawOffsets);
					}
					multiDrawOffsetsCapacity = Math.max(1024, drawcount);
					multiDrawOffsets = org.lwjgl.system.MemoryUtil.nmemAlloc(4L * multiDrawOffsetsCapacity);
				}
				for (int i = 0; i < drawcount; i++) {
					org.lwjgl.system.MemoryUtil.memPutInt(multiDrawOffsets + 4L * i, (int)org.lwjgl.system.MemoryUtil.memGetLong(indices + 8L * i));
				}
				applyBaseVertex(base);
				if (selfReady) {
					jsMultiDrawElements(gl, mode, (int)count, type, (int)multiDrawOffsets, drawcount);
				} else {
					gl.useProgram(twin);
					jsMultiDrawElements(gl, mode, (int)count, type, (int)multiDrawOffsets, drawcount);
					gl.useProgram(programs.get(currentProgram));
				}
				return;
			}
		}
		for (int i = 0; i < drawcount; i++) {
			applyBaseVertex(org.lwjgl.system.MemoryUtil.memGetInt(basevertex + 4L * i));
			gl.drawElements(
				mode,
				org.lwjgl.system.MemoryUtil.memGetInt(count + 4L * i),
				type,
				(int) org.lwjgl.system.MemoryUtil.memGetLong(indices + 8L * i)
			);
		}
	}

	/**
	 * Direct zero-base terrain multi-draw: takes 32-bit counts and 32-bit index byte offsets already
	 * packed in shared WASM linear memory and passes the cached Int32Array view directly to
	 * {@code multiDrawElementsWEBGL}, skipping per-call baseVertex verification and 64-bit pointer narrowing.
	 */
	public static void multiDrawTerrainZeroBase(
		final int mode, final int type, final long countsAddress, final long indexByteOffsetsAddress, final int drawCount
	) {
		if (drawCount <= 0) {
			return;
		}
		byte state = currentProgram > 0 && currentProgram < twinState.length ? twinState[currentProgram] : TWIN_NONE;
		boolean selfReady = state == TWIN_SELF_READY && multiDrawAvailable;
		WebGLProgram twin = state == TWIN_READY && currentProgram < twinPrograms.size() ? twinPrograms.get(currentProgram) : null;
		applyBaseVertex(0);
		if ((selfReady || twin != null)
			&& countsAddress < (1L << 40) && indexByteOffsetsAddress < (1L << 40)
			&& (countsAddress & 3L) == 0L && (indexByteOffsetsAddress & 3L) == 0L) {
			if (selfReady) {
				jsMultiDrawElements(gl, mode, (int)countsAddress, type, (int)indexByteOffsetsAddress, drawCount);
			} else {
				gl.useProgram(twin);
				jsMultiDrawElements(gl, mode, (int)countsAddress, type, (int)indexByteOffsetsAddress, drawCount);
				gl.useProgram(programs.get(currentProgram));
			}
			return;
		}
		for (int i = 0; i < drawCount; i++) {
			gl.drawElements(
				mode,
				org.lwjgl.system.MemoryUtil.memGetInt(countsAddress + 4L * i),
				type,
				org.lwjgl.system.MemoryUtil.memGetInt(indexByteOffsetsAddress + 4L * i)
			);
		}
	}
	public static void glDrawArraysIndirect(int mode, long indirect) { throw unsupported("indirect draw"); }
	public static void glDrawElementsIndirect(int mode, int type, long indirect) { throw unsupported("indirect draw"); }
	public static void glMultiDrawArraysIndirect(int mode, long indirect, int drawcount, int stride) { throw unsupported("indirect draw"); }
	public static void glMultiDrawElementsIndirect(int mode, int type, long indirect, int drawcount, int stride) { throw unsupported("indirect draw"); }
	public static void glDrawArraysInstancedBaseInstance(int mode, int first, int count, int primcount, int baseinstance) { throw unsupported("base instance"); }
	public static void glDrawElementsInstancedBaseVertexBaseInstance(int mode, int count, int type, long indices, int primcount, int basevertex, int baseinstance) { throw unsupported("base instance"); }
	public static void glBindVertexBuffer(int bindingindex, int buffer, long offset, int stride) { throw unsupported("vertex attrib binding"); }
	public static void glVertexAttribBinding(int attribindex, int bindingindex) { throw unsupported("vertex attrib binding"); }
	public static void glVertexAttribFormat(int attribindex, int size, int type, boolean normalized, int relativeoffset) { throw unsupported("vertex attrib binding"); }
	public static void glVertexAttribIFormat(int attribindex, int size, int type, int relativeoffset) { throw unsupported("vertex attrib binding"); }
	public static void glVertexBindingDivisor(int bindingindex, int divisor) { throw unsupported("vertex attrib binding"); }
	public static void glClipControl(int origin, int depth) { throw unsupported("clip control"); }

	public static long glFenceSync(int condition, int flags) {
		return register(syncs, freeSyncs, gl.fenceSync(condition, flags));
	}
	public static int glClientWaitSync(long sync, int flags, long timeout) {
		int id = (int) sync;
		WebGLSync s = (id > 0 && id < syncs.size()) ? syncs.get(id) : null;
		int result = gl.clientWaitSync(s, flags, 0);
		if (result == 37147 && timeout != 0L) {
			return 37148;
		}
		return result;
	}
	public static void glDeleteSync(long sync) {
		WebGLSync s = release(syncs, freeSyncs, (int) sync);
		if (s != null) {
			gl.deleteSync(s);
		}
	}

	@JSBody(params = {"gl"}, script = "var s = gl.fenceSync(0x9117, 0); if (s) { gl.flush(); } return s || null;")
	private static native JSObject jsCreateFence(WebGL2RenderingContext gl);

	@JSBody(params = {"gl", "sync"}, script = "var r = gl.clientWaitSync(sync, 0, 0); return r === 0x911A || r === 0x911C || r === 0x911D || r !== 0x911B;")
	private static native boolean jsPollFence(WebGL2RenderingContext gl, JSObject sync);

	@JSBody(params = {"gl", "sync"}, script = "gl.deleteSync(sync);")
	private static native void jsDeleteFence(WebGL2RenderingContext gl, JSObject sync);

	/**
	 * Inserts a WebGL2 GPU fence ({@code SYNC_GPU_COMMANDS_COMPLETE}) and flushes the command
	 * buffer so ANGLE starts queued work immediately. Returns 0 if unavailable.
	 */
	public static int glCreateFence() {
		if (gl == null) {
			return 0;
		}
		JSObject sync = jsCreateFence(gl);
		return sync == null ? 0 : register(fences, freeFences, sync);
	}

	/**
	 * Non-blocking poll ({@code timeout = 0}): returns true once signaled ({@code ALREADY_SIGNALED}
	 * / {@code CONDITION_SATISFIED}), failed ({@code WAIT_FAILED}), or null/invalid; returns false
	 * while still pending ({@code TIMEOUT_EXPIRED}).
	 */
	public static boolean glPollFence(final int fence) {
		if (gl == null || fence <= 0 || fence >= fences.size()) {
			return true;
		}
		JSObject sync = fences.get(fence);
		if (sync == null) {
			return true;
		}
		return jsPollFence(gl, sync);
	}

	/** Deletes a fence created by {@link #glCreateFence()} and releases its table slot. */
	public static void glDeleteFence(final int fence) {
		JSObject sync = release(fences, freeFences, fence);
		if (sync != null && gl != null) {
			jsDeleteFence(gl, sync);
		}
	}
	public static int glGenQueries() { return register(queries, freeQueries, gl.createQuery()); }
	public static void glGenQueries(int[] out) {
		for (int i = 0; i < out.length; i++) {
			out[i] = glGenQueries();
		}
	}
	public static void glDeleteQueries(int query) {
		if (query != 0) {
			WebGLQueryObject obj = release(queries, freeQueries, query);
			if (obj != null) {
				gl.deleteQuery(obj);
			}
		}
	}
	public static void glDeleteQueries(int[] qs) {
		for (int q : qs) {
			glDeleteQueries(q);
		}
	}
	public static void glQueryCounter(int query, int target) {
	}
	public static int glGetQueryObjecti(int query, int pname) { return 1; }
	public static long glGetQueryObjectui64(int query, int pname) { return 0L; }

	public static void glObjectLabel(int identifier, int name, CharSequence label) { }
	public static void glPushDebugGroup(int source, int id, CharSequence message) { }
	public static void glPopDebugGroup() { }
	public static void glLabelObjectEXT(int type, int object, CharSequence label) { }

	@JSBody(params = "value", script = "return +value;")
	private static native double jsNumber(JSObject value);
	@JSBody(params = "value", script = "return typeof value === 'number' || typeof value === 'boolean' ? 1 : Array.isArray(value) || ArrayBuffer.isView(value) ? value.length : -1;")
	private static native int parameterLength(JSObject value);
	@JSBody(params = {"value", "index"}, script = "return +(typeof value === 'number' || typeof value === 'boolean' ? value : value[index]);")
	private static native double parameterNumber(JSObject value, int index);
}
