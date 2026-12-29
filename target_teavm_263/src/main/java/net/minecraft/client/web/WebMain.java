// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.renderpearl.backend.opengl.GlApi;
import com.mojang.renderpearl.backend.opengl.GlCompat;
import com.mojang.blaze3d.platform.DisplayData;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.webgl.WebGL2RenderingContext;
import java.io.File;
import java.net.Proxy;
import java.util.Locale;
import java.util.OptionalInt;
import net.minecraft.SharedConstants;
import net.minecraft.client.ClientBootstrap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionsStorage;
import net.minecraft.client.PreferredGraphicsApi;
import net.minecraft.client.User;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.main.GameConfig;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.telemetry.TelemetryProperty;
import net.minecraft.client.telemetry.events.GameLoadTimesEvent;
import net.minecraft.core.MappedRegistry;
import net.minecraft.server.Bootstrap;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import org.teavm.classlib.PlatformDetector;
import org.teavm.classlib.impl.Trampoline;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSObject;
import org.teavm.jso.browser.Window;
import org.teavm.jso.core.JSString;
import org.teavm.jso.dom.html.HTMLCanvasElement;

public class WebMain {
	private static final long DEFERRED_BUDGET_MS = 40L;
	private static final long LOADING_DEFERRED_BUDGET_MS = 120L;
	private static final int RING_BIOME_SEARCH_RADIUS = 8;

	private static Minecraft minecraft;
	private static int frames;
	private static long bootStartMs;
	private static boolean deferredIdle;
	private static String lastStatus = "";
	private static boolean statusInitialized;
	private static Object lastScreen;
	private static Object lastOverlay;
	private static boolean lastHasLevel;
	private static boolean lastHasPlayer;
	private static boolean lastHasConn;
	private static boolean lastSrvReady;

	public static int framesPresented() {
		return frames;
	}

	private static int savesReconcileFrames;
	private static boolean workerStarted;

	private static void ensureWorkerStarted() {
		if (workerStarted) {
			return;
		}
		workerStarted = true;
		try {
			if (!WebWorkerTransport.supported()) {
				WebWorkerNet.markStartupFailed("Web Workers are unavailable in this browser");
				return;
			}
			WebWorkerNet.startPage();
			if (!WebWorkerNet.hasFailed()) {
				System.out.println("[26.3-web] worker: waiting for server realm READY");
			}
		} catch (Throwable t) {
			WebWorkerNet.markStartupFailed("Could not start the integrated server worker: " + t);
		}
	}

	public static void main(String[] args) {
		// boot (every engine instance): each block state's shape/occlusion/light caches and the unifont glyphs
		// are built on first use, an advancement criterion codec's debug name only if asked for, and block and
		// item models when a world starts loading or connecting instead of at startup (?lazyblockcache=0,
		// ?lazyunifont=0, ?lazycriterion=0, ?lazymodels=0 restore the eager work)
		System.setProperty("web263.lazyBlockCache", Boolean.toString(WebWorkerTransport.queryInt("lazyblockcache", 1) != 0));
		System.setProperty("web263.lazyCriterionName", Boolean.toString(WebWorkerTransport.queryInt("lazycriterion", 1) != 0));
		System.setProperty("web263.lazyUnifont", Boolean.toString(WebWorkerTransport.queryInt("lazyunifont", 1) != 0));
		System.setProperty("web263.lazyModels", Boolean.toString(WebWorkerTransport.queryInt("lazymodels", 1) != 0));
		if (WebWorkerTransport.inWorker()) {
			WebServerMain.main(args);
			return;
		}
		bootStartMs = System.currentTimeMillis();
		System.out.println(Credits.banner());
		if (PlatformDetector.isWebAssemblyGC()) {
			WasmGC.touch();
		}
		WebMemProbe.install();
		final boolean tryWebGpu = com.mojang.blaze3d.webgpu.WebGpuBackend.wanted();
		if (tryWebGpu) {
			com.mojang.blaze3d.webgpu.WebGpuNatives.hookEarlyProbe();
			com.mojang.blaze3d.webgpu.WebGpuBackend.startProbe();
		}
		System.setProperty(Credits.open(16150, 30252, 50378, 23864, 65121, 56953, 20163, 9233, 4513, 32803, 63638, 55468, 13928, 63354, 22928, 47281, 34039, 2192, 25633, 23918, 62245, 16541), "true");
		System.setProperty("java.awt.headless", "true");
		final boolean constrainedMemory = lowRamOrWeakGpu();
		final boolean lowEnd = lowEndDevice();
		System.setProperty("web263.constrainedMemory", Boolean.toString(constrainedMemory));
		System.setProperty("web263.lowmemCull", Boolean.toString(lowEnd));
		System.setProperty("web263.stagingBufferSize", constrainedMemory ? "4194304" : "8388608");
		System.setProperty("web263.vertexHeapSize", constrainedMemory ? "16777216" : "33554432");
		System.setProperty("web263.indexHeapSize", constrainedMemory ? "4194304" : "8388608");
		System.setProperty("web263.skipMapErrorDrain", "true");
		System.setProperty("web263.fogCulling", Boolean.toString(!queryFlag("nofogculling")));
		System.setProperty("web263.entityCulling", Boolean.toString(!queryFlag("noentityculling")));
		System.setProperty("web263.visibleAnimations", Boolean.toString(!queryFlag("noanimationculling")));
		System.setProperty("web263.tickCulling", Boolean.toString(!queryFlag("notickculling")));
		if (!queryFlag("fullanim")) {
			System.setProperty("web263.animationUploadInterval", lowEnd ? "3" : "2");
		}
		System.setProperty("web263.sodiumChunks", Boolean.toString(!queryFlag("nosodiumchunks")));
		System.setProperty("web263.fastGui", Boolean.toString(!queryFlag("nofastgui")));
		System.setProperty("web263.hudCache", Boolean.toString(!queryFlag("nohudcache")));
		System.setProperty("web263.tbdrFuse", Boolean.toString(!queryFlag("notbdr")));
		if (!queryFlag("fullterrain")) {
			System.setProperty("web263.fastTerrainShader", "true");
		}
		System.setProperty("web263.glBindFilter", Boolean.toString(!queryFlag("noglfilter")));
		if (queryFlag("verifypngcrc")) {
			System.setProperty("web263.verifyPngCrc", "true");
		}
		if (queryFlag("chunknetdebug")) {
			System.setProperty("web263.chunkTransportDebug", "true");
		}
		if (locationSearch().contains("readback")) {
			System.setProperty("web263.readback", "true");
		}
		HTMLCanvasElement canvas = canvas();
		if (canvas == null) {
			System.out.println("[26.3-web] no #game_frame canvas; cannot boot");
			return;
		}
		ensureWorkerStarted();
		WebSaves.prefetchRestore();
		SharedConstants.CHECK_DATA_FIXER_SCHEMA = false;
		SharedConstants.tryDetectVersion();
		long bootstrapStart = System.currentTimeMillis();
		Bootstrap.bootStrap();
		ClientBootstrap.bootstrap();
		System.out.println("[26.3-web] registries bootstrapped in " + (System.currentTimeMillis() - bootstrapStart) + "ms");
		GameLoadTimesEvent.INSTANCE.beginStep(TelemetryProperty.LOAD_TIME_TOTAL_TIME_MS);
		GameLoadTimesEvent.INSTANCE.beginStep(TelemetryProperty.LOAD_TIME_PRE_WINDOW_MS);

		if (tryWebGpu) {
			com.mojang.blaze3d.webgpu.WebGpuBackend.whenReady(() -> chooseBackend(canvas, true));
			return;
		}
		chooseBackend(canvas, false);
	}

