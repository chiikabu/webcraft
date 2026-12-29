// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.blaze3d.webgpu;

import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import java.nio.ByteBuffer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.sdl.SDLBrowser;
import org.lwjgl.sdl.SDLVideo;
import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;

public class WebGpuBackend implements GpuBackend {
	public static final boolean DEFAULT_ON = true;
	public static final int PROBE_TIMEOUT_MS = 2500;
	private static boolean live;
	private static String reason = "not decided";

	@Override
	public String getName() {
		return "WebGPU";
	}

	public static boolean live() {
		return live;
	}

	/** Frees idle CPU-side WebGPU staging memory while the page is hidden. */
	public static void trimForBackground() {
		WebGpuBuffer.releaseMapScratch();
	}

	public static String reason() {
		return reason;
	}

	public static int override() {
		return overrideJs();
	}

	public static boolean wanted() {
		int o = override();
		if (o < 0) {
			reason = fallbackMarked() ? "WebGL2 forced after a WebGPU failure earlier in this tab (" + fallbackReason() + ")" : "WebGL2 forced by URL";
			return false;
		}
		if (o == 0 && net.minecraft.client.web.shaderpack.ShaderPacks.wantsWebGL()) {
			reason = "a shader pack is selected (shader packs need WebGL2)";
			return false;
		}
		if (o == 0 && !DEFAULT_ON) {
			reason = "WebGPU is opt-in (?webgpu)";
			return false;
		}
		if (!WebGpuNatives.hasGpu()) {
			reason = "navigator.gpu is absent";
			return false;
		}
		return true;
	}

	public static boolean claimCanvas() {
		if (!deviceReady()) {
			reason = "WebGPU probe gave no device (" + WebGpuNatives.state() + ")";
			return false;
		}
		if (!WebGpuDevice.manifestPresent()) {
			reason = "the asset bundle has no WGSL (" + WebGpuDevice.WGSL_ROOT + "manifest.json)";
			WebGpuNatives.release();
			return false;
		}
		WebGpuNatives.install();
		if (!WebGpuNatives.configureCanvas()) {
			reason = "the canvas refused a WebGPU context";
			WebGpuNatives.release();
			return false;
		}
		live = true;
		reason = "WebGPU adapter and device ready (" + WebGpuNatives.adapterIdentity() + ")";
		return true;
	}

	public static void fallBackToGl(String why) {
		if (live) {
			live = false;
			GlslCompiler.reflectionOnly = false;
			WebGpuNatives.release();
			SDLBrowser.replaceCanvas();
			reason = "fell back to WebGL2: " + why;
			System.out.println("[26.3-web] graphics: " + reason);
		}
	}

	public static void startProbe() {
		WebGpuNatives.startProbe(false);
	}

	public static void whenReady(final Runnable next) {
		if (deviceReady()) {
			next.run();
			return;
		}
		WebGpuNatives.startProbe(false);
		if (!"probing".equals(WebGpuNatives.state())) {
			next.run();
			return;
		}
		WebGpuNatives.waitSettled(next::run, PROBE_TIMEOUT_MS);
	}

	public static boolean deviceReady() {
		return "ready".equals(WebGpuNatives.state()) && WebGpuNatives.hasDevice();
	}

	@Override
	public void loadLibrary() throws BackendCreationException {
		if (!live) {
			throw unavailable("canvas not bound to WebGPU (" + reason + ")");
		}
	}

	@Override
	public void unloadLibrary() {
		fallBackToGl("device creation failed");
	}

	@Override
	public long createWindow(final @Nullable String title, final int width, final int height, final long flags) {
		return SDLVideo.SDL_CreateWindow(title, width, height, flags);
	}

	@Override
	public GpuDevice createDevice(final GpuDebugOptions debugOptions) throws BackendCreationException {
		if (!live) {
			throw unavailable("canvas not bound (probe state: " + WebGpuNatives.state() + ")");
		}
		GlslCompiler.reflectionOnly = true;
		try {
			return new FrontendGpuDevice(new WebGpuDevice());
		} catch (RuntimeException e) {
			System.out.println("[26.3-web] webgpu: device creation failed: " + e);
			fallBackToGl("device creation failed: " + e);
			throw unavailable(String.valueOf(e));
		}
	}

	private static BackendCreationException unavailable(final String detail) {
		return new BackendCreationException("WebGPU unavailable: " + detail, BackendCreationException.Reason.OPENGL_MISSING);
	}

	public static final int STARTUP_FRAMES = 300;
	public static final int SUSTAINED_ERROR_STREAK = 15;
	private static int reportedErrors;
	private static boolean reloading;

	public static boolean deviceLost() {
		return WebGpuNatives.healthFlags() < 0;
	}

	public static void recoverAfterFrameFailure() {
		if (live() && WebGpuDevice.current != null) {
			WebGpuDevice.current.abortFrameForRecovery();
		}
	}

