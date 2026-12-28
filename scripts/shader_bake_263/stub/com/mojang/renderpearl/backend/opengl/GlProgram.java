// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.renderpearl.backend.opengl;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.util.ShaderCompileException;
import com.mojang.renderpearl.util.UncheckedAutoCloseable;
import java.util.List;
import org.jspecify.annotations.Nullable;

public class GlProgram implements UncheckedAutoCloseable {
	private GlProgram() {
	}

	public static int startLink(final List<GlShaderModule> compiledShaders) throws ShaderCompileException {
		throw new UnsupportedOperationException("self-check stub");
	}

	public static GlProgram finishLink(final int programId, final List<GlShaderModule> compiledShaders, final String debugLabel)
		throws ShaderCompileException {
		throw new UnsupportedOperationException("self-check stub");
	}

	public static GlProgram link(final List<GlShaderModule> compiledShaders, final String debugLabel) throws ShaderCompileException {
		throw new UnsupportedOperationException("self-check stub");
	}

	public void setupBindGroupLayouts(final GlStateManager stateManager, final List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms) {
		throw new UnsupportedOperationException("self-check stub");
	}

	public void setupBindGroupLayouts(
		final GlStateManager stateManager, final List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms,
		final boolean checkPushConstants, final long activeUniformMask
	) {
		throw new UnsupportedOperationException("self-check stub");
	}

	public void retain() {
	}

	public boolean isAlive() {
		return false;
	}

	public void setOnRelease(final @Nullable Runnable onRelease) {
	}

	@Override
	public void close() {
	}
}
