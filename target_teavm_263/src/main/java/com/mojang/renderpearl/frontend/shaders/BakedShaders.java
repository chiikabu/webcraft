// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.renderpearl.frontend.shaders;

import com.mojang.blaze3d.pipeline.GlslCompiler;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.resources.Identifier;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.web.WebPackResources;
import org.jspecify.annotations.Nullable;

public final class BakedShaders {
	public static final String ASSET_PATH = "assets/minecraft/shaders/baked263.bin";
	private static final int MAGIC = 0x4D435342;
	private static final int VERSION_V1 = 1;
	private static final int VERSION_V2 = 2;
	private static final int VERSION_V3 = 3;
	// 12-byte synthetic SPIR-V handle for v2/v3 (4-byte magic + 8-byte original module hash); cannot collide with SPIR-V magic 0x07230203.
	static final int V2_HANDLE_MAGIC = 0x4D435356;
	private static @Nullable BakedShaders instance;

	public static final class PendingMetadata {
		public final String bakeKey;
		public final String fallbackName;
		public final String fallbackSource;
		public final ShaderDefines fallbackDefines;

		PendingMetadata(final String bakeKey, final String fallbackName, final String fallbackSource, final ShaderDefines fallbackDefines) {
			this.bakeKey = bakeKey;
			this.fallbackName = fallbackName;
			this.fallbackSource = fallbackSource;
			this.fallbackDefines = fallbackDefines;
		}
	}

	private static final Map<Long, PendingMetadata> PENDING_METADATA = new HashMap<>();

	public static synchronized void recordPendingMetadata(
		final ByteBuffer handle, final String bakeKey, final String name, final String source, final ShaderDefines defines
	) {
		long key = isV2Handle(handle) ? readV2HandleHash(handle) : fnv1a64(handle);
		PENDING_METADATA.put(key, new PendingMetadata(bakeKey, name, source, defines));
	}

	public static synchronized @Nullable PendingMetadata lookupPendingMetadata(final long originalHash) {
		return PENDING_METADATA.get(originalHash);
	}

	private @Nullable byte[] data;
	private boolean capturedShaders;
	private final int version;
	private final Map<String, int[]> spv = new HashMap<>();
	private final Map<String, Long> spvHashes = new HashMap<>();
	private final Map<String, Module> reflection = new HashMap<>();
	private @Nullable Map<String, int[]> glsl;
	private final int glslOffset;
	private int pos;

	private BakedShaders(byte[] data) {
		this.data = data;
		if (this.i32() != MAGIC) throw new IllegalStateException("baked263.bin: bad magic");
		int version = this.i32();
		if (version != VERSION_V1 && version != VERSION_V2 && version != VERSION_V3) {
			throw new IllegalStateException("baked263.bin: unsupported version " + version);
		}
		this.version = version;
		this.i32();
		this.i32();
		if (version == VERSION_V1) {
			int blobCount = this.i32();
			int[][] blobs = new int[blobCount][];
			for (int i = 0; i < blobCount; i++) {
				int len = this.i32();
				blobs[i] = new int[] {this.pos, len};
				this.pos += len;
			}
			int spvCount = this.i32();
			for (int i = 0; i < spvCount; i++) {
				String key = this.str();
				this.spv.put(key, blobs[this.i32()]);
			}
		} else {
			int spvCount = this.i32();
			for (int i = 0; i < spvCount; i++) {
				String key = this.str();
				this.spvHashes.put(key, this.i64());
				if (key.startsWith("@")) this.capturedShaders = true;
			}
		}
		int reflCount = this.i32();
		for (int i = 0; i < reflCount; i++) {
			String key = this.moduleKey();
			this.reflection.put(key, this.module());
		}
		this.glslOffset = this.pos;
		// WebGPU mode (GlslCompiler.reflectionOnly == true) never uses baked GLSL strings;
		// skip building the map eagerly and drop the raw baked263.bin byte[] (v2 stores hashes only).
		if (!GlslCompiler.reflectionOnly) {
			this.glsl = this.readGlslTable(this.glslOffset);
		} else if (version >= VERSION_V2) {
			this.data = null;
		}
	}

