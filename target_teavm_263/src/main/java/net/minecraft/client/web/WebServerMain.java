// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import org.teavm.classlib.PlatformDetector;
import org.teavm.classlib.impl.Trampoline;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

public final class WebServerMain {

	// Reserve one unreachable chunk X on the existing ordered debug channel.
	// Z is the subscription state. No extra per-frame messages or polling.
	static final int F3_CONTROL = Integer.MIN_VALUE;

	private static final int MAX_POLL_MS = 8;
	private static final int BACKGROUND_IDLE_POLL_MS = 1000;
	private static final long IDLE_DRAIN_NANOS = 40L * 1_000_000L;
	private static final long HELD_DRAIN_NANOS = 8L * 1_000_000L;
	private static final long PREWARM_SLICE_NANOS = 12L * 1_000_000L;
	private static final long INLINE_BUDGET_NANOS = 18L * 1_000_000L;
	private static final long GEN_RESULT_BUDGET_NANOS = 1_500_000L;
	private static long genCreditNanos;
	private static long genCreditStamp;
	private static final long GEN_CREDIT_MAX_NANOS = 50L * 1_000_000L;
	private static final long GEN_CREDIT_MIN_NANOS = -500L * 1_000_000L;
	private static final Callback LOOP = WebServerMain::loop;
	private static String bootStage = "starting server main";

	private WebServerMain() {
	}

	private static void markStage(final String stage) {
		bootStage = stage;
		WebWorkerNet.announceWorkerStage(stage);
	}

	public static void main(final String[] args) {
		if (PlatformDetector.isWebAssemblyGC()) {
			WasmGC.touch();
		}
		if (!WebWorkerTransport.inWorker()) {
			System.out.println("[26.3-server] not in a worker; this module has nothing to do on the page");
			return;
		}
		if (WebGenWorker.isGenRole()) {
			try {
				WebGenWorker.run();
			} catch (Throwable e) {
				WebGenWorker.fail(e);
			}
			return;
		}
		try {
			boot();
		} catch (Throwable e) {
			WebWorkerNet.announceWorkerFailed(bootStage, e);
		}
	}

	private static void boot() {
		markStage("bootstrapping registries");
		System.setProperty(Credits.open(16150, 30252, 50378, 23864, 65121, 56953, 20163, 9233, 4513, 32803, 63638, 55468, 13928, 63354, 22928, 47281, 34039, 2192, 25633, 23918, 62245, 16541), "true");
		System.setProperty("java.awt.headless", "true");
		System.setProperty("web263.playerSpawnRadius", "1");
		net.minecraft.TracingExecutor.namedExecutorOverride = name -> "structureRings".equals(name) ? WebYieldingExecutor.forName(name) : null;
		net.minecraft.world.level.chunk.ChunkGeneratorStructureState.nonBlockingRingPositions = true;
		net.minecraft.world.level.chunk.ChunkGeneratorStructureState.ringBiomeSearchRadius = 8;
		net.minecraft.world.level.chunk.status.Web263GenOffload.dispatcherExecutor =
			org.teavm.classlib.impl.Trampoline::defer;
		WebServerPump.tickHold = WebWorkerTransport.queryInt("tickhold", 1) != 0;
		net.minecraft.server.Web263ServerLoad.eagerSaveDelayMs =
			Math.max(0, Math.min(60_000, WebWorkerTransport.queryInt("eagersavedelayms", 10_000)));
		net.minecraft.server.Web263ServerLoad.externalBacklog = WebGenLane::inflightCount;
		net.minecraft.world.level.levelgen.structure.templatesystem.loader.TemplateSource.gzipInflater = WebInflate::gzip;
		if (WebWorkerTransport.chunkTransportDebugEnabled()) {
			System.setProperty("web263.chunkTransportDebug", "true");
		}
		SharedConstants.CHECK_DATA_FIXER_SCHEMA = false;
		SharedConstants.tryDetectVersion();
		MinecraftServer.maxPrepareLevelsSteps = 200;
		MinecraftServer.worldScreenshotsSupported = false;

		bootStage = "initializing storage";
		WebSaves.prefetchRestore();
		bootStage = "bootstrapping registries";
		// Mod initializers can read vanilla data during bootstrap.
		WebPackResources.preload();
		long t = System.currentTimeMillis();
		Bootstrap.bootStrap();
		MappedRegistry.webCompleteBuiltInRegistries();
		System.out.println("[26.3-server] registries bootstrapped in " + (System.currentTimeMillis() - t) + "ms");
		WebSimdKernels.install();
		WebWorkerServer.installBenchHooks();

		markStage("initializing storage");
		WebSaves.restore(WebServerMain::ready);
	}

	private static void ready() {
		try {
			markStage("starting server channels");
			WebWorkerNet.startWorker();
			loop();
			WebWorkerNet.announceWorkerReady();
			System.out.println("[26.3-server] worker realm READY; /saves restored, channels live");
			pushWorldList();
			WebWorkerServer.scheduleFallbackPrewarm(4000);
			wake();
		} catch (Throwable e) {
			WebWorkerNet.announceWorkerFailed(bootStage, e);
		}
	}

	static void pushWorldList() {
		WebSavesIpc.respond(WebSavesIpc.listRequest());
	}

	// Time spent inside loop turns since boot (the server thread's busy time), for the stats hook.
	static long busyNanos;

