// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.blaze3d.webgpu;

import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.lwjgl.sdl.SDLBrowser;

final class WebGpuSurface implements GpuSurfaceBackend {
	private final BooleanSupplier isIconified;
	private boolean configured;
	private int configuredWidth;
	private int configuredHeight;

	WebGpuSurface(BooleanSupplier isIconified) {
		this.isIconified = isIconified != null ? isIconified : () -> false;
	}

	@Override
	public boolean isDXGI() {
		return false;
	}

	@Override
	public void configure(GpuSurface.Configuration config) throws SurfaceException {
		if (configured) {
			WebGpuNatives.reconfigureSwapchain();
		}
		configuredWidth = config.width();
		configuredHeight = config.height();
		configured = true;
	}

	@Override
	public boolean isSuboptimal() {
		return configured && configuredWidth > 0 && configuredHeight > 0
			&& (SDLBrowser.pixelWidth() != configuredWidth || SDLBrowser.pixelHeight() != configuredHeight);
	}

	@Override
	public void acquireNextTexture() throws SurfaceException {
		if (!configured) {
			throw new SurfaceException("surface not configured");
		}
		if (isIconified.getAsBoolean()) {
			throw new SurfaceException("Cannot acquire minimized window");
		}
	}

	@Override
	public void blitFromTexture(CommandEncoderBackend commandEncoder, GpuTextureView textureView) {
		if (textureView instanceof WebGpuTextureView view && !view.isClosed()) {
			WebGpuNatives.blit(view.handle);
		}
	}

	@Override
	public void present() {
	}

	@Override
	public void close() {
		configured = false;
	}

	@Override
	public Collection<GpuSurface.PresentMode> supportedPresentModes() {
		return List.of(GpuSurface.PresentMode.FIFO);
	}
}