	private byte[] ensureData() {
		byte[] bytes = this.data;
		if (bytes == null) {
			bytes = WebPackResources.rawAsset(ASSET_PATH);
			if (bytes == null) {
				throw new IllegalStateException("Missing " + ASSET_PATH);
			}
			this.data = bytes;
		}
		return bytes;
	}

	private Map<String, int[]> readGlslTable(final int startPos) {
		this.ensureData();
		this.pos = startPos;
		int glslCount = this.i32();
		Map<String, int[]> table = new HashMap<>(Math.max(16, (int)(glslCount / 0.75F) + 1));
		for (int i = 0; i < glslCount; i++) {
			String key = this.moduleKey();
			int len = this.i32();
			table.put(key, new int[] {this.pos, len});
			this.pos += len;
		}
		return table;
	}

	private Map<String, int[]> glslTable() {
		Map<String, int[]> table = this.glsl;
		if (table == null) {
			synchronized (this) {
				table = this.glsl;
				if (table == null) {
					table = this.readGlslTable(this.glslOffset);
					this.glsl = table;
				}
			}
		}
		return table;
	}

	public static synchronized BakedShaders get() throws ShaderCompileException {
		if (instance == null) {
			byte[] bytes = WebPackResources.rawAsset(ASSET_PATH);
			if (bytes == null) {
				throw new ShaderCompileException("Missing " + ASSET_PATH + " (run scripts/bake_shaders_263.py and bundle its output)");
			}
			instance = new BakedShaders(bytes);
		}
		return instance;
	}

	// Optional shader captures can share an identifier across mod versions.
	// Use the actual source and preserve the entire name, stage and defines.
	private static String capturedKey(String key, String source) throws ShaderCompileException {
		try {
			byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
			StringBuilder result = new StringBuilder("@");
			for (byte b : digest) {
				result.append(Character.forDigit((b >> 4) & 15, 16));
				result.append(Character.forDigit(b & 15, 16));
			}
			return result.append(':').append(key).toString();
		} catch (java.security.NoSuchAlgorithmException ex) {
			throw new ShaderCompileException("Cannot authenticate captured shader source");
		}
	}

	// The v2 table hashes compiled modules, not GLSL. Check the immutable vanilla assets
	// against the exact input to the compiler, including the current reload's include cache.
	private static final Pattern INCLUDE = Pattern.compile("(?m)^[ \\t]*#[ \\t]*(?:include|moj_import)[ \\t]*[<\"]([^>\"]+)[>\"]");

	public boolean matchesSource(String key, String source, ShaderType type, ShaderSource resources) {
		if (source == null) return false;
		boolean captured = key.startsWith("@");
		String name = key.substring(captured ? key.indexOf(':') + 1 : 0, key.indexOf('|'));
		Identifier id = Identifier.tryParse(name);
		if (id == null) return false;
		if (!captured) {
			Identifier file = new net.minecraft.resources.FileToIdConverter("shaders", type.getExtension()).idToFile(id);
			String path = "assets/" + file.getNamespace() + "/" + file.getPath();
			byte[] original = WebPackResources.rawAsset(path);
			if (original == null) {
				// Only the desktop baker has a vanilla-only classpath. In the browser
				// a classpath lookup can return a mod asset when vanilla data is missing.
				if (System.getProperty("shaderbake.bin") == null) return false;
				try (var input = BakedShaders.class.getResourceAsStream("/" + path)) {
					return input != null && source.equals(new String(input.readAllBytes(), StandardCharsets.UTF_8));
				} catch (java.io.IOException ignored) {
					return false;
				}
			}
			if (!source.equals(new String(original, StandardCharsets.UTF_8))) return false;
		}
		return matchesIncludes(source, id.getNamespace(), resources, new HashSet<>());
	}

	private static boolean matchesIncludes(String source, String namespace, ShaderSource resources, Set<Identifier> seen) {
		Matcher matcher = INCLUDE.matcher(source);
		while (matcher.find()) {
			String ref = matcher.group(1);
			int colon = ref.indexOf(':');
			String ns = colon < 0 ? namespace : ref.substring(0, colon);
			String path = ref.substring(colon + 1);
			if (path.startsWith("shaders/include/")) path = path.substring("shaders/include/".length());
			if (!path.endsWith(".glsl")) path += ".glsl";
			Identifier id = Identifier.tryBuild(ns, path);
			if (id == null || resources == null) return false;
			if (!seen.add(id)) continue;
			byte[] vanilla = WebPackResources.rawAsset("assets/" + ns + "/shaders/include/" + path);
			if (vanilla == null) return false;
			ShaderSource.CachedIncludeSource cached = resources.getInclude(id);
			if (cached == null) return false;
			String actual = RuntimeModShader.lookupInclude(cached.includeResultPtr());
			if (!new String(vanilla, StandardCharsets.UTF_8).equals(actual)
					|| !matchesIncludes(actual, ns, resources, seen)) return false;
		}
		return true;
	}