	public static boolean startupHealthy(int frames) {
		int flags = WebGpuNatives.healthFlags();
		if (flags < 0) {
			reloadWithWebGl("device " + WebGpuNatives.state());
			return false;
		}
		if (flags > reportedErrors) {
			reportedErrors = flags;
			if (frames < STARTUP_FRAMES) {
				reloadWithWebGl(flags + " WebGPU error(s), last: " + WebGpuNatives.lastError());
				return false;
			}
		}
		int streak = WebGpuNatives.errorStreak();
		if (streak >= SUSTAINED_ERROR_STREAK) {
			reloadWithWebGl("sustained WebGPU errors (" + flags + " total, " + streak + " consecutive frames), last: " + WebGpuNatives.lastError());
			return false;
		}
		return true;
	}

	public static void reloadWithWebGl(String why) {
		if (reloading) {
			return;
		}
		reloading = true;
		System.out.println("[26.3-web] graphics: WebGPU failed after start (" + why + "); reloading with WebGL2");
		net.minecraft.client.web.mods.WebMods.reloadForGpuRecovery(markWebGlFallback(why));
	}

	@JSBody(script = "var p = new URLSearchParams(window.location.search);\n"
		+ "var fb = false; try { fb = !!sessionStorage.getItem('minecraft-web.webgpuFailed'); } catch (e) {}\n"
		+ "if (p.has('webgl') && p.get('webgl') !== '0') { return -1; }\n"
		+ "if (fb) { return -1; }\n"
		+ "if (p.has('webgpu')) { return p.get('webgpu') === '0' ? -1 : 1; }\n"
		+ "return 0;")
	private static native int overrideJs();

	@JSBody(script = "try { return !!sessionStorage.getItem('minecraft-web.webgpuFailed'); } catch (e) { return false; }")
	private static native boolean fallbackMarked();

	@JSBody(script = "try { return sessionStorage.getItem('minecraft-web.webgpuFailed') || ''; } catch (e) { return ''; }")
	private static native String fallbackReason();

	@JSBody(params = {"why"}, script =
		"var marked = false;\n"
		+ "try { sessionStorage.setItem('minecraft-web.webgpuFailed', String(why).slice(0, 200)); marked = !!sessionStorage.getItem('minecraft-web.webgpuFailed'); } catch (e) {}\n"
		+ "if (marked) { return null; }\n"
		+ "try {\n"
		+ "  var u = new URL(window.location.href);\n"
		+ "  u.searchParams.delete('webgpu');\n"
		+ "  u.searchParams.set('webgl', '1');\n"
		+ "  return u.toString();\n"
		+ "} catch (e2) {\n"
		+ "  var href = String(window.location.href || '');\n"
		+ "  var hashIdx = href.indexOf('#');\n"
		+ "  var base = hashIdx >= 0 ? href.slice(0, hashIdx) : href;\n"
		+ "  var hash = hashIdx >= 0 ? href.slice(hashIdx) : '';\n"
		+ "  var sep = base.indexOf('?') >= 0 ? '&' : '?';\n"
		+ "  return base + sep + 'webgl=1' + hash;\n"
		+ "}")
	private static native String markWebGlFallback(String why);

	/**
	 * Uploads RGBA8 pixel data from a JS TypedArray directly to a WebGPU texture via
	 * {@code queue.writeTexture} with zero WASM linear-memory allocation and zero transient
	 * scratch-buffer growth. Returns {@code false} on non-WebGPU backends so callers can fall back.
	 */
	public static boolean writeTextureDirectJs(final GpuTexture destination, final int x, final int y,
			final int w, final int h, final Int8Array rgba) {
		if (!(destination instanceof WebGpuTexture tex) || tex.isClosed() || tex.handle == null
				|| rgba == null || w <= 0 || h <= 0 || x < 0 || y < 0
				|| x + w > tex.getWidth(0) || y + h > tex.getHeight(0)) {
			return false;
		}
		int bpp = Math.max(1, tex.getFormat().blockSize());
		long needed = (long) w * (long) h * (long) bpp;
		if (rgba.getByteLength() < needed) {
			return false;
		}
		tex.pendingClear = false;
		WebGpuNatives.writeTexture(tex.handle, 0, x, y, 0, w, h, rgba, w * bpp);
		return true;
	}

	/**
	 * Uploads RGBA8 pixel data from a Java {@code byte[]} directly to a WebGPU texture without
	 * allocating a {@code NativeImage} or growing per-frame transient linear-memory scratch blocks.
	 */
	public static boolean writeTextureDirectBytes(final GpuTexture destination, final int x, final int y,
			final int w, final int h, final byte[] rgba) {
		if (!(destination instanceof WebGpuTexture tex) || tex.isClosed() || tex.handle == null
				|| rgba == null || w <= 0 || h <= 0 || x < 0 || y < 0
				|| x + w > tex.getWidth(0) || y + h > tex.getHeight(0)) {
			return false;
		}
		int bpp = Math.max(1, tex.getFormat().blockSize());
		long needed = (long) w * (long) h * (long) bpp;
		if (rgba.length < needed) {
			return false;
		}
		tex.pendingClear = false;
		WebGpuDevice.writeTex(tex, ByteBuffer.wrap(rgba, 0, (int) needed), 0, 0, x, y, w, h);
		return true;
	}
}
