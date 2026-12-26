// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.pipeline.Web263SceneScale;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.webgpu.WebGpuBackend;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.opengl.GlApi;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.web.WebSaves;
import net.minecraft.client.web.WebUpdater;
import net.minecraft.client.web.WebZipPack;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Matrix4f;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Shader packs in the browser build: storage, selection and the per-frame hook.
 *
 * <p>Packs are zips stored in the browser's file system at {@code /config/shaderpacks} (persisted to
 * IndexedDB like resource packs); the chosen pack's name is in {@code /config/shaderpacks/selected.txt}.
 * The pack is compiled lazily on the render thread, on the first world frame after it is chosen
 * or after the dimension changes (packs keep per-dimension program folders).
 *
 * <p>{@link #afterLevel} is called by the GameRenderer twin right after the world is drawn and
 * before the hand, so post-processing sees the world's depth, not the hand's.
 */
public final class ShaderPacks {
	/**
	 * Under /config because WebSaves mirrors only /saves, /resourcepacks, /downloads and /config to
	 * IndexedDB, and /config stays with the page when the integrated server owns /saves.
	 */
	private static final String DIR = "/config/shaderpacks";
	private static final String NL = String.valueOf((char) 10);
	private static final String SELECTED = DIR + "/selected.txt";

	private static String selected;
	private static boolean loadedSelection;
	private static String lastSelected;
	private static boolean loadedLastSelected;
	private static final Set<String> installing = new HashSet<>();
	private static ShaderPackBackend runtime;
	private static ShaderUniforms uniforms;
	private static String builtForName;
	private static ResourceKey<Level> builtForDimension;
	private static String status = "";
	private static final List<String> lastLog = new ArrayList<>();
	private static Runnable onAdded;
	private static boolean targetBytesLogged;
	private static final String LS_RENDER_SCALE = "minecraft.shaderpack.renderScale";
	public static final float LOW_END_DEFAULT_RENDER_SCALE = 0.75F;
	private static float renderScale = 1.0F;
	private static boolean renderScaleLoaded;
	private static boolean renderScaleUserSet;
	private static boolean explicitShadowInterval;
	private static boolean shadowGeometryDirty;
	private static byte cachedLowEndGpu = -1;

	private ShaderPacks() {
	}

	/** Install the hidden file input. Call once after the client exists. */
	public static void install() {
		installFileInput(ShaderPacks::accept);
		// ?shadowevery=N: redraw the shadow map every N frames (default 1 desktop; adaptive 2-4 on Chromebooks/weak GPUs)
		explicitShadowInterval = hasQueryParam("shadowevery");
		ShaderPackRuntime.shadowInterval = Math.max(1, Math.min(8, queryInt("shadowevery", ShaderPackRuntime.shadowInterval)));
		ShaderPackRuntime.effectiveShadowInterval = ShaderPackRuntime.shadowInterval;
		// ?packprepass=0: no depth pre-pass for a pack's opaque terrain (ShaderPackRuntime.depthPrepass);
		// ?packprepassmin=N: only for terrain fragment shaders of at least N characters.
		ShaderPackRuntime.depthPrepass = queryInt("packprepass", 1) != 0;
		// ?packhoist=0: implicit-derivative lookups stay inside branches as the pack wrote them
		ShaderPackRuntime.derivativeHoist = queryInt("packhoist", 1) != 0;
		// ?packpar=1: programs the driver rejected are repaired and relinked together, not one after another
		ShaderPackRuntime.parallelRepair = queryInt("packpar", 1) != 0;
		// ?packmultidraw=0: disable GL_ANGLE_multi_draw + Web263SectionTable in pack terrain/water/shadow shaders
		GlslTranslator.terrainMultiDraw = queryInt("packmultidraw", 1) != 0;
		// ?packcoerce=0: disable upfront conservative int->float coercion (fall back to GlslFixer)
		GlslTranslator.upfrontIntCoercion = queryInt("packcoerce", 1) != 0;
		// ?noshadercache: bypass IndexedDB & in-memory translated shader-pack cache (default ON)
		shaderCacheEnabled = !queryFlag("noshadercache");
		ShaderPackRuntime.prepassMinChars = Math.max(0, queryInt("packprepassmin", ShaderPackRuntime.prepassMinChars));
		// Apply persisted or low-end default render scale unless ?renderscale= / ?shaderscale= was explicitly set in URL
		if (!hasQueryParam("renderscale") && !hasQueryParam("shaderscale")) {
			float savedScale = renderScale();
			if (savedScale < 1.0F) {
				Web263SceneScale.set(savedScale);
			}
		}
		// test and support hooks: window.__shaderPack("name.zip" | null), window.__shaderPackStatus()
		// window.__shaderPackDebug(passes, colortex): run only the first passes and show one buffer; (-1, -1) = normal
		installDebugHook((passes, show) -> {
			ShaderPackRuntime.debugPasses = passes;
			ShaderPackRuntime.debugShow = show;
		});
		// window.__shaderPackDump("composite6"): that pass's final GLSL ES and its live uniform values
		installDumpHook(pass -> runtime == null || uniforms == null ? "no pack running" : runtime.describe(pass, uniforms));
		installPageHooks(name -> select(name == null || name.isEmpty() ? null : name),
			() -> String.join(NL, selected() == null ? "off" : selected(), status, String.join(NL, lastLog), "stored: " + String.join(", ", list())));
		net.minecraft.client.Options.web263ShaderKeybindsVisibleHook = ShaderPacks::hasShaderKeybindsTarget;
		net.minecraft.client.Minecraft.web263ShaderToggleHook = ShaderPacks::toggleSelected;
		net.minecraft.client.Minecraft.web263ShaderReloadHook = ShaderPacks::reloadSelected;
	}

	@JSBody(params = {"name", "fallback"}, script = "try { var m = new RegExp('[?&]' + name + '=(-?[0-9]+)').exec(location.search || '');"
		+ " return m ? parseInt(m[1], 10) : fallback; } catch (e) { return fallback; }")
	private static native int queryInt(String name, int fallback);

	@JSBody(params = {"name"}, script = "try { var s = location.search || '';"
		+ " return new RegExp('[?&]' + name + '(?:=(?!0(?:&|$)|false(?:&|$))[^&]*|&|$)', 'i').test(s);"
		+ " } catch (e) { return false; }")
	private static native boolean queryFlag(String name);

	@JSBody(params = {"name"}, script = "try { var s = location.search || '';"
		+ " return new RegExp('[?&]' + name + '=(?:0|false)(?:&|$)', 'i').test(s);"
		+ " } catch (e) { return false; }")
	private static native boolean queryFlagOff(String name);

	@JSBody(params = {"name"}, script = "try { var s = location.search || '';"
		+ " return new RegExp('[?&]' + name + '(?:=|&|$)', 'i').test(s);"
		+ " } catch (e) { return false; }")
	private static native boolean hasQueryParam(String name);
	@JSFunctor
	private interface DebugHook extends JSObject {
		void debug(int passes, int show);
	}

	@JSBody(params = {"debug"}, script = "window.__shaderPackDebug = debug;")
	private static native void installDebugHook(DebugHook debug);

	@JSFunctor
	private interface DumpHook extends JSObject {
		String dump(String pass);
	}

	@JSBody(params = {"dump"}, script = "window.__shaderPackDump = dump;")
	private static native void installDumpHook(DumpHook dump);

	@JSFunctor
	private interface SelectHook extends JSObject {
		void select(String name);
	}

	@JSFunctor
	private interface StatusHook extends JSObject {
		String status();
	}

	@JSBody(params = {"select", "status"}, script = "window.__shaderPack = select; window.__shaderPackStatus = status;")
	private static native void installPageHooks(SelectHook select, StatusHook status);

	public static List<String> list() {
		File dir = new File(DIR);
		String[] names = dir.list();
		List<String> out = new ArrayList<>();
		if (names != null) {
			for (String n : names) {
				if (n.toLowerCase(Locale.ROOT).endsWith(".zip")) {
					out.add(n);
				}
			}
		}
		Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
		return out;
	}

	private static boolean isValidInstalledPack(final String name) {
		return name != null && !name.isEmpty() && name.equals(sanitize(name)) && new File(DIR, name).isFile();
	}

	/** The chosen pack's file name, or null for Off. */
	public static String selected() {
		if (!loadedSelection) {
			if (!WebSaves.restoreComplete()) return null;
			byte[] b = WebSaves.readFile(SELECTED);
			// An explicitly empty file means Off. An absent file may still
			// have a valid boot mirror from an earlier interrupted save.
			String s = b == null ? lsGet(LS_SELECTED) : new String(b, StandardCharsets.UTF_8).trim();
			selected = isValidInstalledPack(s) ? s : null;
			loadedSelection = WebSaves.persistenceEnabled();
			if (loadedSelection) lsSet(LS_SELECTED, selected == null ? "" : selected);
			if (selected != null) {
				lastSelected = selected;
				loadedLastSelected = true;
				lsSetRaw(LS_LAST_SELECTED, selected);
			}
		}
		return selected;
	}

	/** Last non-null shader pack selected by the player (still installed), or null if none. */
	public static String lastSelected() {
		if (!loadedLastSelected) {
			if (!WebSaves.restoreComplete()) return null;
			String s = lsGet(LS_LAST_SELECTED);
			String trimmed = s == null ? null : s.trim();
			lastSelected = isValidInstalledPack(trimmed) ? trimmed : null;
			loadedLastSelected = WebSaves.persistenceEnabled();
			if (loadedLastSelected && lastSelected == null && trimmed != null && !trimmed.isEmpty()) {
				lsSetRaw(LS_LAST_SELECTED, "");
			}
		}
		if (lastSelected != null && !isValidInstalledPack(lastSelected)) {
			lastSelected = null;
			lsSetRaw(LS_LAST_SELECTED, "");
		}
		if (lastSelected == null) {
			String current = selected();
			if (current != null) {
				lastSelected = current;
				loadedLastSelected = true;
				lsSetRaw(LS_LAST_SELECTED, current);
			}
		}
		return lastSelected;
	}

	/** True when a shader pack is currently selected or can be toggled back on. */
	public static boolean hasShaderKeybindsTarget() {
		return selected() != null || lastSelected() != null;
	}

	public static void select(final String name) {
		if (!WebSaves.restoreComplete()) {
			WebSaves.restore(() -> select(name));
			return;
		}
		selected();
		if (name == null ? selected == null : name.equals(selected)) {
			return;
		}
		try {
			WebSaves.mkdirs(DIR);
			WebSaves.writeFile(SELECTED, (name == null ? "" : name).getBytes(StandardCharsets.UTF_8));
		} catch (Throwable e) {
			saveError("shader selection", String.valueOf(e));
			return;
		}
		selected = name;
		loadedSelection = true;
		if (name != null) {
			lastSelected = name;
			loadedLastSelected = true;
			lsSetRaw(LS_LAST_SELECTED, name);
		}
		ramCache.clear();
		unload();
		if (name != null && !renderScaleUserSet && !hasQueryParam("renderscale") && !hasQueryParam("shaderscale")) {
			float scale = renderScale();
			if (scale < 1.0F) {
				Web263SceneScale.set(scale);
			}
		}
		status = name == null ? "" : "Loads when the world is drawn";
		persist("shader selection", ok -> {
			if (ok && java.util.Objects.equals(selected, name)) lsSet(LS_SELECTED, name == null ? "" : name);
		});
	}

	/** Toggles the active shader pack off or restores {@link #lastSelected()}. Returns the newly selected pack, or null. */
	public static String toggleSelected() {
		String current = selected();
		if (current != null) {
			lastSelected = current;
			loadedLastSelected = true;
			lsSetRaw(LS_LAST_SELECTED, current);
			select(null);
			showActionBar("Shaders: Off");
			return null;
		}
		String prev = lastSelected();
		if (prev == null) {
			return null;
		}
		select(prev);
		showActionBar("Shaders: " + prev);
		return prev;
	}

	/** Evicts caches and reloads the currently active shader pack on the next world frame. */
	public static boolean reloadSelected() {
		String current = selected();
		if (current == null) {
			return false;
		}
		evictRamCache(current);
		optionsCache.remove(current);
		unload();
		status = "Reloading...";
		showActionBar("Reloading shaderpack: " + current);
		return true;
	}

	private static void showActionBar(final String message) {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.gui != null && mc.gui.hud != null) {
			mc.gui.hud.setOverlayMessage(Component.literal(message), false);
		}
	}

	private static void saveError(String item, String detail) {
		status = "Could not save " + item + ". " + detail;
		System.out.println("[shaderpack] " + status);
		toast("Could not save " + item, detail);
	}

	private static void persist(String item, Consumer<Boolean> done) {
		WebSaves.flushFinal(true, ok -> {
			if (!ok) saveError(item, WebSaves.saveFailureReason());
			done.accept(ok);
		});
	}

	/** localStorage mirror of the selection: readable synchronously at boot, before the VFS is restored. */
	private static final String LS_SELECTED = "minecraft.shaderpack.selected";
	private static final String LS_LAST_SELECTED = "minecraft.shaderpack.lastSelected";

	/**
	 * True when shader packs should run natively on WebGPU (default ON; opt out with {@code ?webgpushaders=0}).
	 */
	public static boolean webgpuShadersEnabled() {
		try {
			return !queryFlagOff("webgpushaders");
		} catch (Throwable e) {
			return true;
		}
	}

	/**
	 * True when a shader pack is selected AND WebGPU shaders were explicitly disabled via {@code ?webgpushaders=0},
	 * so the page should boot WebGL2 instead. Returns {@code false} by default so WebGPU runs shader packs live.
	 */
	public static boolean wantsWebGL() {
		try {
			if (webgpuShadersEnabled()) {
				return false;
			}
			String v = lsGet(LS_SELECTED);
			return v != null && !v.isEmpty();
		} catch (Throwable e) {
			return false;
		}
	}

	static float defaultRenderScaleForGpu(final boolean lowEnd) {
		return lowEnd ? LOW_END_DEFAULT_RENDER_SCALE : 1.0F;
	}

	/** Current shader-pack scene render scale (0.5..1.0; defaults to 0.75 on low-end/Chromebook GPUs, 1.0 on desktop). */
	public static float renderScale() {
		if (!renderScaleLoaded) {
			renderScaleLoaded = true;
			boolean loaded = false;
			try {
				String v = lsGet(LS_RENDER_SCALE);
				if (v != null && !v.isEmpty()) {
					float parsed = Float.parseFloat(v.trim());
					if (parsed >= 0.5F && parsed <= 1.0F) {
						renderScale = parsed;
						renderScaleUserSet = true;
						loaded = true;
					}
				}
			} catch (Throwable ignored) {
				// fall back to GPU default
			}
			if (!loaded) {
				renderScale = defaultRenderScaleForGpu(isLowEndGpu());
			}
		}
		return renderScale;
	}

	/** Sets and persists the 3D scene render scale (0.5..1.0) in {@code localStorage} and updates {@link Web263SceneScale}. */
	public static float setRenderScale(final float value) {
		float clamped = Math.max(0.5F, Math.min(1.0F, value));
		renderScale = clamped;
		renderScaleLoaded = true;
		renderScaleUserSet = true;
		lsSetRaw(LS_RENDER_SCALE, Float.toString(clamped));
		return Web263SceneScale.set(clamped);
	}

	@JSBody(params = {"k"}, script = "try { return window.localStorage.getItem(k); } catch (e) { return null; }")
	private static native String lsGet(String k);

	@JSBody(params = {"k", "v"}, script = "try { window.localStorage.setItem(k, v);"
		+ " window.dispatchEvent(new Event('minecraft-web:shaderpack')); } catch (e) {}")
	private static native void lsSet(String k, String v);

	@JSBody(params = {"k", "v"}, script = "try { window.localStorage.setItem(k, v); } catch (e) {}")
	private static native void lsSetRaw(String k, String v);

	public static void remove(final String name) {
		if (installing.contains(name)) {
			toast("Still saving shader pack", "Try removing " + name + " again in a moment.");
			return;
		}
		boolean wasSelected = name.equals(selected());
		boolean wasLastSelected = name.equals(lastSelected());
		File pack = new File(DIR, name);
		File options = new File(optionsFile(name));
		if ((options.exists() && !options.delete()) || !pack.delete()) {
			saveError("shader removal", "Could not delete " + name);
			return;
		}
		if (wasLastSelected) {
			lastSelected = null;
			loadedLastSelected = true;
			lsSetRaw(LS_LAST_SELECTED, "");
		}
		if (wasSelected) {
			select(null);
		}
		optionsCache.remove(name);
		evictRamCache(name);
		persist("shader removal", ok -> {
			if (ok) net.minecraft.client.web.mods.ModrinthClient.forgetInstalled("", name);
		});
	}

	private static final Map<String, PackOptions> optionsCache = new HashMap<>();

	/** OptiFine keeps a pack's option values next to it as {@code <pack>.zip.txt}; so do we. */
	private static String optionsFile(final String name) {
		return DIR + "/" + name + ".txt";
	}

	/** The pack's options, read from its zip on first use; null if the pack cannot be read. */
	public static PackOptions packOptions(final String name) {
		PackOptions cached = optionsCache.get(name);
		if (cached != null) {
			return cached;
		}
		byte[] zip = WebSaves.readFile(DIR + "/" + name);
		Map<String, byte[]> entries = zip == null ? null : WebZipPack.unzip(zip);
		ShaderPack pack = entries == null ? null : ShaderPack.fromZipEntries(name, entries);
		return pack == null ? null : packOptions(name, pack);
	}

	private static PackOptions packOptions(final String name, final ShaderPack pack) {
		PackOptions cached = optionsCache.get(name);
		if (cached == null) {
			cached = PackOptions.parse(pack);
			optionsCache.put(name, cached);
		}
		return cached;
	}

	/** The saved values ({@code NAME=value}, non-defaults only); empty when nothing was changed. */
	public static Map<String, String> optionValues(final String name) {
		byte[] b = WebSaves.readFile(optionsFile(name));
		return PackOptions.readValues(b == null ? null : new String(b, StandardCharsets.UTF_8));
	}

	/**
	 * Saves the values that differ from the pack's defaults and, if this pack is running, drops it
	 * so the next world frame rebuilds it with them (a recompile, so callers only save on a change).
	 */
	public static void saveOptionValues(final String name, final Map<String, String> nonDefault) {
		try {
			WebSaves.mkdirs(DIR);
			WebSaves.writeFile(optionsFile(name), PackOptions.writeValues(nonDefault).getBytes(StandardCharsets.UTF_8));
		} catch (Throwable e) {
			saveError("options for " + name, String.valueOf(e));
			return;
		}
		evictRamCache(name);
		if (name.equals(selected())) {
			unload();
			status = "Reloads with the new options when the world is drawn";
		}
		persist("options for " + name, ok -> {});
	}

	public static String status() {
		return status;
	}

	public static List<String> lastLog() {
		return lastLog;
	}

	public static void choosePack(final Runnable afterAdd) {
		onAdded = afterAdd;
		clickPicker();
	}

	/** A picked or dropped file: stored if it is a shader pack. Returns a problem sentence, or null. */
	public static String accept(final String filename, final Int8Array data) {
		return accept(filename, data.copyToJavaArray());
	}

	public static String accept(final String filename, final byte[] bytes) {
		return accept(filename, bytes, (error, stored) -> {});
	}

	/** Returns immediate validation errors. The completion reports the durable result and on-disk name. */
	public static String accept(final String filename, final byte[] bytes, BiConsumer<String, String> done) {
		String name = sanitize(filename);
		Set<String> entryNames = WebZipPack.entryNames(bytes);
		if (entryNames == null) {
			toast("Could not add " + filename, "Not a .zip file.");
			done.accept("not a zip", name);
			return "not a zip";
		}
		if (ShaderPack.findRoot(entryNames) == null) {
			toast("Could not add " + filename, "No shaders/ folder inside: not a shader pack.");
			done.accept("not a shader pack", name);
			return "not a shader pack";
		}
		String path = DIR + "/" + name;
		if (!installing.add(name)) {
			toast("Still saving shader pack", name);
			done.accept("Already saving " + name, name);
			return "Already saving " + name;
		}
		byte[] previous = WebSaves.readFile(path);
		optionsCache.remove(name); // a new version of the pack may have different options
		evictRamCache(name);
		try {
			WebSaves.mkdirs(DIR);
			if (previous == null && new File(path).exists()) throw new java.io.IOException("Could not back up " + name);
			WebSaves.writeFile(path, bytes);
		} catch (Throwable e) {
			installing.remove(name);
			toast("Could not add " + filename, "The browser refused to store it (out of space?)");
			done.accept("store failed", name);
			return "store failed";
		}
		Runnable r = onAdded;
		onAdded = null;
		int length = bytes.length;
		persist(name, ok -> {
			installing.remove(name);
			if (!ok) {
				String reason = WebSaves.saveFailureReason();
				try {
					if (previous != null) WebSaves.writeFile(path, previous);
					else new File(path).delete();
					WebSaves.flush();
				} catch (Throwable e) {
					saveError("previous shader pack", String.valueOf(e));
				}
				done.accept(reason, name);
				return;
			}
			System.out.println("[shaderpack] added " + name + " (" + length + " bytes)");
			done.accept(null, name);
			if (r != null) r.run();
		});
		return null;
	}

	private static String sanitize(final String filename) {
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < filename.length() && out.length() < 80; i++) {
			char c = filename.charAt(i);
			out.append(c == '/' || c == '\\' || c == ':' || c < ' ' ? '_' : c);
		}
		String name = out.toString();
		return name.toLowerCase(Locale.ROOT).endsWith(".zip") ? name : name + ".zip";
	}

	static void toast(final String title, final String message) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			return;
		}
		net.minecraft.client.gui.components.toasts.SystemToast.addOrUpdate(
			minecraft.gui.toastManager(),
			net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId.PACK_LOAD_FAILURE,
			Component.literal(title), Component.literal(message));
	}

	public static boolean isActive() {
		return runtime != null && !runtime.broken();
	}

	/** Hands draw after the pack's final pass, so carry its held light into the vanilla lightmap. */
	public static int handLightCoords(final int lightCoords) {
		return isActive() && uniforms != null ? uniforms.handLightCoords(lightCoords) : lightCoords;
	}

	public static boolean active() {
		return isActive();
	}

	static ShaderPackBackend activeBackend() {
		return runtime;
	}

	static ShaderUniforms activeUniforms() {
		return uniforms;
	}

	private static void maybeResyncGlState() {
		if (!WebGpuBackend.live() && GlApi.ready()) {
			ShaderPackRuntime.resyncGlState();
		}
	}

	private static boolean isWebGpuInstancedTerrain() {
		GpuDevice device = RenderSystem.tryGetDevice();
		if (device == null) {
			return false;
		}
		com.mojang.renderpearl.api.device.DeviceInfo info = device.getDeviceInfo();
		return info.limits().maxDrawIndirectDrawCount() > 0
			&& info.features().nonZeroFirstInstance()
			&& !info.hintsAndWorkarounds().multiDrawIndirectHasKnownIssues();
	}

	private static ShaderPackBackend createRuntime(final ShaderPack.Directives directives) {
		if (WebGpuBackend.live()) {
			return new WebGpuShaderPackRuntime(directives);
		}
		return new ShaderPackRuntime(directives);
	}

	/**
	 * True when an active shader pack's current world/shadow/prepass terrain program supports
	 * {@code Web263SectionTable} + {@code GL_ANGLE_multi_draw} and the GL backend supports multi-draw.
	 */
	public static boolean isCurrentWorldProgramMultiDrawReady() {
		ShaderPackBackend rt = runtime;
		return rt != null && rt.isCurrentWorldProgramMultiDrawReady();
	}

	/** True while the active shader pack is drawing its shadow map pass. */
	public static boolean isShadowPass() {
		ShaderPackBackend rt = runtime;
		return rt != null && rt.isShadowMode();
	}

	/** True when an active shader pack has a ready shadow map pass. */
	public static boolean hasShadowPass() {
		ShaderPackBackend rt = runtime;
		return rt != null && !rt.broken() && rt.hasShadowPass();
	}

	/**
	 * True when the active shader pack will render a fresh shadow map on this frame (not reusing a
	 * cached shadow map from a previous frame). Valid after {@link #beforeLevel}.
	 */
	public static boolean willRenderShadowThisFrame() {
		ShaderPackBackend rt = runtime;
		ShaderUniforms u = uniforms;
		return rt != null && !rt.broken() && rt.hasShadowPass() && (u == null || !u.reuseShadow);
	}

	/** Active shadow map width/height in texels (0 if inactive or no shadow pass). */
	public static int shadowResolution() {
		ShaderPackBackend rt = runtime;
		return rt != null && !rt.broken() ? rt.shadowResolution() : 0;
	}

	/** Current active shader pack's configured {@code shadowDistance} in blocks (0 if inactive). */
	public static float shadowDistance() {
		ShaderPackBackend rt = runtime;
		return rt != null ? rt.shadowDistance() : 0.0F;
	}

	/** Effective shadow culling half-width in blocks ({@code shadowDistance} scaled by clamped {@code shadowDistanceRenderMul}). */
	public static float shadowCullDistance() {
		ShaderUniforms u = uniforms;
		if (u != null) {
			return u.shadowCullHalfWidth();
		}
		ShaderPackBackend rt = runtime;
		return rt != null ? rt.shadowDistance() : 0.0F;
	}

	/**
	 * Globally monotonic version of the active shadow frustum cache key. Stays constant while rotating
	 * the camera or walking inside a 4x4x4 cell so shadow section lists can be reused at near-zero CPU cost.
	 */
	public static int shadowFrustumVersion() {
		ShaderUniforms u = uniforms;
		return u != null ? u.shadowFrustumVersion() : 0;
	}

	/**
	 * Writes {@code [minSecX, minSecY, minSecZ, maxSecX, maxSecY, maxSecZ]} enclosing the current
	 * light-space shadow frustum in world section coordinates. Returns {@code false} if unavailable.
	 */
	public static boolean shadowFrustumSectionBounds(final int[] out6) {
		ShaderUniforms u = uniforms;
		return u != null && u.shadowFrustumSectionBounds(out6);
	}

	/**
	 * Zero-allocation 3D light-space SAT AABB test for a 16x16x16 chunk section at block origin {@code (ox, oy, oz)}.
	 * Includes conservative padding for quantized caching, grid snapping, and extended sun-ward Z depth.
	 */
	public static boolean isSectionInShadowFrustum(final int ox, final int oy, final int oz) {
		ShaderUniforms u = uniforms;
		return u == null || u.isSectionInShadowFrustum(ox, oy, oz);
	}

	@JSBody(script = "try { if (typeof window.__minecraftWebWeakGpu === 'function' ? !!window.__minecraftWebWeakGpu() : !!window.__minecraftWebWeakGpu) { return true; }"
		+ " if (typeof navigator !== 'undefined') {"
		+ "  var ua = navigator.userAgent || '';"
		+ "  if (/\\bCrOS\\b/.test(ua)) { return true; }"
		+ "  if (navigator.deviceMemory > 0 && navigator.deviceMemory <= 4) { return true; }"
		+ "  if (navigator.hardwareConcurrency > 0 && navigator.hardwareConcurrency <= 4) { return true; }"
		+ " }"
		+ " return false; } catch (e) { return false; }")
	private static native boolean detectLowEndGpuJs();

	@JSBody(script = "try { var r = window.__minecraftWebWeakGpuReady; return typeof r === 'function' ? !!r() : (typeof r === 'boolean' ? r : true); } catch (e) { return true; }")
	private static native boolean weakGpuProbeReadyJs();

	/**
	 * Cached low-end / Chromebook GPU flag backed by {@code window.__minecraftWebWeakGpu} plus
	 * {@code CrOS}, {@code deviceMemory <= 4}, and {@code hardwareConcurrency <= 4}.
	 * Cached in Java once resolved (and after GPU probe readiness) so hot render-loop callers
	 * incur zero WasmGC->JS crossings.
	 */
	public static boolean isLowEndGpu() {
		byte c = cachedLowEndGpu;
		if (c >= 0) {
			return c != 0;
		}
		boolean weak;
		boolean probeReady;
		try {
			weak = detectLowEndGpuJs();
			probeReady = weak || weakGpuProbeReadyJs();
		} catch (Throwable ignored) {
			weak = false;
			probeReady = false;
		}
		if (weak || (probeReady && (runtime != null || job != null || RenderSystem.tryGetDevice() != null))) {
			cachedLowEndGpu = (byte) (weak ? 1 : 0);
		}
		return weak;
	}

	/** Bounded per-frame behind-camera shadow caster compile budget (2 on Chromebooks/weak GPUs, 4 on desktop). */
	public static int shadowBackgroundCompileBudget() {
		return isLowEndGpu() ? 2 : 4;
	}

	/**
	 * Marks shadow-casting terrain geometry dirty so adaptive shadow reuse on low-end GPUs
	 * triggers an immediate fresh shadow draw on the very next frame (0-frame lag on block edits).
	 */
	public static void notifyShadowGeometryChanged() {
		shadowGeometryDirty = true;
	}

	private static boolean isShadowDistanceOptionKey(final String k) {
		return k.equalsIgnoreCase("shadowDistance") || k.equalsIgnoreCase("SHADOW_DISTANCE")
			|| k.equalsIgnoreCase("SHADOW_DIST") || k.equalsIgnoreCase("SHADOW_RANGE")
			|| k.equalsIgnoreCase("SHADOW_DISTANCE_SLIDER");
	}

	/** Unloads the active shader pack runtime and releases all GPU resources cleanly. */
	public static void unload() {
		setTagging(false);
		nextIdbToken++;
		boolean closedAny = false;
		ShaderPackBackend jobRt = job != null ? job.runtime : null;
		job = null;
		ShaderPackBackend activeRt = runtime;
		runtime = null;
		uniforms = null;
		builtForName = null;
		builtForDimension = null;
		uniformsUpdatedBeforeLevel = false;
		reloadHintShown = false;
		targetBytesLogged = false;
		atlasSampler = 0;
		shadowGeometryDirty = false;
		rebind = false;
		dirtyPass = false;
		try {
			if (jobRt != null) {
				closedAny = true;
				try {
					jobRt.close();
				} catch (Throwable t) {
					System.err.println("[shaderpack] failed to close pending runtime: " + t);
				}
			}
			if (activeRt != null) {
				closedAny = true;
				try {
					activeRt.close();
				} catch (Throwable t) {
					System.err.println("[shaderpack] failed to close active runtime: " + t);
				}
			}
		} finally {
			if (closedAny) {
				maybeResyncGlState();
			}
		}
	}

	/**
	 * Called from GameRenderer when {@code minecraft.level == null} (title screen / world exit) so
	 * 100-300 MB of FBOs and colortex targets are released and per-world state is reset cleanly.
	 */
	public static void onNoLevel() {
		if (!ramCache.isEmpty()) {
			ramCache.clear();
		}
		if (runtime != null || job != null || builtForName != null) {
			unload();
			if (selected != null) {
				status = "Loads when the world is drawn";
			}
		}
	}

	/**
	 * Called from LevelRenderer right after the {@code "Main"} RenderPass closes, before
	 * {@code executeOutline} / {@code executeSeeThrough}, so those passes draw to vanilla targets.
	 */
	public static void endWorldPass() {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.endWorldPass();
		}
	}

	/** Called from GameRenderer.renderLevel after the world pass, before the hand. */
	public static void afterLevel(final GameRenderer gameRenderer, final Matrix4f projection, final GameRenderState state) {
		String name = selected();
		if (name == null) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			return;
		}
		boolean webgpu = WebGpuBackend.live();
		if (webgpu && !webgpuShadersEnabled()) {
			if (!reloadHintShown) {
				reloadHintShown = true;
				status = "Reload required";
				toast("Reload required", "Click Apply & Reload in Shader Packs.");
			}
			return;
		}
		if (!webgpu && !GlApi.ready()) {
			return;
		}
		ResourceKey<Level> dimKey = mc.level.dimension();
		if (dimKey != builtForDimension || !name.equals(builtForName)) {
			unload();
			builtForName = name;
			builtForDimension = dimKey;
			job = begin(name, dimKey.identifier().toString());
		}
		if (job != null) {
			// the pack is still being built or warmed up: one step per frame while vanilla keeps drawing
			step();
			return;
		}
		if (runtime == null || runtime.broken()) {
			return;
		}
		com.mojang.blaze3d.pipeline.RenderTarget main = gameRenderer.mainRenderTarget();
		GpuTexture color = main.getColorTexture();
		GpuTexture depth = main.getDepthTexture();
		if (color == null || depth == null) {
			return;
		}
		if (!webgpu && (!(color instanceof GlTexture) || !(depth instanceof GlTexture))) {
			return;
		}
		if (!uniformsUpdatedBeforeLevel) {
			uniforms.reuseShadow = false;
			uniforms.update(mc, state, projection, main.width, main.height);
		}
		uniformsUpdatedBeforeLevel = false;
		runtime.render(color, depth, main.width, main.height, uniforms);
		if (runtime.broken()) {
			setTagging(false);
			List<String> rtLog = runtime.log();
			String err = rtLog.isEmpty() ? "render failed" : rtLog.get(rtLog.size() - 1);
			status = "Stopped: " + err;
			toast("Shader pack stopped", err);
		} else if (!targetBytesLogged && runtime.targetBytes() > 0L) {
			targetBytesLogged = true;
			System.out.println("[shaderpack] " + name + " targets " + (runtime.targetBytes() >> 20) + " MB (" + main.width + "x" + main.height + ")");
		}
	}

	private static boolean uniformsUpdatedBeforeLevel;
	private static boolean reloadHintShown;

	/**
	 * Called from GameRenderer.renderLevel before the world is drawn. With a pack that has a world
	 * program (gbuffers_terrain), its buffers are cleared, prepare* passes run, and its uniforms
	 * are computed here so the terrain it shades during the world pass sees this frame's values.
	 */
	public static void beforeLevel(final GameRenderer gameRenderer, final Matrix4f projection, final GameRenderState state) {
		if (runtime == null || runtime.broken() || !runtime.hasWorldProgram()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.level.dimension() != builtForDimension) {
			return; // a dimension change rebuilds in afterLevel first
		}
		if (ShaderBlockIds.hasPendingTags() && ShaderBlockIds.rebuildIfTagsArrived(lastLog)) {
			refreshBlockIdsAndSections();
		}
		com.mojang.blaze3d.pipeline.RenderTarget main = gameRenderer.mainRenderTarget();
		GpuTexture color = main.getColorTexture();
		GpuTexture depth = main.getDepthTexture();
		if (color == null || depth == null) {
			return;
		}
		if (!WebGpuBackend.live() && (!(color instanceof GlTexture) || !(depth instanceof GlTexture))) {
			return;
		}
		int shadowInt;
		if (explicitShadowInterval) {
			shadowInt = ShaderPackRuntime.shadowInterval;
		} else if (isLowEndGpu() && runtime.hasShadowPass()) {
			net.minecraft.world.phys.Vec3 camPos = state.levelRenderState.cameraRenderState.pos;
			float skyAngle = ShaderUniforms.computeSkyAngle(state.levelRenderState.skyRenderState);
			shadowInt = uniforms.computeAdaptiveShadowInterval(camPos.x, camPos.y, camPos.z, skyAngle, shadowGeometryDirty);
		} else {
			shadowInt = ShaderPackRuntime.shadowInterval;
		}
		ShaderPackRuntime.effectiveShadowInterval = shadowInt;
		boolean reuse = runtime.reuseShadowThisFrame();
		if (!reuse) {
			shadowGeometryDirty = false;
		}
		uniforms.reuseShadow = reuse;
		uniforms.update(mc, state, projection, main.width, main.height);
		uniformsUpdatedBeforeLevel = true;
		runtime.beginWorld(color, depth, main.width, main.height, uniforms);
	}

	/**
	 * Block ids and face directions in new terrain meshes (ShaderBlockIds), on while a pack's world
	 * program draws terrain. Switching rebuilds every section: vanilla's terrain shader must not
	 * see the extra lightmap bits, and the pack's program needs them on every section.
	 */
	/**
	 * Called when world block tags sync from the server (or automatically on first world frame
	 * if {@code block.properties} tags were empty at boot): rebuilds {@link ShaderBlockIds},
	 * re-uploads {@code iris_BlockIdTable}, and triggers section re-tagging without recompiling shaders.
	 */
	public static void onTagsUpdated() {
		if (ShaderBlockIds.rebuildOnTagsUpdated(lastLog)) {
			refreshBlockIdsAndSections();
		}
	}

	private static void refreshBlockIdsAndSections() {
		ShaderPackBackend rt = runtime;
		if (rt != null && !rt.broken()) {
			try {
				rt.refreshBlockIds();
			} catch (RuntimeException e) {
				lastLog.add("block id texture refresh failed: " + e);
			}
		}
		if (ShaderBlockIds.active) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.levelExtractor != null) {
				mc.levelExtractor.allChanged();
			}
		}
	}

	private static void setTagging(final boolean on) {
		if (ShaderBlockIds.active == on) {
			return;
		}
		ShaderBlockIds.active = on;
		ShaderBlockIds.version++;
		Minecraft mc = Minecraft.getInstance();
		if (mc.levelExtractor != null) {
			mc.levelExtractor.allChanged();
		}
	}

	/** Set to make the GlCommandEncoder twin re-bind (and report) the next draw's pipeline. */
	public static boolean rebind;

	/**
	 * Called by the ChunkSectionsToRender twin before opaque terrain: true if the pack's shadow
	 * program is ready, in which case the caller draws solid and cutout terrain once more (into the
	 * shadow map) and then calls {@link #endShadow}.
	 */
	public static boolean beginShadow() {
		ShaderPackBackend rt = runtime;
		if (rt == null || !rt.beginShadow()) {
			return false;
		}
		rebind = true;
		return true;
	}

	/** While a pack's world program draws: its atlas sampler object (0 = none) and vanilla's atlas texture unit. */
	public static int atlasSampler;
	public static int atlasUnit;

	/** Set after the pack's passes ran inside a render pass: the GlCommandEncoder twin re-binds all of that pass's state. */
	public static boolean dirtyPass;

	/** Current render pass debug label (e.g. "Sun", "Moon") set by GlCommandEncoder for celestial renderStage detection. */
	public static String currentPassLabel = "";

	/**
	 * Called by the ChunkSectionsToRender twin before translucent terrain: the pack's deferred
	 * passes run now, as in Iris, so they light the opaque world only and water is drawn over
	 * their result.
	 */
	public static void beforeTranslucent() {
		ShaderPackBackend rt = runtime;
		if (rt != null && rt.beforeTranslucent()) {
			rebind = true;
			dirtyPass = true;
		}
	}

	public static void endShadow() {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.endShadow();
		}
		rebind = true;
	}

	/**
	 * Called by the ChunkSectionsToRender twin before opaque terrain, after the shadow map: true if
	 * the pack's terrain program is expensive enough to be worth a depth pre-pass, in which case the
	 * caller draws solid and cutout terrain once (depth only), calls {@link #endDepthPrepass}, draws
	 * them again and calls {@link #endOpaqueTerrain}.
	 */
	public static boolean beginDepthPrepass() {
		ShaderPackBackend rt = runtime;
		if (rt == null || !rt.beginDepthPrepass()) {
			return false;
		}
		rebind = true;
		return true;
	}

	public static void endDepthPrepass() {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.endDepthPrepass();
		}
		rebind = true;
	}

	public static void endOpaqueTerrain() {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.endOpaqueTerrain();
		}
		rebind = true;
	}

	/**
	 * Marks the start of a Distant Horizons / WebLOD draw bucket. Bypasses opaque depth-prepass
	 * {@code EQUAL} shading (LODs did not run in the vanilla prepass) and, when {@code grainSampler}
	 * is true, preserves the tiled {@code REPEAT} pixel-grain sampler on {@code Sampler0}.
	 */
	public static void beginLodDraw(final boolean grainSampler) {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.setLodDrawState(true, grainSampler);
			rebind = true;
			if (grainSampler) {
				// Force GlCommandEncoder to rebind Sampler0 (grainSampler) even when FrontendRenderPass
				// deduplicates identical (grainView, grainSampler) across Grain Opaque -> Grain Water.
				dirtyPass = true;
			}
		}
	}

	/** Restores normal shader-pack terrain/sampler state after a WebLOD draw bucket finishes. */
	public static void endLodDraw() {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.setLodDrawState(false, false);
			rebind = true;
		}
	}

	/** Returns the active shader pack's {@code clouds} setting ({@code "off"}, {@code "fast"}, {@code "fancy"}, or {@code null}). */
	public static String cloudsSetting() {
		ShaderPackBackend rt = runtime;
		return rt != null && !rt.broken() ? rt.cloudsSetting() : null;
	}

	/** True when the active shader pack disables vanilla clouds ({@code clouds=off} or disabled {@code gbuffers_clouds}). */
	public static boolean isCloudsDisabled() {
		ShaderPackBackend rt = runtime;
		return rt != null && !rt.broken() && rt.isCloudsDisabled();
	}

	/** Routes the next vertex-backed cloud draw into {@code gbuffers_clouds} with {@code STAGE_CLOUDS} on both WebGL2 and WebGPU. */
	public static void beginCloudDraw() {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.setCloudDrawState(true);
			rebind = true;
			dirtyPass = true;
		}
	}

	/** Restores normal entity/world pipeline routing after a shader-pack cloud draw finishes. */
	public static void endCloudDraw() {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.setCloudDrawState(false);
			rebind = true;
		}
	}

	/**
	 * True when the active WebGPU shader pack expects per-instance chunk section transforms on
	 * vertex buffer slot 1 ({@code SOLID_TERRAIN_MULTIDRAW} / {@code TRANSLUCENT_TERRAIN_MULTIDRAW}).
	 */
	public static boolean isWebGpuInstancedTerrainActive() {
		ShaderPackBackend rt = runtime;
		return rt != null && !rt.broken() && rt.isWebGpuInstancedTerrainActive();
	}

	/** Called by the GlCommandEncoder twin whenever a pipeline is bound for drawing. */
	public static void onPipelineBound(final com.mojang.renderpearl.backend.opengl.GlRenderPipeline pipeline) {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.onPipelineBound(pipeline);
		}
	}

	/** Called by backend command encoders (e.g. WebGPU) when a backend render pipeline is bound. */
	public static void onPipelineBound(final BackendRenderPipeline pipeline) {
		ShaderPackBackend rt = runtime;
		if (rt != null) {
			rt.onPipelineBound(pipeline);
		}
	}

	/**
	 * A pack being built. Translating, compiling, linking and warming up run incrementally (one
	 * small piece per frame) so large packs do not freeze the browser page or stall Frame 1.
	 */
	private static final class Job {
		String name;
		String dimension;
		long startedMs;
		byte[] zipBytes;
		String cacheKey;
		boolean cacheHit;
		String cacheSource = "cold";
		int idbToken;
		volatile boolean idbDone;
		byte[] idbBytes;
		ShaderPack pack;
		Map<String, byte[]> ramCustomImages;
		Map<String, Integer> ramCustomFlags;
		PackPrograms programs;
		ShaderPackBackend runtime;
		/** -1 async IDB cache lookup, 0 translating (+ pipelined compile/link), 1 compiling (cached/fallback), 2 waiting for links, 3 warming up 1x1 PSO draws. */
		int phase;
		String shown = "";
		boolean repaired;
		boolean repairing;
		boolean streamingStarted;
		boolean userSetShadowRes;
		boolean userSetShadowDist;
		long phase2StartedMs;
	}

	private static Job job;

	/** True while a pack is being built (the Shader Packs screen shows the progress line). */
	public static boolean building() {
		return job != null;
	}

	/** Opt-out via {@code ?noshadercache}; default ON. */
	public static boolean shaderCacheEnabled = true;
	private static final String SHADER_CACHE_DB = "minecraft-web-shader-cache";
	private static final int SHADER_CACHE_DB_VERSION = 1;
	private static final String TRANSLATOR_SCHEMA_VERSION = "mw-sp-v10";
	private static final int SHADER_CACHE_MAGIC = 0x4D575343;
	private static final int SHADER_CACHE_FORMAT = 2;
	private static final int RAM_CACHE_MAX_ENTRIES = 3;
	private static final int IDB_MAX_ENTRIES = 12;
	private static final long IDB_LOOKUP_TIMEOUT_MS = 1500L;
	private static final long LINK_TIMEOUT_MS = 45_000L;
	private static int nextIdbToken;

	/** Small in-memory LRU cache (Overworld/Nether/End; capped to 1 on low-end/Chromebook) so dimension switches hit RAM in ~1 ms. */
	private static final LinkedHashMap<String, CachedPackData> ramCache = new LinkedHashMap<String, CachedPackData>(4, 0.75F, true) {
		@Override
		protected boolean removeEldestEntry(final Map.Entry<String, CachedPackData> eldest) {
			return this.size() > (isLowEndGpu() ? 1 : RAM_CACHE_MAX_ENTRIES);
		}
	};

	private static void evictRamCache(final String packName) {
		if (packName == null || ramCache.isEmpty()) {
			return;
		}
		Iterator<Map.Entry<String, CachedPackData>> it = ramCache.entrySet().iterator();
		while (it.hasNext()) {
			CachedPackData d = it.next().getValue();
			if (d != null && packName.equals(d.packName)) {
				it.remove();
			}
		}
	}

	private static Job begin(final String name, final String dimension) {
		lastLog.clear();
		byte[] zip = WebSaves.readFile(DIR + "/" + name);
		if (zip == null) {
			fail(name, "could not read the pack");
			return null;
		}
		byte[] optBytes = WebSaves.readFile(optionsFile(name));
		boolean userSetShadowRes = false;
		boolean userSetShadowDist = false;
		if (optBytes != null && optBytes.length > 0) {
			try {
				Map<String, String> saved = PackOptions.readValues(new String(optBytes, StandardCharsets.UTF_8));
				for (String k : saved.keySet()) {
					if (k.equalsIgnoreCase("shadowMapResolution") || k.equalsIgnoreCase("SHADOW_QUALITY")
						|| k.equalsIgnoreCase("SHADOW_RES") || k.equalsIgnoreCase("shadowResolution")) {
						userSetShadowRes = true;
					} else if (isShadowDistanceOptionKey(k)) {
						userSetShadowDist = true;
					}
				}
			} catch (RuntimeException ignored) {
				// handled during cold parse if needed
			}
		}

		Job j = new Job();
		j.name = name;
		j.dimension = dimension;
		j.startedMs = System.currentTimeMillis();
		j.zipBytes = zip;
		j.userSetShadowRes = userSetShadowRes;
		j.userSetShadowDist = userSetShadowDist;

		if (shaderCacheEnabled) {
			j.cacheKey = buildCacheKey(name, zip, optBytes, dimension, userSetShadowRes, userSetShadowDist);
			CachedPackData ramHit = ramCache.get(j.cacheKey);
			if (ramHit != null) {
				j.cacheHit = true;
				j.cacheSource = "ram";
				if (startCompileFromCache(j, ramHit)) {
					progress(j, "Loading: compiling cached shaders");
					return j;
				}
				ramCache.remove(j.cacheKey);
				j.cacheHit = false;
				j.cacheSource = "cold";
				return beginColdTranslation(j) ? j : null;
			}
			final int token = ++nextIdbToken;
			j.idbToken = token;
			j.phase = -1;
			progress(j, "Loading: checking shader cache");
			idbGet(SHADER_CACHE_DB, SHADER_CACHE_DB_VERSION, j.cacheKey, data -> {
				Job cur = job;
				if (cur != null && cur.idbToken == token) {
					cur.idbBytes = data == null ? null : data.copyToJavaArray();
					cur.idbDone = true;
				}
			});
			return j;
		}

		j.cacheSource = "disabled";
		return beginColdTranslation(j) ? j : null;
	}

	private static boolean beginColdTranslation(final Job j) {
		byte[] zip = j.zipBytes;
		j.zipBytes = null;
		Map<String, byte[]> entries = zip == null ? null : WebZipPack.unzip(zip);
		ShaderPack pack = entries == null ? null : ShaderPack.fromZipEntries(j.name, entries);
		if (pack == null) {
			job = null;
			fail(j.name, "could not read the pack");
			return false;
		}
		j.pack = pack;
		Map<String, String> overrides;
		Map<String, String> optionMacros = new HashMap<>();
		PackOptions packOptions = null;
		Set<String> disabledPrograms = Collections.emptySet();
		boolean userSetShadowRes = false;
		boolean userSetShadowDist = false;
		try {
			packOptions = packOptions(j.name, pack);
			Map<String, String> saved = optionValues(j.name);
			if (saved != null) {
				for (String k : saved.keySet()) {
					if (k.equalsIgnoreCase("shadowMapResolution") || k.equalsIgnoreCase("SHADOW_QUALITY")
						|| k.equalsIgnoreCase("SHADOW_RES") || k.equalsIgnoreCase("shadowResolution")) {
						userSetShadowRes = true;
					} else if (isShadowDistanceOptionKey(k)) {
						userSetShadowDist = true;
					}
				}
			}
			overrides = packOptions.effective(saved);
			optionMacros = packOptions.macros(saved);
			disabledPrograms = packOptions.disabledPrograms(packOptions.values(saved));
			if (!overrides.isEmpty()) {
				lastLog.add(overrides.size() + " option(s) changed from the defaults: " + overrides);
			}
			if (!disabledPrograms.isEmpty()) {
				lastLog.add("profile disables programs: " + disabledPrograms);
			}
		} catch (RuntimeException e) {
			// a menu the parser does not understand must not stop the pack from running
			lastLog.add("could not read the pack's options, using its defaults: " + e);
			overrides = null;
		}
		PackPrograms programs = new PackPrograms(pack, j.dimension, overrides);
		programs.packOptions = packOptions;
		programs.optionMacros.putAll(optionMacros);
		programs.disabledPrograms.addAll(disabledPrograms);
		boolean webgpu = WebGpuBackend.live();
		programs.webgpuMode = webgpu;
		programs.webgpuInstancedTerrain = webgpu && isWebGpuInstancedTerrain();
		programs.terrainMultiDraw = !webgpu && GlslTranslator.terrainMultiDraw && GlApi.terrainMultiDrawAvailable();
		boolean lowEnd = isLowEndGpu();
		programs.maxShadowResolution = (!userSetShadowRes && lowEnd) ? 1024 : 0;
		programs.maxShadowDistance = (!userSetShadowDist && lowEnd) ? 96.0F : 0.0F;
		// Iris's BIOME_* macros, numbered like the biome uniform
		programs.macros.putAll(ShaderUniforms.biomeMacros(Minecraft.getInstance().level));
		try {
			programs.loadBegin();
		} catch (RuntimeException e) {
			job = null;
			fail(j.name, "could not preprocess: " + e);
			return false;
		}
		j.programs = programs;
		j.userSetShadowRes = userSetShadowRes;
		j.userSetShadowDist = userSetShadowDist;
		j.phase = 0;
		progress(j, "Loading: reading the pack");
		return true;
	}

	private static boolean startCompileFromCache(final Job j, final CachedPackData cached) {
		try {
			ShaderPack tempPack = null;
			String folder = cached.folder;
			if (folder == null || cached.ramCustomImages == null || cached.ramCustomFlags == null) {
				byte[] zip = j.zipBytes;
				Map<String, byte[]> entries = zip == null ? null : WebZipPack.unzip(zip);
				tempPack = entries == null ? null : ShaderPack.fromZipEntries(j.name, entries);
				if (tempPack == null) {
					return false;
				}
				if (folder == null) {
					folder = tempPack.dimensionFolder(j.dimension);
					cached.folder = folder;
				}
			}
			PackPrograms programs = cached.toPackPrograms(folder, j.dimension);
			if (programs == null) {
				return false;
			}
			boolean lowEnd = isLowEndGpu();
			Map<String, Integer> textureFlags = cached.ramCustomFlags;
			Map<String, byte[]> images = cached.ramCustomImages;
			if (images == null || textureFlags == null) {
				textureFlags = new HashMap<>();
				images = customTextures(tempPack, programs, textureFlags);
				if (!lowEnd) {
					cached.ramCustomImages = images;
					cached.ramCustomFlags = textureFlags;
				}
			}
			j.ramCustomImages = lowEnd ? null : images;
			j.ramCustomFlags = lowEnd ? null : textureFlags;
			try {
				ShaderBlockIds.build(programs.blockProperties, lastLog);
			} catch (RuntimeException e) {
				ShaderBlockIds.clear();
				lastLog.add("block.properties not understood: " + e);
			}
			ShaderPackBackend rt = createRuntime(programs.directives);
			rt.setCustomShadowResolution(j.userSetShadowRes);
			rt.setCachedPassSources(cached.finalPasses);
			boolean ok = rt.buildBegin(programs, images, textureFlags);
			maybeResyncGlState();
			if (!ok) {
				rt.close();
				maybeResyncGlState();
				return false;
			}
			j.programs = programs;
			j.runtime = rt;
			j.zipBytes = null;
			j.ramCustomImages = null;
			j.ramCustomFlags = null;
			j.phase = 1;
			long hitMs = System.currentTimeMillis() - j.startedMs;
			System.out.println("[shaderpack] cache hit (" + j.cacheSource + ") for " + j.name + " [" + j.dimension
				+ "] in " + hitMs + "ms (" + programs.programs.size() + " post passes, "
				+ cached.finalPasses.size() + " cached shaders)");
			return true;
		} catch (Throwable e) {
			System.out.println("[shaderpack] shader cache restore failed, falling back to cold translate: " + e);
			return false;
		}
	}

	/** One piece of the build; ends the job when the pack is ready or has failed. */
	private static void step() {
		Job j = job;
		try {
			if (j.phase == -1) {
				boolean timedOut = !j.idbDone && System.currentTimeMillis() - j.startedMs >= IDB_LOOKUP_TIMEOUT_MS;
				if (!j.idbDone && !timedOut) {
					return;
				}
				byte[] payload = j.idbBytes;
				j.idbBytes = null;
				if (payload != null && payload.length > 0) {
					CachedPackData cached = CachedPackData.deserialize(payload, j.name);
					if (cached != null) {
						j.cacheHit = true;
						j.cacheSource = "idb";
						if (startCompileFromCache(j, cached)) {
							ramCache.put(j.cacheKey, cached);
							progress(j, "Loading: compiling cached shaders");
							return;
						}
						j.cacheHit = false;
						j.cacheSource = "cold";
					}
				}
				if (timedOut) {
					System.out.println("[shaderpack] IndexedDB cache lookup timed out; translating cold");
				}
				beginColdTranslation(j);
			} else if (j.phase == 0) {
				long until = System.currentTimeMillis() + 8L;
				boolean more = true;
				while (more) {
					try {
						more = j.programs.loadStep();
					} catch (RuntimeException e) {
						job = null;
						if (j.runtime != null) {
							j.runtime.close();
							maybeResyncGlState();
						}
						fail(j.name, "could not preprocess: " + e);
						return;
					}
					if (!j.streamingStarted && j.programs.directivesReady()) {
						if (!startCompileStreaming(j)) {
							return;
						}
					} else if (j.streamingStarted) {
						for (PackPrograms.BuiltEntry entry : j.programs.drainStreamed()) {
							j.runtime.submitBuiltEntry(entry);
						}
					}
					if (!more || System.currentTimeMillis() >= until) {
						break;
					}
				}
				progress(j, "Loading: translated " + j.programs.stepsDone() + " of " + j.programs.stepsTotal() + " programs");
				if (!more) {
					if (j.streamingStarted) {
						for (PackPrograms.BuiltEntry entry : j.programs.drainStreamed()) {
							j.runtime.submitBuiltEntry(entry);
						}
						j.runtime.submitRemainingPrelinkLayouts();
						lastLog.addAll(j.programs.log);
						j.phase = j.runtime.buildStepsDone() < j.runtime.buildStepsTotal() ? 1 : 2;
					} else {
						startCompile(j);
					}
				}
			} else if (j.phase == 1) {
				// Time-budgeted submission (8 ms/frame) so cached/pre-translated packs kick off all parallel ANGLE links in 1-2 frames
				long until = System.currentTimeMillis() + 8L;
				boolean more = true;
				while (more) {
					more = j.runtime.buildStep();
					if (!more || System.currentTimeMillis() >= until) {
						break;
					}
				}
				progress(j, "Loading: compiled " + j.runtime.buildStepsDone() + " of " + j.runtime.buildStepsTotal() + " programs");
				if (!more) {
					j.phase = 2;
				}
			} else if (j.phase == 2) {
				if (j.phase2StartedMs == 0L) {
					j.phase2StartedMs = System.currentTimeMillis();
				}
				int started = j.runtime.linksStarted();
				int done = j.runtime.linksDone();
				if (done < started && System.currentTimeMillis() - j.phase2StartedMs >= LINK_TIMEOUT_MS) {
					job = null;
					j.runtime.log().add("shader link timed out after " + (LINK_TIMEOUT_MS / 1000L) + "s (" + done + "/" + started + ")");
					lastLog.addAll(j.runtime.log());
					j.runtime.close();
					maybeResyncGlState();
					fail(j.name, "shader link timed out (" + done + "/" + started + " programs)");
					return;
				}
				progress(j, "Loading: the graphics driver has built " + done + " of " + started + " programs");
				if (ShaderPackRuntime.parallelRepair && !j.repaired && (j.repairing || done >= started)) {
					// repair the programs the driver rejected, a few per frame; their new links then run together
					j.repairing = true;
					if (!j.runtime.repairStep()) {
						j.repaired = true;
					}
				} else if (done >= started) {
					startWarmup(j);
				}
			} else {
				boolean more = j.runtime.warmupStep();
				if (more) {
					progress(j, "Warming up: " + j.runtime.warmupDone() + " of " + j.runtime.warmupTotal() + " passes");
				} else {
					finish(j);
				}
			}
		} catch (RuntimeException e) {
			job = null;
			if (j.runtime != null) {
				j.runtime.log().add("build failed: " + e);
				lastLog.addAll(j.runtime.log());
				j.runtime.close();
				maybeResyncGlState();
			}
			fail(j.name, "build failed: " + e);
		}
	}

	/**
	 * Initializes the runtime as soon as buffer Format directives and gbuffers_terrain are translated,
	 * submitting already-translated programs immediately so the driver compiles them while remaining passes translate.
	 */
	private static boolean startCompileStreaming(final Job j) {
		PackPrograms programs = j.programs;
		boolean lowEnd = isLowEndGpu();
		Map<String, Integer> textureFlags = new HashMap<>();
		Map<String, byte[]> images = customTextures(programs.pack, programs, textureFlags);
		j.ramCustomImages = lowEnd ? null : images;
		j.ramCustomFlags = lowEnd ? null : textureFlags;
		try {
			ShaderBlockIds.build(programs.blockProperties, lastLog);
		} catch (RuntimeException e) {
			ShaderBlockIds.clear();
			lastLog.add("block.properties not understood: " + e);
		}
		ShaderPackBackend rt = createRuntime(programs.directives);
		rt.setCustomShadowResolution(j.userSetShadowRes);
		j.runtime = rt;
		boolean ok = rt.buildBeginStreaming(programs, images, textureFlags);
		maybeResyncGlState();
		if (!ok) {
			job = null;
			List<String> rtLog = rt.log();
			lastLog.addAll(programs.log);
			lastLog.addAll(rtLog);
			rt.close();
			maybeResyncGlState();
			fail(j.name, rtLog.isEmpty() ? "no program compiled" : rtLog.get(rtLog.size() - 1));
			return false;
		}
		j.streamingStarted = true;
		for (PackPrograms.BuiltEntry entry : programs.drainStreamed()) {
			rt.submitBuiltEntry(entry);
		}
		return true;
	}

	/** Fallback non-streaming compile entry point. */
	private static void startCompile(final Job j) {
		PackPrograms programs = j.programs;
		lastLog.addAll(programs.log);
		boolean lowEnd = isLowEndGpu();
		Map<String, Integer> textureFlags = new HashMap<>();
		Map<String, byte[]> images = customTextures(programs.pack, programs, textureFlags);
		j.ramCustomImages = lowEnd ? null : images;
		j.ramCustomFlags = lowEnd ? null : textureFlags;
		try {
			ShaderBlockIds.build(programs.blockProperties, lastLog);
		} catch (RuntimeException e) {
			ShaderBlockIds.clear();
			lastLog.add("block.properties not understood: " + e);
		}
		ShaderPackBackend rt = createRuntime(programs.directives);
		rt.setCustomShadowResolution(j.userSetShadowRes);
		j.runtime = rt;
		boolean ok = rt.buildBegin(programs, images, textureFlags);
		maybeResyncGlState();
		if (!ok) {
			job = null;
			List<String> rtLog = rt.log();
			lastLog.addAll(rtLog);
			rt.close();
			maybeResyncGlState();
			fail(j.name, rtLog.isEmpty() ? "no program compiled" : rtLog.get(rtLog.size() - 1));
			return;
		}
		j.phase = 1;
	}

	/** Collects finished links and enters staggered 1x1 PSO warmup (1 pass per frame). */
	private static void startWarmup(final Job j) {
		ShaderPackBackend rt = j.runtime;
		boolean ok;
		try {
			ok = rt.buildFinish();
		} catch (RuntimeException e) {
			rt.log().add("build failed: " + e);
			ok = false;
		}
		maybeResyncGlState();
		List<String> rtLog = rt.log();
		lastLog.addAll(rtLog);
		for (String line : lastLog) {
			System.out.println("[shaderpack] " + line);
		}
		if (!ok) {
			job = null;
			rt.close();
			maybeResyncGlState();
			fail(j.name, rtLog.isEmpty() ? "no program compiled" : rtLog.get(rtLog.size() - 1));
			return;
		}
		if (rt.warmupTotal() > 0) {
			j.phase = 3;
			progress(j, "Warming up: 0 of " + rt.warmupTotal() + " passes");
		} else {
			finish(j);
		}
	}

	private static void finish(final Job j) {
		job = null;
		ShaderPackBackend rt = j.runtime;
		PackPrograms programs = j.programs;
		runtime = rt;
		uniforms = new ShaderUniforms(programs);
		uniforms.configureActiveUniforms(rt.collectActiveUniformNames(), rt.hasShadowPass());
		targetBytesLogged = false;
		setTagging(rt.hasWorldProgram());
		if (!j.cacheHit && shaderCacheEnabled && j.cacheKey != null) {
			try {
				boolean lowEnd = isLowEndGpu();
				CachedPackData cached = CachedPackData.from(j.name, programs, rt.exportFinalPassSources(),
					lowEnd ? null : j.ramCustomImages, lowEnd ? null : j.ramCustomFlags);
				ramCache.put(j.cacheKey, cached);
				byte[] payload = cached.serialize();
				if (payload != null && payload.length > 0) {
					idbPut(SHADER_CACHE_DB, SHADER_CACHE_DB_VERSION, j.cacheKey,
						Int8Array.copyFromJavaArray(payload), IDB_MAX_ENTRIES);
				}
			} catch (Throwable e) {
				System.out.println("[shaderpack] could not store shader cache: " + e);
			}
		}
		j.ramCustomImages = null;
		j.ramCustomFlags = null;
		long ms = System.currentTimeMillis() - j.startedMs;
		StringBuilder logMsg = new StringBuilder();
		logMsg.append(programs.programs.size()).append(" passes ready in ").append(ms).append(" ms");
		if (rt.hasShadowPass()) {
			logMsg.append("; shadows on");
		} else if (!programs.unsupported.isEmpty()) {
			logMsg.append("; no shadows");
		}
		logMsg.append(rt.hasWorldProgram() ? "; pack shades terrain" : "; world shading is vanilla");
		status = "Active";
		System.out.println("[shaderpack] " + j.name + " for " + j.dimension + ": " + logMsg + " (cache=" + j.cacheSource + ")");
		if (ms > 3000) {
			toast("Shader pack ready", shortName(j.name));
		}
	}

	/** The status line while loading, and a toast when the stage changes (not every frame). */
	private static void progress(final Job j, final String text) {
		status = text;
		String stage = text.indexOf(':') < 0 ? text : j.phase <= 0 ? "translating" : j.phase == 1 ? "compiling" : j.phase == 2 ? "linking" : "warming";
		if (!stage.equals(j.shown) && System.currentTimeMillis() - j.startedMs > 1500) {
			j.shown = stage;
			toast("Loading shader pack", shortName(j.name) + (j.phase == 3 ? ": warming up passes" : ""));
		}
	}

	private static String shortName(final String file) {
		String n = file.toLowerCase(Locale.ROOT).endsWith(".zip") ? file.substring(0, file.length() - 4) : file;
		return n.length() > 40 ? n.substring(0, 40) + "..." : n;
	}

	private static void fail(final String name, final String why) {
		status = "Failed: " + why;
		lastLog.add(why);
		System.out.println("[shaderpack] " + name + ": " + why);
		toast("Shader pack failed", why.length() > 80 ? why.substring(0, 80) + "..." : why);
	}

	private static final Pattern MCMETA_BLUR = Pattern.compile("\"blur\"\\s*:\\s*(true|false)");
	private static final Pattern MCMETA_CLAMP = Pattern.compile("\"clamp\"\\s*:\\s*(true|false)");

	/**
	 * Parses a custom texture's optional {@code .png.mcmeta} into bit flags:
	 * bit 0 = blur (LINEAR vs NEAREST), bit 1 = clamp (CLAMP_TO_EDGE vs REPEAT).
	 * Without an {@code .mcmeta}, defaults to blur=true, clamp=false (flag 1) to match legacy repeat/linear.
	 */
	private static int parseMcmetaFlags(final String mcmeta) {
		if (mcmeta == null || mcmeta.isEmpty()) {
			return ShaderPackRuntime.CUSTOM_FLAG_BLUR;
		}
		boolean blur = false;
		boolean clamp = false;
		Matcher bm = MCMETA_BLUR.matcher(mcmeta);
		if (bm.find()) {
			blur = bm.group(1).equals("true");
		}
		Matcher cm = MCMETA_CLAMP.matcher(mcmeta);
		if (cm.find()) {
			clamp = cm.group(1).equals("true");
		}
		return (blur ? ShaderPackRuntime.CUSTOM_FLAG_BLUR : 0) | (clamp ? ShaderPackRuntime.CUSTOM_FLAG_CLAMP : 0);
	}

	/** {@code texture.noise} and {@code texture.<stage>.<sampler>} images, keeping each stage isolated. */
	private static Map<String, byte[]> customTextures(final ShaderPack pack, final PackPrograms programs,
		final Map<String, Integer> flagsOut) {
		Map<String, byte[]> out = new LinkedHashMap<>();
		for (Map.Entry<String, String> e : programs.properties.asMap().entrySet()) {
			String k = e.getKey();
			String sampler;
			if (k.equals("texture.noise")) {
				sampler = "noisetex";
			} else if (k.startsWith("texture.composite.") || k.startsWith("texture.deferred.") || k.startsWith("texture.prepare.")
				|| k.startsWith("texture.final.") || k.startsWith("texture.gbuffers.") || k.startsWith("texture.shadow.")) {
				// Keep each stage in its own namespace (final: and shadow: stay isolated, with fallback lookup in runtime)
				int dot = k.indexOf('.', "texture.".length());
				String stage = k.substring("texture.".length(), dot);
				sampler = stage + ":" + k.substring(dot + 1);
			} else {
				continue;
			}
			String path = e.getValue().trim();
			int space = path.indexOf(' ');
			if (space > 0) {
				path = path.substring(0, space); // raw-texture parameters are not supported
			}
			String abs = GlslPreprocessor.resolve("/" + programs.folder + "/x", path);
			String resolvedPath = abs;
			byte[] bytes = pack.bytes(abs);
			if (bytes == null) {
				resolvedPath = GlslPreprocessor.resolve("/x", path);
				bytes = pack.bytes(resolvedPath);
			}
			if (bytes != null && !out.containsKey(sampler)) {
				out.put(sampler, bytes);
				String mcmeta = pack.text(resolvedPath + ".mcmeta");
				flagsOut.put(sampler, parseMcmetaFlags(mcmeta));
			} else if (bytes == null) {
				programs.log.add("custom texture " + path + " for " + sampler + " not found");
			}
		}
		return out;
	}

	static int uploadPng(final byte[] png, final int flags) {
		try (NativeImage image = NativeImage.read(png)) {
			int w = image.getWidth();
			int h = image.getHeight();
			int[] abgr = image.getPixelsABGR();
			byte[] rgba = new byte[w * h * 4];
			for (int i = 0; i < abgr.length; i++) {
				int p = abgr[i];
				rgba[i * 4] = (byte) p;
				rgba[i * 4 + 1] = (byte) (p >> 8);
				rgba[i * 4 + 2] = (byte) (p >> 16);
				rgba[i * 4 + 3] = (byte) (p >>> 24);
			}
			int tex = ShaderPackRuntime.rgbaTexture(w, h, rgba);
			boolean blur = (flags & ShaderPackRuntime.CUSTOM_FLAG_BLUR) != 0;
			boolean clamp = (flags & ShaderPackRuntime.CUSTOM_FLAG_CLAMP) != 0;
			int filter = blur ? ShaderPackRuntime.LINEAR : ShaderPackRuntime.NEAREST;
			int wrap = clamp ? ShaderPackRuntime.CLAMP_TO_EDGE : ShaderPackRuntime.REPEAT;
			GlApi.glTexParameteri(ShaderPackRuntime.TEXTURE_2D, ShaderPackRuntime.MIN_FILTER, filter);
			GlApi.glTexParameteri(ShaderPackRuntime.TEXTURE_2D, ShaderPackRuntime.MAG_FILTER, filter);
			GlApi.glTexParameteri(ShaderPackRuntime.TEXTURE_2D, ShaderPackRuntime.WRAP_S, wrap);
			GlApi.glTexParameteri(ShaderPackRuntime.TEXTURE_2D, ShaderPackRuntime.WRAP_T, wrap);
			return tex;
		} catch (Throwable e) {
			System.out.println("[shaderpack] could not decode a custom texture: " + e);
			return 0;
		}
	}

	private static String buildCacheKey(final String name, final byte[] zip, final byte[] optBytes,
		final String dimension, final boolean userSetShadowRes, final boolean userSetShadowDist) {
		StringBuilder sb = new StringBuilder(192);
		boolean webgpu = WebGpuBackend.live();
		String backend = webgpu ? "webgpu" : "webgl2";
		String appVer = WebUpdater.currentVersion();
		sb.append(TRANSLATOR_SCHEMA_VERSION).append('|')
			.append(appVer != null ? appVer : "").append('|')
			.append(backend).append('|')
			.append(name).append('|')
			.append(zip.length).append(':').append(hashBytes128(zip)).append('|')
			.append(optBytes == null ? 0 : optBytes.length).append(':').append(hashBytes128(optBytes)).append('|')
			.append(dimension).append('|');
		Map<String, String> biomes = ShaderUniforms.biomeMacros(Minecraft.getInstance().level);
		sb.append("bm=").append(hashStringMap(biomes)).append('|');
		boolean lowEnd = isLowEndGpu();
		if (webgpu) {
			GpuDevice device = RenderSystem.tryGetDevice();
			int maxDb = device != null ? Math.min(8, Math.max(4, device.getDeviceInfo().limits().maxColorAttachments())) : 8;
			sb.append("inst=").append(isWebGpuInstancedTerrain() ? 1 : 0)
				.append(",co=").append(GlslTranslator.upfrontIntCoercion ? 1 : 0)
				.append(",ho=").append(ShaderPackRuntime.derivativeHoist ? 1 : 0)
				.append(",dp=").append(ShaderPackRuntime.depthPrepass ? 1 : 0).append(':').append(ShaderPackRuntime.prepassMinChars)
				.append(",db=").append(maxDb)
				.append(",wg=").append(lowEnd ? 1 : 0).append(':').append(userSetShadowRes ? 1 : 0).append(':').append(userSetShadowDist ? 1 : 0);
		} else {
			boolean md = GlslTranslator.terrainMultiDraw && GlApi.terrainMultiDrawAvailable();
			boolean ft = GlApi.hasColorBufferFloat();
			boolean f32 = GlApi.hasFloatBlend() && GlApi.hasFloatLinear();
			int maxDb = Math.min(8, Math.max(4, GlApi.glGetInteger(34852)));
			sb.append("md=").append(md ? 1 : 0)
				.append(",co=").append(GlslTranslator.upfrontIntCoercion ? 1 : 0)
				.append(",ho=").append(ShaderPackRuntime.derivativeHoist ? 1 : 0)
				.append(",dp=").append(ShaderPackRuntime.depthPrepass ? 1 : 0).append(':').append(ShaderPackRuntime.prepassMinChars)
				.append(",nn=").append(ShaderPackRuntime.nativeNorm ? 1 : 0).append(':').append(ShaderPackRuntime.normExtensionFlags())
				.append(",ft=").append(ft ? 1 : 0).append(':').append(f32 ? 1 : 0)
				.append(",db=").append(maxDb)
				.append(",wg=").append(lowEnd ? 1 : 0).append(':').append(userSetShadowRes ? 1 : 0).append(':').append(userSetShadowDist ? 1 : 0);
		}
		return sb.toString();
	}

	/** Fast deterministic 128-bit two-lane hash over raw bytes (no JCA overhead in WasmGC). */
	private static String hashBytes128(final byte[] data) {
		if (data == null || data.length == 0) {
			return "0";
		}
		long h1 = 0xcbf29ce484222325L ^ data.length;
		long h2 = 0x9e3779b97f4a7c15L ^ ((long) data.length << 32);
		for (int i = 0; i < data.length; i++) {
			long b = data[i] & 0xFFL;
			h1 = (h1 ^ b) * 0x100000001b3L;
			h2 = Long.rotateLeft(h2 ^ (b * 0xbf58476d1ce4e5b9L), 13) * 0x94d049bb133111ebL;
		}
		h1 ^= h1 >>> 33;
		h1 *= 0xff51afd7ed558ccdL;
		h1 ^= h1 >>> 33;
		h2 ^= h2 >>> 30;
		h2 *= 0xbf58476d1ce4e5b9L;
		h2 ^= h2 >>> 27;
		return Long.toHexString(h1) + "_" + Long.toHexString(h2);
	}

	private static String hashStringMap(final Map<String, String> map) {
		if (map == null || map.isEmpty()) {
			return "0";
		}
		TreeMap<String, String> sorted = new TreeMap<>(map);
		StringBuilder sb = new StringBuilder(sorted.size() * 24);
		for (Map.Entry<String, String> e : sorted.entrySet()) {
			sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
		}
		return hashBytes128(sb.toString().getBytes(StandardCharsets.UTF_8));
	}

	private static final class BinWriter {
		private final ByteArrayOutputStream out = new ByteArrayOutputStream(65536);
		private final List<String> pool = new ArrayList<>(128);
		private final Map<String, Integer> poolIndex = new HashMap<>(256);

		void writeByte(final int v) {
			this.out.write(v & 0xFF);
		}

		void writeBool(final boolean v) {
			this.out.write(v ? 1 : 0);
		}

		void writeTriBool(final Boolean v) {
			this.out.write(v == null ? 0 : (v ? 2 : 1));
		}

		void writeInt(final int v) {
			this.out.write((v >>> 24) & 0xFF);
			this.out.write((v >>> 16) & 0xFF);
			this.out.write((v >>> 8) & 0xFF);
			this.out.write(v & 0xFF);
		}

		void writeFloat(final float v) {
			this.writeInt(Float.floatToRawIntBits(v));
		}

		void writeRawString(final String s) {
			if (s == null) {
				this.writeInt(-1);
				return;
			}
			byte[] b = s.getBytes(StandardCharsets.UTF_8);
			this.writeInt(b.length);
			this.out.write(b, 0, b.length);
		}

		void writePooled(final String s) {
			if (s == null) {
				this.writeInt(-1);
				return;
			}
			Integer idx = this.poolIndex.get(s);
			if (idx == null) {
				idx = this.pool.size();
				this.pool.add(s);
				this.poolIndex.put(s, idx);
			}
			this.writeInt(idx);
		}

		byte[] finishWithPool(final int magic, final int format, final String schema) {
			ByteArrayOutputStream full = new ByteArrayOutputStream(this.out.size() + this.pool.size() * 32 + 64);
			writeIntTo(full, magic);
			writeIntTo(full, format);
			byte[] schemaBytes = schema.getBytes(StandardCharsets.UTF_8);
			writeIntTo(full, schemaBytes.length);
			full.write(schemaBytes, 0, schemaBytes.length);
			writeIntTo(full, this.pool.size());
			for (int i = 0, n = this.pool.size(); i < n; i++) {
				byte[] sb = this.pool.get(i).getBytes(StandardCharsets.UTF_8);
				writeIntTo(full, sb.length);
				full.write(sb, 0, sb.length);
			}
			byte[] body = this.out.toByteArray();
			full.write(body, 0, body.length);
			return full.toByteArray();
		}

		private static void writeIntTo(final ByteArrayOutputStream dst, final int v) {
			dst.write((v >>> 24) & 0xFF);
			dst.write((v >>> 16) & 0xFF);
			dst.write((v >>> 8) & 0xFF);
			dst.write(v & 0xFF);
		}
	}

	private static final class BinReader {
		private final byte[] buf;
		private int pos;
		private String[] pool;

		BinReader(final byte[] buf) {
			this.buf = buf;
		}

		private void need(final int n) {
			if (n < 0 || this.pos + n > this.buf.length) {
				throw new IllegalArgumentException("truncated shader cache entry");
			}
		}

		int readByte() {
			this.need(1);
			return this.buf[this.pos++] & 0xFF;
		}

		boolean readBool() {
			return this.readByte() != 0;
		}

		Boolean readTriBool() {
			int v = this.readByte();
			return v == 0 ? null : (v == 2 ? Boolean.TRUE : Boolean.FALSE);
		}

		int readInt() {
			this.need(4);
			int p = this.pos;
			this.pos = p + 4;
			return ((this.buf[p] & 0xFF) << 24)
				| ((this.buf[p + 1] & 0xFF) << 16)
				| ((this.buf[p + 2] & 0xFF) << 8)
				| (this.buf[p + 3] & 0xFF);
		}

		float readFloat() {
			return Float.intBitsToFloat(this.readInt());
		}

		String readRawString() {
			int len = this.readInt();
			if (len < 0) {
				return null;
			}
			this.need(len);
			String s = new String(this.buf, this.pos, len, StandardCharsets.UTF_8);
			this.pos += len;
			return s;
		}

		void readPool() {
			int count = this.readInt();
			if (count < 0 || count > 262144) {
				throw new IllegalArgumentException("invalid string pool size");
			}
			this.pool = new String[count];
			for (int i = 0; i < count; i++) {
				this.pool[i] = this.readRawString();
			}
		}

		String readPooled() {
			int idx = this.readInt();
			if (idx < 0) {
				return null;
			}
			if (this.pool == null || idx >= this.pool.length) {
				throw new IllegalArgumentException("invalid string pool index");
			}
			return this.pool[idx];
		}
	}

	private static final class CachedProgram {
		String name;
		String vertex;
		String fragment;
		int[] drawBuffers;
		Map<Integer, String> outputs = new LinkedHashMap<>();
		Map<Integer, String> outputTypes = new LinkedHashMap<>();
		List<String> errors = new ArrayList<>();
		Map<Integer, Boolean> flips = new LinkedHashMap<>();
		float scale = 1.0F;
		float scaleX = 1.0F;
		float scaleY = 1.0F;
		String blend;
		Map<Integer, String> bufferBlends = new LinkedHashMap<>();
		String alphaTest;
		String enabledExprText;
		int mipmapMask;
		int postOrderIndex = -1;

		static CachedProgram from(final PackPrograms.Program p) {
			CachedProgram cp = new CachedProgram();
			cp.name = p.name;
			cp.vertex = p.vertex;
			cp.fragment = p.fragment;
			cp.drawBuffers = p.drawBuffers == null ? null : p.drawBuffers.clone();
			if (p.outputs != null) {
				cp.outputs.putAll(p.outputs);
			}
			if (p.outputTypes != null) {
				cp.outputTypes.putAll(p.outputTypes);
			}
			cp.errors.addAll(p.errors);
			cp.flips.putAll(p.flips);
			cp.scale = p.scale;
			cp.scaleX = p.scaleX;
			cp.scaleY = p.scaleY;
			cp.blend = p.blend;
			cp.bufferBlends.putAll(p.bufferBlends);
			cp.alphaTest = p.alphaTest;
			cp.enabledExprText = p.enabledExpr == null ? null : p.enabledExpr.text();
			cp.mipmapMask = p.mipmapMask;
			cp.postOrderIndex = p.postOrderIndex;
			return cp;
		}

		PackPrograms.Program toProgram() {
			PackPrograms.Program p = new PackPrograms.Program(this.name);
			p.vertex = this.vertex;
			p.fragment = this.fragment;
			p.drawBuffers = this.drawBuffers == null ? null : this.drawBuffers.clone();
			p.outputs = new LinkedHashMap<>(this.outputs);
			p.outputTypes = new LinkedHashMap<>(this.outputTypes);
			p.errors.addAll(this.errors);
			p.flips.putAll(this.flips);
			p.scale = this.scale;
			p.scaleX = this.scaleX;
			p.scaleY = this.scaleY;
			p.blend = this.blend;
			p.bufferBlends.putAll(this.bufferBlends);
			p.alphaTest = this.alphaTest;
			if (this.enabledExprText != null && !this.enabledExprText.isEmpty()) {
				try {
					p.enabledExpr = PackExpression.parse(this.enabledExprText);
				} catch (RuntimeException ignored) {
					p.enabledExpr = null;
				}
			}
			p.mipmapMask = this.mipmapMask;
			p.postOrderIndex = this.postOrderIndex;
			return p;
		}
	}

	/** Complete translated shader-pack snapshot stored in RAM LRU and IndexedDB. */
	private static final class CachedPackData {
		String packName;
		int sceneTarget;
		boolean terrainMultiDraw;
		boolean webgpuMode;
		boolean webgpuInstancedTerrain;
		int maxShadowResolution;
		ShaderPack.Directives directives = new ShaderPack.Directives();
		Map<String, String> properties = new LinkedHashMap<>();
		Map<String, String> blockProperties = new LinkedHashMap<>();
		List<String> unsupported = new ArrayList<>();
		List<CachedProgram> programPool = new ArrayList<>();
		int terrainIdx = -1;
		int waterIdx = -1;
		int entitiesIdx = -1;
		int shadowIdx = -1;
		Map<String, Integer> worldRoleToIdx = new LinkedHashMap<>();
		int[] postPassIndices = new int[0];
		Map<String, ShaderPackBackend.CachedPassSource> finalPasses = new LinkedHashMap<>();
		// RAM-only helpers (not serialized to IDB) for <1 ms dimension switch hits
		String folder;
		Map<String, byte[]> ramCustomImages;
		Map<String, Integer> ramCustomFlags;

		static CachedPackData from(final String packName, final PackPrograms src,
			final Map<String, ShaderPackBackend.CachedPassSource> finalPasses,
			final Map<String, byte[]> ramImages, final Map<String, Integer> ramFlags) {
			CachedPackData d = new CachedPackData();
			d.packName = packName;
			d.folder = src.folder;
			d.sceneTarget = src.sceneTarget;
			d.terrainMultiDraw = src.terrainMultiDraw;
			d.webgpuMode = src.webgpuMode;
			d.webgpuInstancedTerrain = src.webgpuInstancedTerrain;
			d.maxShadowResolution = src.maxShadowResolution;
			copyDirectives(src.directives, d.directives);
			d.properties.putAll(src.properties.asMap());
			d.blockProperties.putAll(src.blockProperties);
			d.unsupported.addAll(src.unsupported);
			IdentityHashMap<PackPrograms.Program, Integer> ids = new IdentityHashMap<>();
			d.terrainIdx = internProgram(src.terrain, ids, d.programPool);
			d.waterIdx = internProgram(src.water, ids, d.programPool);
			d.entitiesIdx = internProgram(src.entities, ids, d.programPool);
			d.shadowIdx = internProgram(src.shadow, ids, d.programPool);
			for (Map.Entry<String, PackPrograms.Program> e : src.worldPrograms.entrySet()) {
				int idx = internProgram(e.getValue(), ids, d.programPool);
				if (idx >= 0) {
					d.worldRoleToIdx.put(e.getKey(), idx);
				}
			}
			d.postPassIndices = new int[src.programs.size()];
			for (int i = 0; i < src.programs.size(); i++) {
				d.postPassIndices[i] = internProgram(src.programs.get(i), ids, d.programPool);
			}
			if (finalPasses != null) {
				d.finalPasses.putAll(finalPasses);
			}
			d.ramCustomImages = ramImages;
			d.ramCustomFlags = ramFlags;
			return d;
		}

		private static int internProgram(final PackPrograms.Program prog,
			final IdentityHashMap<PackPrograms.Program, Integer> ids, final List<CachedProgram> pool) {
			if (prog == null) {
				return -1;
			}
			Integer existing = ids.get(prog);
			if (existing != null) {
				return existing;
			}
			int idx = pool.size();
			ids.put(prog, idx);
			pool.add(CachedProgram.from(prog));
			return idx;
		}

		private static void copyDirectives(final ShaderPack.Directives src, final ShaderPack.Directives dst) {
			for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
				dst.formats[i] = src.formats[i];
				dst.clear[i] = src.clear[i];
				dst.clearColor[i] = src.clearColor[i] == null ? null : src.clearColor[i].clone();
				dst.mipmap[i] = src.mipmap[i];
				dst.nearest[i] = src.nearest[i];
				dst.bufferSizes[i] = src.bufferSizes[i];
			}
			for (int i = 0; i < ShaderPack.MAX_SHADOW_COLOR_TARGETS; i++) {
				dst.shadowColorFormats[i] = src.shadowColorFormats[i];
				dst.shadowColorClear[i] = src.shadowColorClear[i];
				dst.shadowColorClearColor[i] = src.shadowColorClearColor[i] == null ? null : src.shadowColorClearColor[i].clone();
				dst.shadowColorMipmap[i] = src.shadowColorMipmap[i];
				dst.shadowColorNearest[i] = src.shadowColorNearest[i];
			}
			for (int i = 0; i < 2; i++) {
				dst.shadowHardwareFiltering[i] = src.shadowHardwareFiltering[i];
				dst.shadowTexNearest[i] = src.shadowTexNearest[i];
				dst.shadowTexMipmap[i] = src.shadowTexMipmap[i];
			}
			dst.separateAo = src.separateAo;
			dst.oldLighting = src.oldLighting;
			dst.oldHandLight = src.oldHandLight;
			dst.shadowFrustumCulling = src.shadowFrustumCulling;
			dst.particlesBeforeDeferred = src.particlesBeforeDeferred;
			dst.separateHardwareSamplers = src.separateHardwareSamplers;
			dst.consts.clear();
			dst.consts.putAll(src.consts);
		}

		PackPrograms toPackPrograms(final String folder, final String dimension) {
			PackPrograms out = new PackPrograms(folder, dimension);
			out.sceneTarget = this.sceneTarget;
			out.terrainMultiDraw = this.terrainMultiDraw;
			out.webgpuMode = this.webgpuMode;
			out.webgpuInstancedTerrain = this.webgpuInstancedTerrain;
			out.maxShadowResolution = this.maxShadowResolution;
			copyDirectives(this.directives, out.directives);
			out.properties.asMap().putAll(this.properties);
			out.blockProperties.putAll(this.blockProperties);
			out.unsupported.addAll(this.unsupported);
			List<PackPrograms.Program> rebuilt = new ArrayList<>(this.programPool.size());
			for (int i = 0, n = this.programPool.size(); i < n; i++) {
				rebuilt.add(this.programPool.get(i).toProgram());
			}
			out.terrain = this.terrainIdx >= 0 && this.terrainIdx < rebuilt.size() ? rebuilt.get(this.terrainIdx) : null;
			out.water = this.waterIdx >= 0 && this.waterIdx < rebuilt.size() ? rebuilt.get(this.waterIdx) : null;
			out.entities = this.entitiesIdx >= 0 && this.entitiesIdx < rebuilt.size() ? rebuilt.get(this.entitiesIdx) : null;
			out.shadow = this.shadowIdx >= 0 && this.shadowIdx < rebuilt.size() ? rebuilt.get(this.shadowIdx) : null;
			for (Map.Entry<String, Integer> e : this.worldRoleToIdx.entrySet()) {
				int idx = e.getValue();
				if (idx >= 0 && idx < rebuilt.size()) {
					out.worldPrograms.put(e.getKey(), rebuilt.get(idx));
				}
			}
			for (int idx : this.postPassIndices) {
				if (idx >= 0 && idx < rebuilt.size()) {
					out.programs.add(rebuilt.get(idx));
				}
			}
			return out;
		}

		byte[] serialize() {
			BinWriter w = new BinWriter();
			w.writeInt(this.sceneTarget);
			w.writeBool(this.terrainMultiDraw);
			w.writeBool(this.webgpuMode);
			w.writeBool(this.webgpuInstancedTerrain);
			w.writeInt(this.maxShadowResolution);

			ShaderPack.Directives d = this.directives;
			for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
				w.writePooled(d.formats[i]);
				w.writeTriBool(d.clear[i]);
				float[] cc = d.clearColor[i];
				w.writeBool(cc != null && cc.length >= 4);
				if (cc != null && cc.length >= 4) {
					w.writeFloat(cc[0]); w.writeFloat(cc[1]); w.writeFloat(cc[2]); w.writeFloat(cc[3]);
				}
				w.writeBool(d.mipmap[i]);
				w.writeBool(d.nearest[i]);
				ShaderPack.BufferSize bs = d.bufferSizes[i];
				w.writeBool(bs != null);
				if (bs != null) {
					w.writeBool(bs.relative);
					w.writeFloat(bs.width);
					w.writeFloat(bs.height);
				}
			}
			for (int i = 0; i < ShaderPack.MAX_SHADOW_COLOR_TARGETS; i++) {
				w.writePooled(d.shadowColorFormats[i]);
				w.writeTriBool(d.shadowColorClear[i]);
				float[] cc = d.shadowColorClearColor[i];
				w.writeBool(cc != null && cc.length >= 4);
				if (cc != null && cc.length >= 4) {
					w.writeFloat(cc[0]); w.writeFloat(cc[1]); w.writeFloat(cc[2]); w.writeFloat(cc[3]);
				}
				w.writeBool(d.shadowColorMipmap[i]);
				w.writeBool(d.shadowColorNearest[i]);
			}
			for (int i = 0; i < 2; i++) {
				w.writeBool(d.shadowHardwareFiltering[i]);
				w.writeBool(d.shadowTexNearest[i]);
				w.writeBool(d.shadowTexMipmap[i]);
			}
			w.writeBool(d.separateAo);
			w.writeTriBool(d.oldLighting);
			w.writeTriBool(d.oldHandLight);
			w.writeTriBool(d.shadowFrustumCulling);
			w.writeTriBool(d.particlesBeforeDeferred);
			w.writeTriBool(d.separateHardwareSamplers);
			writeStringMap(w, d.consts);
			writeStringMap(w, this.properties);
			writeStringMap(w, this.blockProperties);
			w.writeInt(this.unsupported.size());
			for (String s : this.unsupported) {
				w.writePooled(s);
			}

			w.writeInt(this.programPool.size());
			for (CachedProgram cp : this.programPool) {
				w.writePooled(cp.name);
				w.writePooled(cp.vertex);
				w.writePooled(cp.fragment);
				if (cp.drawBuffers == null) {
					w.writeInt(-1);
				} else {
					w.writeInt(cp.drawBuffers.length);
					for (int db : cp.drawBuffers) {
						w.writeInt(db);
					}
				}
				w.writeInt(cp.outputs.size());
				for (Map.Entry<Integer, String> e : cp.outputs.entrySet()) {
					w.writeInt(e.getKey());
					w.writePooled(e.getValue());
				}
				w.writeInt(cp.outputTypes.size());
				for (Map.Entry<Integer, String> e : cp.outputTypes.entrySet()) {
					w.writeInt(e.getKey());
					w.writePooled(e.getValue());
				}
				w.writeInt(cp.errors.size());
				for (String err : cp.errors) {
					w.writePooled(err);
				}
				w.writeInt(cp.flips.size());
				for (Map.Entry<Integer, Boolean> e : cp.flips.entrySet()) {
					w.writeInt(e.getKey());
					w.writeBool(Boolean.TRUE.equals(e.getValue()));
				}
				w.writeFloat(cp.scale);
				w.writeFloat(cp.scaleX);
				w.writeFloat(cp.scaleY);
				w.writePooled(cp.blend);
				w.writeInt(cp.bufferBlends.size());
				for (Map.Entry<Integer, String> e : cp.bufferBlends.entrySet()) {
					w.writeInt(e.getKey());
					w.writePooled(e.getValue());
				}
				w.writePooled(cp.alphaTest);
				w.writePooled(cp.enabledExprText);
				w.writeInt(cp.mipmapMask);
				w.writeInt(cp.postOrderIndex);
			}

			w.writeInt(this.terrainIdx);
			w.writeInt(this.waterIdx);
			w.writeInt(this.entitiesIdx);
			w.writeInt(this.shadowIdx);
			w.writeInt(this.worldRoleToIdx.size());
			for (Map.Entry<String, Integer> e : this.worldRoleToIdx.entrySet()) {
				w.writePooled(e.getKey());
				w.writeInt(e.getValue());
			}
			w.writeInt(this.postPassIndices.length);
			for (int idx : this.postPassIndices) {
				w.writeInt(idx);
			}
			w.writeInt(this.finalPasses.size());
			for (Map.Entry<String, ShaderPackBackend.CachedPassSource> e : this.finalPasses.entrySet()) {
				ShaderPackBackend.CachedPassSource cs = e.getValue();
				w.writePooled(e.getKey());
				w.writePooled(cs.vertex);
				w.writePooled(cs.fragment);
				w.writeBool(cs.hasCustomAlphaTest);
				w.writeBool(cs.marksScene);
				w.writePooled(cs.vertWgsl);
				w.writePooled(cs.fragWgsl);
				w.writePooled(cs.metaJson);
			}
			return w.finishWithPool(SHADER_CACHE_MAGIC, SHADER_CACHE_FORMAT, TRANSLATOR_SCHEMA_VERSION);
		}

		static CachedPackData deserialize(final byte[] bytes, final String packName) {
			try {
				BinReader r = new BinReader(bytes);
				if (r.readInt() != SHADER_CACHE_MAGIC || r.readInt() != SHADER_CACHE_FORMAT) {
					return null;
				}
				String schema = r.readRawString();
				if (!TRANSLATOR_SCHEMA_VERSION.equals(schema)) {
					return null;
				}
				r.readPool();

				CachedPackData out = new CachedPackData();
				out.packName = packName;
				out.sceneTarget = r.readInt();
				out.terrainMultiDraw = r.readBool();
				out.webgpuMode = r.readBool();
				out.webgpuInstancedTerrain = r.readBool();
				out.maxShadowResolution = r.readInt();

				ShaderPack.Directives d = out.directives;
				for (int i = 0; i < ShaderPack.MAX_COLOR_TARGETS; i++) {
					d.formats[i] = r.readPooled();
					d.clear[i] = r.readTriBool();
					if (r.readBool()) {
						d.clearColor[i] = new float[] {r.readFloat(), r.readFloat(), r.readFloat(), r.readFloat()};
					}
					d.mipmap[i] = r.readBool();
					d.nearest[i] = r.readBool();
					if (r.readBool()) {
						d.bufferSizes[i] = new ShaderPack.BufferSize(r.readBool(), r.readFloat(), r.readFloat());
					}
				}
				for (int i = 0; i < ShaderPack.MAX_SHADOW_COLOR_TARGETS; i++) {
					d.shadowColorFormats[i] = r.readPooled();
					d.shadowColorClear[i] = r.readTriBool();
					if (r.readBool()) {
						d.shadowColorClearColor[i] = new float[] {r.readFloat(), r.readFloat(), r.readFloat(), r.readFloat()};
					}
					d.shadowColorMipmap[i] = r.readBool();
					d.shadowColorNearest[i] = r.readBool();
				}
				for (int i = 0; i < 2; i++) {
					d.shadowHardwareFiltering[i] = r.readBool();
					d.shadowTexNearest[i] = r.readBool();
					d.shadowTexMipmap[i] = r.readBool();
				}
				d.separateAo = r.readBool();
				d.oldLighting = r.readTriBool();
				d.oldHandLight = r.readTriBool();
				d.shadowFrustumCulling = r.readTriBool();
				d.particlesBeforeDeferred = r.readTriBool();
				d.separateHardwareSamplers = r.readTriBool();
				readStringMap(r, d.consts);
				readStringMap(r, out.properties);
				readStringMap(r, out.blockProperties);
				int unsupN = r.readInt();
				for (int i = 0; i < unsupN; i++) {
					out.unsupported.add(r.readPooled());
				}

				int poolN = r.readInt();
				for (int i = 0; i < poolN; i++) {
					CachedProgram cp = new CachedProgram();
					cp.name = r.readPooled();
					cp.vertex = r.readPooled();
					cp.fragment = r.readPooled();
					int dbLen = r.readInt();
					if (dbLen >= 0) {
						cp.drawBuffers = new int[dbLen];
						for (int k = 0; k < dbLen; k++) {
							cp.drawBuffers[k] = r.readInt();
						}
					}
					int outN = r.readInt();
					for (int k = 0; k < outN; k++) {
						cp.outputs.put(r.readInt(), r.readPooled());
					}
					int otN = r.readInt();
					for (int k = 0; k < otN; k++) {
						cp.outputTypes.put(r.readInt(), r.readPooled());
					}
					int errN = r.readInt();
					for (int k = 0; k < errN; k++) {
						cp.errors.add(r.readPooled());
					}
					int flipN = r.readInt();
					for (int k = 0; k < flipN; k++) {
						cp.flips.put(r.readInt(), r.readBool());
					}
					cp.scale = r.readFloat();
					cp.scaleX = r.readFloat();
					cp.scaleY = r.readFloat();
					cp.blend = r.readPooled();
					int bbN = r.readInt();
					for (int k = 0; k < bbN; k++) {
						cp.bufferBlends.put(r.readInt(), r.readPooled());
					}
					cp.alphaTest = r.readPooled();
					cp.enabledExprText = r.readPooled();
					cp.mipmapMask = r.readInt();
					cp.postOrderIndex = r.readInt();
					out.programPool.add(cp);
				}

				out.terrainIdx = r.readInt();
				out.waterIdx = r.readInt();
				out.entitiesIdx = r.readInt();
				out.shadowIdx = r.readInt();
				int wrN = r.readInt();
				for (int i = 0; i < wrN; i++) {
					out.worldRoleToIdx.put(r.readPooled(), r.readInt());
				}
				int postN = r.readInt();
				out.postPassIndices = new int[postN];
				for (int i = 0; i < postN; i++) {
					out.postPassIndices[i] = r.readInt();
				}
				int fpN = r.readInt();
				for (int i = 0; i < fpN; i++) {
					String key = r.readPooled();
					String vs = r.readPooled();
					String fs = r.readPooled();
					boolean customAlpha = r.readBool();
					boolean marksScene = r.readBool();
					String vertWgsl = r.readPooled();
					String fragWgsl = r.readPooled();
					String metaJson = r.readPooled();
					out.finalPasses.put(key, new ShaderPackBackend.CachedPassSource(
						vs, fs, customAlpha, marksScene, vertWgsl, fragWgsl, metaJson));
				}
				return out;
			} catch (Throwable e) {
				return null;
			}
		}

		private static void writeStringMap(final BinWriter w, final Map<String, String> map) {
			w.writeInt(map.size());
			for (Map.Entry<String, String> e : map.entrySet()) {
				w.writePooled(e.getKey());
				w.writePooled(e.getValue());
			}
		}

		private static void readStringMap(final BinReader r, final Map<String, String> dst) {
			int n = r.readInt();
			for (int i = 0; i < n; i++) {
				String k = r.readPooled();
				String v = r.readPooled();
				if (k != null && v != null) {
					dst.put(k, v);
				}
			}
		}
	}

	@JSFunctor
	private interface CacheReadCallback extends JSObject {
		void onResult(Int8Array data);
	}

	@JSBody(params = {"dbName", "version", "key", "cb"}, script = ""
		+ "var settled = false;"
		+ "var done = function(val) {"
		+ "  if (settled) { return; }"
		+ "  settled = true;"
		+ "  try { cb(val); } catch (e) {}"
		+ "};"
		+ "try {"
		+ "  if (!globalThis.indexedDB) { done(null); return; }"
		+ "  var readFrom = function(db) {"
		+ "    try {"
		+ "      var tx = db.transaction('entries', 'readonly');"
		+ "      var req = tx.objectStore('entries').get(key);"
		+ "      req.onsuccess = function() {"
		+ "        var rec = req.result;"
		+ "        var buf = rec && rec.data ? rec.data : (rec instanceof ArrayBuffer ? rec : null);"
		+ "        done(buf ? new Int8Array(buf) : null);"
		+ "      };"
		+ "      req.onerror = function() { done(null); };"
		+ "      tx.onabort = function() { done(null); };"
		+ "    } catch (e) {"
		+ "      if (globalThis.__minecraftShaderCacheDb === db) { globalThis.__minecraftShaderCacheDb = null; }"
		+ "      done(null);"
		+ "    }"
		+ "  };"
		+ "  var cached = globalThis.__minecraftShaderCacheDb;"
		+ "  if (cached) { readFrom(cached); return; }"
		+ "  var rq = globalThis.indexedDB.open(dbName, version);"
		+ "  rq.onupgradeneeded = function() {"
		+ "    var db = rq.result;"
		+ "    if (!db.objectStoreNames.contains('entries')) { db.createObjectStore('entries'); }"
		+ "  };"
		+ "  rq.onerror = function() { done(null); };"
		+ "  rq.onblocked = function() { done(null); };"
		+ "  rq.onsuccess = function() {"
		+ "    var db = rq.result;"
		+ "    db.onversionchange = function() {"
		+ "      try { db.close(); } catch (e) {}"
		+ "      if (globalThis.__minecraftShaderCacheDb === db) { globalThis.__minecraftShaderCacheDb = null; }"
		+ "    };"
		+ "    db.onclose = function() {"
		+ "      if (globalThis.__minecraftShaderCacheDb === db) { globalThis.__minecraftShaderCacheDb = null; }"
		+ "    };"
		+ "    globalThis.__minecraftShaderCacheDb = db;"
		+ "    readFrom(db);"
		+ "  };"
		+ "} catch (e) { done(null); }")
	private static native void idbGet(String dbName, int version, String key, CacheReadCallback cb);

	@JSBody(params = {"dbName", "version", "key", "data", "maxEntries"}, script = ""
		+ "try {"
		+ "  if (!globalThis.indexedDB || !data) { return; }"
		+ "  var buf = data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength);"
		+ "  var writeTo = function(db) {"
		+ "    try {"
		+ "      var tx = db.transaction('entries', 'readwrite');"
		+ "      tx.onerror = function(e) { if (e && e.preventDefault) { e.preventDefault(); } };"
		+ "      tx.onabort = function(e) { if (e && e.preventDefault) { e.preventDefault(); } };"
		+ "      var store = tx.objectStore('entries');"
		+ "      store.put({ ts: Date.now(), data: buf }, key);"
		+ "      if (maxEntries > 0) {"
		+ "        var items = [];"
		+ "        var cur = store.openCursor();"
		+ "        cur.onsuccess = function() {"
		+ "          var c = cur.result;"
		+ "          if (c) {"
		+ "            var v = c.value;"
		+ "            items.push({ k: c.key, ts: (v && typeof v.ts === 'number') ? v.ts : 0 });"
		+ "            c.continue();"
		+ "          } else if (items.length > maxEntries) {"
		+ "            items.sort(function(a, b) { return a.ts - b.ts; });"
		+ "            var drop = items.length - maxEntries;"
		+ "            for (var i = 0; i < drop; i++) {"
		+ "              if (items[i].k !== key) {"
		+ "                try { store.delete(items[i].k); } catch (e) {}"
		+ "              }"
		+ "            }"
		+ "          }"
		+ "        };"
		+ "      }"
		+ "    } catch (e) {"
		+ "      if (globalThis.__minecraftShaderCacheDb === db) { globalThis.__minecraftShaderCacheDb = null; }"
		+ "    }"
		+ "  };"
		+ "  var cached = globalThis.__minecraftShaderCacheDb;"
		+ "  if (cached) { writeTo(cached); return; }"
		+ "  var rq = globalThis.indexedDB.open(dbName, version);"
		+ "  rq.onupgradeneeded = function() {"
		+ "    var db = rq.result;"
		+ "    if (!db.objectStoreNames.contains('entries')) { db.createObjectStore('entries'); }"
		+ "  };"
		+ "  rq.onerror = function() {};"
		+ "  rq.onblocked = function() {};"
		+ "  rq.onsuccess = function() {"
		+ "    var db = rq.result;"
		+ "    db.onversionchange = function() {"
		+ "      try { db.close(); } catch (e) {}"
		+ "      if (globalThis.__minecraftShaderCacheDb === db) { globalThis.__minecraftShaderCacheDb = null; }"
		+ "    };"
		+ "    db.onclose = function() {"
		+ "      if (globalThis.__minecraftShaderCacheDb === db) { globalThis.__minecraftShaderCacheDb = null; }"
		+ "    };"
		+ "    globalThis.__minecraftShaderCacheDb = db;"
		+ "    writeTo(db);"
		+ "  };"
		+ "} catch (e) {}")
	private static native void idbPut(String dbName, int version, String key, Int8Array data, int maxEntries);

	@JSFunctor
	private interface PackHandler extends JSObject {
		void pack(String filename, Int8Array data);
	}

	@JSBody(params = {"onPack"}, script = ""
		+ "if (document.getElementById('minecraft-shaderpack-file')) { return; }"
		+ "var input = document.createElement('input');"
		+ "input.type = 'file'; input.accept = '.zip,application/zip';"
		+ "input.id = 'minecraft-shaderpack-file'; input.style.display = 'none';"
		+ "input.onchange = function() {"
		+ "  var f = input.files && input.files[0];"
		+ "  input.value = '';"
		+ "  if (!f) { return; }"
		+ "  var fr = new FileReader();"
		+ "  fr.onload = function() { onPack(f.name, new Int8Array(fr.result)); };"
		+ "  fr.readAsArrayBuffer(f);"
		+ "};"
		+ "document.body.appendChild(input);")
	private static native void installFileInput(PackHandler onPack);

	@JSBody(params = {}, script = ""
		+ "var input = document.getElementById('minecraft-shaderpack-file');"
		+ "if (!input) { console.error('[shaderpack] file input missing'); return; }"
		+ "input.click();")
	private static native void clickPicker();
}