	/** A resource pack can publish the very same shader under a second ID.
	 * Compare source on misses only. Keep the full stage and defines suffix,
	 * and avoid relative imports whose resolution depends on the file path. */
	public @Nullable String equivalentKey(String key, String source, ShaderType type, ShaderSource resources) throws ShaderCompileException {
		if (resources == null || source == null || source.isBlank()) return null;
		if (this.capturedShaders) {
			String captured = capturedKey(key, source);
			if (this.spvHashes.containsKey(captured)) return captured;
		}
		String normalized = normalizeLines(source);
		for (String line : normalized.split("\n")) {
			String directive = line.stripLeading();
			if (directive.startsWith("#") && (directive.contains("include") || directive.contains("moj_import"))) {
				int open = directive.indexOf('<');
				int close = directive.indexOf('>', open + 1);
				if (open < 0 || close <= open || !directive.substring(open, close).contains(":")) return null;
			}
		}
		String suffix = key.substring(key.indexOf('|'));
		for (String candidate : this.version >= VERSION_V2 ? this.spvHashes.keySet() : this.spv.keySet()) {
			int separator = candidate.indexOf('|');
			if (separator < 0 || !candidate.substring(separator).equals(suffix)) continue;
			Identifier id = Identifier.tryParse(candidate.substring(0, separator));
			if (id == null) continue;
			String original = resources.getShader(id, type);
			if (original != null && normalized.equals(normalizeLines(original))) return candidate;
		}
		return null;
	}

	// The asset pack removes indentation and spacing around punctuation.
	// Keep directive boundaries, adjacent identifiers and split operators distinct.
	private static String normalizeLines(String source) {
		StringBuilder result = new StringBuilder(source.length());
		String operators = "+-*/%<>=!&|^~";
		String delimiters = ";,{}()[]?:";
		for (String line : source.replace('\r', '\n').split("\n")) {
			String text = line.strip();
			if (text.isEmpty()) continue;
			if (text.startsWith("#")) {
				result.append(text).append('\n');
				continue;
			}
			boolean space = false;
			char prev = 0;
			for (int i = 0; i < text.length(); i++) {
				char ch = text.charAt(i);
				if (ch == ' ' || ch == '\t') {
					space = true;
					continue;
				}
				if (space && delimiters.indexOf(prev) < 0 && delimiters.indexOf(ch) < 0
						&& (operators.indexOf(prev) < 0) == (operators.indexOf(ch) < 0)) {
					result.append(' ');
				}
				space = false;
				result.append(ch);
				prev = ch;
			}
			result.append('\n');
		}
		return result.toString();
	}

	public @Nullable ByteBuffer spirv(String key) {
		if (this.version >= VERSION_V2) {
			Long hash = this.spvHashes.get(key);
			if (hash == null) return null;
			ByteBuffer handle = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
			handle.putInt(V2_HANDLE_MAGIC);
			handle.putLong(hash);
			handle.flip();
			return handle;
		}
		int[] at = this.spv.get(key);
		if (at == null) return null;
		ByteBuffer copy = ByteBuffer.allocate(at[1]).order(ByteOrder.LITTLE_ENDIAN);
		copy.put(this.data, at[0], at[1]);
		copy.flip();
		return copy;
	}

	static boolean isV2Handle(final @Nullable ByteBuffer buf) {
		if (buf == null || buf.remaining() != 12) return false;
		int p = buf.position();
		int magic = (buf.get(p) & 0xFF)
			| ((buf.get(p + 1) & 0xFF) << 8)
			| ((buf.get(p + 2) & 0xFF) << 16)
			| ((buf.get(p + 3) & 0xFF) << 24);
		return magic == V2_HANDLE_MAGIC;
	}

