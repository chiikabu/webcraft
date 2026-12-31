// minecraft-web by chiikabu (https://github.com/chiikabu)

package shaderbake263;

import com.google.gson.Gson;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;

// Input consists of pipeline registrations and GLSL. No mod JAR is
// loaded into the JVM or added to the shader compiler's class path.
final class AdditionalPipelines implements ShaderSource {
	private record Capture(int schema, List<Pipeline> pipelines, Map<String,String> sources) {}
	private record Attribute(String name, int offset, GpuFormat format) {}
	private record Binding(int index, int step, int size, List<Attribute> elements) {
		VertexFormat build() {
			if (elements.isEmpty() || elements.getFirst().offset != 0 || size < 1)
				throw new IllegalArgumentException("Invalid vertex binding " + index);
			var builder = VertexFormat.builder(step);
			for (int i = 0; i < elements.size(); i++) {
				Attribute a = elements.get(i);
				int end = i + 1 < elements.size() ? elements.get(i + 1).offset : size;
				if (end - a.offset < a.format.blockSize()) throw new IllegalArgumentException("Overlapping " + a.name);
				builder.addAttribute(a.name, end - a.offset, a.format);
			}
			VertexFormat v = builder.build();
			if (v.getVertexSize() != size || v.getStepRate() != step) throw new IllegalStateException("Vertex format mismatch");
			return v;
		}
	}
	private record Uniform(String name, UniformType type, GpuFormat format) {
		BindGroupLayout.UniformDescription build() {
			return new BindGroupLayout.UniformDescription(name, Objects.requireNonNull(type), format);
		}
	}
	private record Pipeline(String location, Map<ShaderType,String> shaders, Map<String,String> defines,
			Set<String> flags, List<List<Uniform>> layouts, List<Binding> formats, List<String> colors,
			String depth, PrimitiveTopology topology, PolygonMode mode, boolean cull, int push) {
		Map<ShaderType,Identifier> shaderIds() {
			var result = new java.util.EnumMap<ShaderType,Identifier>(ShaderType.class);
			shaders.forEach((k,v) -> result.put(k, Identifier.parse(v)));
			return result;
		}
		VertexFormat[] vertexFormats(int size) {
			VertexFormat[] bindings = new VertexFormat[size];
			for (Binding b : formats) {
				if (bindings[b.index] != null) throw new IllegalArgumentException("Duplicate binding " + b.index);
				bindings[b.index] = b.build();
			}
			return bindings;
		}
	}

	private static final class Captured extends RenderPipeline {
		Captured(Pipeline p, Map<String,ColorTargetState> colors, Map<String,DepthStencilState> depths, int size) {
			super(Identifier.parse(p.location), p.shaderIds(), new ShaderDefines(p.defines, p.flags),
				p.layouts.stream().map(g -> new BindGroupLayout(g.stream().map(Uniform::build).toList())).toList(),
				p.colors.stream().map(key -> find(colors, key)).toArray(ColorTargetState[]::new),
				find(depths, p.depth), Objects.requireNonNull(p.mode), p.cull, p.vertexFormats(size),
				Objects.requireNonNull(p.topology), p.push);
		}
	}

	private static <T> T find(Map<String,T> states, String key) {
		if (key == null) return null;
		T result = states.get(key);
		if (result == null) throw new IllegalArgumentException("Unrecognized pipeline state " + key);
		return result;
	}

	private final ShaderSource base;
	private final Map<String,String> shaders = new TreeMap<>();

	private AdditionalPipelines(ShaderSource base) {
		this.base = base;
	}

	static ShaderSource add(String[] files, ShaderSource source, Map<String,PipelineCache.Key> pipelines) throws IOException {
		if (files.length == 0) return source;
		AdditionalPipelines overlay = new AdditionalPipelines(source);
		Map<String,ColorTargetState> colors = new HashMap<>();
		Map<String,DepthStencilState> depths = new HashMap<>();
		int bindings = 0;
		for (PipelineCache.Key k : pipelines.values()) {
			RenderPipeline p = k.pipeline();
			for (ColorTargetState c : p.getColorTargetStates()) if (c != null) colors.put(c.toString(), c);
			DepthStencilState d = p.getDepthStencilState();
			if (d != null) depths.put(d.toString(), d);
			bindings = Math.max(bindings, p.getVertexFormatBindings().size());
		}
		for (String file : files) {
			Capture capture = new Gson().fromJson(Files.readString(Path.of(file)), Capture.class);
			if (capture.schema != 1 || capture.pipelines.isEmpty())
				throw new IllegalArgumentException("Expected a nonempty shader capture in " + file);
			for (var entry : capture.sources.entrySet()) {
				String key = entry.getKey();
				int split = key.indexOf('|');
				Identifier id = Identifier.parse(key.substring(0, split));
				ShaderType type = ShaderType.valueOf(key.substring(split + 1));
				String code = entry.getValue();
				if (code.isBlank() || !key.equals(id + "|" + type.name()) || source.getShader(id, type) != null)
					throw new IllegalArgumentException("Invalid or shadowed shader " + key);
				String old = overlay.shaders.putIfAbsent(key, code);
				if (old != null && !old.equals(code)) throw new IllegalArgumentException("Conflicting shader " + key);
			}
			for (Pipeline p : capture.pipelines) {
				String key = "captured:" + p.location;
				RenderPipeline rp = new Captured(p, colors, depths, bindings);
				PipelineCache.Key pk = new PipelineCache.Key(rp, RenderPassLayouts.COLOR_DEPTH.subpass(0));
				if (pipelines.putIfAbsent(key, pk) != null)
					throw new IllegalArgumentException("Duplicate pipeline " + p.location);
			}
		}
		return overlay;
	}

	@Override
	public String getShader(Identifier id, ShaderType type) {
		String code = shaders.get(id + "|" + type.name());
		return code != null ? code : base.getShader(id, type);
	}

	@Override
	public CachedIncludeSource getInclude(Identifier id) {
		return base.getInclude(id);
	}

	@Override
	public void close() {
		base.close();
	}

	boolean captured(String name, ShaderType type) {
		return shaders.containsKey(name + "|" + type.name());
	}

	String key(String key, String name, ShaderType type, String source) {
		if (!captured(name, type)) return key;
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
			return "@" + HexFormat.of().formatHex(digest) + ":" + key;
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