	private static void chooseBackend(HTMLCanvasElement canvas, boolean tryWebGpu) {
		if (tryWebGpu && com.mojang.blaze3d.webgpu.WebGpuBackend.claimCanvas()) {
			System.out.println("[26.3-web] graphics: WebGPU - " + com.mojang.blaze3d.webgpu.WebGpuBackend.reason());
			initRenderThread();
		} else {
			System.out.println("[26.3-web] graphics: WebGL2 - " + com.mojang.blaze3d.webgpu.WebGpuBackend.reason());
			if (!initGl(canvas)) {
				return;
			}
		}
		afterContext(canvas);
	}

	static final class BrowserServerStorage implements ServerList.Storage {
		@Override
		public byte[] read(File file) throws java.io.IOException {
			return OptionsStorage.readBytesStatus(file);
		}

		@Override
		public boolean write(File file, byte[] contents) {
			return OptionsStorage.writeBytesChecked(file, contents);
		}
	}

	private static void afterContext(HTMLCanvasElement canvas) {
		net.minecraft.client.Screenshot.saveHandler = WebScreenshot::save;
		ServerList.storage = new BrowserServerStorage();

		net.minecraft.client.Minecraft.workerWorldHost = WebWorkerLifecycle.HOST;
		ensureWorkerStarted();

		net.minecraft.TracingExecutor.namedExecutorOverride = WebYieldingExecutor::forName;
		cachedLowEnd = lowEndDevice();
		int spikeLog = queryInt("spikelog", 0);
		net.minecraft.client.ClientPhaseProbe.enabled = queryFlag("frameprobe") || spikeLog > 0;
		boolean lowEndChunks = cachedLowEnd || !com.mojang.blaze3d.webgpu.WebGpuBackend.live();
		WebChunkBuildQueue.setLowEnd(lowEndChunks);
		net.minecraft.client.renderer.chunk.Web263MeshOffload.web263LowEnd = lowEndChunks;
		net.minecraft.client.renderer.chunk.SectionRenderDispatcher.web263CoalescePump = true;
		WebAudio.setLowEnd(cachedLowEnd);
		WebChunkBuildQueue.setBudgetMs(queryInt("chunkbudget", 0));
		WebMeshWorker.install(queryFlag("nomeshworker"));
		if (!queryFlag("nosimd")) {
			WebSimdKernels.install();
			WebSimdKernels.installClient();
		}
		WebFrameProbe.spikeLogMs = spikeLog;
		ChunkGeneratorStructureState.ringBiomeSearchRadius = RING_BIOME_SEARCH_RADIUS;
		ChunkGeneratorStructureState.nonBlockingRingPositions = true;
		net.minecraft.server.MinecraftServer.maxPrepareLevelsSteps = 200;
		net.minecraft.server.MinecraftServer.worldScreenshotsSupported = false;
		net.minecraft.server.packs.resources.ReloadableResourceManager.forceProfiledReload = true;
		net.minecraft.client.sounds.SoundManager.web263BeforePrepareHook = WebPackResources::ensureAudioIndexed;
		net.minecraft.client.sounds.SoundManager.web263ParseSoundsJsonHook = WebAudio::parseSoundsJsonFast;
		net.minecraft.client.sounds.SoundManager.web263SetTimeoutHook = r -> org.teavm.jso.browser.Window.setTimeout(() -> r.run(), 4);

		WebPackResources.preload();

		WebProfile.load();
		WebSaves.restore(() -> boot(canvas));
	}

	private static final String KEY_DEFAULTS = "minecraft_web:defaults";
	private static final String FAST_DEFAULTS_VERSION = "3";
	private static final String KEY_LOWEND_CLOUDS = "minecraft_web:lowend_clouds";
	private static final String LOWEND_CLOUDS_VERSION = "1";
	private static final String KEY_PAUSE_FOCUS_DEFAULT = "minecraft_web:pause_focus_default";
	private static final String PAUSE_FOCUS_DEFAULT_VERSION = "1";

	private static void applyFastDefaults(final net.minecraft.client.Options options) {
		options.renderDistance().set(4);
		options.simulationDistance().set(5);
		options.chunkSectionFadeInTime().set(0.0);
		options.cutoutLeaves().set(false);
		options.improvedTransparency().set(false);
		options.entityShadows().set(false);
		options.entityDistanceScaling().set(0.5);
		options.particles().set(net.minecraft.server.level.ParticleStatus.MINIMAL);
		options.biomeBlendRadius().set(0);
		options.ambientOcclusion().set(false);
		options.menuBackgroundBlurriness().set(0);
		options.vignette().set(false);
		options.mipmapLevels().set(1);
		options.weatherRadius().set(5);
		if (lowRamForCloudDisable()) {
			options.cloudStatus().set(net.minecraft.client.CloudStatus.OFF);
		}
		System.out.println("[26.3-web] fast defaults: view 4, simulation 5, fast leaves, no shadows,"
			+ " minimal particles, no biome blend, flat lighting, no menu blur, no vignette, mipmap 1, weather radius 5");
	}

	// Low-end devices that keep clouds on (4 cores, ChromeOS) still pay for fancy
	// extruded clouds. Switch them to flat clouds once: one face per cloud cell
	// instead of up to six. A separate marker keeps this from touching other saved
	// options and from undoing a later cloud choice.
	private static void applyLowEndCloudDefaults(final net.minecraft.client.Options options) {
		if (!cachedLowEnd) {
			return;
		}
		String applied = lsGet(KEY_LOWEND_CLOUDS);
		if (LOWEND_CLOUDS_VERSION.equals(applied)) {
			return;
		}
		net.minecraft.client.CloudStatus current = options.cloudStatus().get();
		net.minecraft.client.CloudStatus next = lowEndCloudStatus(true, applied, current);
		if (next != current) {
			options.cloudStatus().set(next);
			options.save();
			System.out.println("[26.3-web] low-end clouds: FANCY -> FAST (flat clouds)");
		}
		lsSet(KEY_LOWEND_CLOUDS, LOWEND_CLOUDS_VERSION);
	}

	private static void applyPauseFocusDefault(final net.minecraft.client.Options options) {
		if (PAUSE_FOCUS_DEFAULT_VERSION.equals(lsGet(KEY_PAUSE_FOCUS_DEFAULT))) {
			return;
		}
		if (options.pauseOnLostFocus) {
			options.pauseOnLostFocus = false;
			options.save();
			System.out.println("[26.3-web] pause on lost focus: on -> off");
		}
		lsSet(KEY_PAUSE_FOCUS_DEFAULT, PAUSE_FOCUS_DEFAULT_VERSION);
	}

	static net.minecraft.client.CloudStatus lowEndCloudStatus(final boolean lowEnd, final String appliedVersion,
			final net.minecraft.client.CloudStatus current) {
		if (!lowEnd || LOWEND_CLOUDS_VERSION.equals(appliedVersion)) {
			return current;
		}
		return current == net.minecraft.client.CloudStatus.FANCY ? net.minecraft.client.CloudStatus.FAST : current;
	}

	@JSBody(params = { "k" }, script = "try { return window.localStorage.getItem(k) || ''; } catch (e) { return ''; }")
	private static native String lsGet(String k);

	@JSBody(params = { "k", "v" }, script = "try { window.localStorage.setItem(k, v); } catch (e) {}")
	private static native void lsSet(String k, String v);