	static long readV2HandleHash(final ByteBuffer buf) {
		int p = buf.position() + 4;
		long lo = (buf.get(p) & 0xFFL)
			| ((buf.get(p + 1) & 0xFFL) << 8)
			| ((buf.get(p + 2) & 0xFFL) << 16)
			| ((buf.get(p + 3) & 0xFFL) << 24);
		long hi = (buf.get(p + 4) & 0xFFL)
			| ((buf.get(p + 5) & 0xFFL) << 8)
			| ((buf.get(p + 6) & 0xFFL) << 16)
			| ((buf.get(p + 7) & 0xFFL) << 24);
		return lo | (hi << 32);
	}

	public static long stateHash(
		final long originalHash,
		final int[] inputLocations,
		final int[] outputLocations,
		final int[] descSets,
		final int[] descBindings
	) {
		long h = 0xcbf29ce484222325L;
		h = fnv1a64Long(h, originalHash);
		h = fnv1a64Int(h, inputLocations.length);
		for (int v : inputLocations) {
			h = fnv1a64Int(h, v);
		}
		h = fnv1a64Int(h, outputLocations.length);
		for (int v : outputLocations) {
			h = fnv1a64Int(h, v);
		}
		h = fnv1a64Int(h, descSets.length);
		for (int i = 0; i < descSets.length; i++) {
			h = fnv1a64Int(h, descSets[i]);
			h = fnv1a64Int(h, descBindings[i]);
		}
		return h;
	}

	private static long fnv1a64Int(long h, final int v) {
		h ^= v & 0xFF;
		h *= 0x100000001b3L;
		h ^= (v >>> 8) & 0xFF;
		h *= 0x100000001b3L;
		h ^= (v >>> 16) & 0xFF;
		h *= 0x100000001b3L;
		h ^= (v >>> 24) & 0xFF;
		h *= 0x100000001b3L;
		return h;
	}

	private static long fnv1a64Long(long h, final long v) {
		h = fnv1a64Int(h, (int)v);
		h = fnv1a64Int(h, (int)(v >>> 32));
		return h;
	}

	public @Nullable Module reflection(long hash, ShaderType type) {
		return this.reflection.get(moduleKey(hash, type));
	}

	public @Nullable String glsl(long hash, ShaderType type) {
		int[] at = this.glslTable().get(moduleKey(hash, type));
		return at == null ? null : new String(this.ensureData(), at[0], at[1], StandardCharsets.UTF_8);
	}

	public static String spvKey(String name, ShaderType type, ShaderDefines defines) {
		StringBuilder sb = new StringBuilder(name).append('|').append(type.name()).append('|');
		boolean first = true;
		for (Map.Entry<String, String> e : new TreeMap<>(defines.values()).entrySet()) {
			if (!first) sb.append(',');
			sb.append(e.getKey()).append('=').append(e.getValue());
			first = false;
		}
		sb.append('|');
		first = true;
		for (String f : new TreeSet<>(defines.flags())) {
			if (!first) sb.append(',');
			sb.append(f);
			first = false;
		}
		return sb.toString();
	}

	public static long fnv1a64(ByteBuffer buf) {
		long h = 0xcbf29ce484222325L;
		for (int i = buf.position(), end = buf.limit(); i < end; i++) {
			h ^= buf.get(i) & 0xFF;
			h *= 0x100000001b3L;
		}
		return h;
	}

	static String moduleKey(long hash, ShaderType type) {
		return Long.toHexString(hash) + ":" + (type == ShaderType.VERTEX ? 0 : 1);
	}

	private int i32() {
		byte[] d = this.data;
		int p = this.pos;
		this.pos = p + 4;
		return (d[p] & 0xFF) << 24 | (d[p + 1] & 0xFF) << 16 | (d[p + 2] & 0xFF) << 8 | d[p + 3] & 0xFF;
	}

	private long i64() {
		long hi = this.i32() & 0xFFFFFFFFL;
		long lo = this.i32() & 0xFFFFFFFFL;
		return hi << 32 | lo;
	}

	private String str() {
		int len = this.i32();
		String s = new String(this.data, this.pos, len, StandardCharsets.UTF_8);
		this.pos += len;
		return s;
	}

	private String moduleKey() {
		long hash = this.i64();
		int type = this.data[this.pos++];
		return Long.toHexString(hash) + ":" + type;
	}

