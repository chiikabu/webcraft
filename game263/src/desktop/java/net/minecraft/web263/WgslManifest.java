// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.web263;

import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.DebugPrimitiveRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.oit.OitStage;

public final class WgslManifest {
	private WgslManifest() {
	}

	public static void main(String[] args) throws Exception {
		Map<String, Pipeline> dedup = new LinkedHashMap<>();
		for (Object pipeline : allPipelines()) {
			Pipeline p = readPipeline(pipeline);
			String key = p.location() + "\0" + variantKey(p);
			dedup.putIfAbsent(key, p);
		}
		List<Pipeline> pipelines = new ArrayList<>(dedup.values());
		pipelines.sort((a, b) -> {
			int location = a.location().compareTo(b.location());
			return location != 0 || !a.renderPearl() || !b.renderPearl()
				? location : variantKey(a).compareTo(variantKey(b));
		});
		StringBuilder out = new StringBuilder("[\n");
		for (int i = 0; i < pipelines.size(); i++) {
			Pipeline p = pipelines.get(i);
			Map<String, String> values = new TreeMap<>(p.defines().values());
			TreeSet<String> flags = new TreeSet<>(p.defines().flags());
			out.append("  {\"location\": ").append(q(p.location()))
				.append(", \"vertex\": ").append(q(p.vertex()))
				.append(", \"fragment\": ").append(q(p.fragment()))
				.append(", \"values\": {");
			boolean first = true;
			for (Map.Entry<String, String> e : values.entrySet()) {
				out.append(first ? "" : ", ").append(q(e.getKey())).append(": ").append(q(e.getValue()));
				first = false;
			}
			out.append("}, \"flags\": [");
			first = true;
			for (String f : flags) {
				out.append(first ? "" : ", ").append(q(f));
				first = false;
			}
			out.append("]");
			if (p.renderPearl()) out.append(", \"backend\": \"renderpearl\"");
			out.append("}").append(i + 1 < pipelines.size() ? ",\n" : "\n");
		}
		out.append("]\n");
		Files.writeString(Path.of(args[0]), out.toString(), StandardCharsets.UTF_8);
		System.out.println("wgsl manifest: " + pipelines.size() + " pipelines -> " + args[0]);
	}

	private record Pipeline(String location, String vertex, String fragment, ShaderDefines defines, boolean renderPearl) {}

	private static Collection<?> allPipelines() throws ReflectiveOperationException {
		List<Object> pipelines = new ArrayList<>();
		Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		RenderPipelines.staticPipelinesToPrecompile().forEach(k -> {
			if (seen.add(k.pipeline())) pipelines.add(k.pipeline());
		});
		for (boolean improvedTransparency : new boolean[] {false, true}) {
			for (boolean improvedFog : new boolean[] {false, true}) {
				for (boolean multidraw : new boolean[] {false, true}) {
					for (CloudStatus cloud : new CloudStatus[] {CloudStatus.OFF, CloudStatus.FAST, CloudStatus.FANCY}) {
						OptionsRenderState opts = new OptionsRenderState();
						opts.improvedTransparency = improvedTransparency;
						opts.improvedFog = improvedFog;
						opts.cloudStatus = cloud;
						ShaderManager.PipelineCompilationContext ctx = new ShaderManager.PipelineCompilationContext(opts, multidraw);
						RenderPipelines.dynamicPipelinesToPrecompile(ctx).forEach(k -> {
							if (seen.add(k.pipeline())) pipelines.add(k.pipeline());
						});
					}
				}
			}
		}
		for (DebugPrimitiveRenderPipelineVariant v : List.of(
			DebugPrimitiveRenderPipelineVariant.POINTS,
			DebugPrimitiveRenderPipelineVariant.QUADS,
			DebugPrimitiveRenderPipelineVariant.TRIANGLE_FAN
		)) {
			Object p0 = RenderPipelines.debugPrimitive(new RenderPipelines.DebugPrimitiveParameters(v, null));
			if (seen.add(p0)) pipelines.add(p0);
			for (OitStage stage : OitStage.values()) {
				Object ps = RenderPipelines.debugPrimitive(new RenderPipelines.DebugPrimitiveParameters(v, stage));
				if (seen.add(ps)) pipelines.add(ps);
			}
		}
		for (TerrainRenderPipelineVariant v : TerrainRenderPipelineVariant.values()) {
			for (boolean improvedFog : new boolean[] {false, true}) {
				for (boolean multidraw : new boolean[] {false, true}) {
					Object pw = RenderPipelines.terrain(new RenderPipelines.TerrainParameters(v, improvedFog, false, multidraw, true, null, false));
					if (seen.add(pw)) pipelines.add(pw);
				}
			}
		}
		for (var field : RenderPipelines.class.getFields()) {
			if (Modifier.isStatic(field.getModifiers()) && field.getType().getSimpleName().equals("RenderPipeline")) {
				Object pipeline = field.get(null);
				if (pipeline != null && seen.add(pipeline)) pipelines.add(pipeline);
			}
		}
		return pipelines;
	}

	private static String variantKey(Pipeline pipeline) {
		return pipeline.vertex() + "\0" + pipeline.fragment() + "\0"
			+ new TreeMap<>(pipeline.defines().values()) + "\0" + new TreeSet<>(pipeline.defines().flags());
	}

	private static Pipeline readPipeline(Object pipeline) throws ReflectiveOperationException {
		String location = call(pipeline, "getLocation").toString();
		ShaderDefines defines = (ShaderDefines) call(pipeline, "getShaderDefines");
		Map<?, ?> shaders = (Map<?, ?>) call(pipeline, "getShaders");
		if (shaders.size() != 2) throw new IllegalArgumentException("Unsupported shader stages: " + location);
		return new Pipeline(location, shader(shaders, "VERTEX"), shader(shaders, "FRAGMENT"), defines, true);
	}

	private static String shader(Map<?, ?> shaders, String stage) {
		return shaders.entrySet().stream()
			.filter(e -> e.getKey() instanceof Enum<?> key && key.name().equals(stage))
			.map(e -> e.getValue().toString()).findFirst().orElseThrow();
	}

	private static Object call(Object target, String method) throws ReflectiveOperationException {
		return target.getClass().getMethod(method).invoke(target);
	}

	private static String q(String s) {
		return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}
}