	private static String seedFastOptions() {
		// Minecraft applies the saved preset after loading options. Fancy would overwrite
		// these individual settings and select RGSS before the first resource load.
		return "version:" + SharedConstants.getCurrentVersion().dataVersion().version() + "\n"
			+ "graphicsPreset:\"custom\"\n"
			+ "textureFiltering:0\n"
			+ "maxAnisotropyBit:1\n"
			+ "cloudRange:64\n"
			+ "renderDistance:4\n"
			+ "simulationDistance:5\n"
			+ "chunkSectionFadeInTime:0.0\n"
			+ "cutoutLeaves:false\n"
			+ "improvedTransparency:false\n"
			+ "entityShadows:false\n"
			+ "entityDistanceScaling:0.5\n"
			+ "particles:2\n"
			+ "biomeBlendRadius:0\n"
			+ "ao:false\n"
			+ "menuBackgroundBlurriness:0\n"
			+ "vignette:false\n"
			+ "mipmapLevels:1\n"
			+ "weatherRadius:5\n"
			+ "pauseOnLostFocus:false\n";
	}

	private static void boot(HTMLCanvasElement canvas) {
		long t = System.currentTimeMillis();
		try {
			File optionsFile = new File("/options.txt");
			boolean firstRun = net.minecraft.client.OptionsStorage.read(optionsFile) == null;
			if (firstRun) {
				net.minecraft.client.OptionsStorage.write(optionsFile, seedFastOptions());
			}
			Minecraft.allowOfflineProfileKeys = true;
			Minecraft.web263MaxTicksPerFrame = Math.max(1, Math.min(10, queryInt("maxticks", 4)));
			tickBudgetAuto = queryInt("maxticks", -1) < 0;
			Minecraft.web263TickBudgetNanos = tickBudgetAuto ? 18_000_000L : 0L;
			net.minecraft.client.FramerateLimiter.externallyPaced = true;
			minecraft = new Minecraft(gameConfig(canvas));
			MappedRegistry.webCompleteBuiltInRegistries();
			WebProfile.syncActiveSession();
			WebProfile.applySkin();
			if (queryFlag("memcheck")) {
				WebMemCheck.run();
			}
			minecraft.options.prioritizeChunkUpdates().set(net.minecraft.client.PrioritizeChunkUpdates.PLAYER_AFFECTED);
			if (firstRun || !FAST_DEFAULTS_VERSION.equals(lsGet(KEY_DEFAULTS))) {
				applyFastDefaults(minecraft.options);
				// The seed may not have persisted when local storage is unavailable.
				if (firstRun) {
					minecraft.options.textureFiltering().set(net.minecraft.client.TextureFilteringMethod.NONE);
				}
				lsSet(KEY_DEFAULTS, FAST_DEFAULTS_VERSION);
			}
			applyLowEndCloudDefaults(minecraft.options);
			applyPauseFocusDefault(minecraft.options);
			if (!com.mojang.blaze3d.webgpu.WebGpuBackend.live()) {
				minecraft.options.cloudStatus().set(net.minecraft.client.CloudStatus.OFF);
			}
			WebProfile.install();
			WebRelayAuth.restore();
			WebPacks.install();
			net.minecraft.client.web.via.WebVia.installHooks();
			WebSaves.bindDirectoryManager();
			net.minecraft.util.Util.openUriHandler = WebMain::openUri;
		} catch (Throwable e) {
			System.out.println("[26.3-web] construction failed: " + e.getClass().getName() + " msg=" + e.getMessage());
			if (com.mojang.blaze3d.webgpu.WebGpuBackend.live()
					&& graphicsConstructionFailure(e, "engine".equals(WebMods.engineMode()))) {
				com.mojang.blaze3d.webgpu.WebGpuBackend.reloadWithWebGl("construction failed: " + e);
				return;
			}
			org.slf4j.LoggerFactory.getLogger("26.3-web").error("Minecraft construction failed", e);
			Throwable c = e;
			for (int depth = 0; c != null && depth < 6; depth++) {
				StackTraceElement[] st = c.getStackTrace();
				System.out.println("[26.3-web] cause" + depth + " " + c.getClass().getName() + " nframes=" + (st == null ? -1 : st.length));
				if (st != null) {
					for (int i = 0; i < Math.min(st.length, 24); i++) {
						System.out.println("[26.3-web]   at " + st[i]);
					}
				}
				c = c.getCause();
			}
			// With mods running, the page starts again without them and the Mods screen says what went wrong.
			net.minecraft.client.web.mods.WebMods.engineHoldAndReload(String.valueOf(e));
			return;
		}
		System.out.println("[26.3-web] Minecraft constructed in " + (System.currentTimeMillis() - t) + "ms; starting frame loop");
		// The game's own loop method up to its first frame: the browser paces the frames, but what hooks into the
		// start of that method (a mod's "client started") has to run once.
		Minecraft.web263FrameDriven = true;
		if (!Minecraft.web263SkipRun) {
			try {
				minecraft.run();
			} catch (Throwable e) {
				System.out.println("[26.3-web] start of the game loop failed: " + e);
			}
		}
		installFullscreenSync();
		installVisibilitySync();
		scheduleFrame();
	}

