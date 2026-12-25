// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.blaze3d.webgl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GlslEs {
	private GlslEs() {
	}

	private static final Pattern VERSION_LINE = Pattern.compile("(?m)^[ \\t]*#[ \\t]*version[ \\t]+(\\d+)([ \\t]+\\w+)?[ \\t]*$");
	private static final Pattern EXTENSION_LINE = Pattern.compile("(?m)^[ \\t]*#[ \\t]*extension\\b.*$");
	private static final Pattern MOJ_IMPORT = Pattern.compile("#\\s*moj_import\\s*(?:\"([^\"]*)\"|<([^>]*)>)");

	private static final String[] SAMPLER_TYPES = {
		"sampler2DArray", "sampler2DShadow", "usampler2D", "isampler2D", "samplerCube", "sampler3D", "sampler2D"
	};
	private static final Pattern[] SAMPLER_TYPE_PATTERNS = new Pattern[SAMPLER_TYPES.length];
	static {
		for (int i = 0; i < SAMPLER_TYPES.length; i++) {
			SAMPLER_TYPE_PATTERNS[i] = Pattern.compile("\\b" + SAMPLER_TYPES[i] + "\\b");
		}
	}

	private static final Pattern TERRAIN_RGSS_BRANCH = Pattern.compile(
		"if \\([^)]*\\.UseRgss == 1\\)\\s*\\{\\s*vec2 param = (\\w+);\\s*vec2 param_1 = [^;]+;\\s*(\\w+) = sampleRGSS\\((\\w+), param, param_1\\);\\s*\\}\\s*else\\s*\\{[^}]*\\}"
	);

	public static final String SECTION_TABLE_BLOCK = "Web263SectionTable";
	public static final int SECTION_TABLE_ROWS = 1024;
	private static final Pattern CHUNK_SECTION_BLOCK = Pattern.compile(
		"uniform\\s+\\w+\\s*\\{\\s*ivec3\\s+ChunkPosition\\s*;\\s*float\\s+ChunkVisibility\\s*;\\s*\\}\\s*(\\w+)\\s*;"
	);

	/**
	 * The vertex shader of a terrain program's multi-draw twin (GlApi.terrainBatchReady): section origin
	 * and visibility come from a table row per draw (gl_DrawID) instead of the ChunkSection block, so
	 * one multiDrawElementsWEBGL call draws many sections. {@code translated} is a vertex shader as
	 * translate() returned it; the result is null if it has no ChunkSection block.
	 */
	public static String withSectionTable(String translated) {
		int versionEnd = translated.indexOf('\n');
		Matcher m = CHUNK_SECTION_BLOCK.matcher(translated);
		if (versionEnd < 0 || !translated.startsWith("#version 300 es") || !m.find()) {
			return null;
		}
		String pos = m.group(1) + ".ChunkPosition";
		String vis = m.group(1) + ".ChunkVisibility";
		String rest = translated.substring(m.end());
		if (!rest.contains(pos)) {
			return null;
		}
		return translated.substring(0, versionEnd + 1)
			+ "#extension GL_ANGLE_multi_draw : require\n"
			+ translated.substring(versionEnd + 1, m.end())
			+ "\nlayout(std140) uniform " + SECTION_TABLE_BLOCK + "\n{\n    ivec4 web263Rows[" + SECTION_TABLE_ROWS + "];\n};\n"
			+ rest.replace(pos, "web263Rows[gl_DrawID].xyz").replace(vis, "intBitsToFloat(web263Rows[gl_DrawID].w)");
	}

	public static String translate(String source, boolean fragmentShader) {
		if (fragmentShader && "true".equals(System.getProperty("web263.fastTerrainShader")) && source.contains("sampleRGSS(")) {
			source = TERRAIN_RGSS_BRANCH.matcher(source).replaceAll("$2 = texture($3, $1);");
		}
		source = lowerTextureBuffers(source);
		source = addExplicitIntToFloatCasts(source);
		String body;
		int versionLineEnd;
		if (source.contains("version")) {
			Matcher versionMatch = VERSION_LINE.matcher(source);
			if (versionMatch.find()) {
				body = source.substring(0, versionMatch.start()) + "#version 300 es" + source.substring(versionMatch.end());
				versionLineEnd = versionMatch.start() + "#version 300 es".length();
			} else {
				body = "#version 300 es\n" + source;
				versionLineEnd = "#version 300 es".length();
			}
		} else {
			body = "#version 300 es\n" + source;
			versionLineEnd = "#version 300 es".length();
		}

		if (body.contains("extension")) {
			body = EXTENSION_LINE.matcher(body).replaceAll("");
		}

		StringBuilder precision = new StringBuilder();
		precision.append("precision highp float;\n");
		precision.append("precision highp int;\n");
		if (body.contains("sampler")) {
			for (int i = 0; i < SAMPLER_TYPES.length; i++) {
				String type = SAMPLER_TYPES[i];
				if (body.contains(type) && SAMPLER_TYPE_PATTERNS[i].matcher(body).find()) {
					precision.append("precision highp ").append(type).append(";\n");
				}
			}
		}

		int insertAt = body.indexOf('\n', versionLineEnd);
		insertAt = (insertAt < 0) ? body.length() : insertAt + 1;
		return body.substring(0, insertAt) + precision + body.substring(insertAt);
	}

	private static final Pattern LIGHTMAP_UV_DIV = Pattern.compile("\\buv\\s*/\\s*256\\.0");
	private static final Pattern VERTEX_ID_DIV = Pattern.compile(
		"\\(\\s*gl_VertexID\\s*(>>|<<|[-+*])\\s*(\\w+)\\s*\\)\\s*/\\s*(\\d+\\.\\d*)"
	);
	private static final Pattern TEXTURE_LOD_CALL = Pattern.compile(
		"\\btextureLod\\s*\\(([^(),]+),([^(),]+),\\s*([^(),\\s]+)\\s*\\)"
	);
	private static final Pattern CHUNK_OFFSET = Pattern.compile(
		"\\(\\s*ChunkPosition\\s*-\\s*CameraBlockPos\\s*\\)"
	);
	private static final Pattern TEXTURE_SIZE_DIV = Pattern.compile("/\\s*TextureSize\\b");
	private static final Pattern LIGHTMAP_LEVEL = Pattern.compile(
		"floor\\((texCoord\\.[xy])\\s*\\*\\s*16\\)\\s*/\\s*15\\b"
	);
	private static final Pattern FOG_INT_LITERAL = Pattern.compile(
		"linear_fog_value\\(([^(),]+),\\s*(\\d+),"
	);

	static String addExplicitIntToFloatCasts(String source) {
		if (source.contains("256.0") && source.contains("uv")) {
			source = LIGHTMAP_UV_DIV.matcher(source).replaceAll("vec2(uv) / 256.0");
		}
		if (source.contains("gl_VertexID")) {
			source = VERTEX_ID_DIV.matcher(source).replaceAll("float(gl_VertexID $1 $2) / $3");
		}
		if (source.contains("ChunkPosition")) {
			source = CHUNK_OFFSET.matcher(source).replaceAll("vec3(ChunkPosition - CameraBlockPos)");
		}
		if (source.contains("TextureSize")) {
			source = TEXTURE_SIZE_DIV.matcher(source).replaceAll("/ vec2(TextureSize)");
		}
		if (source.contains("texCoord.")) {
			source = LIGHTMAP_LEVEL.matcher(source).replaceAll("floor($1 * 16.0) / 15.0");
		}
		if (source.contains("linear_fog_value(")) {
			source = FOG_INT_LITERAL.matcher(source).replaceAll("linear_fog_value($1, $2.0,");
		}
		if (source.contains("textureLod")) {
			source = TEXTURE_LOD_CALL.matcher(source).replaceAll("textureLod($1,$2, float($3))");
		}
		source = fixImplicitIntToFloat(source);
		return source;
	}

	private static final int TOK_IDENT = 1;
	private static final int TOK_INT = 2;
	private static final int TOK_FLOAT = 3;
	private static final int TOK_OP = 4;

	private static boolean isGlslFloatType(String t) {
		return "float".equals(t) || "vec2".equals(t) || "vec3".equals(t) || "vec4".equals(t);
	}

	private static boolean isGlslFloatVecType(String t) {
		return "vec2".equals(t) || "vec3".equals(t) || "vec4".equals(t);
	}

	private static boolean isGlslIntVecType(String t) {
		return "ivec2".equals(t) || "ivec3".equals(t) || "ivec4".equals(t)
			|| "uvec2".equals(t) || "uvec3".equals(t) || "uvec4".equals(t);
	}

	private static boolean isGlslScalarIntType(String t) {
		return "int".equals(t) || "uint".equals(t);
	}

	private static String matchingFloatVecForIntVec(String intType, String floatType) {
		if ("ivec2".equals(intType) || "uvec2".equals(intType)) {
			return "vec2".equals(floatType) || "float".equals(floatType) ? "vec2" : null;
		}
		if ("ivec3".equals(intType) || "uvec3".equals(intType)) {
			return "vec3".equals(floatType) || "float".equals(floatType) ? "vec3" : null;
		}
		if ("ivec4".equals(intType) || "uvec4".equals(intType)) {
			return "vec4".equals(floatType) || "float".equals(floatType) ? "vec4" : null;
		}
		return null;
	}

	private static String glslKnownType(String s) {
		switch (s) {
			case "float": case "vec2": case "vec3": case "vec4":
			case "int": case "uint": case "ivec2": case "ivec3": case "ivec4":
			case "uvec2": case "uvec3": case "uvec4":
			case "bool": case "bvec2": case "bvec3": case "bvec4":
			case "mat2": case "mat3": case "mat4":
			case "mat2x3": case "mat2x4": case "mat3x2": case "mat3x4": case "mat4x2": case "mat4x3":
			case "sampler2D": case "sampler3D": case "samplerCube":
			case "sampler2DArray": case "sampler2DShadow":
			case "isampler2D": case "usampler2D": case "isampler3D": case "usampler3D":
			case "isampler2DArray": case "usampler2DArray": case "samplerCubeShadow":
				return s;
			default:
				return null;
		}
	}

	private static boolean isGlslQualifier(String s) {
		switch (s) {
			case "const": case "in": case "out": case "inout": case "uniform":
			case "highp": case "mediump": case "lowp":
			case "flat": case "smooth": case "centroid": case "invariant": case "noperspective":
				return true;
			default:
				return false;
		}
	}

	private static String floatBuiltinReturnType(String fn) {
		switch (fn) {
			case "float": case "sin": case "cos": case "tan": case "asin": case "acos": case "atan":
			case "sinh": case "cosh": case "tanh": case "asinh": case "acosh": case "atanh":
			case "pow": case "exp": case "log": case "exp2": case "log2":
			case "sqrt": case "inversesqrt": case "floor": case "ceil": case "trunc": case "round":
			case "roundEven": case "fract": case "length": case "distance": case "dot":
			case "smoothstep": case "step": case "mix": case "dFdx": case "dFdy": case "fwidth":
			case "normalize": case "reflect": case "refract":
				return "float";
			case "vec2":
				return "vec2";
			case "vec3": case "cross":
				return "vec3";
			case "vec4": case "texture": case "textureLod": case "textureGrad":
			case "textureOffset": case "textureProj": case "textureLodOffset": case "textureProjOffset":
				return "vec4";
			default:
				return null;
		}
	}

	private static boolean isSwizzle(String s) {
		int len = s.length();
		if (len < 1 || len > 4) {
			return false;
		}
		int set = 0;
		for (int i = 0; i < len; i++) {
			char c = s.charAt(i);
			int g;
			if (c == 'x' || c == 'y' || c == 'z' || c == 'w') g = 1;
			else if (c == 'r' || c == 'g' || c == 'b' || c == 'a') g = 2;
			else if (c == 's' || c == 't' || c == 'p' || c == 'q') g = 3;
			else return false;
			if (set == 0) set = g;
			else if (set != g) return false;
		}
		return true;
	}

	private static String swizzleFloatType(int len) {
		switch (len) {
			case 1: return "float";
			case 2: return "vec2";
			case 3: return "vec3";
			case 4: return "vec4";
			default: return null;
		}
	}

	private static String lookupScopeType(ArrayList<HashMap<String, String>> scopes, String name) {
		for (int s = scopes.size() - 1; s >= 0; s--) {
			String t = scopes.get(s).get(name);
			if (t != null) {
				return t;
			}
		}
		return null;
	}

	private static void recordFieldType(HashMap<String, String> fields, String name, String type) {
		String prev = fields.get(name);
		if (prev == null) {
			fields.put(name, type);
		} else if (!prev.equals(type)) {
			fields.put(name, "");
		}
	}

	private static int matchForward(String[] tok, int openIdx, String open, String close) {
		int depth = 1;
		for (int j = openIdx + 1; j < tok.length; j++) {
			if (open.equals(tok[j])) depth++;
			else if (close.equals(tok[j])) {
				depth--;
				if (depth == 0) return j;
			}
		}
		return -1;
	}

	private static int matchBackward(String[] tok, int closeIdx, String open, String close) {
		int depth = 1;
		for (int j = closeIdx - 1; j >= 0; j--) {
			if (close.equals(tok[j])) depth++;
			else if (open.equals(tok[j])) {
				depth--;
				if (depth == 0) return j;
			}
		}
		return -1;
	}

	private static boolean isTighterThanAddSub(String op) {
		return "*".equals(op) || "/".equals(op) || "%".equals(op)
			|| "<<".equals(op) || ">>".equals(op) || "&".equals(op) || "^".equals(op) || "|".equals(op);
	}

	private static boolean isIntOnlyNeighborOp(String op) {
		return "%".equals(op) || "<<".equals(op) || ">>".equals(op)
			|| "&".equals(op) || "^".equals(op) || "|".equals(op);
	}

	private static String exprTypeEndingAt(
		int idx, int[] kind, String[] tok,
		ArrayList<HashMap<String, String>> scopes,
		HashMap<String, String> fields,
		HashMap<String, String> funcReturns,
		String[] castTypeAt
	) {
		if (idx < 0) return null;
		if (castTypeAt[idx] != null) return castTypeAt[idx];
		if (kind[idx] == TOK_FLOAT) return "float";
		if (kind[idx] == TOK_IDENT) {
			if (idx >= 2 && ".".equals(tok[idx - 1])) {
				String base = exprTypeEndingAt(idx - 2, kind, tok, scopes, fields, funcReturns, castTypeAt);
				if (isGlslFloatVecType(base) && isSwizzle(tok[idx])) {
					return swizzleFloatType(tok[idx].length());
				}
				if (isGlslIntVecType(base) && isSwizzle(tok[idx])) {
					return null;
				}
				String ft = fields.get(tok[idx]);
				return (ft != null && !ft.isEmpty()) ? ft : null;
			}
			return lookupScopeType(scopes, tok[idx]);
		}
		if ("]".equals(tok[idx])) {
			int open = matchBackward(tok, idx, "[", "]");
			return open > 0 ? exprTypeEndingAt(open - 1, kind, tok, scopes, fields, funcReturns, castTypeAt) : null;
		}
		if (")".equals(tok[idx])) {
			int open = matchBackward(tok, idx, "(", ")");
			if (open < 0) return null;
			if (open > 0 && kind[open - 1] == TOK_IDENT) {
				String fn = tok[open - 1];
				String bt = floatBuiltinReturnType(fn);
				if (bt != null) return bt;
				String fr = funcReturns.get(fn);
				if (fr != null) return fr;
				return null;
			}
			// Parenthesized sub-expression: infer float/vec type from top-level operands inside.
			String best = null;
			int depth = 0;
			for (int j = open + 1; j < idx; j++) {
				if ("(".equals(tok[j]) || "[".equals(tok[j])) {
					depth++;
					continue;
				}
				if (")".equals(tok[j]) || "]".equals(tok[j])) {
					depth--;
					if (depth == 0) {
						String sub = exprTypeEndingAt(j, kind, tok, scopes, fields, funcReturns, castTypeAt);
						if (isGlslFloatType(sub) && (best == null || "float".equals(best))) best = sub;
					}
					continue;
				}
				if (depth > 0) continue;
				if (",".equals(tok[j])) return null;
				if (kind[j] == TOK_FLOAT) {
					if (best == null) best = "float";
				} else if (kind[j] == TOK_IDENT && (j + 1 >= idx || !"(".equals(tok[j + 1]))) {
					String sub = exprTypeEndingAt(j, kind, tok, scopes, fields, funcReturns, castTypeAt);
					if (isGlslFloatType(sub) && (best == null || "float".equals(best))) best = sub;
				}
			}
			return best;
		}
		return null;
	}

	private static String exprTypeStartingAt(
		int idx, int[] kind, String[] tok,
		ArrayList<HashMap<String, String>> scopes,
		HashMap<String, String> fields,
		HashMap<String, String> funcReturns,
		String[] castTypeAt
	) {
		int n = tok.length;
		while (idx < n && ("+".equals(tok[idx]) || "-".equals(tok[idx]))) {
			idx++;
		}
		if (idx >= n) return null;
		int endIdx;
		if ("(".equals(tok[idx])) {
			endIdx = matchForward(tok, idx, "(", ")");
			if (endIdx < 0) return null;
		} else if (kind[idx] == TOK_FLOAT) {
			return "float";
		} else if (kind[idx] == TOK_IDENT) {
			if (idx + 1 < n && "(".equals(tok[idx + 1])) {
				endIdx = matchForward(tok, idx + 1, "(", ")");
				if (endIdx < 0) return null;
			} else {
				endIdx = idx;
			}
		} else {
			return null;
		}
		// Advance past postfix [..] and .field/.swizzle chains.
		while (endIdx + 1 < n) {
			if ("[".equals(tok[endIdx + 1])) {
				int close = matchForward(tok, endIdx + 1, "[", "]");
				if (close < 0) break;
				endIdx = close;
			} else if (".".equals(tok[endIdx + 1]) && endIdx + 2 < n && kind[endIdx + 2] == TOK_IDENT) {
				endIdx += 2;
			} else {
				break;
			}
		}
		return exprTypeEndingAt(endIdx, kind, tok, scopes, fields, funcReturns, castTypeAt);
	}

	/**
	 * Rewrites desktop GLSL implicit int/ivec -> float/vec conversions that WebGL2 GLSL ES 3.00 rejects:
	 *  - vec2/vec3 initialization or assignment from textureSize(...) (ivec2/ivec3 -> vec2/vec3)
	 *  - float/vec binary arithmetic (+, -, *, /) and compound assignments with int literals or int variables
	 *  - float variable initialization/assignment from a bare integer literal (e.g. const float x = 2;)
	 */
	static String fixImplicitIntToFloat(String source) {
		final int len = source.length();
		int cap = Math.max(64, len / 4);
		int[] kind = new int[cap];
		int[] start = new int[cap];
		int[] end = new int[cap];
		int n = 0;

		boolean lineStart = true;
		int p = 0;
		while (p < len) {
			char c = source.charAt(p);
			if (c == '\n') {
				lineStart = true;
				p++;
				continue;
			}
			if (c == ' ' || c == '\t' || c == '\r' || c == '\f') {
				p++;
				continue;
			}
			// Preprocessor directive: skip verbatim to end of logical line.
			if (lineStart && c == '#') {
				p++;
				while (p < len) {
					char ch = source.charAt(p);
					if (ch == '\\' && p + 1 < len) {
						p++;
						if (source.charAt(p) == '\r' && p + 1 < len && source.charAt(p + 1) == '\n') p++;
						p++;
						continue;
					}
					if (ch == '\n') {
						p++;
						break;
					}
					p++;
				}
				lineStart = true;
				continue;
			}
			// Line comment.
			if (c == '/' && p + 1 < len && source.charAt(p + 1) == '/') {
				p += 2;
				while (p < len && source.charAt(p) != '\n') p++;
				continue;
			}
			// Block comment.
			if (c == '/' && p + 1 < len && source.charAt(p + 1) == '*') {
				p += 2;
				while (p + 1 < len && !(source.charAt(p) == '*' && source.charAt(p + 1) == '/')) {
					if (source.charAt(p) == '\n') lineStart = true;
					p++;
				}
				p = Math.min(len, p + 2);
				continue;
			}
			lineStart = false;
			if (n == cap) {
				cap *= 2;
				kind = java.util.Arrays.copyOf(kind, cap);
				start = java.util.Arrays.copyOf(start, cap);
				end = java.util.Arrays.copyOf(end, cap);
			}
			int tokStart = p;
			int tokKind;
			if (Character.isLetter(c) || c == '_') {
				p++;
				while (p < len && isIdentChar(source.charAt(p))) p++;
				tokKind = TOK_IDENT;
			} else if (Character.isDigit(c) || (c == '.' && p + 1 < len && Character.isDigit(source.charAt(p + 1)))) {
				boolean isFloat = (c == '.');
				boolean isHex = false;
				boolean isUint = false;
				if (c == '0' && p + 1 < len && (source.charAt(p + 1) == 'x' || source.charAt(p + 1) == 'X')) {
					isHex = true;
					p += 2;
					while (p < len && isIdentChar(source.charAt(p))) p++;
				} else {
					p++;
					while (p < len && Character.isDigit(source.charAt(p))) p++;
					if (!isFloat && p < len && source.charAt(p) == '.') {
						isFloat = true;
						p++;
						while (p < len && Character.isDigit(source.charAt(p))) p++;
					}
					if (p < len && (source.charAt(p) == 'e' || source.charAt(p) == 'E')) {
						isFloat = true;
						p++;
						if (p < len && (source.charAt(p) == '+' || source.charAt(p) == '-')) p++;
						while (p < len && Character.isDigit(source.charAt(p))) p++;
					}
					if (p < len && (source.charAt(p) == 'f' || source.charAt(p) == 'F')) {
						isFloat = true;
						p++;
					} else if (!isFloat && p < len && (source.charAt(p) == 'u' || source.charAt(p) == 'U')) {
						isUint = true;
						p++;
					}
				}
				tokKind = isFloat ? TOK_FLOAT : ((isHex || isUint) ? TOK_OP : TOK_INT);
			} else {
				p++;
				if (p < len) {
					char c2 = source.charAt(p);
					if ((c == '+' && (c2 == '=' || c2 == '+'))
						|| (c == '-' && (c2 == '=' || c2 == '-'))
						|| (c == '*' && c2 == '=')
						|| (c == '/' && c2 == '=')
						|| (c == '=' && c2 == '=')
						|| (c == '!' && c2 == '=')
						|| (c == '<' && (c2 == '=' || c2 == '<'))
						|| (c == '>' && (c2 == '=' || c2 == '>'))
						|| (c == '&' && c2 == '&')
						|| (c == '|' && c2 == '|')) {
						p++;
					}
				}
				tokKind = TOK_OP;
			}
			kind[n] = tokKind;
			start[n] = tokStart;
			end[n] = p;
			n++;
		}
		if (n == 0) {
			return source;
		}
		String[] tok = new String[n];
		for (int i = 0; i < n; i++) {
			tok[i] = source.substring(start[i], end[i]);
		}

		ArrayList<HashMap<String, String>> scopes = new ArrayList<>();
		HashMap<String, String> global = new HashMap<>();
		global.put("gl_FragCoord", "vec4");
		global.put("gl_PointCoord", "vec2");
		global.put("gl_Position", "vec4");
		global.put("gl_FragDepth", "float");
		global.put("gl_PointSize", "float");
		global.put("gl_VertexID", "int");
		global.put("gl_InstanceID", "int");
		global.put("gl_VertexIndex", "int");
		global.put("gl_InstanceIndex", "int");
		scopes.add(global);
		HashMap<String, String> fields = new HashMap<>();
		HashMap<String, String> funcReturns = new HashMap<>();
		HashMap<String, String> pendingParams = null;

		String[] prefix = new String[n];
		String[] suffix = new String[n];
		String[] castTypeAt = new String[n];
		boolean changed = false;

		boolean atStmtStart = true;
		for (int i = 0; i < n; i++) {
			String t = tok[i];
			if ("{".equals(t)) {
				scopes.add(pendingParams != null ? pendingParams : new HashMap<>());
				pendingParams = null;
				atStmtStart = true;
				continue;
			}
			if ("}".equals(t)) {
				if (scopes.size() > 1) {
					scopes.remove(scopes.size() - 1);
				}
				atStmtStart = true;
				continue;
			}
			if (";".equals(t)) {
				atStmtStart = true;
				continue;
			}

			// Parse declarations at statement start (or inside `for (<decl>; ...)`).
			if (atStmtStart || ("(".equals(t) && i > 0 && "for".equals(tok[i - 1]))) {
				int d = atStmtStart ? i : i + 1;
				boolean sawUniform = false;
				while (d < n) {
					if ("layout".equals(tok[d]) && d + 1 < n && "(".equals(tok[d + 1])) {
						int close = matchForward(tok, d + 1, "(", ")");
						if (close < 0) break;
						d = close + 1;
						continue;
					}
					if (isGlslQualifier(tok[d])) {
						if ("uniform".equals(tok[d])) sawUniform = true;
						d++;
						continue;
					}
					break;
				}
				// Uniform block or struct definition: record its member types.
				if (d < n && ("struct".equals(tok[d]) || (sawUniform && kind[d] == TOK_IDENT && d + 1 < n && "{".equals(tok[d + 1])))) {
					boolean isUbo = sawUniform && !"struct".equals(tok[d]);
					int brace = isUbo ? d + 1 : (d + 1 < n && "{".equals(tok[d + 1]) ? d + 1 : (d + 2 < n && "{".equals(tok[d + 2]) ? d + 2 : -1));
					if (brace >= 0) {
						int close = matchForward(tok, brace, "{", "}");
						if (close > brace) {
							boolean uninstancedUbo = isUbo && close + 1 < n && ";".equals(tok[close + 1]);
							int m = brace + 1;
							while (m < close) {
								while (m < close) {
									if ("layout".equals(tok[m]) && m + 1 < close && "(".equals(tok[m + 1])) {
										int lc = matchForward(tok, m + 1, "(", ")");
										if (lc < 0 || lc >= close) break;
										m = lc + 1;
										continue;
									}
									if (isGlslQualifier(tok[m])) {
										m++;
										continue;
									}
									break;
								}
								String mt = m < close ? glslKnownType(tok[m]) : null;
								if (mt != null && m + 1 < close && kind[m + 1] == TOK_IDENT) {
									int mv = m + 1;
									int dep = 0;
									while (mv < close && !";".equals(tok[mv])) {
										if (dep == 0 && kind[mv] == TOK_IDENT && (mv == m + 1 || ",".equals(tok[mv - 1]))) {
											recordFieldType(fields, tok[mv], mt);
											if (uninstancedUbo) {
												global.put(tok[mv], mt);
											}
										} else if ("(".equals(tok[mv]) || "[".equals(tok[mv])) {
											dep++;
										} else if (")".equals(tok[mv]) || "]".equals(tok[mv])) {
											dep--;
										}
										mv++;
									}
									m = mv + 1;
								} else {
									while (m < close && !";".equals(tok[m])) m++;
									m++;
								}
							}
							i = close;
							atStmtStart = false;
							continue;
						}
					}
				}
				// Variable or function declaration.
				String declType = d < n ? glslKnownType(tok[d]) : null;
				if (declType != null && d + 1 < n && kind[d + 1] == TOK_IDENT) {
					String name = tok[d + 1];
					if (d + 2 < n && "(".equals(tok[d + 2])) {
						// Function declaration or definition.
						int close = matchForward(tok, d + 2, "(", ")");
						if (close > d + 2) {
							if (isGlslFloatType(declType)) {
								funcReturns.put(name, declType);
							}
							if (close + 1 < n && "{".equals(tok[close + 1])) {
								pendingParams = new HashMap<>();
								int pm = d + 3;
								while (pm < close) {
									while (pm < close && isGlslQualifier(tok[pm])) pm++;
									String pt = pm < close ? glslKnownType(tok[pm]) : null;
									if (pt != null && pm + 1 < close && kind[pm + 1] == TOK_IDENT) {
										pendingParams.put(tok[pm + 1], pt);
									}
									while (pm < close && !",".equals(tok[pm])) pm++;
									pm++;
								}
							}
							i = close;
							atStmtStart = false;
							continue;
						}
					} else {
						// Variable declaration (possibly multi-declarator `vec2 a = ..., b = ...;`).
						HashMap<String, String> cur = scopes.get(scopes.size() - 1);
						cur.put(name, declType);
						int scan = d + 2;
						int dep = 0;
						while (scan < n && !(dep == 0 && ";".equals(tok[scan]))) {
							if ("(".equals(tok[scan]) || "[".equals(tok[scan]) || "{".equals(tok[scan])) dep++;
							else if (")".equals(tok[scan]) || "]".equals(tok[scan]) || "}".equals(tok[scan])) dep--;
							else if (dep == 0 && ",".equals(tok[scan]) && scan + 1 < n && kind[scan + 1] == TOK_IDENT) {
								cur.put(tok[scan + 1], declType);
							}
							scan++;
						}
					}
				}
				atStmtStart = false;
			}

			// 1. Implicit ivec2/ivec3 -> vec2/vec3/float from textureSize(...).
			if (kind[i] == TOK_IDENT && "textureSize".equals(t) && i + 1 < n && "(".equals(tok[i + 1])) {
				boolean alreadyCast = i >= 2 && "(".equals(tok[i - 1])
					&& ("vec2".equals(tok[i - 2]) || "vec3".equals(tok[i - 2]) || "vec4".equals(tok[i - 2])
						|| "float".equals(tok[i - 2]) || "ivec2".equals(tok[i - 2]) || "ivec3".equals(tok[i - 2]));
				int close = matchForward(tok, i + 1, "(", ")");
				if (!alreadyCast && close > i + 1) {
					int endExpr = close;
					int swizLen = 0;
					if (close + 2 < n && ".".equals(tok[close + 1]) && kind[close + 2] == TOK_IDENT && isSwizzle(tok[close + 2])) {
						endExpr = close + 2;
						swizLen = tok[close + 2].length();
					}
					String cast = null;
					if (i > 0 && "=".equals(tok[i - 1])) {
						String lhsType = exprTypeEndingAt(i - 2, kind, tok, scopes, fields, funcReturns, castTypeAt);
						if (isGlslFloatType(lhsType)) {
							cast = swizLen > 0 ? swizzleFloatType(swizLen) : lhsType;
						}
					} else {
						String other = null;
						if (i > 0 && ("+".equals(tok[i - 1]) || "-".equals(tok[i - 1]) || "*".equals(tok[i - 1]) || "/".equals(tok[i - 1]))) {
							other = exprTypeEndingAt(i - 2, kind, tok, scopes, fields, funcReturns, castTypeAt);
						} else if (endExpr + 1 < n && ("+".equals(tok[endExpr + 1]) || "-".equals(tok[endExpr + 1]) || "*".equals(tok[endExpr + 1]) || "/".equals(tok[endExpr + 1]))) {
							other = exprTypeStartingAt(endExpr + 2, kind, tok, scopes, fields, funcReturns, castTypeAt);
						}
						if (isGlslFloatType(other)) {
							if (swizLen > 0) {
								cast = swizzleFloatType(swizLen);
							} else if ("vec2".equals(other) || "vec3".equals(other)) {
								cast = other;
							} else {
								String sampType = (i + 2 < close && kind[i + 2] == TOK_IDENT)
									? lookupScopeType(scopes, tok[i + 2]) : null;
								cast = (sampType != null && (sampType.contains("3D") || sampType.contains("Array")))
									? "vec3" : "vec2";
							}
						}
					}
					if (cast != null && prefix[i] == null && suffix[endExpr] == null) {
						prefix[i] = cast + "(";
						suffix[endExpr] = ")";
						castTypeAt[endExpr] = cast;
						changed = true;
					}
				}
				continue;
			}

			// 2. Direct float assignment / compound arithmetic assignment with bare integer literal or int var.
			if ("=".equals(t) || "+=".equals(t) || "-=".equals(t) || "*=".equals(t) || "/=".equals(t)) {
				boolean compound = t.length() == 2;
				String lhsType = exprTypeEndingAt(i - 1, kind, tok, scopes, fields, funcReturns, castTypeAt);
				if (compound ? isGlslFloatType(lhsType) : "float".equals(lhsType)) {
					int r = i + 1;
					if (r < n && ("+".equals(tok[r]) || "-".equals(tok[r]))) r++;
					if (r < n && r + 1 < n && (";".equals(tok[r + 1]) || ",".equals(tok[r + 1]) || ")".equals(tok[r + 1]))) {
						if (kind[r] == TOK_INT && suffix[r] == null) {
							suffix[r] = ".0";
							kind[r] = TOK_FLOAT;
							changed = true;
						} else if (compound && kind[r] == TOK_IDENT && prefix[r] == null && suffix[r] == null) {
							String rt = lookupScopeType(scopes, tok[r]);
							if (isGlslScalarIntType(rt)) {
								prefix[r] = "float(";
								suffix[r] = ")";
								kind[r] = TOK_FLOAT;
								changed = true;
							} else {
								String cast = matchingFloatVecForIntVec(rt, lhsType);
								if (cast != null) {
									prefix[r] = cast + "(";
									suffix[r] = ")";
									changed = true;
								}
							}
						}
					}
				}
				continue;
			}

			// 3. Binary arithmetic (+, -, *, /) mixing float/vec and int/ivec.
			if ("+".equals(t) || "-".equals(t) || "*".equals(t) || "/".equals(t)) {
				if (i == 0 || i + 1 >= n) continue;
				int prevKind = kind[i - 1];
				boolean binary = prevKind == TOK_IDENT || prevKind == TOK_INT || prevKind == TOK_FLOAT
					|| ")".equals(tok[i - 1]) || "]".equals(tok[i - 1]);
				if (!binary) continue;
				boolean addSub = "+".equals(t) || "-".equals(t);
				String lhsType = exprTypeEndingAt(i - 1, kind, tok, scopes, fields, funcReturns, castTypeAt);
				if (isGlslFloatType(lhsType)) {
					int r = i + 1;
					if (r < n && ("+".equals(tok[r]) || "-".equals(tok[r]))) r++;
					if (r >= n) continue;
					String nextAfter = r + 1 < n ? tok[r + 1] : "";
					if (addSub ? isTighterThanAddSub(nextAfter) : isIntOnlyNeighborOp(nextAfter)) continue;
					if (kind[r] == TOK_INT && suffix[r] == null) {
						suffix[r] = ".0";
						kind[r] = TOK_FLOAT;
						changed = true;
					} else if (kind[r] == TOK_IDENT && !"(".equals(nextAfter) && !"[".equals(nextAfter) && !".".equals(nextAfter)
						&& prefix[r] == null && suffix[r] == null) {
						String rt = lookupScopeType(scopes, tok[r]);
						if (isGlslScalarIntType(rt)) {
							prefix[r] = "float(";
							suffix[r] = ")";
							kind[r] = TOK_FLOAT;
							changed = true;
						} else {
							String cast = matchingFloatVecForIntVec(rt, lhsType);
							if (cast != null) {
								prefix[r] = cast + "(";
								suffix[r] = ")";
								changed = true;
							}
						}
					}
				} else {
					String rhsType = exprTypeStartingAt(i + 1, kind, tok, scopes, fields, funcReturns, castTypeAt);
					if (isGlslFloatType(rhsType)) {
						int l = i - 1;
						int beforeL = l - 1;
						if (beforeL >= 0 && ("+".equals(tok[beforeL]) || "-".equals(tok[beforeL]))) {
							boolean unary = beforeL == 0 || !(kind[beforeL - 1] == TOK_IDENT || kind[beforeL - 1] == TOK_INT
								|| kind[beforeL - 1] == TOK_FLOAT || ")".equals(tok[beforeL - 1]) || "]".equals(tok[beforeL - 1]));
							if (unary) beforeL--;
						}
						String prevBefore = beforeL >= 0 ? tok[beforeL] : "";
						if (".".equals(prevBefore) || (addSub ? isTighterThanAddSub(prevBefore) : isIntOnlyNeighborOp(prevBefore))) {
							continue;
						}
						if (kind[l] == TOK_INT && suffix[l] == null) {
							suffix[l] = ".0";
							kind[l] = TOK_FLOAT;
							changed = true;
						} else if (kind[l] == TOK_IDENT && !".".equals(prevBefore)
							&& prefix[l] == null && suffix[l] == null) {
							String lt = lookupScopeType(scopes, tok[l]);
							if (isGlslScalarIntType(lt)) {
								prefix[l] = "float(";
								suffix[l] = ")";
								kind[l] = TOK_FLOAT;
								changed = true;
							} else {
								String cast = matchingFloatVecForIntVec(lt, rhsType);
								if (cast != null) {
									prefix[l] = cast + "(";
									suffix[l] = ")";
									changed = true;
								}
							}
						}
					}
				}
			}
		}

		if (!changed) {
			return source;
		}
		StringBuilder out = new StringBuilder(len + 64);
		int pos = 0;
		for (int i = 0; i < n; i++) {
			if (prefix[i] != null || suffix[i] != null) {
				out.append(source, pos, start[i]);
				if (prefix[i] != null) out.append(prefix[i]);
				out.append(source, start[i], end[i]);
				if (suffix[i] != null) out.append(suffix[i]);
				pos = end[i];
			}
		}
		return out.append(source, pos, len).toString();
	}

	private static final Pattern SAMPLER_BUFFER_DECL = Pattern.compile(
		"(?m)^([ \\t]*uniform[ \\t]+)(?:(?:highp|mediump|lowp)[ \\t]+)?([iu]?)samplerBuffer([ \\t]+)(\\w+)([ \\t]*;[ \\t]*)$"
	);

	static String lowerTextureBuffers(String source) {
		if (!source.contains("samplerBuffer")) {
			return source;
		}
		Matcher decl = SAMPLER_BUFFER_DECL.matcher(source);
		java.util.ArrayList<String> samplers = null;
		StringBuilder rewritten = new StringBuilder(source.length() + 32);
		int from = 0;
		while (decl.find()) {
			if (samplers == null) {
				samplers = new java.util.ArrayList<>(2);
			}
			samplers.add(decl.group(4));
			rewritten.append(source, from, decl.start())
				.append(decl.group(1))
				.append("highp ")
				.append(decl.group(2))
				.append("sampler2D")
				.append(decl.group(3))
				.append(decl.group(4))
				.append(decl.group(5));
			from = decl.end();
		}
		if (samplers == null) {
			return source;
		}
		rewritten.append(source, from, source.length());
		String out = rewritten.toString();
		if (out.contains("texelFetch")) {
			for (int i = 0; i < samplers.size(); i++) {
				out = rewriteBufferTexelFetch(out, samplers.get(i));
			}
		}
		return out;
	}

	private static boolean isIdentChar(char c) {
		return Character.isLetterOrDigit(c) || c == '_';
	}

	private static String rewriteBufferTexelFetch(String source, String sampler) {
		final String fn = "texelFetch";
		final int fnLen = fn.length();
		final int sLen = sampler.length();
		final int srcLen = source.length();
		StringBuilder out = new StringBuilder(srcLen + 64);
		int from = 0;
		int at;
		while ((at = source.indexOf(fn, from)) >= 0) {
			if (at > 0 && isIdentChar(source.charAt(at - 1))) {
				out.append(source, from, at + fnLen);
				from = at + fnLen;
				continue;
			}
			int p = at + fnLen;
			while (p < srcLen && Character.isWhitespace(source.charAt(p))) {
				p++;
			}
			if (p >= srcLen || source.charAt(p) != '(') {
				out.append(source, from, at + fnLen);
				from = at + fnLen;
				continue;
			}
			int openParen = p;
			p++;
			while (p < srcLen && Character.isWhitespace(source.charAt(p))) {
				p++;
			}
			if (p + sLen > srcLen || !source.regionMatches(p, sampler, 0, sLen)
				|| (p + sLen < srcLen && isIdentChar(source.charAt(p + sLen)))) {
				out.append(source, from, openParen + 1);
				from = openParen + 1;
				continue;
			}
			p += sLen;
			while (p < srcLen && Character.isWhitespace(source.charAt(p))) {
				p++;
			}
			if (p >= srcLen || source.charAt(p) != ',') {
				out.append(source, from, openParen + 1);
				from = openParen + 1;
				continue;
			}
			int commaPos = p;
			int depth = 1;
			int i = commaPos + 1;
			boolean extraComma = false;
			while (i < srcLen && depth > 0) {
				char c = source.charAt(i);
				if (c == '(') {
					depth++;
				} else if (c == ')') {
					depth--;
					if (depth == 0) {
						break;
					}
				} else if (c == ',' && depth == 1) {
					extraComma = true;
				}
				i++;
			}
			if (depth != 0 || extraComma) {
				out.append(source, from, openParen + 1);
				from = openParen + 1;
				continue;
			}
			String idxExpr = source.substring(commaPos + 1, i).trim();
			if (idxExpr.contains(fn)) {
				idxExpr = rewriteBufferTexelFetch(idxExpr, sampler);
			}
			out.append(source, from, at)
				.append("texelFetch(").append(sampler)
				.append(", ivec2((").append(idxExpr).append(") % textureSize(").append(sampler).append(", 0).x, (")
				.append(idxExpr).append(") / textureSize(").append(sampler).append(", 0).x), 0)");
			from = i + 1;
		}
		return out.append(source, from, srcLen).toString();
	}

	public static String resolveImports(String source, Function<String, String> loader) {
		if (!source.contains("moj_import")) {
			return source;
		}
		return resolveImports(source, loader, "minecraft:", new HashSet<>());
	}

	private static String resolveImports(String source, Function<String, String> loader, String currentDir, Set<String> imported) {
		if (!source.contains("moj_import")) {
			return source;
		}
		Matcher m = MOJ_IMPORT.matcher(source);
		StringBuilder out = new StringBuilder();
		int last = 0;
		while (m.find()) {
			out.append(source, last, m.start());
			last = m.end();

			String quoted = m.group(1);
			String resolvedPath;
			if (quoted != null) {
				resolvedPath = normalize(currentDir + quoted);
			} else {
				String path = m.group(2);
				int colon = path.indexOf(':');
				String namespace = colon >= 0 ? path.substring(0, colon) : "minecraft";
				String rest = colon >= 0 ? path.substring(colon + 1) : path;
				resolvedPath = namespace + ":include/" + rest;
			}

			if (!imported.add(resolvedPath)) {
				continue;
			}
			String content = loader.apply(resolvedPath);
			if (content == null) {
				throw new IllegalArgumentException("Missing #moj_import: " + resolvedPath);
			}
			String nested = commentOutVersionLines(resolveImports(content, loader, dirOf(resolvedPath), imported));
			out.append(nested);
			if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
				out.append('\n');
			}
		}
		out.append(source, last, source.length());
		return out.toString();
	}

	private static String commentOutVersionLines(String s) {
		if (!s.contains("version")) {
			return s;
		}
		Matcher vm = VERSION_LINE.matcher(s);
		StringBuilder sb = new StringBuilder();
		int last = 0;
		while (vm.find()) {
			sb.append(s, last, vm.start());
			sb.append("/*").append(vm.group()).append("*/");
			last = vm.end();
		}
		sb.append(s, last, s.length());
		return sb.toString();
	}

	private static String dirOf(String resolvedPath) {
		int slash = resolvedPath.lastIndexOf('/');
		return slash < 0 ? resolvedPath.substring(0, resolvedPath.indexOf(':') + 1) : resolvedPath.substring(0, slash + 1);
	}

	private static String normalize(String path) {
		int colon = path.indexOf(':');
		String namespace = colon >= 0 ? path.substring(0, colon + 1) : "";
		String rest = colon >= 0 ? path.substring(colon + 1) : path;
		String[] parts = rest.split("/");
		java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
		for (String part : parts) {
			if (part.isEmpty() || part.equals(".")) {
				continue;
			} else if (part.equals("..")) {
				if (!stack.isEmpty()) {
					stack.removeLast();
				}
			} else {
				stack.addLast(part);
			}
		}
		return namespace + String.join("/", stack);
	}
}
