// minecraft-web by chiikabu (https://github.com/chiikabu)

package shaderbake263;

import com.mojang.blaze3d.pipeline.PipelineBuilder;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.backend.opengl.GlPipelineRecompiler;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class PipelineRunner {
	private PipelineRunner() {
	}

	public record StageResult(String name, String type, byte[] finalSpv, String glsl) {
	}

	private static final Method GENERATE;

	static {
		try {
			GENERATE = PipelineBuilder.class.getDeclaredMethod("generateBackendCreateInfo",
				RenderPipeline.class, RenderPassLayout.Subpass.class, ShaderSource.class);
			GENERATE.setAccessible(true);
		} catch (NoSuchMethodException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	public static List<StageResult> run(PipelineBuilder builder, GlPipelineRecompiler recompiler, PipelineCache.Key key, ShaderSource source)
		throws ReflectiveOperationException {
		CompiledRenderPipeline.CreateInfo info = (CompiledRenderPipeline.CreateInfo) GENERATE.invoke(
			builder, key.pipeline(), key.subpass(), source);
		if (info == null) return null;
		try {
			Map<SpvModule, String> glsl = recompiler.decompileShaders(info);
			if (glsl == null) return null;
			List<StageResult> out = new ArrayList<>();
			for (SpvModule shader : info.shaders()) {
				ByteBuffer spv = shader.spv();
				byte[] bytes = new byte[spv.limit()];
				for (int i = 0; i < bytes.length; i++) bytes[i] = spv.get(i);
				out.add(new StageResult(shader.name(), shader.type().name(), bytes, glsl.get(shader)));
			}
			return out;
		} finally {
			for (SpvModule shader : info.shaders()) shader.close();
		}
	}
}