	private static boolean graphicsConstructionFailure(Throwable cause, boolean modsActive) {
		boolean backend = false;
		boolean renderer = false;
		for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
			String detail = (cause.getClass().getName() + " " + cause.getMessage()).toLowerCase(Locale.ROOT);
			if (detail.contains("mixin") || detail.contains("registry") || detail.contains("registries")
					|| detail.contains("mod initializer") || detail.contains("mod entrypoint")
					|| detail.contains("failed to load mod") || detail.contains("fabricloader")) return false;
			backend |= detail.contains("webgpu") || detail.contains("gpuvalidationerror")
				|| detail.contains("gpu device lost") || detail.contains("wgsl");
			renderer |= detail.contains("renderer") || detail.contains("graphics backend")
				|| detail.contains("render pipeline") || detail.contains("shader compilation");
			StackTraceElement[] trace = cause.getStackTrace();
			if (trace != null && trace.length > 0) {
				String origin = String.valueOf(trace[0].getClassName());
				if (origin.contains("Mixin") || origin.contains("MappedRegistry")
						|| origin.startsWith("net.fabricmc.loader.")) return false;
				backend |= origin.startsWith("com.mojang.blaze3d.webgpu.");
				renderer |= origin.startsWith("com.mojang.renderpearl.") || origin.startsWith("com.mojang.blaze3d.");
			}
		}
		return backend || (!modsActive && renderer);
	}

	private static void installFullscreenSync() {
		Window.current().getDocument().addEventListener("fullscreenchange", event -> {
			if (minecraft.getWindow() == null || isDocumentFullscreen()) {
				return;
			}
			minecraft.fullscreenStateChanged(false);
		});
	}

	public static boolean ensureGl() {
		if (GlApi.ready()) {
			return true;
		}
		HTMLCanvasElement canvas = canvas();
		return canvas != null && initGl(canvas);
	}

	private static boolean renderThreadReady;

	private static void initRenderThread() {
		if (!renderThreadReady) {
			renderThreadReady = true;
			RenderSystem.initRenderThread();
		}
	}

	private static boolean initGl(HTMLCanvasElement canvas) {
		boolean capture = locationSearch().contains("capture");
		JSObject rawContext = getWebGL2Context(canvas, capture);
		if (rawContext == null) {
			System.out.println("[26.3-web] WebGL2 unavailable; cannot boot");
			return false;
		}
		System.out.println("[26.3-web] GL " + glIdentity(rawContext) + "; canvas "
			+ canvas.getWidth() + "x" + canvas.getHeight() + " backing");
		installGlContextLossGuard(canvas, () -> glContextLost = true, () -> WebMods.reloadForGpuRecovery(null));
		initRenderThread();
		WebGL2RenderingContext gl = rawContext.cast();
		GlApi.captureMode = capture;
		GlApi.init(gl);
		glPacer = createGlPacer(rawContext, SCHEDULE);
		GlCompat.setup(gl.getExtension(JSString.valueOf("EXT_texture_filter_anisotropic")) != null);
		return true;
	}

	private static GameConfig gameConfig(HTMLCanvasElement canvas) {
		User user = WebProfile.activeUser(WebProfile.activeName());
		return new GameConfig(
			new GameConfig.UserData(user, Proxy.NO_PROXY),
			new DisplayData(canvas.getClientWidth(), canvas.getClientHeight(), OptionalInt.empty(), OptionalInt.empty(), false),
			new GameConfig.FolderData(new File("/"), new File("/resourcepacks"), new File("/assets"), null),
			new GameConfig.GameData(
				false,
				SharedConstants.getCurrentVersion().name(),
				"release",
				false,
				false,
				false,
				false,
				false,
				PreferredGraphicsApi.OPENGL,
				true
			),
			quickPlay()
		);
	}

	private static GameConfig.QuickPlayData quickPlay() {
		String server = quickPlayServer();
		if (server == null || server.isBlank()) {
			return new GameConfig.QuickPlayData(null, GameConfig.QuickPlayVariant.DISABLED);
		}
		System.out.println("[26.3-web] quick play: joining " + server);
		return new GameConfig.QuickPlayData(null, new GameConfig.QuickPlayMultiplayerData(server));
	}

	@JSBody(script = "var s = window.__minecraftWebServer; return typeof s === 'string' ? s : null;")
	private static native String quickPlayServer();

	private static final FrameCallback PUMP = WebMain::onFrameCallback;
	private static final FrameCallback SCHEDULE = WebMain::scheduleReadyFrame;
	private static JSObject guardedPump;

	private static long frameStartMs;
	private static final FramePacer FRAME_PACER = new FramePacer();
	private static JSObject pacerPort;
	private static JSObject glPacer;

	private static boolean visibilitySyncInstalled;
	private static boolean pageHiddenCached;
	private static boolean frameCallbackScheduled;
	private static boolean frameLoopSuspended;
	private static boolean windowFocusedCached;
	private static long focusLostAtMs;

	private static void pauseForBackgroundTab() {
		focusLostAtMs = 0L;
		if (minecraft != null && minecraft.isRunning()) {
			if (minecraft.level != null && minecraft.options.pauseOnLostFocus && !WebMods.isReloading()) {
				minecraft.pauseGame(false);
				WebWorkerLifecycle.setPaused(true);
			}
			minecraft.getSoundManager().pauseAllExcept();
		}
		WebSimdKernels.releaseTransientArenas();
		com.mojang.blaze3d.webgpu.WebGpuBackend.trimForBackground();
	}

	private static void suspendFrameLoop() {
		if (!frameLoopSuspended) {
			pauseForBackgroundTab();
		}
		frameLoopSuspended = true;
		WebWorkerNet.setFramePacedDrain(false);
		WebWorkerLifecycle.setTabHidden(true);
	}

	private static void markFocusLost() {
		windowFocusedCached = false;
		if (focusLostAtMs == 0L) {
			focusLostAtMs = System.currentTimeMillis();
		}
	}

	private static void applyLostFocusPause() {
		if (focusLostAtMs == 0L || pageHidden()) {
			return;
		}
		long elapsed = System.currentTimeMillis() - focusLostAtMs;
		if (elapsed < 500L) {
			if (windowFocusedCached) {
				focusLostAtMs = 0L;
			}
			return;
		}
		focusLostAtMs = 0L;
		if (minecraft != null && minecraft.isRunning() && minecraft.level != null
				&& minecraft.options.pauseOnLostFocus && !WebMods.isReloading()) {
			minecraft.pauseGame(false);
		}
	}

	@JSBody(script = "return typeof document.hasFocus === 'function' ? document.hasFocus() : true;")
	private static native boolean queryWindowFocusRaw();

	private static void onFrameCallback() {
		frameCallbackScheduled = false;
		if (pageHidden()) {
			suspendFrameLoop();
			return;
		}
		applyLostFocusPause();
		pumpFrame();
	}

	private static void installVisibilitySync() {
		if (visibilitySyncInstalled) {
			return;
		}
		visibilitySyncInstalled = true;
		pageHiddenCached = queryPageHiddenRaw();
		windowFocusedCached = queryWindowFocusRaw();
		if (pageHiddenCached) {
			suspendFrameLoop();
		}
		Window.current().getDocument().addEventListener("visibilitychange", event -> {
			boolean hidden = queryPageHiddenRaw();
			pageHiddenCached = hidden;
			if (hidden) {
				markFocusLost();
				suspendFrameLoop();
				return;
			}
			windowFocusedCached = queryWindowFocusRaw();
			if (!frameLoopSuspended) {
				return;
			}
			frameLoopSuspended = false;
			WebWorkerLifecycle.setTabHidden(false);
			if (minecraft != null && minecraft.isRunning()) {
				minecraft.getSoundManager().resume();
				if (minecraft.gui.isPausing()) {
					minecraft.getSoundManager().pauseAllExcept(SoundSource.MUSIC, SoundSource.UI);
				}
			}
			if (!WebMods.isReloading() && com.mojang.blaze3d.webgpu.WebGpuBackend.live()) {
				com.mojang.blaze3d.webgpu.WebGpuNatives.reconfigureSwapchain();
			}
			if (minecraft != null && minecraft.isRunning() && !frameCallbackScheduled) {
				scheduleFrame();
			}
		});
		Window.current().addEventListener("blur", event -> markFocusLost());
		Window.current().addEventListener("focus", event -> windowFocusedCached = queryWindowFocusRaw());
	}

	private static int trackedFramerateLimit() {
		final var renderer = minecraft.gameRenderer;
		final var state = renderer == null ? null : renderer.gameRenderState();
		int limit = state != null && state.framerateLimit > 0 ? state.framerateLimit : minecraft.options.framerateLimit().get();
		return FramePacer.backgroundLimit(limit, !minecraft.isWindowActive() || pageHidden());
	}

	private static boolean pageHidden() {
		return visibilitySyncInstalled ? pageHiddenCached : queryPageHiddenRaw();
	}

	@JSBody(script = "return !!document.hidden;")
	private static native boolean queryPageHiddenRaw();

	private static JSObject guardedPump() {
		if (guardedPump == null) {
			guardedPump = wrapFrameCallback(PUMP, WebMain::recoverAfterFrameFailure);
		}
		return guardedPump;
	}

	private static void scheduleFrame() {
		if (pageHidden()) {
			suspendFrameLoop();
			return;
		}
		if (frameCallbackScheduled) {
			return;
		}
		frameCallbackScheduled = true;
		if (com.mojang.blaze3d.webgpu.WebGpuBackend.live()) {
			paceGpuFrame(SCHEDULE);
		} else if (glPacer != null && minecraft != null
			&& (!minecraft.options.enableVsync().get() || trackedFramerateLimit() < 60)) {
			paceGlFrame(glPacer);
		} else {
			scheduleReadyFrame();
		}
	}

	private static void scheduleReadyFrame() {
		if (pageHidden()) {
			frameCallbackScheduled = false;
			suspendFrameLoop();
			return;
		}
		final long delay = minecraft == null ? -1L
			: FRAME_PACER.nextDelayMs(minecraft.options.enableVsync().get(),
				trackedFramerateLimit(), frameStartMs, System.nanoTime() / 1_000_000L);
		if (delay < 0L) {
			requestGuardedFrame(guardedPump());
		} else if (delay == 0L) {
			if (pacerPort == null) {
				pacerPort = createRawPacerPort(guardedPump());
			}
			pacerPost(pacerPort);
		} else {
			setTimeoutRaw(guardedPump(), (int) delay);
		}
	}

	@org.teavm.jso.JSFunctor
	private interface FrameCallback extends JSObject {
		void run();
	}

	@JSBody(params = {"fn", "onTrap"}, script = ""
		+ "var traps = 0;"
		+ "var run = function() {"
		+ "  try {"
		+ "    fn();"
		+ "    traps = 0;"
		+ "  } catch (err) {"
		+ "    traps++;"
		+ "    console.error('[26.3-web] frame trap (' + traps + '/5):', err);"
		+ "    if (onTrap) { try { onTrap(); } catch (e2) {} }"
		+ "    if (traps <= 5) {"
		+ "      window.requestAnimationFrame(run);"
		+ "    } else {"
		+ "      console.error('[26.3-web] FRAME LOOP STOPPED after ' + traps + ' consecutive JS/WASM traps; reload to recover.');"
		+ "    }"
		+ "  }"
		+ "};"
		+ "return run;")
	private static native JSObject wrapFrameCallback(FrameCallback fn, FrameCallback onTrap);

	@JSBody(params = {"run"}, script = "window.requestAnimationFrame(run);")
	private static native void requestGuardedFrame(JSObject run);

	@JSBody(params = {"run", "ms"}, script = "window.setTimeout(run, ms);")
	private static native void setTimeoutRaw(JSObject run, int ms);

	@JSBody(params = {"run"}, script = "var ch = new MessageChannel(); ch.port1.onmessage = function() { run(); }; return ch.port2;")
	private static native JSObject createRawPacerPort(JSObject run);

	@JSBody(params = {"cb"}, script = """
		var gpu = window.__mcgpu;
		if (!gpu.paceDone) {
			gpu.inFlightCount = 0;
			gpu.inFlightWaiter = null;
			gpu.paceTimer = 0;
			gpu.paceResume = function () {
				if (gpu.paceTimer) {
					window.clearTimeout(gpu.paceTimer);
					gpu.paceTimer = 0;
				}
				var w = gpu.inFlightWaiter;
				if (w) {
					gpu.inFlightWaiter = null;
					w();
				}
			};
			gpu.paceDone = function () {
				if (gpu.inFlightCount > 0) { gpu.inFlightCount--; }
				if (gpu.inFlightWaiter && gpu.inFlightCount < 3) {
					gpu.paceResume();
				}
			};
			gpu.paceErr = function (error) {
				gpu.errors++;
				gpu.lastError = String(error);
				console.error('[webgpu] frame completion failed: ' + error);
				gpu.paceDone();
			};
		}
		if (gpu.paceTimer) {
			window.clearTimeout(gpu.paceTimer);
			gpu.paceTimer = 0;
		}
		gpu.inFlightCount++;
		gpu.dev.queue.onSubmittedWorkDone().then(gpu.paceDone, gpu.paceErr);
		if (gpu.inFlightCount < 3) {
			cb();
		} else {
			gpu.inFlightWaiter = cb;
			gpu.paceTimer = window.setTimeout(function () {
				gpu.paceTimer = 0;
				if (gpu.inFlightCount > 0) { gpu.inFlightCount--; }
				gpu.paceResume();
			}, 250);
		}
		""")
	private static native void paceGpuFrame(FrameCallback cb);

	// Without animation-frame pacing, a slow draw can queue seconds of GPU
	// work ahead of input. Check the fence from two frames ago without
	// blocking the main thread. The browser still controls vsynced frames.
	@JSBody(params = {"gl", "resume"}, script = """
		if (!gl.fenceSync || !gl.clientWaitSync || !gl.deleteSync) { return null; }
		var oldest = null, latest = null, waiting = null, delay = 0, pollTimer = 0, waitStart = 0;
		function finishWait() {
			delay = 0;
			waitStart = 0;
			if (waiting) {
				try { gl.deleteSync(waiting); } catch (e) {}
				waiting = null;
			}
			resume();
		}
		function poll() {
			pollTimer = 0;
			if (!waiting || (gl.isContextLost && gl.isContextLost())) {
				finishWait();
				return;
			}
			var waitStatus;
			try {
				waitStatus = gl.clientWaitSync(waiting, 0, 0);
			} catch (e) {
				finishWait();
				return;
			}
			if (waitStatus === gl.TIMEOUT_EXPIRED) {
				// Bound fence polling so a stalled WebGL2 driver or context hiccup can never freeze the frame loop.
				if (waitStart && (Date.now() - waitStart) >= 250) {
					finishWait();
					return;
				}
				// Outside rAF the browser can defer flushing commands until
				// the next composite. Submit once and yield between checks.
				if (!delay && gl.flush) { try { gl.flush(); } catch (e) {} }
				delay = Math.min(12, delay + 4);
				pollTimer = window.setTimeout(poll, document.hidden ? 50 : delay);
				return;
			}
			finishWait();
		}
		return function() {
			if (pollTimer) {
				window.clearTimeout(pollTimer);
				pollTimer = 0;
			}
			if (waiting) {
				try { gl.deleteSync(waiting); } catch (e) {}
				waiting = null;
			}
			waiting = oldest;
			oldest = latest;
			latest = null;
			if (!(gl.isContextLost && gl.isContextLost())) {
				try { latest = gl.fenceSync(gl.SYNC_GPU_COMMANDS_COMPLETE, 0); } catch (e) { latest = null; }
			}
			if (waiting) {
				delay = 0;
				waitStart = Date.now();
				poll();
			} else {
				resume();
			}
		};
		""")
	private static native JSObject createGlPacer(JSObject gl, FrameCallback resume);

	@JSBody(params = {"pace"}, script = "pace();")
	private static native void paceGlFrame(JSObject pace);

	@JSBody(params = {"cb"}, script = "var ch = new MessageChannel(); ch.port1.onmessage = function() { cb(); }; return ch.port2;")
	private static native JSObject createPacerPort(FrameCallback cb);

	@JSBody(params = {"port"}, script = "port.postMessage(0);")
	private static native void pacerPost(JSObject port);

	private static final long FAILURE_WINDOW_MS = 10_000L;
	private static final int MAX_FAILURES_PER_WINDOW = 200;
	private static long failureWindowStart;
	private static int failuresInWindow;
	private static int consecutiveFrameFailures;

	private static int recordFailure() {
		long now = System.currentTimeMillis();
		if (now - failureWindowStart > FAILURE_WINDOW_MS) {
			failureWindowStart = now;
			failuresInWindow = 0;
		}
		return ++failuresInWindow;
	}

	private static long frameAttempts;

	private static boolean glContextLost;
	private static long lastRenderAndSaveNanos;
	private static final long MIN_CHUNK_PROGRESS_NANOS = 250_000L;

	private static boolean meshThroughputMode() {
		return minecraft == null || minecraft.level == null || minecraft.gui.overlay() != null
			|| minecraft.gui.screen() instanceof net.minecraft.client.gui.screens.LevelLoadingScreen;
	}

	private static boolean serverDetailsRequested;

	private static void updateServerDebug() {
		if (!WebWorkerLifecycle.isLocalWorld()) {
			serverDetailsRequested = false;
			return;
		}
		boolean requested = minecraft.debugEntries.isOverlayVisible()
			|| minecraft.debugEntries.isCurrentlyEnabled(net.minecraft.client.gui.components.debug.DebugScreenEntries.SYSTEM_SPECS);
		if (requested != serverDetailsRequested) {
			WebWorkerLifecycle.requestChunkDebug(WebServerMain.F3_CONTROL, requested ? 1 : 0);
			serverDetailsRequested = requested;
		}
	}

	private static final long[] frameMarks = new long[6];
	private static final int[] innerPhaseMicros = new int[net.minecraft.client.ClientPhaseProbe.PHASES];
	private static boolean cachedLowEnd;
	private static boolean tickBudgetAuto = true;

	private static void pumpFrame() {
		if (WebMods.isReloading()) {
			return;
		}
		if (glContextLost) {
			WebWorkerNet.setFramePacedDrain(false);
			WebWorkerNet.drainMessages();
			frameCallbackScheduled = true;
			setTimeoutRaw(guardedPump(), 50);
			return;
		}
		long[] mark = frameMarks;
		mark[0] = System.nanoTime();
		frameStartMs = mark[0] / 1_000_000L;
		frameAttempts++;
		try {
			WebMeshWorker.beginFrame();
			boolean throughput = meshThroughputMode();
			boolean framePaced = !throughput && minecraft != null && minecraft.level != null && !pageHidden();
			WebWorkerNet.setFramePacedDrain(framePaced);
			WebWorkerNet.setChunkPacketYield(framePaced);
			long netBudgetNanos;
			if (throughput) {
				netBudgetNanos = 16_000_000L;
			} else {
				int inbound = WebWorkerNet.inboundSize();
				if (inbound > 96) {
					netBudgetNanos = cachedLowEnd ? 6_000_000L : 8_000_000L;
				} else if (inbound > 32) {
					netBudgetNanos = cachedLowEnd ? 4_000_000L : 6_000_000L;
				} else if (lastRenderAndSaveNanos > 35_000_000L) {
					netBudgetNanos = 2_000_000L;
				} else {
					netBudgetNanos = cachedLowEnd ? 2_500_000L : 4_000_000L;
				}
			}
			long w263Def0 = System.nanoTime();
			WebWorkerNet.drainMessages(netBudgetNanos);
			long w263DefNet = System.nanoTime();
			if (WebMods.isReloading()) {
				return;
			}
			updateServerDebug();
			WebWorkerLifecycle.updateDistances(minecraft.options.getEffectiveClientRenderDistance(), minecraft.options.simulationDistance().get());
			int chunkRate = WebChunkBuildQueue.frameBudgetRate(trackedFramerateLimit(), mark[0], framePaced);
			// Reserve the last render and save cost until this frame's actual cost is known.
			long frameDeadline = mark[0] + 920_000_000L / chunkRate;
			long meshDeadline = Math.min(frameDeadline - lastRenderAndSaveNanos,
				mark[0] + WebChunkBuildQueue.frameBudgetNanos(chunkRate, 0L));
			long w263DefPre = System.nanoTime();
			drainDeferredWork(throughput ? Long.MAX_VALUE : meshDeadline - System.nanoTime());
			long w263DefTramp = System.nanoTime();
			mark[1] = w263DefTramp;
			if (net.minecraft.client.ClientPhaseProbe.enabled && w263DefTramp - w263Def0 >= 12_000_000L) {
				System.out.println("[26.3-web] deferredSpike " + (w263DefTramp - w263Def0) / 1_000_000L + "ms net=" + (w263DefNet - w263Def0) / 1_000_000L
					+ " msgs=" + WebWorkerNet.probeDrainCount + " bytes=" + WebWorkerNet.probeDrainBytes + " pre=" + (w263DefPre - w263DefNet) / 1_000_000L
					+ " tramp=" + (w263DefTramp - w263DefPre) / 1_000_000L + " queued=" + WebWorkerNet.inboundSize());
			}
			if (throughput) {
				meshDeadline = mark[1] + (long)(WebChunkBuildQueue.LOADING_BUDGET_MS * 1_000_000.0);
			}
			WebMeshWorker.publishUntil(throughput ? 0L : meshDeadline);
			long floor = throughput ? 4_000_000L : MIN_CHUNK_PROGRESS_NANOS;
			WebChunkBuildQueue.drainForFrame(Math.max(floor, meshDeadline - System.nanoTime()), throughput);
			if (tickBudgetAuto) {
				long tickAllowance = frameDeadline - System.nanoTime() - lastRenderAndSaveNanos;
				Minecraft.web263TickBudgetNanos = Math.max(1L, tickAllowance);
			}
			mark[2] = System.nanoTime();
			minecraft.runFrame();
			if (WebMods.isReloading()) {
				return;
			}
			net.minecraft.client.renderer.texture.CubeMapTexture.tickDeferredWorldEvict(minecraft);
			try {
				WebMods.onFrame();
				WebUpdater.onFrame(minecraft);
				WebModErrors.onFrame(minecraft);
			} catch (Throwable modErr) {
				System.out.println("[webmods] onFrame error: " + modErr);
			}
			if (WebMods.isReloading()) {
				return;
			}
			long now = System.nanoTime();
			lastRenderAndSaveNanos = throughput ? 0L : now - mark[2];
			long remaining = (throughput ? meshDeadline : frameDeadline) - now;
			if (remaining > 2_000_000L && !net.minecraft.client.renderer.chunk.Web263MeshOffload.saturated()) {
				WebChunkBuildQueue.drainPostFrameForWorker(Math.min(2_500_000L, remaining - 1_000_000L));
			}
			mark[3] = now;
			mark[4] = System.nanoTime();
			WebSaves.tick();
			if ((++savesReconcileFrames & 15) == 0 && Minecraft.getInstance() != null && Minecraft.getInstance().level == null) {
				WebSavesIpc.reconcile();
			}
			mark[5] = System.nanoTime();
			if (!throughput) {
				lastRenderAndSaveNanos += mark[5] - mark[4];
			}
			if (net.minecraft.client.ClientPhaseProbe.enabled) {
				net.minecraft.client.ClientPhaseProbe.takeFrame(innerPhaseMicros);
			}
			WebFrameProbe.record(mark, innerPhaseMicros);
			consecutiveFrameFailures = 0;
		} catch (Throwable e) {
			if (WebMods.isReloading()) {
				return;
			}
			if (com.mojang.blaze3d.webgpu.WebGpuBackend.live()
					&& (com.mojang.blaze3d.webgpu.WebGpuBackend.deviceLost()
					|| (frames < com.mojang.blaze3d.webgpu.WebGpuBackend.STARTUP_FRAMES && consecutiveFrameFailures >= 2))) {
				com.mojang.blaze3d.webgpu.WebGpuBackend.reloadWithWebGl("frames failing: " + e);
				return;
			}
			int inWindow = recordFailure();
			if (++consecutiveFrameFailures == 1) {
				org.slf4j.LoggerFactory.getLogger("26.3-web").error("frame attempt " + frameAttempts
						+ " failed, continuing (presented frames stay at " + frames + ")", e);
			} else {
				System.out.println("[26.3-web] frame attempt " + frameAttempts + " failed ("
						+ consecutiveFrameFailures + " in a row, " + inWindow + " in " + (FAILURE_WINDOW_MS / 1000)
						+ "s; presented frames stuck at " + frames + "): " + e);
			}
			if (inWindow >= MAX_FAILURES_PER_WINDOW) {
				org.slf4j.LoggerFactory.getLogger("26.3-web").error("FRAME LOOP STOPPED — the client is no"
						+ " longer rendering. " + inWindow + " failures in " + (FAILURE_WINDOW_MS / 1000)
						+ "s, after " + frames + " presented frames and " + frameAttempts
						+ " attempts. The canvas is frozen from here; reload to recover.", e);
				return;
			}
			recoverAfterFrameFailure();
			scheduleFrame();
			return;
		}
		reportStatus();
		if (com.mojang.blaze3d.webgpu.WebGpuBackend.live() && !com.mojang.blaze3d.webgpu.WebGpuBackend.startupHealthy(frames)) {
			return;
		}
		org.lwjgl.glfw.GLFW.setUnloadPrompt(minecraft.level != null || WebWorkerLifecycle.active());
		if (frames++ == 0) {
			System.out.println("[26.3-web] MILESTONE 4: first client frame presented "
					+ (System.currentTimeMillis() - bootStartMs) + "ms after Play");
		}
		if (minecraft.isRunning()) {
			scheduleFrame();
			armWorkPump();
		} else {
			WebWorkerNet.setFramePacedDrain(false);
			System.out.println("[26.3-web] client stopped after " + frames + " frames");
		}
	}

	private static void recoverAfterFrameFailure() {
		boolean webGpu = com.mojang.blaze3d.webgpu.WebGpuBackend.live();
		try {
			if (webGpu) {
				com.mojang.blaze3d.webgpu.WebGpuBackend.recoverAfterFrameFailure();
			} else {
				com.mojang.renderpearl.backend.opengl.GlStateManager._glBindFramebuffer(36160, 0);
				com.mojang.renderpearl.backend.opengl.GlStateManager._disableScissorTest();
				com.mojang.renderpearl.backend.opengl.GlStateManager._colorMask(15);
				GlApi.invalidateDrawStateShadow();
			}
		} catch (Throwable ignored) {
		}
		com.mojang.renderpearl.api.commands.CommandEncoder encoder = null;
		try {
			var device = RenderSystem.getDevice();
			if (device != null) {
				encoder = device.createCommandEncoder();
				com.mojang.renderpearl.frontend.Web263FrontendRecovery.closeOpenRenderPass(encoder);
			}
		} catch (Throwable ignored) {
		}
		if (minecraft != null) {
			try {
				var surface = minecraft.windowSurface();
				if (surface != null && surface.isAcquired()) {
					try {
						surface.present();
					} catch (Throwable second) {
						try {
							var colorTex = minecraft.gameRenderer != null && minecraft.gameRenderer.mainRenderTarget() != null
								? minecraft.gameRenderer.mainRenderTarget().getColorTextureView()
								: null;
							if (colorTex != null && encoder != null) {
								surface.blitFromTexture(encoder, colorTex);
								surface.present();
								encoder.submit();
							}
						} catch (Throwable ignored2) {
							if (webGpu) {
								com.mojang.blaze3d.webgpu.WebGpuBackend.recoverAfterFrameFailure();
							}
						}
					}
				}
			} catch (Throwable ignored) {
			}
		}
		if (consecutiveFrameFailures >= 2 && minecraft != null && minecraft.gui != null) {
			Object scr = minecraft.gui.screen();
			if (scr instanceof net.minecraft.client.web.mods.ModsScreen.ModConfigHostScreen hostScr) {
				try {
					System.err.println("[26.3-web] Closing crashing ModConfigHostScreen after "
						+ consecutiveFrameFailures + " failed frames");
					hostScr.onClose();
				} catch (Throwable ignored) {
					try {
						minecraft.gui.setScreen(null);
					} catch (Throwable ignored2) {
					}
				}
			}
		}
	}

	private static void reportStatus() {
		Object screen = minecraft.gui.screen();
		Object overlay = minecraft.gui.overlay();
		boolean hasLevel = minecraft.level != null;
		boolean hasPlayer = minecraft.player != null;
		boolean hasConn = minecraft.getConnection() != null;
		boolean srvReady = minecraft.getSingleplayerServer() != null && minecraft.getSingleplayerServer().isReady();
		if (statusInitialized && screen == lastScreen && overlay == lastOverlay
				&& hasLevel == lastHasLevel && hasPlayer == lastHasPlayer
				&& hasConn == lastHasConn && srvReady == lastSrvReady) {
			return;
		}
		statusInitialized = true;
		lastScreen = screen;
		lastOverlay = overlay;
		lastHasLevel = hasLevel;
		lastHasPlayer = hasPlayer;
		lastHasConn = hasConn;
		lastSrvReady = srvReady;
		String status = "screen=" + (screen == null ? "-" : screen.getClass().getSimpleName())
				+ " overlay=" + (overlay == null ? "-" : overlay.getClass().getSimpleName())
				+ " level=" + hasLevel
				+ " player=" + hasPlayer
				+ " conn=" + hasConn
				+ " srvReady=" + srvReady;
		if (!status.equals(lastStatus)) {
			lastStatus = status;
			System.out.println("[26.3-web] frame " + frames + " " + status);
		}
	}

	public static boolean openUri(java.net.URI uri) {
		String scheme = uri.getScheme();
		if ("file".equalsIgnoreCase(scheme)) {
			String authority = uri.getAuthority();
			String path = uri.getPath();
			return (authority == null || authority.isEmpty() || "localhost".equalsIgnoreCase(authority))
				&& uri.getQuery() == null && uri.getFragment() == null && path != null && path.startsWith("/")
				&& openVfsDirectory(path);
		}
		if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
			return false;
		}
		String url = uri.toString();
		if (openTab(url)) {
			return true;
		}
		System.out.println("[26.3-web] popup blocked, URL copied to the clipboard instead: " + url);
		if (minecraft != null) {
			minecraft.keyboardHandler.setClipboard(url);
		}
		return true;
	}

	@JSBody(params = {"path"}, script = "var web = window.MinecraftWeb;"
		+ "return !!(web && web.openVfsDirectory && web.openVfsDirectory(path));")
	private static native boolean openVfsDirectory(String path);

	@JSBody(params = { "url" }, script = "try {"
		+ " var active = !!(navigator.userActivation && navigator.userActivation.isActive);"
		+ " var w = window.open(url, '_blank', 'noopener,noreferrer');"
		+ " if (w) { return true; }"
		+ " if (active) { return true; }"
		+ " var a = document.createElement('a');"
		+ " a.href = url; a.target = '_blank'; a.rel = 'noopener noreferrer'; a.style.display = 'none';"
		+ " (document.body || document.documentElement).appendChild(a); a.click();"
		+ " if (a.parentNode) { a.parentNode.removeChild(a); }"
		+ " return true;"
		+ " } catch (e) { return false; }")
	private static native boolean openTab(String url);

	@JSBody(params = { "canvas", "lost", "restored" }, script = "if (!canvas || canvas.__wcGlLossHooked) { return; }"
		+ " canvas.__wcGlLossHooked = true;"
		+ " var lossActive = false, recovered = false, fallbackTimer = 0;"
		+ " function clearFallback() { if (fallbackTimer) { window.clearTimeout(fallbackTimer); fallbackTimer = 0; } }"
		+ " function triggerRecovery(reason) {"
		+ "   if (recovered) { return; }"
		+ "   recovered = true;"
		+ "   lossActive = false;"
		+ "   clearFallback();"
		+ "   console.warn('[26.3-web] WebGL2 context ' + reason + '; reloading to rebuild GPU resources');"
		+ "   restored();"
		+ " }"
		+ " function armFallback(ms) {"
		+ "   clearFallback();"
		+ "   if (!lossActive || recovered) { return; }"
		+ "   if (typeof document !== 'undefined' && document.hidden) { return; }"
		+ "   fallbackTimer = window.setTimeout(function () {"
		+ "     fallbackTimer = 0;"
		+ "     if (lossActive && !recovered && !(typeof document !== 'undefined' && document.hidden)) {"
		+ "       triggerRecovery('did not restore while visible');"
		+ "     }"
		+ "   }, ms);"
		+ " }"
		+ " if (typeof document !== 'undefined' && document.addEventListener) {"
		+ "   document.addEventListener('visibilitychange', function () {"
		+ "     if (lossActive && !recovered && !document.hidden) { armFallback(3000); }"
		+ "   }, false);"
		+ " }"
		+ " canvas.addEventListener('webglcontextlost', function (e) {"
		+ "   if (e && e.preventDefault) { e.preventDefault(); }"
		+ "   lossActive = true;"
		+ "   lost();"
		+ "   console.warn('[26.3-web] WebGL2 context lost (background tab / GPU reset); awaiting restore');"
		+ "   armFallback(5000);"
		+ " }, false);"
		+ " canvas.addEventListener('webglcontextrestored', function () {"
		+ "   triggerRecovery('restored');"
		+ " }, false);")
	private static native void installGlContextLossGuard(HTMLCanvasElement canvas, FrameCallback lost, FrameCallback restored);

	private static void drainDeferredWork(long remainingNanos) {
		if (!Trampoline.hasDeferred()) {
			deferredIdle = true;
			return;
		}
		if (deferredIdle) {
			deferredIdle = false;
			System.out.println("[26.3-web] background work queued at frame " + frames
					+ " (collapses so far: " + Trampoline.collapseCount() + ")");
			return;
		}
		long budget = minecraft != null && minecraft.level != null
			? 4L
			: (isLoadingScreen() ? LOADING_DEFERRED_BUDGET_MS : DEFERRED_BUDGET_MS);
		budget = Math.min(budget, Math.max(1L, remainingNanos / 1_000_000L));
		if (Trampoline.drainDeferred(budget)) {
			System.out.println("[26.3-web] background work drained at frame " + frames
					+ ", " + (System.currentTimeMillis() - bootStartMs) + "ms after boot");
		}
	}

	private static boolean isLoadingScreen() {
		if (minecraft == null || minecraft.level != null || minecraft.gui == null) {
			return false;
		}
		Object screen = minecraft.gui.screen();
		return screen instanceof net.minecraft.client.gui.screens.GenericMessageScreen
			|| screen instanceof net.minecraft.client.gui.screens.LevelLoadingScreen
			|| screen instanceof net.minecraft.client.gui.screens.ProgressScreen;
	}

	private static final long WORK_SLICE_MS = 8L;
	private static final long LOADING_WORK_SLICE_MS = 28L;
	private static final FrameCallback WORK = WebMain::pumpBackgroundWork;
	private static JSObject workPort;
	private static boolean workPumpArmed;

	private static boolean backgroundWorkWanted() {
		return !glContextLost && !WebMods.isReloading() && !pageHidden() && minecraft != null && minecraft.level == null && !deferredIdle && Trampoline.hasDeferred();
	}

	private static void armWorkPump() {
		if (workPumpArmed || !backgroundWorkWanted()) {
			return;
		}
		workPumpArmed = true;
		if (workPort == null) {
			workPort = createPacerPort(WORK);
		}
		pacerPost(workPort);
	}

	private static void pumpBackgroundWork() {
		workPumpArmed = false;
		if (!backgroundWorkWanted()) {
			return;
		}
		try {
			if (Trampoline.drainDeferred(isLoadingScreen() ? LOADING_WORK_SLICE_MS : WORK_SLICE_MS)) {
				System.out.println("[26.3-web] background work drained between frames, "
						+ (System.currentTimeMillis() - bootStartMs) + "ms after boot");
				return;
			}
		} catch (Throwable e) {
			org.slf4j.LoggerFactory.getLogger("26.3-web").error("background work slice failed", e);
			return;
		}
		armWorkPump();
	}

	private static HTMLCanvasElement canvas() {
		return (HTMLCanvasElement)Window.current().getDocument().getElementById("game_frame");
	}

	@JSBody(params = {}, script = "return window.location.search;")
	private static native String locationSearch();

	@JSBody(script = "try { return (navigator.hardwareConcurrency || 8) <= 4 || (navigator.deviceMemory || 8) <= 4 || /\\bCrOS\\b/.test(navigator.userAgent || '') || !!(typeof window.__minecraftWebWeakGpu === 'function' && window.__minecraftWebWeakGpu()) || !!(typeof window.__twitcraftWeakGpu === 'function' && window.__twitcraftWeakGpu()); } catch (e) { return false; }")
	private static native boolean lowEndDevice();

	@JSBody(script = "try { var mem = navigator.deviceMemory; var weakGpu = !!(typeof window.__minecraftWebWeakGpu === 'function' && window.__minecraftWebWeakGpu()) || !!(typeof window.__twitcraftWeakGpu === 'function' && window.__twitcraftWeakGpu()); if (mem > 0) { if (mem <= 4) { return true; } if (mem >= 8) { return weakGpu; } } return ((navigator.hardwareConcurrency || 8) <= 4) || /\\bCrOS\\b/.test(navigator.userAgent || '') || weakGpu; } catch (e) { return false; }")
	private static native boolean lowRamOrWeakGpu();

	@JSBody(script = "try { return ((navigator.deviceMemory || 8) <= 4) || !!(typeof window.__minecraftWebWeakGpu === 'function' && window.__minecraftWebWeakGpu()) || !!(typeof window.__twitcraftWeakGpu === 'function' && window.__twitcraftWeakGpu()); } catch (e) { return false; }")
	private static native boolean lowRamForCloudDisable();

	@JSBody(script = "return !!(window.matchMedia && matchMedia('(pointer: coarse)').matches && !matchMedia('(hover: hover)').matches);")
	private static native boolean touchDevice();

	static boolean queryFlag(String name) {
		String search = locationSearch();
		if (search == null) {
			return false;
		}
		String params = "&" + search.replaceFirst("^\\?", "") + "&";
		return params.contains("&" + name + "&") || params.contains("&" + name + "=1&");
	}

	private static int queryInt(String name, int fallback) {
		String search = locationSearch();
		if (search == null) {
			return fallback;
		}
		for (String param : search.replaceFirst("^\\?", "").split("&")) {
			int eq = param.indexOf('=');
			if (eq > 0 && param.substring(0, eq).equals(name)) {
				try {
					return Integer.parseInt(param.substring(eq + 1).trim());
				} catch (NumberFormatException ignored) {
					return fallback;
				}
			}
		}
		return fallback;
	}

	@JSBody(params = {"canvas", "capture"}, script = "return canvas.getContext('webgl2', {alpha:false, antialias:false, depth:false, stencil:false, powerPreference:'high-performance', preserveDrawingBuffer:capture});")
	private static native JSObject getWebGL2Context(HTMLCanvasElement canvas, boolean capture);

	@JSBody(params = {"gl"}, script = "var d = gl.getExtension('WEBGL_debug_renderer_info');"
		+ " return (d ? gl.getParameter(d.UNMASKED_VENDOR_WEBGL) + ' / ' + gl.getParameter(d.UNMASKED_RENDERER_WEBGL)"
		+ " : gl.getParameter(gl.VENDOR) + ' / ' + gl.getParameter(gl.RENDERER)) + ' | ' + gl.getParameter(gl.VERSION);")
	private static native String glIdentity(JSObject gl);

	@JSBody(script = "return !!document.fullscreenElement;")
	private static native boolean isDocumentFullscreen();
}
