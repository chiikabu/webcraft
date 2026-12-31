// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.renderpearl.frontend.shaders;

import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.backend.browser.RenderPearlGlslEs;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.web.WebPackResources;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * Runtime preprocessor, reflector, and WebGL2 / WebGPU emitter for mod-provided
 * RenderPearl GLSL shaders that are not present in the pre-baked vanilla bundle.
 */
public final class RuntimeModShader {
	private static final int SPV_DECORATION_FLAT = 14;
	private static final int MAX_INCLUDE_DEPTH = 16;

	private static long nextIncludeId = 1L;
	private static final Map<Long, String> INCLUDE_REGISTRY = new HashMap<>();

	private static final Pattern INCLUDE_LINE = Pattern.compile("^[ \\t]*#[ \\t]*(?:include|moj_import)[ \\t]*(?:<([^>]+)>|\"([^\"]+)\")[ \\t]*$");
	private static final Pattern DEFINE_OBJ_LINE = Pattern.compile("^[ \\t]*#[ \\t]*define[ \\t]+([A-Za-z_]\\w*)(?:[ \\t]+(.*))?$");
	private static final Pattern DEFINE_FN_LINE = Pattern.compile("^[ \\t]*#[ \\t]*define[ \\t]+([A-Za-z_]\\w*)\\([^)]*\\).*$");
	private static final Pattern UNDEF_LINE = Pattern.compile("^[ \\t]*#[ \\t]*undef[ \\t]+([A-Za-z_]\\w*)\\b.*$");
	private static final Pattern IFDEF_LINE = Pattern.compile("^[ \\t]*#[ \\t]*(ifdef|ifndef)[ \\t]+([A-Za-z_]\\w*)\\b[ \\t]*$");
	private static final Pattern IF_LINE = Pattern.compile("^[ \\t]*#[ \\t]*if\\b(.*)$");
	private static final Pattern ELIF_LINE = Pattern.compile("^[ \\t]*#[ \\t]*elif\\b(.*)$");
	private static final Pattern ELSE_LINE = Pattern.compile("^[ \\t]*#[ \\t]*else\\b[ \\t]*$");
	private static final Pattern ENDIF_LINE = Pattern.compile("^[ \\t]*#[ \\t]*endif\\b[ \\t]*$");
	private static final Pattern ERROR_LINE = Pattern.compile("^[ \\t]*#[ \\t]*error\\b(.*)$");
	private static final Pattern VERSION_LINE = Pattern.compile("^[ \\t]*#[ \\t]*version\\b.*$");
	private static final Pattern EXTENSION_LINE = Pattern.compile("^[ \\t]*#[ \\t]*extension\\b.*$");