	private static void loop() {
		boolean more = false;
		boolean hold = false;
		boolean lodFollowup = false;
		long turnStart = System.nanoTime();
		try {
			long deadline = turnStart + INLINE_BUDGET_NANOS;
			org.teavm.classlib.impl.Trampoline.setInlineDeadline(deadline);
			boolean backgroundIdle = WebWorkerServer.backgroundInactive();
			hold = backgroundIdle ? false : WebServerPump.holdForPlayerChunks();
			if (!hold) {
				int drained = WebWorkerNet.drainMessages();
				boolean lanActive = WebWorkerServer.drainLan();
				backgroundIdle = WebWorkerServer.backgroundInactive();
				if (drained > 0 || lanActive) {
					// a packet handled just now may have moved a player into a chunk that is not loaded
					hold = backgroundIdle ? false : WebServerPump.holdForPlayerChunks();
				}
			}
			if (!backgroundIdle) {
				boolean genResults = WebGenLane.drainResults(GEN_RESULT_BUDGET_NANOS);
				WebServerPump.publishStats();
				if (!hold) {
					WebServerPump.pumpIfRunning();
				}
				long afterPump = System.nanoTime();
				boolean slice = true;
				int share = WebWorkerServer.lanGenShare();
				if (share > 0) {
					if (genCreditStamp != 0L) {
						genCreditNanos = Math.min(GEN_CREDIT_MAX_NANOS, genCreditNanos + (afterPump - genCreditStamp) * share / 100L);
					}
					genCreditStamp = afterPump;
					if (genCreditNanos <= 0L && WebServerPump.millisUntilNextTick(1) == 0) {
						slice = false;
						net.minecraft.server.Web263Lan.genSlicesSkipped++;
					}
				} else {
					genCreditStamp = 0L;
					genCreditNanos = 0L;
				}
				if (slice) {
					org.teavm.classlib.impl.Trampoline.drainUntil(Math.max(deadline, afterPump + 2_000_000L));
				}
				more = genResults || (hold ? WebServerPump.drainHeld(HELD_DRAIN_NANOS) : WebServerPump.drainIdle(IDLE_DRAIN_NANOS));
				if (!more && WebWorkerServer.current() == null) {
					more = WebWorkerServer.tickPrewarm(PREWARM_SLICE_NANOS);
				} else if (!hold && !more && WebWorkerServer.current() != null
					&& net.minecraft.server.Web263Lan.ticketsInExecution == 0) {
					MinecraftServer srv = WebWorkerServer.current();
					boolean inWorld = srv != null && srv.getPlayerList() != null && srv.getPlayerList().getPlayerCount() > 0;
					if (inWorld) {
						int genInflight = WebGenLane.inflightCount();
						if (genInflight == 0) {
							lodFollowup = WebWorkerLodSampler.tickIdle(false);
						} else if (WebServerPump.millisUntilNextTick(MAX_POLL_MS) >= 4) {
							WebWorkerLodSampler.tickIdle(true);
						}
					}
				}
				if (share > 0) {
					genCreditNanos = Math.max(GEN_CREDIT_MIN_NANOS, genCreditNanos - (System.nanoTime() - afterPump));
				}
			}
			WebSaves.tick();
		} catch (Throwable e) {
			org.slf4j.LoggerFactory.getLogger("26.3-server").error("server loop turn failed", e);
		}
		busyNanos += System.nanoTime() - turnStart;
		if (WebWorkerServer.backgroundInactive()) {
			scheduleTurn(LOOP, BACKGROUND_IDLE_POLL_MS);
			return;
		}
		scheduleNextTurn(more, hold, lodFollowup);
	}

	private static void scheduleNextTurn(final boolean more, final boolean hold, final boolean lodFollowup) {
		// While held with nothing runnable, the next turn comes with the next worker result (wake) or the poll timer.
		int delayMillis;
		if (more) {
			delayMillis = 0;
		} else if (hold) {
			delayMillis = MAX_POLL_MS;
		} else {
			int until = WebServerPump.millisUntilNextTick(MAX_POLL_MS);
			delayMillis = (lodFollowup && until >= 3) ? 1 : until;
		}
		scheduleTurn(LOOP, delayMillis);
	}

	@JSFunctor
	private interface Callback extends JSObject {
		void run();
	}

	@JSBody(params = {"cb", "ms"}, script = ""
		+ "var s = self.__minecraftServerSchedule;"
		+ "if (!s) {"
		+ "  var ch = new MessageChannel();"
		+ "  s = self.__minecraftServerSchedule = {port: ch.port2, timer: null, onTimer: null};"
		+ "  ch.port1.onmessage = function() { cb(); };"
		+ "  s.onTimer = function() { s.timer = null; cb(); };"
		+ "}"
		+ "if (ms === 0) { s.port.postMessage(0); }"
		+ "else { s.timer = self.setTimeout(s.onTimer, ms); }")
	private static native void scheduleTurn(Callback cb, int ms);

	@JSBody(script = ""
		+ "var s = self.__minecraftServerSchedule;"
		+ "if (s && s.timer !== null) {"
		+ "  self.clearTimeout(s.timer);"
		+ "  s.timer = null;"
		+ "  s.port.postMessage(0);"
		+ "}")
	public static native void wake();
}
