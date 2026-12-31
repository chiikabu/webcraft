// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.blaze3d.pipeline;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import org.teavm.jso.JSBody;

/**
 * Render scale for the 3D scene, with a shader pack on (shaders off is CPU-bound, nothing to gain). While the level is drawn, the main render target carries smaller
 * colour and depth attachments, so everything that asks it for its textures or its size (the level
 * renderer, a shader pack and its uniforms, post effects, the hand) works at the scaled size. The
 * picture is then stretched into the full-size colour attachment and the interface is drawn over
 * it at full size. {@code __minecraftTune('renderScale', x)} or {@code ?renderscale=x}, 0.5 to 1;
 * at 1 nothing is allocated and the frame is drawn exactly as without this class.
 */
public final class Web263SceneScale {
	private static float scale = 1.0F;
	/** Set by the tune: the page's own choice ({@code window.__minecraftWebSceneScale}, {@code ?renderscale=}) is no longer asked. */
	private static boolean tuned;
	private static int pageCountdown;
	/** The scaled attachments; while {@link #active}, the main target's own full-size ones. */
	private static TextureTarget spare;
	private static boolean active;

	private Web263SceneScale() {
	}

	public static float set(final double value) {
		scale = (float)Math.max(0.5, Math.min(1.0, value));
		tuned = true;
		return scale;
	}

	@JSBody(script = "try { var f = window.__minecraftWebSceneScale; var v = typeof f === 'function' ? +f() : 1; return v >= 0.5 && v < 1 ? v : 1; }"
		+ " catch (e) { return 1; }")
	private static native float pageScale();

	/** Before the level is drawn: true if the main target now carries the scaled attachments. */
	public static boolean begin(final RenderTarget main) {
		if (active) {
			// the previous frame failed between begin and end
			exchange(main);
		}
		if (!tuned && --pageCountdown < 0) {
			pageCountdown = 63;
			scale = pageScale();
		}
		float s = scale;
		int w = Math.max(1, Math.round(main.width * s));
		int h = Math.max(1, Math.round(main.height * s));
		if (!(s < 1.0F) || !net.minecraft.client.web.shaderpack.ShaderPacks.isActive() || (w == main.width && h == main.height)
			|| main.colorTexture == null || main.depthTexture == null) {
			if (spare != null) {
				spare.destroyBuffers();
				spare = null;
			}
			return false;
		}
		if (spare == null) {
			spare = new TextureTarget("Scene", w, h, main.colorFormat, main.depthFormat);
		} else if (spare.width != w || spare.height != h) {
			spare.resize(w, h);
		}
		exchange(main);
		return true;
	}

	/** Release the scaled render target when no level is loaded (e.g. Title Screen). */
	public static void release() {
		if (!active && spare != null) {
			spare.destroyBuffers();
			spare = null;
		}
	}

	/** After the level: the main target has its full-size attachments again, with the scene stretched into the colour one. */
	public static void end(final RenderTarget main) {
		if (!active) {
			return;
		}
		exchange(main);
		if (main.colorTextureView == null || spare == null || spare.colorTextureView == null) {
			return;
		}
		try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
			.createRenderPass(() -> "Scene scale", RenderPassLayouts.COLOR_ONLY, main.colorTextureView, Optional.empty())) {
			pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.TRACY_BLIT, pass.activeSubpass()));
			RenderSystem.bindDefaultUniforms(pass);
			pass.setUniform("InSampler", spare.colorTextureView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
			pass.draw(3, 1, 0, 0);
		}
	}

	/** Restores the main target's full-size attachments without blitting, for exception unwind or shutdown. */
	public static void restore(final RenderTarget main) {
		if (active) {
			exchange(main);
		}
	}

	private static void exchange(final RenderTarget main) {
		if (spare == null) {
			active = false;
			return;
		}
		GpuTexture color = main.colorTexture;
		GpuTextureView colorView = main.colorTextureView;
		GpuTexture depth = main.depthTexture;
		GpuTextureView depthView = main.depthTextureView;
		int width = main.width;
		int height = main.height;
		main.colorTexture = spare.colorTexture;
		main.colorTextureView = spare.colorTextureView;
		main.depthTexture = spare.depthTexture;
		main.depthTextureView = spare.depthTextureView;
		main.width = spare.width;
		main.height = spare.height;
		spare.colorTexture = color;
		spare.colorTextureView = colorView;
		spare.depthTexture = depth;
		spare.depthTextureView = depthView;
		spare.width = width;
		spare.height = height;
		active = !active;
	}
}