	private static final Pattern UBO_BLOCK = Pattern.compile(
		"(layout\\s*\\([^)]*\\)\\s*uniform\\s+(\\w+)\\s*\\{)([\\s\\S]*?)(\\})"
	);
	private static final Pattern UBO_BLOCK_DECL = Pattern.compile(
		"(layout\\s*\\([^)]*\\)\\s*uniform\\s+(\\w+)\\s*\\{)([\\s\\S]*?)(\\})(?:\\s*(\\w+))?\\s*;"
	);
	private static final Pattern SAMPLER_DECL = Pattern.compile(
		"^[ \\t]*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+(?:(?:highp|mediump|lowp)\\s+)?([iu]?sampler(?:2DArray|2DShadow|2DRect|2D|3D|Cube|Buffer))\\s+(\\w+)\\s*;\\s*$"
	);
	private static final Pattern IO_DECL = Pattern.compile(
		"^[ \\t]*(?:layout\\s*\\(([^)]*)\\)\\s*)?((?:(?:flat|smooth|noperspective|centroid|sample|highp|mediump|lowp)\\s+)*)(in|out)\\s+(\\w+)\\s+(\\w+)(?:\\s*\\[(\\d+)\\])?\\s*;\\s*$"
	);
	private static final Pattern ARRAY_MACRO = Pattern.compile("\\[\\s*([A-Za-z_]\\w*)\\s*\\]");
	private static final Pattern LOCATION_ATTR = Pattern.compile("\\blocation\\s*=\\s*(\\d+)");
	private static final Pattern MAIN_DECL = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)");
	private static final Pattern POINT_SIZE_LINE = Pattern.compile("(?m)^[ \\t]*gl_PointSize\\s*=.*;\\s*$");
	private static final Pattern HELPER_SAMPLER_FN = Pattern.compile("\\b\\w+\\s+(\\w+)\\s*\\(\\s*[iu]?sampler\\w+\\s+\\w+");
	private static final Pattern HELPER_SAMPLER_PARAM = Pattern.compile("\\b([iu]?sampler(?:2DArray|2DShadow|2D|Cube))\\s+(\\w+)(?=\\s*[,\\)])");

	private static final String[] TEXTURE_OPS = {
		"textureLodOffset", "textureProjOffset", "textureOffset",
		"textureLod", "textureProj", "textureSize", "textureGrad", "texelFetch", "texture"
	};

	private final String name;
	private final ShaderType type;
	private final String definesBlock;
	private final String preprocessedBody;
	private final List<VarSlot> inputs;
	private final List<VarSlot> outputs;
	private final List<DescSlot> descriptors;
	private final SpvModule.Reflection reflection;

	private RuntimeModShader(
		final String name,
		final ShaderType type,
		final String definesBlock,
		final String preprocessedBody,
		final List<VarSlot> inputs,
		final List<VarSlot> outputs,
		final List<DescSlot> descriptors
	) {
		this.name = name;
		this.type = type;
		this.definesBlock = definesBlock;
		this.preprocessedBody = preprocessedBody;
		this.inputs = inputs;
		this.outputs = outputs;
		this.descriptors = descriptors;
		this.reflection = buildReflection(inputs, outputs, descriptors);
	}

	public static synchronized long registerInclude(final @Nullable String source) {
		if (source == null) {
			return 0L;
		}
		long id = nextIncludeId++;
		if (id == 0L) {
			id = nextIncludeId++;
		}
		INCLUDE_REGISTRY.put(id, source);
		return id;
	}

	public static synchronized void releaseInclude(final long ptr) {
		if (ptr != 0L) {
			INCLUDE_REGISTRY.remove(ptr);
		}
	}

	public static synchronized @Nullable String lookupInclude(final long ptr) {
		return ptr == 0L ? null : INCLUDE_REGISTRY.get(ptr);
	}

	public static final int RUNTIME_HANDLE_MAGIC = 0x4D435254;
	private static long nextRuntimeId = 1L;
	private static final Map<Long, RuntimeModShader> RUNTIME_REGISTRY = new HashMap<>();

	public static synchronized ByteBuffer compileToHandle(
		final String name,
		final String rawSource,
		final ShaderType type,
		final ShaderDefines shaderDefines,
		final @Nullable ShaderSource shaderSource,
		final String bakeKey
	) throws ShaderCompileException {
		RuntimeModShader runtime = compileInternal(name, rawSource, type, shaderDefines, shaderSource, bakeKey);
		long id = nextRuntimeId++;
		if (id == 0L) {
			id = nextRuntimeId++;
		}
		RUNTIME_REGISTRY.put(id, runtime);
		ByteBuffer handle = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
		handle.putInt(RUNTIME_HANDLE_MAGIC);
		handle.putLong(id);
		handle.flip();
		return handle;
	}

	public static boolean isRuntimeHandle(final @Nullable ByteBuffer buf) {
		if (buf == null || buf.remaining() != 12) {
			return false;
		}
		int p = buf.position();
		int magic = (buf.get(p) & 0xFF)
			| ((buf.get(p + 1) & 0xFF) << 8)
			| ((buf.get(p + 2) & 0xFF) << 16)
			| ((buf.get(p + 3) & 0xFF) << 24);
		return magic == RUNTIME_HANDLE_MAGIC;
	}

	public static synchronized @Nullable RuntimeModShader takeRuntimeHandle(final ByteBuffer buf) {
		if (!isRuntimeHandle(buf)) {
			return null;
		}
		int p = buf.position() + 4;
		long lo = (buf.get(p) & 0xFFL)
			| ((buf.get(p + 1) & 0xFFL) << 8)
			| ((buf.get(p + 2) & 0xFFL) << 16)
			| ((buf.get(p + 3) & 0xFFL) << 24);
		long hi = (buf.get(p + 4) & 0xFFL)
			| ((buf.get(p + 5) & 0xFFL) << 8)
			| ((buf.get(p + 6) & 0xFFL) << 16)
			| ((buf.get(p + 7) & 0xFFL) << 24);
		long id = lo | (hi << 32);
		return RUNTIME_REGISTRY.remove(id);
	}

	public static SPIRVModule compile(
		final String name,
		final String rawSource,
		final ShaderType type,
		final ShaderDefines shaderDefines,
		final @Nullable ShaderSource shaderSource,
		final String bakeKey
	) throws ShaderCompileException {
		RuntimeModShader runtime = compileInternal(name, rawSource, type, shaderDefines, shaderSource, bakeKey);
		return new SPIRVModule(runtime, type);
	}

	private static RuntimeModShader compileInternal(
		final String name,
		final String rawSource,
		final ShaderType type,
		final @Nullable ShaderDefines shaderDefines,
		final @Nullable ShaderSource shaderSource,
		final String bakeKey
	) throws ShaderCompileException {
		if (rawSource == null || rawSource.isBlank()) {
			throw new ShaderCompileException("Couldn't parse GLSL: no baked SPIR-V for " + bakeKey);
		}
		String namespace = "minecraft";
		int colon = name.indexOf(':');
		if (colon > 0) {
			namespace = name.substring(0, colon);
		}
		String definesBlock = buildDefinesBlock(shaderDefines);
		Map<String, String> macros = collectInitialMacros(shaderDefines);
		Set<String> activeIncluded = new HashSet<>();
		Set<String> activeStack = new HashSet<>();
		List<String> chain = new ArrayList<>();
		chain.add(name);

		String cleaned = preprocessUnified(
			rawSource, namespace, shaderSource, macros, activeIncluded, activeStack, chain, 0, bakeKey
		);
		cleaned = stripUboInnerUniforms(cleaned);
		cleaned = normalizeTopLevelDeclarations(cleaned);
		if (!MAIN_DECL.matcher(cleaned).find()) {
			throw new ShaderCompileException("Couldn't parse GLSL: no baked SPIR-V for " + bakeKey);
		}

		List<VarSlot> inputs = new ArrayList<>();
		List<VarSlot> outputs = new ArrayList<>();
		List<DescSlot> descriptors = new ArrayList<>();
		parseDeclarations(cleaned, inputs, outputs, descriptors, name);

		return new RuntimeModShader(name, type, definesBlock, cleaned, inputs, outputs, descriptors);
	}

	/**
	 * Links implicit-location varyings by name when both stages are runtime shaders,
	 * preventing silent channel swaps when VS outputs and FS inputs are declared in different orders.
	 */
	public static void linkStageVaryings(final List<SpvModule> shaders) throws ShaderCompileException {
		RuntimeModShader vs = null;
		RuntimeModShader fs = null;
		for (SpvModule sh : shaders) {
			if (sh instanceof SPIRVModule sm && sm.runtimeShader != null) {
				if (sm.type() == ShaderType.VERTEX) {
					vs = sm.runtimeShader;
				} else if (sm.type() == ShaderType.FRAGMENT) {
					fs = sm.runtimeShader;
				}
			}
		}
		if (vs == null || fs == null) {
			return;
		}
		boolean anyImplicit = false;
		for (VarSlot v : vs.outputs) {
			if (!v.explicitLocation) {
				anyImplicit = true;
				break;
			}
		}
		if (!anyImplicit) {
			for (VarSlot v : fs.inputs) {
				if (!v.explicitLocation) {
					anyImplicit = true;
					break;
				}
			}
		}
		if (!anyImplicit) {
			return;
		}

		Map<String, VarSlot> vsOutByName = new HashMap<>();
		for (VarSlot out : vs.outputs) {
			vsOutByName.put(out.name, out);
		}
		Set<Integer> fsUsed = new HashSet<>();
		for (VarSlot in : fs.inputs) {
			if (in.explicitLocation) {
				reserveSpan(fsUsed, in.location, in.locationSpan, fs.name, in.name);
			}
		}
		for (VarSlot in : fs.inputs) {
			if (in.explicitLocation) {
				continue;
			}
			VarSlot matched = vsOutByName.get(in.name);
			if (matched == null) {
				throw new ShaderCompileException(
					"Implicit fragment varying '" + in.name + "' in " + fs.name + " has no matching vertex output in " + vs.name
				);
			}
			if (matched.type.baseType() != in.type.baseType()
					|| matched.type.vectorSize() != in.type.vectorSize()
					|| matched.locationSpan != in.locationSpan
					|| matched.flat != in.flat) {
				throw new ShaderCompileException(
					"Implicit varying '" + in.name + "' type/qualifier mismatch between " + vs.name + " and " + fs.name
				);
			}
			in.location = matched.location;
			reserveSpan(fsUsed, in.location, in.locationSpan, fs.name, in.name);
		}
	}

	/**
	 * Dynamically emits WebGL ES 3.00 for a vanilla baked stage whose descriptor set/binding state
	 * was shifted by a paired runtime mod stage in a mixed pipeline (absent from baked263.bin).
	 */
	public static @Nullable String emitFallbackWebGlEs(final SPIRVModule sm, final String shaderName) throws ShaderCompileException {
		if (sm.fallbackSource == null || sm.fallbackSource.isBlank()) {
			return null;
		}
		String key = sm.bakeKey != null ? sm.bakeKey : shaderName;
		RuntimeModShader runtime = compileInternal(
			sm.fallbackName != null ? sm.fallbackName : shaderName,
			sm.fallbackSource,
			sm.type(),
			sm.fallbackDefines,
			null,
			key
		);
		SpvModule.Reflection refl = sm.reflect();
		Map<String, SpvModule.Reflection.Descriptor> descByName = new HashMap<>();
		for (SpvModule.Reflection.Descriptor d : refl.descriptors()) {
			descByName.put(d.name(), d);
		}
		for (DescSlot slot : runtime.descriptors) {
			SpvModule.Reflection.Descriptor orig = descByName.get(slot.name);
			if (orig != null) {
				slot.set = orig.descriptorSetIndex();
				slot.binding = orig.binding();
			}
		}
		Map<String, SpvModule.Reflection.InterfaceVariable> inByName = new HashMap<>();
		for (SpvModule.Reflection.InterfaceVariable v : refl.inputs()) {
			inByName.put(v.name(), v);
		}
		for (VarSlot slot : runtime.inputs) {
			SpvModule.Reflection.InterfaceVariable orig = inByName.get(slot.name);
			if (orig != null) {
				slot.location = orig.location();
			}
		}
		Map<String, SpvModule.Reflection.InterfaceVariable> outByName = new HashMap<>();
		for (SpvModule.Reflection.InterfaceVariable v : refl.outputs()) {
			outByName.put(v.name(), v);
		}
		for (VarSlot slot : runtime.outputs) {
			SpvModule.Reflection.InterfaceVariable orig = outByName.get(slot.name);
			if (orig != null) {
				slot.location = orig.location();
			}
		}
		return runtime.emitWebGlEs();
	}

	public String name() {
		return this.name;
	}

	public ShaderType type() {
		return this.type;
	}

	public SpvModule.Reflection reflection() {
		return this.reflection;
	}

	public Map<String, Integer> vertexInputLocations() {
		Map<String, Integer> map = new LinkedHashMap<>();
		for (VarSlot v : this.inputs) {
			map.put(v.name, v.location);
		}
		return map;
	}

	/**
	 * Emits WebGL2-compatible GLSL ES 3.00 using the exact set/binding numbers
	 * assigned by RenderPearl's PipelineBuilder onto our reflected descriptors.
	 */
	public String emitWebGlEs() {
		// Do this before qualifying UBO fields. GlslEs can no longer recognize
		// ChunkPosition or TextureSize after they acquire an instance prefix.
		String body = replaceIdentifier(this.preprocessedBody, "gl_VertexIndex", "gl_VertexID");
		body = replaceIdentifier(body, "gl_InstanceIndex", "gl_InstanceID");
		body = body.replaceAll("\\(\\s*ChunkPosition\\s*-\\s*CameraBlockPos\\s*\\)", "vec3(ChunkPosition - CameraBlockPos)")
			.replaceAll("/\\s*TextureSize\\b", "/ vec2(TextureSize)");
		if (body.contains("OIT_NUMBER_OF_DEPTH_BINS")) {
			body = explicitOitFloats(unrollOitWrites(body));
		}

		// 1. Rewrite uniform block names to _uniform_SS_BB so GlProgram.setupBindGroupLayouts binds them.
		Map<String, String> uboRename = new HashMap<>();
		Map<String, String> samplerRename = new HashMap<>();
		for (DescSlot d : this.descriptors) {
			String mapped = String.format(Locale.ROOT, "_uniform_%02d_%02d", d.set, d.binding);
			if (d.resourceType == 1) {
				uboRename.put(d.name, mapped);
			} else {
				samplerRename.put(d.name, mapped);
			}
		}

		if (!uboRename.isEmpty()) {
			Matcher m = UBO_BLOCK_DECL.matcher(body);
			List<String> segments = new ArrayList<>();
			Map<String, String> uboInstRenames = new LinkedHashMap<>();
			Map<String, String> uboMemberRenames = new LinkedHashMap<>();
			int last = 0;
			while (m.find()) {
				segments.add(body.substring(last, m.start()));
				String blockName = m.group(2);
				String replacementName = uboRename.get(blockName);
				if (replacementName != null) {
					String inner = m.group(3);
					String origInst = m.group(5);
					String instName = replacementName.replace("_uniform_", "_uniform_instance_");
					segments.add("layout(std140) uniform " + replacementName + " {" + inner + "} " + instName + ";");
					if (origInst != null && !origInst.isEmpty()) {
						uboInstRenames.put(origInst, instName);
					} else {
						for (String field : extractUboFieldNames(inner)) {
							uboMemberRenames.put(field, instName + "." + field);
						}
					}
				} else {
					segments.add(m.group(0));
				}
				last = m.end();
			}
			segments.add(body.substring(last));
			StringBuilder rebuiltUbo = new StringBuilder(body.length() + 128);
			for (int i = 0; i < segments.size(); i++) {
				String seg = segments.get(i);
				if ((i & 1) == 0) {
					for (Map.Entry<String, String> e : uboInstRenames.entrySet()) {
						seg = replaceIdentifier(seg, e.getKey(), e.getValue());
					}
					for (Map.Entry<String, String> e : uboMemberRenames.entrySet()) {
						seg = replaceIdentifier(seg, e.getKey(), e.getValue());
					}
				}
				rebuiltUbo.append(seg);
			}
			body = rebuiltUbo.toString();
		}

		// 2. Rewrite sampler declarations & whole-word usages to _uniform_SS_BB.
		if (!samplerRename.isEmpty()) {
			for (Map.Entry<String, String> e : samplerRename.entrySet()) {
				body = replaceIdentifier(body, e.getKey(), e.getValue());
			}
		}

		// 3. Adjust in/out qualifiers for GLSL ES 3.00:
		//    - Vertex 'in' & Fragment 'out' keep explicit layout(location = N).
		//    - Vertex 'out' & Fragment 'in' strip layout(location = N) (illegal in ES 3.00)
		//      and canonicalize to SPIRV-Cross's _interface_variable_NN convention so pure-mod
		//      and mixed vanilla+mod pipelines always link.
		Map<String, VarSlot> inByName = new HashMap<>();
		for (VarSlot v : this.inputs) {
			inByName.put(v.name, v);
		}
		Map<String, VarSlot> outByName = new HashMap<>();
		for (VarSlot v : this.outputs) {
			outByName.put(v.name, v);
		}
		Map<String, String> varyingRenames = new LinkedHashMap<>();
		String[] lines = body.split("\n", -1);
		StringBuilder rebuilt = new StringBuilder(body.length() + 128);
		int braceDepth = 0;
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			String outLine = line;
			if (braceDepth == 0) {
				Matcher io = IO_DECL.matcher(line);
				if (io.matches()) {
					String quals = io.group(2) == null ? "" : io.group(2).trim();
					String dir = io.group(3);
					String glslType = io.group(4);
					String varName = io.group(5);
					String arrLen = io.group(6);
					String arrSuffix = arrLen != null ? "[" + arrLen + "]" : "";
					String qualPrefix = quals.isEmpty() ? "" : quals + " ";
					boolean isVertex = this.type == ShaderType.VERTEX;
					boolean keepLocation = (isVertex && "in".equals(dir)) || (!isVertex && "out".equals(dir));
					VarSlot slot = "in".equals(dir) ? inByName.get(varName) : outByName.get(varName);
					int loc = slot != null ? slot.location : 0;
					if (keepLocation) {
						outLine = "layout(location = " + loc + ") " + qualPrefix + dir + " " + glslType + " " + varName + arrSuffix + ";";
					} else {
						String canonical = String.format(Locale.ROOT, "_interface_variable_%02d", loc);
						if (!varName.equals(canonical)) {
							varyingRenames.put(varName, canonical);
						}
						outLine = qualPrefix + dir + " " + glslType + " " + canonical + arrSuffix + ";";
					}
				}
			}
			rebuilt.append(outLine);
			if (i + 1 < lines.length) {
				rebuilt.append('\n');
			}
			braceDepth = updateBraceDepth(braceDepth, line);
		}
		body = rebuilt.toString();
		for (Map.Entry<String, String> e : varyingRenames.entrySet()) {
			body = replaceIdentifier(body, e.getKey(), e.getValue());
		}

		String full = "#version 330\n" + this.definesBlock + body;
		return RenderPearlGlslEs.translate(full, this.type == ShaderType.FRAGMENT);
	}

	// ES requires constant indices for fragment output arrays. Each OIT
	// attachment receives four consecutive coefficients (4, 8 or 16 total).
	private static final Pattern OIT_WRITE_LOOP = Pattern.compile(
		"for\\s*\\(int attachmentIndex = 0; attachmentIndex < OIT_COEFF_ATTACHMENT_COUNT; attachmentIndex\\+\\+\\)\\s*\\{"
			+ "\\s*for\\s*\\(int i = 0; i < 4; i\\+\\+\\)\\s*\\{\\s*coeff\\[attachmentIndex\\]\\[i\\]\\s*=\\s*"
			+ "coefficients\\[attachmentIndex \\* 4 \\+ i\\];\\s*\\}\\s*\\}"
	);

	private static String unrollOitWrites(String source) {
		Matcher loop = OIT_WRITE_LOOP.matcher(source);
		if (!loop.find()) return source;
		StringBuilder writes = new StringBuilder();
		for (int i = 0; i < 4; i++) {
			writes.append("\n#if OIT_COEFF_ATTACHMENT_COUNT > ").append(i).append("\ncoeff[").append(i).append("] = vec4(");
			for (int c = 0; c < 4; c++) {
				if (c > 0) writes.append(", ");
				writes.append("coefficients[").append(4 * i + c).append("]");
			}
			writes.append(");\n#endif\n");
		}
		return loop.replaceFirst(writes.toString());
	}

	// Desktop GLSL promotes integers in the 26.3 wavelet functions. ES 3.00
	// requires matching overloads. Keep bin, shift and array indices integral.
	private static String explicitOitFloats(String body) {
		return body.replace("0.0001)), 0, 4.0", "0.0001)), 0.0, 4.0")
			.replace("averageAbsorbance == 0)", "averageAbsorbance == 0.0)")
			.replace("? averageAbsorbance : 0;", "? averageAbsorbance : 0.0;")
			.replace("coefficients[i] = 0;", "coefficients[i] = 0.0;")
			.replace("(1 - depth)", "(1.0 - depth)")
			.replace("originalDepth * (OIT_NUMBER_OF_DEPTH_BINS - 1)", "originalDepth * float(OIT_NUMBER_OF_DEPTH_BINS - 1)")
			.replace("/ OIT_NUMBER_OF_DEPTH_BINS;", "/ float(OIT_NUMBER_OF_DEPTH_BINS);")
			.replace("depthMeasuredInBins >= OIT_NUMBER_OF_DEPTH_BINS", "depthMeasuredInBins >= float(OIT_NUMBER_OF_DEPTH_BINS)")
			.replace("exp2(-power)", "exp2(-float(power))")
			.replace("exp2(power *", "exp2(float(power) *")
			.replaceAll("\\b(isRightHalf[AB]?|waveletSign[AB]?)\\s*\\*\\s*(waveletWidth|depthOffsetRelativeToWavelet)", "float($1) * $2")
			.replaceAll("\\*\\s*(waveletSign[AB]);", "* float($1);");
	}

	// Resolve object aliases at the point of use before splitting the combined
	// sampler. Otherwise the driver expands an alias to a name that no longer exists.
	private static String expandSamplerAliases(String source, Map<String, String> types) {
		Map<String, String> aliases = new LinkedHashMap<>();
		StringBuilder out = new StringBuilder(source.length());
		for (String line : source.split("\n", -1)) {
			if (line.trim().startsWith("#")) {
				Matcher def = DEFINE_OBJ_LINE.matcher(line);
				Matcher undef = UNDEF_LINE.matcher(line);
				if (def.matches() && def.group(2) != null) {
					String value = def.group(2).trim();
					if (types.containsKey(value)) aliases.put(def.group(1), value);
				} else if (undef.matches()) {
					aliases.remove(undef.group(1));
				}
			} else {
				for (Map.Entry<String, String> e : aliases.entrySet()) {
					line = replaceIdentifier(line, e.getKey(), e.getValue());
				}
			}
			out.append(line).append('\n');
		}
		return out.toString();
	}

	// Naga assigns a function handle at its prototype and rejects calls to
	// later handles. Postpone callers (and their callers) until the definition
	// is available. Keep globals and unrelated functions in source order.
	private static final Pattern FUNCTION_HEADER = Pattern.compile(
		"(?m)^[ \\t]*(?!return\\b)\\w+[ \\t]+(\\w+)\\s*\\(([^(){};]*)\\)\\s*([;{])"
	);
	private static final Pattern FUNCTION_CALL = Pattern.compile("\\b(\\w+)\\s*\\(");

	private static String orderForwardCalls(String source) {
		Matcher header = FUNCTION_HEADER.matcher(source);
		Set<String> pending = new HashSet<>();
		StringBuilder delayed = new StringBuilder();
		StringBuilder out = new StringBuilder(source.length());
		int start = 0;
		while (header.find(start)) {
			String name = header.group(1);
			out.append(source, start, header.start());
			start = header.end();
			if (";".equals(header.group(3))) {
				// Only remove a prototype when its matching definition exists.
				String signature = source.substring(header.start(), start - 1).trim();
				if (source.indexOf(signature + " {", start) < 0 && source.indexOf(signature + "{", start) < 0) {
					out.append(source, header.start(), start);
				} else {
					pending.add(name);
				}
				continue;
			}
			int depth = 1;
			while (start < source.length() && depth > 0) {
				char ch = source.charAt(start++);
				if (ch == '{') depth++;
				if (ch == '}') depth--;
			}
			if (depth != 0) return source;
			boolean defer = false;
			if (!pending.isEmpty()) {
				Matcher call = FUNCTION_CALL.matcher(source.substring(header.end(), start));
				while (call.find()) {
					if (pending.contains(call.group(1))) {
						defer = true;
						break;
					}
				}
			}
			if (defer) {
				pending.add(name);
				delayed.append(source, header.start(), start).append('\n');
			} else {
				pending.remove(name);
				out.append(source, header.start(), start);
			}
		}
		return out.append(source, start, source.length()).append('\n').append(delayed).toString();
	}

	// Terrain already computes its atlas gradients before the grass discard.
	// Pass them to both filter paths, including the unswayed pixels.
	private static String explicitTerrainGradients(String source) {
		if (!source.contains("vec2 grassDu = dFdx(texCoord0);")) return source;
		int start = source.indexOf("bool vfx_grass_uv(");
		int end = source.indexOf("void main()", Math.max(0, start));
		if (start < 0 || end < 0 || !source.contains("bool vfx_sway_uv(")) return source;
		// The sprite rectangle is constant across a primitive. Differentiate
		// its affine UV transform using the precomputed atlas gradients.
		String functions = source.substring(start, end)
			.replace("dFdx(across)", "(webDu.x / (rect.z - rect.x))")
			.replace("dFdy(across)", "(webDv.x / (rect.z - rect.x))")
			.replace("dFdx(pos.xz)", "webPosDx.xz").replace("dFdy(pos.xz)", "webPosDy.xz")
			.replace("dFdx(pos)", "webPosDx").replace("dFdy(pos)", "webPosDy")
			.replace("dFdx(corner.x)", "webCornerDx.x").replace("dFdx(corner.y)", "webCornerDx.y")
			.replace("dFdy(corner.x)", "webCornerDy.x").replace("dFdy(corner.y)", "webCornerDy.y")
			.replace("dFdx(uv.x)", "webDu.x").replace("dFdx(uv.y)", "webDu.y")
			.replace("dFdy(uv.x)", "webDv.x").replace("dFdy(uv.y)", "webDv.y")
			.replace("vec2 texel, out vec2 moved)", "vec2 texel, out vec2 moved, vec2 webDu, vec2 webDv,"
				+ " vec3 webPosDx, vec3 webPosDy, vec2 webCornerDx, vec2 webCornerDy)");
		String main = source.substring(end)
			.replace("vec2 grassDv = dFdy(texCoord0);", "vec2 grassDv = dFdy(texCoord0);\n"
				+ "    vec3 webPosDx = dFdx(vfxPos), webPosDy = dFdy(vfxPos);\n"
				+ "    vec2 webCornerDx = dFdx(vfxSwayCorner), webCornerDy = dFdy(vfxSwayCorner);")
			.replace(", grassUv))", ", grassUv, grassDu, grassDv, webPosDx, webPosDy, webCornerDx, webCornerDy))");
		source = source.substring(0, start) + functions + main;
		return source.replaceAll("(vec4 sampleRGSS\\(sampler2D source, vec2 uv, vec2 pixelSize)\\)\\s*\\{\\s*"
				+ "vec2 du = dFdx\\(uv\\);\\s*vec2 dv = dFdy\\(uv\\);", "$1, vec2 du, vec2 dv) {")
			.replaceAll("(sampleRGSS\\(Sampler0, texCoord0, [^(),]+)\\)", "$1, grassDu, grassDv)")
			.replaceAll("(sampleNearest\\(Sampler0, texCoord0, [^(),]+)\\)",
				"$1, grassDu, grassDv, sqrt(grassDu * grassDu + grassDv * grassDv))");
	}

	// Compute derivatives before both the per-particle kind branch and the
	// singular Jacobian guard. The two paths use identical UVs and vertex color.
	private static String uniformFireDerivatives(String source) {
		if (!source.contains("vec4 texelValue(vec2 uv, vec2 cell, vec4 value)")
				|| !source.contains("float det = dx.x * dy.y - dx.y * dy.x;")
				|| !source.contains("int kind = fireInfo.x;")
				|| !source.contains("pool(texCoord0, vertexColor, t)")
				|| !source.contains("foam(texCoord0, vertexColor, t)")) return source;
		return source.replace("dFdx(value)", "webValueDx").replace("dFdy(value)", "webValueDy")
			.replace("float det = dx.x * dy.y - dx.y * dy.x;",
				"vec4 webValueDx = dFdx(value), webValueDy = dFdy(value);\n    float det = dx.x * dy.y - dx.y * dy.x;")
			.replace("texelValue(uv, cell, color)", "color")
			.replace("int kind = fireInfo.x;", "vec4 webCellColor = texelValue(texCoord0, floor(texCoord0), vertexColor);\n    int kind = fireInfo.x;")
			.replace("pool(texCoord0, vertexColor, t)", "pool(texCoord0, webCellColor, t)")
			.replace("foam(texCoord0, vertexColor, t)", "foam(texCoord0, webCellColor, t)");
	}

	/**
	 * Emits Vulkan-flavoured GLSL 450 suitable for minecraft_web_wgsl.wasm (Naga),
	 * allocating consistent global even binding numbers in {@code bindingOf}.
	 */
	public String emitVulkanGlsl450(final Map<String, Integer> bindingOf) {
		for (DescSlot d : this.descriptors) {
			if (!bindingOf.containsKey(d.name)) {
				bindingOf.put(d.name, nextAvailableBinding(bindingOf));
			}
		}

		String body = this.preprocessedBody;
		StringBuilder header = new StringBuilder();
		header.append("#version 450\n");
		if (body.contains("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE") && !this.definesBlock.contains("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE")) {
			header.append("#define RENDERPEARL_DEPTH_IS_ZERO_TO_ONE\n");
		}
		header.append(this.definesBlock);

		// Naga exposes the WebGPU index built-ins as unsigned. Desktop GLSL
		// expects signed arithmetic even when using the Vulkan spelling.
		body = replaceIdentifier(body, "gl_VertexID", "gl_VertexIndex");
		body = replaceIdentifier(body, "gl_InstanceID", "gl_InstanceIndex");
		body = replaceIdentifier(body, "gl_VertexIndex", "int(gl_VertexIndex)");
		body = replaceIdentifier(body, "gl_InstanceIndex", "int(gl_InstanceIndex)");
		// Naga resolves array sizes in global scope. Inline the constant
		// expression only at the local array declaration, leaving loop bounds alone.
		body = body.replaceAll("(const\\s+int\\s+(\\w+)\\s*=\\s*([\\w ()*/+-]+);\\s*\\w+\\s+\\w+\\s*\\[)\\2\\]", "$1($3)]");
		if (this.type == ShaderType.FRAGMENT) {
			body = uniformFireDerivatives(body);
			body = explicitTerrainGradients(body);
			body = orderForwardCalls(body);
			body = body.replaceAll("any\\(isnan\\((\\w+)\\)\\)", "any(notEqual($1, $1))");
			// The volumetric noise tile has only a base mip and is sampled in
			// a ray march whose termination varies per fragment.
			body = body.replace("texture(NetherNoise, (cell + f + 0.5) / NOISE_SIZE)",
				"textureLod(NetherNoise, (cell + f + 0.5) / NOISE_SIZE, 0.0)");
		}
		body = POINT_SIZE_LINE.matcher(body).replaceAll("");

		// 1. Add set=0, binding=B to UBO declarations.
		{
			Matcher m = UBO_BLOCK.matcher(body);
			StringBuffer sb = new StringBuffer(body.length() + 128);
			while (m.find()) {
				String blockName = m.group(2);
				Integer b = bindingOf.get(blockName);
				if (b == null) {
					b = nextAvailableBinding(bindingOf);
					bindingOf.put(blockName, b);
				}
				String rep = "layout(std140, set = 0, binding = " + b + ") uniform " + blockName + " {" + m.group(3) + "}";
				m.appendReplacement(sb, Matcher.quoteReplacement(rep));
			}
			m.appendTail(sb);
			body = sb.toString();
		}

		// 2. Split combined samplers into separate texture + sampler bindings (matching WebGpuPipeline convention).
		Map<String, String> samplerTypes = new LinkedHashMap<>();
		{
			String[] lines = body.split("\n", -1);
			StringBuilder sb = new StringBuilder(body.length() + 128);
			for (int i = 0; i < lines.length; i++) {
				String line = lines[i];
				Matcher sm = SAMPLER_DECL.matcher(line);
				if (sm.matches()) {
					String st = sm.group(1);
					String sname = sm.group(2);
					String texType = samplerToTextureType(st);
					if (texType != null) {
						Integer b = bindingOf.get(sname);
						if (b == null) {
							b = nextAvailableBinding(bindingOf);
							bindingOf.put(sname, b);
						}
						samplerTypes.put(sname, st);
						String sampType = "sampler2DShadow".equals(st) ? "samplerShadow" : "sampler";
						sb.append("layout(set = 0, binding = ").append(b).append(") uniform ").append(texType).append(' ').append(sname).append("_texture;\n");
						sb.append("layout(set = 0, binding = ").append(b + 1).append(") uniform ").append(sampType).append(' ').append(sname).append("_sampler;");
					} else {
						sb.append(line);
					}
				} else {
					sb.append(line);
				}
				if (i + 1 < lines.length) {
					sb.append('\n');
				}
			}
			body = sb.toString();
		}

		if (!samplerTypes.isEmpty() || HELPER_SAMPLER_PARAM.matcher(body).find()) {
			body = expandSamplerAliases(body, samplerTypes);
			Set<String> helperFns = new HashSet<>();
			Matcher hfm = HELPER_SAMPLER_FN.matcher(body);
			while (hfm.find()) {
				helperFns.add(hfm.group(1));
			}
			Matcher hpm = HELPER_SAMPLER_PARAM.matcher(body);
			StringBuffer hsb = new StringBuffer(body.length() + 64);
			while (hpm.find()) {
				String st = hpm.group(1);
				String pname = hpm.group(2);
				String texType = samplerToTextureType(st);
				if (texType != null) {
					samplerTypes.putIfAbsent(pname, st);
					String sampType = "sampler2DShadow".equals(st) ? "samplerShadow" : "sampler";
					hpm.appendReplacement(hsb, Matcher.quoteReplacement(texType + " " + pname + "_texture, " + sampType + " " + pname + "_sampler"));
				} else {
					hpm.appendReplacement(hsb, Matcher.quoteReplacement(hpm.group(0)));
				}
			}
			hpm.appendTail(hsb);
			body = hsb.toString();

			StringBuilder opsAlt = new StringBuilder();
			for (int i = 0; i < TEXTURE_OPS.length; i++) {
				if (i > 0) opsAlt.append('|');
				opsAlt.append(TEXTURE_OPS[i]);
			}
			for (Map.Entry<String, String> e : samplerTypes.entrySet()) {
				String sname = e.getKey();
				String st = e.getValue();
				Pattern callPat = Pattern.compile("\\b(" + opsAlt + ")\\s*\\(\\s*" + Pattern.quote(sname) + "\\s*([,\\)])");
				body = callPat.matcher(body).replaceAll("$1(" + st + "(" + sname + "_texture, " + sname + "_sampler)$2");
			}
			for (String helper : helperFns) {
				Pattern hCall = Pattern.compile("\\b" + Pattern.quote(helper) + "\\s*\\(\\s*(\\w+)\\s*,");
				Matcher cm = hCall.matcher(body);
				StringBuffer csb = new StringBuffer(body.length() + 32);
				while (cm.find()) {
					String arg = cm.group(1);
					if (samplerTypes.containsKey(arg)) {
						cm.appendReplacement(csb, Matcher.quoteReplacement(helper + "(" + arg + "_texture, " + arg + "_sampler,"));
					} else {
						cm.appendReplacement(csb, Matcher.quoteReplacement(cm.group(0)));
					}
				}
				cm.appendTail(csb);
				body = csb.toString();
			}
		}

		// 3. Ensure every top-level in/out declaration has an explicit layout(location = N).
		Map<String, VarSlot> inByName = new HashMap<>();
		for (VarSlot v : this.inputs) {
			inByName.put(v.name, v);
		}
		Map<String, VarSlot> outByName = new HashMap<>();
		for (VarSlot v : this.outputs) {
			outByName.put(v.name, v);
		}
		{
			String[] lines = body.split("\n", -1);
			StringBuilder sb = new StringBuilder(body.length() + 128);
			int braceDepth = 0;
			for (int i = 0; i < lines.length; i++) {
				String line = lines[i];
				String outLine = line;
				if (braceDepth == 0) {
					Matcher io = IO_DECL.matcher(line);
					if (io.matches()) {
						String quals = io.group(2) == null ? "" : io.group(2).trim();
						String dir = io.group(3);
						String glslType = io.group(4);
						String varName = io.group(5);
						String arrLen = io.group(6);
						String arrSuffix = arrLen != null ? "[" + arrLen + "]" : "";
						String qualPrefix = quals.isEmpty() ? "" : quals + " ";
						VarSlot slot = "in".equals(dir) ? inByName.get(varName) : outByName.get(varName);
						int loc = slot != null ? slot.location : 0;
						outLine = "layout(location = " + loc + ") " + qualPrefix + dir + " " + glslType + " " + varName + arrSuffix + ";";
					}
				}
				sb.append(outLine);
				if (i + 1 < lines.length) {
					sb.append('\n');
				}
				braceDepth = updateBraceDepth(braceDepth, line);
			}
			body = sb.toString();
		}

		// 4. Vertex stage adaptations: explicit LOD for texture() and WebGPU Y-flip convention.
		if (this.type == ShaderType.VERTEX) {
			body = rewriteVertexTextureCalls(body);
			Matcher mm = MAIN_DECL.matcher(body);
			if (mm.find()) {
				body = body.substring(0, mm.start()) + "void main_gl()" + body.substring(mm.end());
				body = body + "\nvoid main() { main_gl(); gl_Position.y = -gl_Position.y; }\n";
			}
		}

		return header.toString() + body;
	}

	private static int nextAvailableBinding(final Map<String, Integer> bindingOf) {
		Set<Integer> used = new HashSet<>(bindingOf.values());
		int b = 20;
		while (used.contains(b) || used.contains(b + 1)) {
			b += 2;
		}
		return b;
	}

	private static @Nullable String samplerToTextureType(final String samplerType) {
		return switch (samplerType) {
			case "sampler2D", "sampler2DShadow" -> "texture2D";
			case "isampler2D" -> "itexture2D";
			case "usampler2D" -> "utexture2D";
			case "samplerCube" -> "textureCube";
			case "isamplerCube" -> "itextureCube";
			case "usamplerCube" -> "utextureCube";
			case "sampler2DArray" -> "texture2DArray";
			case "isampler2DArray" -> "itexture2DArray";
			case "usampler2DArray" -> "utexture2DArray";
			case "sampler3D" -> "texture3D";
			default -> null;
		};
	}

	private static String rewriteVertexTextureCalls(final String source) {
		String needle = "texture(";
		if (!source.contains(needle)) {
			return source;
		}
		StringBuilder out = new StringBuilder(source.length() + 32);
		int pos = 0;
		while (true) {
			int idx = source.indexOf(needle, pos);
			if (idx < 0) {
				out.append(source, pos, source.length());
				return out.toString();
			}
			if (idx > 0 && isIdentChar(source.charAt(idx - 1))) {
				out.append(source, pos, idx + needle.length());
				pos = idx + needle.length();
				continue;
			}
			int openPos = idx + "texture".length();
			int depth = 0;
			int end = -1;
			for (int j = openPos; j < source.length(); j++) {
				char ch = source.charAt(j);
				if (ch == '(') depth++;
				else if (ch == ')') {
					depth--;
					if (depth == 0) {
						end = j;
						break;
					}
				}
			}
			if (end < 0) {
				out.append(source, pos, source.length());
				return out.toString();
			}
			out.append(source, pos, idx);
			out.append("textureLod(");
			out.append(source, openPos + 1, end);
			out.append(", 0.0)");
			pos = end + 1;
		}
	}

	private static String buildDefinesBlock(final @Nullable ShaderDefines defines) {
		if (defines == null) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (String flag : defines.flags()) {
			sb.append("#define ").append(flag).append('\n');
		}
		for (Map.Entry<String, String> e : defines.values().entrySet()) {
			sb.append("#define ").append(e.getKey()).append(' ').append(e.getValue()).append('\n');
		}
		return sb.toString();
	}

	private static Map<String, String> collectInitialMacros(final @Nullable ShaderDefines defines) {
		Map<String, String> map = new HashMap<>();
		if (defines != null) {
			for (String flag : defines.flags()) {
				map.put(flag, "1");
			}
			for (Map.Entry<String, String> e : defines.values().entrySet()) {
				map.put(e.getKey(), e.getValue() == null ? "" : e.getValue().trim());
			}
		}
		return map;
	}

	private static final class CondFrame {
		final boolean parentActive;
		boolean branchTaken;
		boolean currentActive;
		final boolean deferBackend;

		CondFrame(final boolean parentActive, final boolean currentActive, final boolean deferBackend) {
			this.parentActive = parentActive;
			this.currentActive = currentActive;
			this.branchTaken = currentActive;
			this.deferBackend = deferBackend;
		}
	}

	/**
	 * Unified single-pass comment stripper, conditional evaluator (#if/#elif/#else/#endif/#ifdef/#ifndef),
	 * #error checker, and active-branch #include/#moj_import expander.
	 */
	private static String preprocessUnified(
		final String raw,
		final String defaultNamespace,
		final @Nullable ShaderSource shaderSource,
		final Map<String, String> macros,
		final Set<String> activeIncluded,
		final Set<String> activeStack,
		final List<String> includeChain,
		final int depth,
		final String bakeKey
	) throws ShaderCompileException {
		if (depth > MAX_INCLUDE_DEPTH) {
			throw new ShaderCompileException(
				"Couldn't parse GLSL: include nesting exceeds " + MAX_INCLUDE_DEPTH + " in " + includeChain + " (no baked SPIR-V for " + bakeKey + ")"
			);
		}
		String text = raw;
		if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
			text = text.substring(1);
		}
		text = text.replace("\r\n", "\n").replace('\r', '\n');
		text = stripComments(text);
		text = joinLineContinuations(text);

		String[] lines = text.split("\n", -1);
		Deque<CondFrame> stack = new ArrayDeque<>();
		StringBuilder out = new StringBuilder(text.length() + 128);
		int braceDepth = 0;

		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			String trim = line.trim();
			boolean active = stack.isEmpty() || stack.peek().currentActive;

			if (trim.startsWith("#")) {
				Matcher mIfdef = IFDEF_LINE.matcher(line);
				if (mIfdef.matches()) {
					String sym = mIfdef.group(2);
					boolean defer = active && braceDepth > 0 && "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE".equals(sym);
					if (defer) {
						stack.push(new CondFrame(true, true, true));
						out.append(line).append('\n');
					} else {
						boolean has = macros.containsKey(sym);
						boolean cond = "ifdef".equals(mIfdef.group(1)) ? has : !has;
						stack.push(new CondFrame(active, active && cond, false));
					}
					continue;
				}
				Matcher mIf = IF_LINE.matcher(line);
				if (mIf.matches()) {
					String expr = mIf.group(1).trim();
					boolean defer = active && braceDepth > 0 && expr.contains("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE");
					if (defer) {
						stack.push(new CondFrame(true, true, true));
						out.append(line).append('\n');
					} else if (!active) {
						stack.push(new CondFrame(false, false, false));
					} else {
						boolean cond = evalPreprocessorExpr(expr, macros, bakeKey) != 0L;
						stack.push(new CondFrame(true, cond, false));
					}
					continue;
				}
				Matcher mElif = ELIF_LINE.matcher(line);
				if (mElif.matches()) {
					if (stack.isEmpty()) {
						throw new ShaderCompileException("Couldn't parse GLSL: stray #elif (no baked SPIR-V for " + bakeKey + ")");
					}
					CondFrame top = stack.peek();
					if (top.deferBackend) {
						out.append(line).append('\n');
					} else if (!top.parentActive || top.branchTaken) {
						top.currentActive = false;
					} else {
						String expr = mElif.group(1).trim();
						boolean cond = evalPreprocessorExpr(expr, macros, bakeKey) != 0L;
						top.currentActive = cond;
						if (cond) {
							top.branchTaken = true;
						}
					}
					continue;
				}
				if (ELSE_LINE.matcher(line).matches()) {
					if (stack.isEmpty()) {
						throw new ShaderCompileException("Couldn't parse GLSL: stray #else (no baked SPIR-V for " + bakeKey + ")");
					}
					CondFrame top = stack.peek();
					if (top.deferBackend) {
						out.append(line).append('\n');
					} else {
						top.currentActive = top.parentActive && !top.branchTaken;
						top.branchTaken = true;
					}
					continue;
				}
				if (ENDIF_LINE.matcher(line).matches()) {
					if (stack.isEmpty()) {
						throw new ShaderCompileException("Couldn't parse GLSL: stray #endif (no baked SPIR-V for " + bakeKey + ")");
					}
					CondFrame popped = stack.pop();
					if (popped.deferBackend) {
						out.append(line).append('\n');
					}
					continue;
				}
				if (!active) {
					continue;
				}
				Matcher mErr = ERROR_LINE.matcher(line);
				if (mErr.matches()) {
					throw new ShaderCompileException(
						"Couldn't parse GLSL: #error" + mErr.group(1) + " (no baked SPIR-V for " + bakeKey + ")"
					);
				}
				if (VERSION_LINE.matcher(line).matches() || EXTENSION_LINE.matcher(line).matches()) {
					continue;
				}
				Matcher mInc = INCLUDE_LINE.matcher(line);
				if (mInc.matches()) {
					String ref = mInc.group(1) != null ? mInc.group(1).trim() : mInc.group(2).trim();
					String resolved = resolveActiveInclude(ref, defaultNamespace, shaderSource, activeIncluded, activeStack, includeChain, bakeKey);
					if (resolved != null && !resolved.isEmpty()) {
						String incNs = ref.contains(":") ? ref.substring(0, ref.indexOf(':')) : defaultNamespace;
						String dedupKey = normalizeIncludeKey(ref, defaultNamespace);
						activeStack.add(dedupKey);
						includeChain.add(dedupKey);
						try {
							String expandedInc = preprocessUnified(
								resolved, incNs, shaderSource, macros, activeIncluded, activeStack, includeChain, depth + 1, bakeKey
							);
							out.append(expandedInc);
							if (!expandedInc.endsWith("\n")) {
								out.append('\n');
							}
						} finally {
							includeChain.remove(includeChain.size() - 1);
							activeStack.remove(dedupKey);
						}
					}
					continue;
				}
				if (DEFINE_FN_LINE.matcher(line).matches()) {
					out.append(line).append('\n');
					continue;
				}
				Matcher mDef = DEFINE_OBJ_LINE.matcher(line);
				if (mDef.matches()) {
					String sym = mDef.group(1);
					String val = mDef.group(2) == null ? "1" : mDef.group(2).trim();
					macros.put(sym, val);
					out.append(line).append('\n');
					continue;
				}
				Matcher mUndef = UNDEF_LINE.matcher(line);
				if (mUndef.matches()) {
					macros.remove(mUndef.group(1));
					out.append(line).append('\n');
					continue;
				}
				out.append(line).append('\n');
				continue;
			}

			if (!active) {
				continue;
			}
			// Reflection runs before the driver preprocessor. Resolve numeric
			// dimensions of interface arrays (notably OIT attachment counts)
			// with the definitions in effect at this declaration.
			if (braceDepth == 0 && line.indexOf('[') >= 0) {
				Matcher dimension = ARRAY_MACRO.matcher(line);
				if (dimension.find()) {
					String value = macros.get(dimension.group(1));
					if (value != null && value.matches("[1-9][0-9]*")) {
						String declaration = dimension.replaceFirst("[" + value + "]");
						if (IO_DECL.matcher(declaration).matches()) line = declaration;
					}
				}
			}
			out.append(line);
			if (i + 1 < lines.length) {
				out.append('\n');
			}
			braceDepth = updateBraceDepth(braceDepth, line);
		}

		if (!stack.isEmpty()) {
			throw new ShaderCompileException("Couldn't parse GLSL: unterminated #if block (no baked SPIR-V for " + bakeKey + ")");
		}
		return out.toString();
	}

	private static String normalizeIncludeKey(final String ref, final String defaultNamespace) {
		String ns;
		String path;
		int colon = ref.indexOf(':');
		if (colon > 0) {
			ns = ref.substring(0, colon);
			path = ref.substring(colon + 1);
		} else {
			ns = defaultNamespace;
			path = ref;
		}
		while (path.startsWith("/")) {
			path = path.substring(1);
		}
		if (path.startsWith("shaders/include/")) {
			path = path.substring("shaders/include/".length());
		}
		return ns + ":" + path;
	}

	private static @Nullable String resolveActiveInclude(
		final String ref,
		final String defaultNamespace,
		final @Nullable ShaderSource shaderSource,
		final Set<String> activeIncluded,
		final Set<String> activeStack,
		final List<String> includeChain,
		final String bakeKey
	) throws ShaderCompileException {
		String ns;
		String path;
		int colon = ref.indexOf(':');
		if (colon > 0) {
			ns = ref.substring(0, colon);
			path = ref.substring(colon + 1);
		} else {
			ns = defaultNamespace;
			path = ref;
		}
		while (path.startsWith("/")) {
			path = path.substring(1);
		}
		if (path.startsWith("shaders/include/")) {
			path = path.substring("shaders/include/".length());
		}
		String dedupKey = ns + ":" + path;
		if (activeStack.contains(dedupKey)) {
			throw new ShaderCompileException(
				"Couldn't parse GLSL: recursive include '" + dedupKey + "' via " + includeChain + " (no baked SPIR-V for " + bakeKey + ")"
			);
		}
		if (activeIncluded.contains(dedupKey)) {
			return "";
		}

		String[] nsTry = colon > 0 ? new String[]{ns} : new String[]{ns, "minecraft"};
		String[] pathTry = path.endsWith(".glsl") ? new String[]{path} : new String[]{path + ".glsl", path};
		for (String tryNs : nsTry) {
			for (String tryPath : pathTry) {
				if (shaderSource != null) {
					Identifier id = Identifier.tryBuild(tryNs, tryPath);
					if (id != null) {
						ShaderSource.CachedIncludeSource cached = shaderSource.getInclude(id);
						if (cached != null) {
							String text = lookupInclude(cached.includeResultPtr());
							if (text != null) {
								activeIncluded.add(dedupKey);
								return text;
							}
						}
					}
				}
				byte[] asset = WebPackResources.rawAsset("assets/" + tryNs + "/shaders/include/" + tryPath);
				if (asset != null) {
					activeIncluded.add(dedupKey);
					return new String(asset, StandardCharsets.UTF_8);
				}
			}
		}
		throw new ShaderCompileException(
			"Couldn't parse GLSL: unresolved include '" + ref + "' in " + includeChain + " (no baked SPIR-V for " + bakeKey + ")"
		);
	}

	private static String joinLineContinuations(final String text) {
		if (!text.contains("\\\n")) {
			return text;
		}
		return text.replace("\\\n", "");
	}

	/**
	 * Evaluates GLSL / C preprocessor integer constant expressions for #if and #elif.
	 */
	static long evalPreprocessorExpr(final String expr, final Map<String, String> macros, final String bakeKey) throws ShaderCompileException {
		String expanded = expandMacrosForExpr(expr, macros, new HashSet<>(), 0);
		ExprParser parser = new ExprParser(expanded, expr, bakeKey);
		long val = parser.parseTernary();
		parser.expectEnd();
		return val;
	}

	private static String expandMacrosForExpr(
		final String input,
		final Map<String, String> macros,
		final Set<String> expanding,
		final int depth
	) {
		if (depth > 16) {
			return input;
		}
		StringBuilder sb = new StringBuilder(input.length() + 16);
		int n = input.length();
		int i = 0;
		while (i < n) {
			char c = input.charAt(i);
			if (isIdentStart(c)) {
				int start = i;
				while (i < n && isIdentChar(input.charAt(i))) i++;
				String ident = input.substring(start, i);
				if ("defined".equals(ident)) {
					int j = i;
					while (j < n && (input.charAt(j) == ' ' || input.charAt(j) == '\t')) j++;
					boolean parens = false;
					if (j < n && input.charAt(j) == '(') {
						parens = true;
						j++;
						while (j < n && (input.charAt(j) == ' ' || input.charAt(j) == '\t')) j++;
					}
					int symStart = j;
					while (j < n && isIdentChar(input.charAt(j))) j++;
					String sym = input.substring(symStart, j);
					if (parens) {
						while (j < n && (input.charAt(j) == ' ' || input.charAt(j) == '\t')) j++;
						if (j < n && input.charAt(j) == ')') j++;
					}
					sb.append(macros.containsKey(sym) ? "1" : "0");
					i = j;
					continue;
				}
				String val = macros.get(ident);
				if (val != null && !expanding.contains(ident)) {
					expanding.add(ident);
					String rep = val.isEmpty() ? "1" : expandMacrosForExpr(val, macros, expanding, depth + 1);
					expanding.remove(ident);
					sb.append('(').append(rep).append(')');
				} else {
					sb.append(ident);
				}
			} else {
				sb.append(c);
				i++;
			}
		}
		return sb.toString();
	}

	private static final class ExprParser {
		private final String s;
		private final String origExpr;
		private final String bakeKey;
		private int pos;

		ExprParser(final String s, final String origExpr, final String bakeKey) {
			this.s = s;
			this.origExpr = origExpr;
			this.bakeKey = bakeKey;
		}

		private void skipWs() {
			while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
		}

		private boolean match(final String tok) {
			skipWs();
			if (s.startsWith(tok, pos)) {
				// Avoid matching '<' for '<<' or '<=', '=' for '==', '&' for '&&', '|' for '||'.
				if (tok.length() == 1 && pos + 1 < s.length()) {
					char c = tok.charAt(0);
					char nxt = s.charAt(pos + 1);
					if ((c == '&' && nxt == '&') || (c == '|' && nxt == '|')
							|| (c == '<' && (nxt == '<' || nxt == '='))
							|| (c == '>' && (nxt == '>' || nxt == '='))
							|| (c == '!' && nxt == '=')) {
						return false;
					}
				}
				pos += tok.length();
				return true;
			}
			return false;
		}

		void expectEnd() throws ShaderCompileException {
			skipWs();
			if (pos < s.length()) {
				throw badExpr();
			}
		}

		private ShaderCompileException badExpr() {
			return new ShaderCompileException(
				"Couldn't parse GLSL: unsupported #if expression '" + origExpr + "' (no baked SPIR-V for " + bakeKey + ")"
			);
		}

		long parseTernary() throws ShaderCompileException {
			long cond = parseOr();
			if (match("?")) {
				long t = parseTernary();
				if (!match(":")) throw badExpr();
				long f = parseTernary();
				return cond != 0L ? t : f;
			}
			return cond;
		}

		private long parseOr() throws ShaderCompileException {
			long v = parseAnd();
			while (match("||")) {
				long r = parseAnd();
				v = (v != 0L || r != 0L) ? 1L : 0L;
			}
			return v;
		}

		private long parseAnd() throws ShaderCompileException {
			long v = parseBitOr();
			while (match("&&")) {
				long r = parseBitOr();
				v = (v != 0L && r != 0L) ? 1L : 0L;
			}
			return v;
		}

		private long parseBitOr() throws ShaderCompileException {
			long v = parseBitXor();
			while (match("|")) {
				v |= parseBitXor();
			}
			return v;
		}

		private long parseBitXor() throws ShaderCompileException {
			long v = parseBitAnd();
			while (match("^")) {
				v ^= parseBitAnd();
			}
			return v;
		}

		private long parseBitAnd() throws ShaderCompileException {
			long v = parseEquality();
			while (match("&")) {
				v &= parseEquality();
			}
			return v;
		}

		private long parseEquality() throws ShaderCompileException {
			long v = parseRelational();
			while (true) {
				if (match("==")) v = (v == parseRelational()) ? 1L : 0L;
				else if (match("!=")) v = (v != parseRelational()) ? 1L : 0L;
				else break;
			}
			return v;
		}

		private long parseRelational() throws ShaderCompileException {
			long v = parseShift();
			while (true) {
				if (match("<=")) v = (v <= parseShift()) ? 1L : 0L;
				else if (match(">=")) v = (v >= parseShift()) ? 1L : 0L;
				else if (match("<")) v = (v < parseShift()) ? 1L : 0L;
				else if (match(">")) v = (v > parseShift()) ? 1L : 0L;
				else break;
			}
			return v;
		}

		private long parseShift() throws ShaderCompileException {
			long v = parseAdd();
			while (true) {
				if (match("<<")) v <<= parseAdd();
				else if (match(">>")) v >>= parseAdd();
				else break;
			}
			return v;
		}

		private long parseAdd() throws ShaderCompileException {
			long v = parseMul();
			while (true) {
				if (match("+")) v += parseMul();
				else if (match("-")) v -= parseMul();
				else break;
			}
			return v;
		}

		private long parseMul() throws ShaderCompileException {
			long v = parseUnary();
			while (true) {
				if (match("*")) v *= parseUnary();
				else if (match("/")) {
					long d = parseUnary();
					if (d == 0L) throw badExpr();
					v /= d;
				} else if (match("%")) {
					long d = parseUnary();
					if (d == 0L) throw badExpr();
					v %= d;
				} else break;
			}
			return v;
		}

		private long parseUnary() throws ShaderCompileException {
			if (match("!")) return parseUnary() == 0L ? 1L : 0L;
			if (match("~")) return ~parseUnary();
			if (match("+")) return parseUnary();
			if (match("-")) return -parseUnary();
			return parsePrimary();
		}

		private long parsePrimary() throws ShaderCompileException {
			skipWs();
			if (pos >= s.length()) throw badExpr();
			if (match("(")) {
				long v = parseTernary();
				if (!match(")")) throw badExpr();
				return v;
			}
			char c = s.charAt(pos);
			if (c >= '0' && c <= '9') {
				int start = pos;
				if (c == '0' && pos + 1 < s.length() && (s.charAt(pos + 1) == 'x' || s.charAt(pos + 1) == 'X')) {
					pos += 2;
					int hexStart = pos;
					while (pos < s.length() && isHexDigit(s.charAt(pos))) pos++;
					if (pos == hexStart) throw badExpr();
					long val = Long.parseUnsignedLong(s.substring(hexStart, pos), 16);
					skipIntSuffix();
					return val;
				}
				while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
				String num = s.substring(start, pos);
				skipIntSuffix();
				try {
					if (num.length() > 1 && num.charAt(0) == '0') {
						return Long.parseLong(num, 8);
					}
					return Long.parseLong(num, 10);
				} catch (NumberFormatException ex) {
					throw badExpr();
				}
			}
			if (isIdentStart(c)) {
				int start = pos;
				while (pos < s.length() && isIdentChar(s.charAt(pos))) pos++;
				String id = s.substring(start, pos);
				if ("true".equals(id)) return 1L;
				if ("false".equals(id)) return 0L;
				// Per GLSL/C preprocessor spec, undefined identifiers evaluate to 0.
				return 0L;
			}
			throw badExpr();
		}

		private void skipIntSuffix() {
			while (pos < s.length()) {
				char c = s.charAt(pos);
				if (c == 'u' || c == 'U' || c == 'l' || c == 'L') pos++;
				else break;
			}
		}

		private static boolean isHexDigit(final char c) {
			return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
		}
	}

	/**
	 * Normalizes top-level (braceDepth == 0) multiline declarations and multiple ';'-separated
	 * declarations on one line so reflection and both backends parse the exact same lines.
	 */
	private static String normalizeTopLevelDeclarations(final String source) {
		String[] lines = source.split("\n", -1);
		StringBuilder out = new StringBuilder(source.length() + 64);
		StringBuilder pending = null;
		int braceDepth = 0;

		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			String trim = line.trim();
			if (braceDepth == 0 && pending == null) {
				if (trim.isEmpty() || trim.startsWith("#")) {
					out.append(line).append('\n');
					continue;
				}
				boolean hasBrace = line.indexOf('{') >= 0 || line.indexOf('}') >= 0;
				if (!hasBrace && looksLikeTopLevelDeclStart(trim)) {
					if (trim.endsWith(";")) {
						emitSplitTopLevelDecls(out, trim);
					} else {
						pending = new StringBuilder(trim);
					}
					continue;
				}
				out.append(line).append('\n');
				braceDepth = updateBraceDepth(braceDepth, line);
				continue;
			}
			if (pending != null) {
				if (trim.isEmpty()) {
					continue;
				}
				if (trim.startsWith("#") || line.indexOf('{') >= 0 || line.indexOf('}') >= 0) {
					out.append(pending).append('\n');
					pending = null;
					out.append(line).append('\n');
					braceDepth = updateBraceDepth(braceDepth, line);
					continue;
				}
				pending.append(' ').append(trim);
				if (trim.endsWith(";")) {
					emitSplitTopLevelDecls(out, pending.toString());
					pending = null;
				}
				continue;
			}
			out.append(line).append('\n');
			braceDepth = updateBraceDepth(braceDepth, line);
		}
		if (pending != null) {
			out.append(pending).append('\n');
		}
		return out.toString();
	}

	private static boolean looksLikeTopLevelDeclStart(final String trim) {
		return trim.startsWith("layout") || trim.startsWith("in ") || trim.startsWith("out ")
			|| trim.startsWith("flat ") || trim.startsWith("smooth ") || trim.startsWith("noperspective ")
			|| trim.startsWith("centroid ") || trim.startsWith("sample ") || trim.startsWith("uniform ");
	}

	private static void emitSplitTopLevelDecls(final StringBuilder out, final String stmt) {
		int start = 0;
		int paren = 0;
		for (int i = 0; i < stmt.length(); i++) {
			char c = stmt.charAt(i);
			if (c == '(') paren++;
			else if (c == ')' && paren > 0) paren--;
			else if (c == ';' && paren == 0) {
				String piece = stmt.substring(start, i + 1).trim();
				if (!piece.isEmpty()) {
					out.append(piece).append('\n');
				}
				start = i + 1;
			}
		}
		if (start < stmt.length()) {
			String rem = stmt.substring(start).trim();
			if (!rem.isEmpty()) {
				out.append(rem).append('\n');
			}
		}
	}

	private static List<String> extractUboFieldNames(final String inner) {
		List<String> fields = new ArrayList<>();
		String[] stmts = inner.split(";");
		for (String rawStmt : stmts) {
			String stmt = rawStmt.trim();
			if (stmt.isEmpty() || stmt.startsWith("#")) {
				continue;
			}
			// Strip leading layout(...) qualifier if present
			if (stmt.startsWith("layout")) {
				int open = stmt.indexOf('(');
				int close = open >= 0 ? stmt.indexOf(')', open) : -1;
				if (close > open) {
					stmt = stmt.substring(close + 1).trim();
				}
			}
			String[] parts = stmt.split(",");
			for (String part : parts) {
				String p = part.trim();
				int eq = p.indexOf('=');
				if (eq >= 0) {
					p = p.substring(0, eq).trim();
				}
				int br = p.indexOf('[');
				if (br >= 0) {
					p = p.substring(0, br).trim();
				}
				int end = p.length();
				int start = end;
				while (start > 0 && isIdentChar(p.charAt(start - 1))) {
					start--;
				}
				if (start < end && isIdentStart(p.charAt(start))) {
					fields.add(p.substring(start, end));
				}
			}
		}
		return fields;
	}

	private static String stripUboInnerUniforms(final String source) {
		Matcher m = UBO_BLOCK.matcher(source);
		StringBuffer sb = new StringBuffer(source.length());
		while (m.find()) {
			String inner = m.group(3).replaceAll("\\buniform\\s+", "");
			m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + inner + m.group(4)));
		}
		m.appendTail(sb);
		return sb.toString();
	}

	private static String stripComments(final String source) {
		int n = source.length();
		StringBuilder out = new StringBuilder(n);
		int i = 0;
		while (i < n) {
			char c = source.charAt(i);
			if (c == '/' && i + 1 < n) {
				char next = source.charAt(i + 1);
				if (next == '/') {
					i += 2;
					while (i < n && source.charAt(i) != '\n') i++;
					continue;
				}
				if (next == '*') {
					i += 2;
					while (i + 1 < n && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/')) {
						if (source.charAt(i) == '\n') out.append('\n');
						i++;
					}
					i = Math.min(n, i + 2);
					continue;
				}
			}
			out.append(c);
			i++;
		}
		return out.toString();
	}

	private static void parseDeclarations(
		final String cleaned,
		final List<VarSlot> inputs,
		final List<VarSlot> outputs,
		final List<DescSlot> descriptors,
		final String shaderName
	) throws ShaderCompileException {
		String[] lines = cleaned.split("\n", -1);
		Set<String> seenDesc = new HashSet<>();
		Set<Integer> usedInLocs = new HashSet<>();
		Set<Integer> usedOutLocs = new HashSet<>();
		int nextInLoc = 0;
		int nextOutLoc = 0;
		int braceDepth = 0;

		Pattern uboStart = Pattern.compile("^[ \\t]*layout\\s*\\([^)]*\\)\\s*uniform\\s+(\\w+)\\s*(?:\\{|$).*");
		for (String line : lines) {
			String trim = line.trim();
			if (trim.isEmpty() || trim.startsWith("#")) {
				continue;
			}
			if (braceDepth == 0) {
				Matcher sm = SAMPLER_DECL.matcher(line);
				if (sm.matches()) {
					String st = sm.group(1);
					String sname = sm.group(2);
					if (seenDesc.add(sname)) {
						descriptors.add(new DescSlot(
							sname,
							new SimpleType(17, samplerDimensions(st), 1, new int[0]),
							7,
							0,
							0
						));
					}
				} else {
					Matcher um = uboStart.matcher(line);
					if (um.matches() && (line.indexOf('{') >= 0 || !trim.endsWith(";"))) {
						String blockName = um.group(1);
						if (seenDesc.add(blockName)) {
							descriptors.add(new DescSlot(
								blockName,
								new SimpleType(15, Integer.MAX_VALUE, 1, new int[0]),
								1,
								0,
								0
							));
						}
					} else {
						Matcher io = IO_DECL.matcher(line);
						if (io.matches()) {
							String layoutArgs = io.group(1);
							String quals = io.group(2) == null ? "" : io.group(2);
							String dir = io.group(3);
							String glslType = io.group(4);
							String varName = io.group(5);
							String arrLen = io.group(6);
							int explicitLoc = -1;
							if (layoutArgs != null) {
								Matcher lm = LOCATION_ATTR.matcher(layoutArgs);
								if (lm.find()) {
									explicitLoc = Integer.parseInt(lm.group(1));
								}
							}
							boolean isFlat = quals.contains("flat");
							int[] arr = arrLen != null ? new int[]{Integer.parseInt(arrLen)} : new int[0];
							int span = Math.max(1, (arr.length > 0 ? arr[0] : 1) * typeLocationSlots(glslType));
							SimpleType stype = glslTypeInfo(glslType, arr);
							if ("in".equals(dir)) {
								int loc = explicitLoc >= 0 ? explicitLoc : nextFreeSpan(usedInLocs, nextInLoc, span);
								reserveSpan(usedInLocs, loc, span, shaderName, varName);
								nextInLoc = Math.max(nextInLoc, loc + span);
								inputs.add(new VarSlot(varName, stype, loc, isFlat, explicitLoc >= 0, span));
							} else {
								int loc = explicitLoc >= 0 ? explicitLoc : nextFreeSpan(usedOutLocs, nextOutLoc, span);
								reserveSpan(usedOutLocs, loc, span, shaderName, varName);
								nextOutLoc = Math.max(nextOutLoc, loc + span);
								outputs.add(new VarSlot(varName, stype, loc, isFlat, explicitLoc >= 0, span));
							}
						}
					}
				}
			}
			braceDepth = updateBraceDepth(braceDepth, line);
		}
	}

	private static int typeLocationSlots(final String glslType) {
		return switch (glslType) {
			case "mat2", "mat2x2", "mat2x3", "mat2x4" -> 2;
			case "mat3", "mat3x2", "mat3x3", "mat3x4" -> 3;
			case "mat4", "mat4x2", "mat4x3", "mat4x4" -> 4;
			default -> 1;
		};
	}

	private static int nextFreeSpan(final Set<Integer> used, final int start, final int span) {
		int candidate = start;
		while (true) {
			boolean ok = true;
			for (int k = 0; k < span; k++) {
				if (used.contains(candidate + k)) {
					ok = false;
					candidate = candidate + k + 1;
					break;
				}
			}
			if (ok) {
				return candidate;
			}
		}
	}

	private static void reserveSpan(final Set<Integer> used, final int loc, final int span, final String shaderName, final String varName)
		throws ShaderCompileException {
		for (int k = 0; k < span; k++) {
			if (!used.add(loc + k)) {
				throw new ShaderCompileException(
					"Conflicting shader location " + (loc + k) + " for variable '" + varName + "' in " + shaderName
				);
			}
		}
	}

	private static int updateBraceDepth(final int depth, final String line) {
		int d = depth;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == '{') d++;
			else if (c == '}' && d > 0) d--;
		}
		return d;
	}

	private static int samplerDimensions(final String samplerType) {
		if (samplerType.endsWith("Buffer")) return 5;
		if (samplerType.endsWith("Cube")) return 3;
		if (samplerType.endsWith("Rect")) return 4;
		return 1; // 2D / 2DArray / 2DShadow / 3D
	}

	private static SimpleType glslTypeInfo(final String glslType, final int[] arr) {
		return switch (glslType) {
			case "float" -> new SimpleType(13, 0, 1, arr);
			case "vec2" -> new SimpleType(13, 0, 2, arr);
			case "vec3" -> new SimpleType(13, 0, 3, arr);
			case "vec4" -> new SimpleType(13, 0, 4, arr);
			case "int" -> new SimpleType(7, 0, 1, arr);
			case "ivec2" -> new SimpleType(7, 0, 2, arr);
			case "ivec3" -> new SimpleType(7, 0, 3, arr);
			case "ivec4" -> new SimpleType(7, 0, 4, arr);
			case "uint" -> new SimpleType(8, 0, 1, arr);
			case "uvec2" -> new SimpleType(8, 0, 2, arr);
			case "uvec3" -> new SimpleType(8, 0, 3, arr);
			case "uvec4" -> new SimpleType(8, 0, 4, arr);
			case "bool" -> new SimpleType(2, 0, 1, arr);
			case "bvec2" -> new SimpleType(2, 0, 2, arr);
			case "bvec3" -> new SimpleType(2, 0, 3, arr);
			case "bvec4" -> new SimpleType(2, 0, 4, arr);
			default -> new SimpleType(13, 0, 4, arr);
		};
	}

	private static boolean isIdentStart(final char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
	}

	private static boolean isIdentChar(final char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
	}

	private static String replaceIdentifier(final String text, final String oldIdent, final String newIdent) {
		if (oldIdent.equals(newIdent) || !text.contains(oldIdent)) {
			return text;
		}
		int n = text.length();
		int olen = oldIdent.length();
		StringBuilder sb = new StringBuilder(n + 32);
		int pos = 0;
		while (pos < n) {
			int idx = text.indexOf(oldIdent, pos);
			if (idx < 0) {
				sb.append(text, pos, n);
				break;
			}
			boolean leftOk = idx == 0 || (!isIdentChar(text.charAt(idx - 1)) && text.charAt(idx - 1) != '.');
			boolean rightOk = idx + olen >= n || !isIdentChar(text.charAt(idx + olen));
			if (leftOk && rightOk) {
				sb.append(text, pos, idx).append(newIdent);
			} else {
				sb.append(text, pos, idx + olen);
			}
			pos = idx + olen;
		}
		return sb.toString();
	}

	private static SpvModule.Reflection buildReflection(
		final List<VarSlot> inputs,
		final List<VarSlot> outputs,
		final List<DescSlot> descriptors
	) {
		final List<SpvModule.Reflection.InterfaceVariable> inList = Collections.unmodifiableList(new ArrayList<>(inputs));
		final List<SpvModule.Reflection.InterfaceVariable> outList = Collections.unmodifiableList(new ArrayList<>(outputs));
		final List<SpvModule.Reflection.Descriptor> allDescs = Collections.unmodifiableList(new ArrayList<>(descriptors));
		final Map<Integer, List<SpvModule.Reflection.Descriptor>> byType = new HashMap<>();
		for (DescSlot d : descriptors) {
			byType.computeIfAbsent(d.resourceType, k -> new ArrayList<>()).add(d);
		}
		final Map<Integer, List<SpvModule.Reflection.Descriptor>> byTypeUnmod = new HashMap<>();
		for (Map.Entry<Integer, List<SpvModule.Reflection.Descriptor>> e : byType.entrySet()) {
			byTypeUnmod.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
		}
		return new SpvModule.Reflection() {
			@Override
			public List<SpvModule.Reflection.InterfaceVariable> inputs() {
				return inList;
			}

			@Override
			public List<SpvModule.Reflection.InterfaceVariable> outputs() {
				return outList;
			}

			@Override
			public List<SpvModule.Reflection.Descriptor> descriptors(final int descriptorType) {
				List<SpvModule.Reflection.Descriptor> list = byTypeUnmod.get(descriptorType);
				return list != null ? list : List.of();
			}

			@Override
			public List<SpvModule.Reflection.Descriptor> descriptors() {
				return allDescs;
			}

			@Override
			public List<SpvModule.Reflection.PushConstant> pushConstants() {
				return List.of();
			}
		};
	}

	private static final class VarSlot implements SpvModule.Reflection.InterfaceVariable {
		final String name;
		final SimpleType type;
		int location;
		final boolean flat;
		final boolean explicitLocation;
		final int locationSpan;

		VarSlot(
			final String name,
			final SimpleType type,
			final int location,
			final boolean flat,
			final boolean explicitLocation,
			final int locationSpan
		) {
			this.name = name;
			this.type = type;
			this.location = location;
			this.flat = flat;
			this.explicitLocation = explicitLocation;
			this.locationSpan = locationSpan;
		}

		@Override
		public String name() {
			return this.name;
		}

		@Override
		public SpvModule.Reflection.Type type() {
			return this.type;
		}

		@Override
		public int location() {
			return this.location;
		}

		@Override
		public void location(final int location) {
			this.location = location;
		}

		@Override
		public boolean hasDecoration(final int decoration) {
			return decoration == SPV_DECORATION_FLAT && this.flat;
		}

		@Override
		public int decoration(final int decoration) {
			return (decoration == SPV_DECORATION_FLAT && this.flat) ? 1 : 0;
		}
	}

	private static final class DescSlot implements SpvModule.Reflection.Descriptor {
		final String name;
		final SimpleType type;
		final int resourceType;
		int set;
		int binding;

		DescSlot(final String name, final SimpleType type, final int resourceType, final int set, final int binding) {
			this.name = name;
			this.type = type;
			this.resourceType = resourceType;
			this.set = set;
			this.binding = binding;
		}

		@Override
		public String name() {
			return this.name;
		}

		@Override
		public SpvModule.Reflection.Type type() {
			return this.type;
		}

		@Override
		public int resourceType() {
			return this.resourceType;
		}

		@Override
		public int descriptorSetIndex() {
			return this.set;
		}

		@Override
		public void descriptorSetIndex(final int descriptorSetIndex) {
			this.set = descriptorSetIndex;
		}

		@Override
		public int binding() {
			return this.binding;
		}

		@Override
		public void binding(final int binding) {
			this.binding = binding;
		}

		@Override
		public int inputAttachmentIndex() {
			return 0;
		}
	}

	private static final class SimpleType implements SpvModule.Reflection.Type {
		private final int baseType;
		private final int dimensions;
		private final int vectorSize;
		private final int[] arrayLengths;

		SimpleType(final int baseType, final int dimensions, final int vectorSize, final int[] arrayLengths) {
			this.baseType = baseType;
			this.dimensions = dimensions;
			this.vectorSize = vectorSize;
			this.arrayLengths = arrayLengths;
		}

		@Override
		public int baseType() {
			return this.baseType;
		}

		@Override
		public int dimensions() {
			return this.dimensions;
		}

		@Override
		public int vectorSize() {
			return this.vectorSize;
		}

		@Override
		public int arrayDimensions() {
			return this.arrayLengths.length;
		}

		@Override
		public int arrayLength(final int dimensionIndex) {
			return dimensionIndex >= 0 && dimensionIndex < this.arrayLengths.length ? this.arrayLengths[dimensionIndex] : 0;
		}
	}
}