	private Module module() {
		List<Var> inputs = this.vars();
		List<Var> outputs = this.vars();
		int typeCount = this.i32();
		int[] resourceTypes = new int[typeCount];
		List<List<Desc>> descriptors = new ArrayList<>(typeCount);
		int totalDescriptors = 0;
		for (int t = 0; t < typeCount; t++) {
			int resourceType = this.i32();
			resourceTypes[t] = resourceType;
			int n = this.i32();
			totalDescriptors += n;
			List<Desc> list = new ArrayList<>(n);
			for (int i = 0; i < n; i++) {
				int inputAttachmentIndex = this.version >= VERSION_V3 ? this.i32() : 0;
				list.add(new Desc(this.str(), this.type(), resourceType, this.i32(), this.i32(), inputAttachmentIndex));
			}
			descriptors.add(list);
		}
		int pushCount = this.i32();
		int[] pushSizes = new int[pushCount];
		for (int i = 0; i < pushCount; i++) pushSizes[i] = this.i32();
		return new Module(inputs, outputs, resourceTypes, descriptors, totalDescriptors, pushSizes);
	}

	private List<Var> vars() {
		int n = this.i32();
		List<Var> list = new ArrayList<>(n);
		for (int i = 0; i < n; i++) {
			String name = this.str();
			TypeInfo type = this.type();
			int location = this.i32();
			int decCount = this.i32();
			int[] decorations = new int[decCount * 2];
			for (int k = 0; k < decorations.length; k++) decorations[k] = this.i32();
			list.add(new Var(name, type, location, decorations));
		}
		return Collections.unmodifiableList(list);
	}

	private TypeInfo type() {
		int baseType = this.i32();
		int dimensions = this.i32();
		int vectorSize = this.i32();
		int arrayDimensions = this.i32();
		int[] lengths = new int[arrayDimensions];
		for (int i = 0; i < arrayDimensions; i++) lengths[i] = this.i32();
		return new TypeInfo(baseType, dimensions, vectorSize, lengths);
	}

	public static final class Module {
		final List<Var> inputs;
		final List<Var> outputs;
		final int[] resourceTypes;
		final List<List<Desc>> descriptors;
		final int totalDescriptors;
		final int[] pushConstantSizes;

		Module(List<Var> inputs, List<Var> outputs, int[] resourceTypes, List<List<Desc>> descriptors, int totalDescriptors, int[] pushConstantSizes) {
			this.inputs = inputs;
			this.outputs = outputs;
			this.resourceTypes = resourceTypes;
			this.descriptors = descriptors;
			this.totalDescriptors = totalDescriptors;
			this.pushConstantSizes = pushConstantSizes;
		}
	}

	static final class Var {
		final String name;
		final TypeInfo type;
		// In v1: SPIR-V word offset of Location decoration. In v2: initial location value.
		final int location;
		final int[] decorations;

		Var(String name, TypeInfo type, int location, int[] decorations) {
			this.name = name;
			this.type = type;
			this.location = location;
			this.decorations = decorations;
		}

		int decoration(int decoration) {
			for (int i = 0; i < this.decorations.length; i += 2) {
				if (this.decorations[i] == decoration) return this.decorations[i + 1];
			}
			return 0;
		}
	}

	static final class Desc {
		final String name;
		final TypeInfo type;
		final int resourceType;
		// In v1: SPIR-V word offsets. In v2/v3: initial descriptor set and binding values.
		final int set;
		final int binding;
		final int inputAttachmentIndex;

		Desc(String name, TypeInfo type, int resourceType, int set, int binding, int inputAttachmentIndex) {
			this.name = name;
			this.type = type;
			this.resourceType = resourceType;
			this.set = set;
			this.binding = binding;
			this.inputAttachmentIndex = inputAttachmentIndex;
		}
	}

	static final class TypeInfo implements SpvModule.Reflection.Type {
		private final int baseType;
		private final int dimensions;
		private final int vectorSize;
		private final int[] arrayLengths;

		TypeInfo(int baseType, int dimensions, int vectorSize, int[] arrayLengths) {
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
		public int arrayLength(int dimensionIndex) {
			return dimensionIndex >= 0 && dimensionIndex < this.arrayLengths.length ? this.arrayLengths[dimensionIndex] : 0;
		}
	}
}
