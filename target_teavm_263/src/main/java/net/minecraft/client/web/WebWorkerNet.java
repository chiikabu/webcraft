// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import io.netty.channel.worker.WorkerChannel;
import io.netty.channel.worker.WorkerChannelRegistry;
import org.teavm.classlib.PlatformDetector;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

public final class WebWorkerNet {
	private static String serverModule() {
		return PlatformDetector.isWebAssemblyGC()
			? "classes263_server_wasm.js"
			: "classes263_server.js";
	}

	private static JSObject worker;
	private static String pageModuleUrl;
	private static boolean pageEmbedded;
	private static final WebWorkerInbox INBOUND = new WebWorkerInbox();
	private static final WebWorkerBoot BOOT = new WebWorkerBoot();
	private static boolean pageReady;
	private static boolean failed;
	private static String failureReason = "";
	private static String lastRuntimeError = "";
	private static final TimeoutCallback BOOT_TIMEOUT_LAST_CHANCE = () -> finishBootTimeout();
	private static final TimeoutCallback BOOT_TIMEOUT = () -> {
		if (!stillWaitingForBoot()) {
			return;
		}
		drainMessages();
		if (!stillWaitingForBoot()) {
			return;
		}
		setTimeout(BOOT_TIMEOUT_LAST_CHANCE, 0);
	};
	private static int cachedInWorker = -1;
	private static final WebWorkerInbox.SliceSink ON_MESSAGE_SLICE = WebWorkerNet::onMessageSlice;
	private static boolean chunkPacketYield;
	private static final WebWorkerInbox.YieldCheck YIELD_AFTER_CHUNK_PACKET = () -> {
		if (net.minecraft.client.multiplayer.ClientPacketListener.web263ChunkPacketApplied) {
			net.minecraft.client.multiplayer.ClientPacketListener.web263ChunkPacketApplied = false;
			return true;
		}
		return false;
	};
	private static boolean pageDrainScheduled;
	private static volatile boolean framePacedDrain;
	private static final long PAGE_MICROTASK_DRAIN_BUDGET_NANOS = 2_000_000L;
	private static final TimeoutCallback PAGE_DRAIN = () -> {
		pageDrainScheduled = false;
		if (framePacedDrain) {
			return;
		}
		drainMessagesWithBudget(PAGE_MICROTASK_DRAIN_BUDGET_NANOS);
		continuePageDrain();
	};
	private static boolean pageContinuationQueued;
	private static final TimeoutCallback PAGE_CONTINUE = () -> {
		pageContinuationQueued = false;
		if (framePacedDrain) {
			return;
		}
		drainMessagesWithBudget(PAGE_MICROTASK_DRAIN_BUDGET_NANOS);
		continuePageDrain();
	};

	public static void setChunkPacketYield(final boolean enabled) {
		if (chunkPacketYield == enabled) {
			return;
		}
		chunkPacketYield = enabled;
		net.minecraft.client.multiplayer.ClientPacketListener.web263ChunkPacketApplied = false;
	}

	public static void setFramePacedDrain(final boolean enabled) {
		if (framePacedDrain == enabled) {
			return;
		}
		framePacedDrain = enabled;
		if (!enabled && INBOUND.size() > 0 && !isInWorker()) {
			schedulePageDrain();
		}
	}

	private static boolean isInWorker() {
		int v = cachedInWorker;
		if (v < 0) {
			v = WebWorkerTransport.inWorker() ? 1 : 0;
			cachedInWorker = v;
		}
		return v == 1;
	}

	private static void continuePageDrain() {
		if (!framePacedDrain && !pageContinuationQueued && INBOUND.size() > 0) {
			pageContinuationQueued = true;
			postContinuation(PAGE_CONTINUE);
		}
	}

	@JSBody(params = {"callback"}, script = "var c = window.__minecraftNetContinue;"
		+ " if (!c) { var ch = new MessageChannel(); c = window.__minecraftNetContinue = {port: ch.port2, cb: callback};"
		+ "  ch.port1.onmessage = function() { var f = c.cb; if (f) { f(); } }; }"
		+ " else if (c.cb !== callback) { c.cb = callback; }"
		+ " c.port.postMessage(0);")
	private static native void postContinuation(TimeoutCallback callback);

	private static boolean stillWaitingForBoot() {
		return BOOT.waiting() && !pageReady && !failed;
	}

	private static void finishBootTimeout() {
		if (!stillWaitingForBoot()) {
			return;
		}
		drainMessages();
		if (!stillWaitingForBoot()) {
			return;
		}
		// A server loading mods can spend the full interval in different
		// phases. Only completed work advances the last-progress timestamp.
		int remaining = BOOT.remainingMillis(System.nanoTime());
		if (remaining > 0) {
			setTimeout(BOOT_TIMEOUT, remaining);
		} else {
			INBOUND.offer(WebWorkerBoot.CHANNEL, WebWorkerBoot.timeout(BOOT.lastStage()));
		}
	}

	private WebWorkerNet() {
	}

	public static boolean savesOwnedByWorker() {
		return !failed && WebWorkerTransport.supported();
	}

	static void markStartupFailed(final String reason) {
		failed = true;
		failureReason = reason;
		System.out.println("[26.3-web] " + reason + "; singleplayer is unavailable");
		WebWorkerLifecycle.onWorkerFailed(reason);
	}

	public static void startPage() {
		final String offline = offlineModuleUrl();
		final boolean embedded = offline != null && !offline.isEmpty();
		startPage(embedded ? offline : absoluteUrl(serverModule()), embedded);
	}

	public static void startPage(final String moduleUrl) {
		startPage(moduleUrl, WebWorkerTransport.embeddedAssetsAvailable());
	}

	private static void startPage(final String moduleUrl, final boolean embedded) {
		cachedInWorker = 0;
		INBOUND.clear();
		framePacedDrain = false;
		pageDrainScheduled = false;
		pageContinuationQueued = false;
		INBOUND.wakeOnOffer(WebWorkerNet::schedulePageDrain);
		BOOT.begin();
		pageReady = false;
		failed = false;
		failureReason = "";
		pageModuleUrl = moduleUrl;
		pageEmbedded = embedded;
		try {
			final JSObject spawned = WebWorkerTransport.startServer(moduleUrl, embedded);
			worker = spawned;
			bootInbound = WebWorkerNet::onPageBoot;
			WebWorkerTransport.receive(spawned, INBOUND);
			WebWorkerTransport.onError(spawned, (kind, detail) -> {
				String clean = WebWorkerBoot.sanitizeDetail(detail);
				if (clean.isEmpty()) {
					clean = "onmessageerror".equals(kind)
						? "Worker message deserialization failed"
						: "Worker script error";
				}
				INBOUND.offer(WebWorkerBoot.CHANNEL, WebWorkerBoot.failed(clean));
			});
			setTimeout(BOOT_TIMEOUT, WebWorkerBoot.TIMEOUT_MS);
		} catch (Throwable e) {
			String jsDetail = WebWorkerTransport.consumeStartError();
			String reason = WebWorkerBoot.sanitizeDetail(
				(jsDetail != null && !jsDetail.isEmpty()) ? jsDetail : String.valueOf(e));
			if (reason.isEmpty()) {
				reason = "Worker constructor failed";
			}
			System.out.println("[26.3-web] worker could not start: " + reason);
			failureReason = reason;
			disableWorker();
		}
	}

	private static void exposePageTransport() {
		final JSObject spawned = worker;
		if (spawned == null) {
			disableWorker();
			return;
		}
		WorkerChannelRegistry.enableClient(new WorkerChannel.Transport() {
			@Override
			public void send(final byte[] packet) {
				WebWorkerTransport.send(spawned, WebWorkerTransport.CH_PACKET, packet);
			}

			@Override
			public void send(final byte[] packet, final int offset, final int length) {
				WebWorkerTransport.send(spawned, WebWorkerTransport.CH_PACKET, packet, offset, length);
			}

			@Override
			public void sendBatch(final byte[] frame) {
				WebWorkerTransport.send(spawned, WebWorkerTransport.CH_PACKET_BATCH, frame);
			}

			@Override
			public void sendBatch(final byte[] frame, final int offset, final int length) {
				WebWorkerTransport.send(spawned, WebWorkerTransport.CH_PACKET_BATCH, frame, offset, length);
			}

			@Override
			public void close() {
			}
		});
		WebSavesIpc.attach(message -> WebWorkerTransport.send(spawned, WebSavesIpc.CHANNEL, message));
		WebWorkerLifecycle.attach(message -> WebWorkerTransport.send(spawned, WebLifecycleMsg.CHANNEL, message));
		WebWorkerLodBridge.attachClient(message -> WebWorkerTransport.send(spawned, WebWorkerTransport.CH_LOD, message));
		savesInbound = WebSavesIpc::receive;
		lifecycleInbound = WebWorkerLifecycle::receive;
		lodInbound = WebWorkerLodBridge::receiveOnClient;
		pageReady = true;
		WebSavesIpc.expectInitialList();
		System.out.println("[26.3-web] worker READY: server realm owns integrated-server worlds");
	}

	public static boolean pageStarted() {
		return pageReady;
	}

	public static boolean hasFailed() {
		return failed;
	}

	public static String failureReason() {
		return failureReason;
	}

	private static boolean clientTitleNotified;
	private static boolean clientTitleSent;

	public static void notifyClientTitle() {
		clientTitleNotified = true;
		sendClientTitleIfReady();
	}

	private static void sendClientTitleIfReady() {
		if (!clientTitleNotified || clientTitleSent || !pageReady || worker == null) {
			return;
		}
		clientTitleSent = true;
		try {
			WebWorkerTransport.send(worker, WebWorkerBoot.CHANNEL, WebWorkerBoot.clientTitle());
		} catch (Throwable ignored) {
		}
	}

	@JSBody(params = {"cb"}, script =
		"if (typeof window === 'undefined') { return; }"
		+ "window.__minecraftNotifyWorkerTitle = cb;"
		+ "if (window.MinecraftWeb && window.MinecraftWeb.titleSeen) { cb(); }")
	private static native void installTitleBridge(TimeoutCallback cb);

	private static void onPageBoot(final byte[] message) {
		int result = BOOT.receive(message);
		if (result == WebWorkerBoot.ACCEPT_READY) {
			try {
				exposePageTransport();
				installTitleBridge(WebWorkerNet::notifyClientTitle);
				sendClientTitleIfReady();
				WebWorkerLifecycle.onWorkerReady();
			} catch (Throwable e) {
				System.out.println("[26.3-web] worker READY activation failed: " + e);
				failureReason = String.valueOf(e);
				disableWorker();
			}
		} else if (result == WebWorkerBoot.ACCEPT_FAILED) {
			String detail = WebWorkerBoot.failureDetail(message);
			if (detail.isEmpty() && WebWorkerBoot.isTimeout(message)) {
				detail = WebWorkerBoot.timeoutDetail(BOOT.lastStage());
			}
			failureReason = WebWorkerBoot.sanitizeDetail(detail);
			System.out.println("[26.3-web] worker did not reach READY"
				+ (failureReason.isEmpty() ? "" : ": " + failureReason) + "; singleplayer is unavailable");
			disableWorker();
		} else if (pageReady && WebWorkerBoot.isFailed(message)) {
			lastRuntimeError = WebWorkerBoot.sanitizeDetail(WebWorkerBoot.failureDetail(message));
			onWorkerError();
		}
	}

	private static void onWorkerError() {
		String detail = lastRuntimeError;
		lastRuntimeError = "";
		if (WebWorkerLifecycle.hasPendingOpen()) {
			failureReason = detail.isEmpty()
				? "The integrated server worker crashed while preparing the world."
				: "The integrated server worker crashed while preparing the world: " + detail;
			disableWorker();
			WebWorkerLifecycle.onWorkerCrashed(failureReason);
			return;
		}
		if (WebWorkerLifecycle.active()) {
			System.out.println("[26.3-web] worker crashed with a world open; cannot recover on the page thread"
				+ (detail.isEmpty() ? "" : " (" + detail + ")"));
			return;
		}
		failureReason = detail.isEmpty()
			? "The integrated server worker crashed. Reload the page to retry."
			: "The integrated server worker crashed (" + detail + "). Reload the page to retry.";
		disableWorker();
	}

	private static void disableWorker() {
		failed = true;
		framePacedDrain = false;
		pageDrainScheduled = false;
		pageContinuationQueued = false;
		INBOUND.wakeOnOffer(null);
		INBOUND.clear();
		BOOT.reset();
		pageReady = false;
		clientTitleSent = false;
		bootInbound = null;
		savesInbound = null;
		lifecycleInbound = null;
		lodInbound = null;
		WorkerChannelRegistry.reset();
		WebSavesIpc.attach(null);
		WebWorkerLifecycle.attach(null);
		WebWorkerLodBridge.attachClient(null);
		if (worker != null) {
			WebWorkerTransport.terminate(worker);
			worker = null;
		}
		System.out.println("[26.3-web] worker unavailable; singleplayer remains worker-only");
		WebWorkerLifecycle.onWorkerFailed(failureReason);
	}

	public static void startWorker() {
		cachedInWorker = 1;
		INBOUND.clear();
		INBOUND.wakeOnOffer(WebServerMain::wake);
		WorkerChannelRegistry.enableServer(new WorkerChannel.Transport() {
			@Override
			public void send(final byte[] packet) {
				WebWorkerTransport.selfSend(WebWorkerTransport.CH_PACKET, packet);
			}

			@Override
			public void send(final byte[] packet, final int offset, final int length) {
				WebWorkerTransport.selfSend(WebWorkerTransport.CH_PACKET, packet, offset, length);
			}

			@Override
			public void sendBatch(final byte[] frame) {
				WebWorkerTransport.selfSend(WebWorkerTransport.CH_PACKET_BATCH, frame);
			}

			@Override
			public void sendBatch(final byte[] frame, final int offset, final int length) {
				WebWorkerTransport.selfSend(WebWorkerTransport.CH_PACKET_BATCH, frame, offset, length);
			}

			@Override
			public void close() {
			}
		});
		WebSavesIpc.attach(message -> WebWorkerTransport.selfSend(WebSavesIpc.CHANNEL, message));
		WebWorkerServer.attach(message -> WebWorkerTransport.selfSend(WebLifecycleMsg.CHANNEL, message));
		WebWorkerLodSampler.attachServer(new WebLifecycleMsg.Pipe() {
			@Override
			public void post(final byte[] message) {
				WebWorkerTransport.selfSend(WebWorkerTransport.CH_LOD, message);
			}

			@Override
			public void post(final byte[] message, final int offset, final int length) {
				WebWorkerTransport.selfSend(WebWorkerTransport.CH_LOD, message, offset, length);
			}
		});
		savesInbound = WebSavesIpc::respond;
		lifecycleInbound = WebWorkerServer::serve;
		lodInbound = WebWorkerLodSampler::receiveOnServer;
		bootInbound = message -> {
			if (WebWorkerBoot.isClientTitle(message)) {
				WebWorkerServer.onClientTitle();
			}
		};
		WebWorkerTransport.selfReceive(INBOUND);
	}

	static void announceWorkerStage(final String stage) {
		WebWorkerTransport.selfSend(WebWorkerBoot.CHANNEL, WebWorkerBoot.stage(stage));
	}

	static void announceWorkerReady() {
		WebWorkerTransport.selfSend(WebWorkerBoot.CHANNEL, WebWorkerBoot.ready());
	}

	static void announceWorkerFailed(final Throwable error) {
		announceWorkerFailed("", error);
	}

	static void announceWorkerFailed(final String stage, final Throwable error) {
		String formatted = formatWorkerThrowable(stage, error);
		System.out.println("[26.3-server] worker boot failed: " + formatted);
		if (error != null) {
			for (Throwable cause = error.getCause(); cause != null && cause != cause.getCause(); cause = cause.getCause()) {
				System.out.println("[26.3-server]   caused by: " + cause);
			}
		}
		WebWorkerTransport.selfSend(WebWorkerBoot.CHANNEL, WebWorkerBoot.failed(formatted));
	}

	static String formatWorkerThrowable(final String stage, final Throwable error) {
		String errText = error == null ? "" : String.valueOf(error);
		if (stage != null && !stage.isEmpty()) {
			String prefix = "initializing storage".equals(stage)
				? "Storage initialization failed"
				: "Worker initialization failed (" + stage + ")";
			return WebWorkerBoot.sanitizeDetail(errText.isEmpty() ? prefix : (prefix + ": " + errText));
		}
		return WebWorkerBoot.sanitizeDetail(errText.isEmpty() ? "Worker initialization failed" : errText);
	}

	private static final long PAGE_DRAIN_BUDGET_NANOS = 4_000_000L;

	static int inboundSize() {
		return INBOUND.size();
	}

	static int drainMessages() {
		return drainMessages(isInWorker() ? 0L : PAGE_DRAIN_BUDGET_NANOS);
	}

	static int probeDrainCount;
	static int probeDrainBytes;

	static int drainMessages(final long budgetNanos) {
		boolean probe = net.minecraft.client.ClientPhaseProbe.enabled && !isInWorker();
		if (probe) {
			probeDrainCount = 0;
			probeDrainBytes = 0;
		}
		if (!isInWorker()) {
			net.minecraft.client.multiplayer.ClientPacketListener.web263ChunkPacketApplied = false;
		}
		if (INBOUND.size() == 0) {
			return 0;
		}
		int drained = drainMessagesWithBudget(isInWorker() ? 0L : budgetNanos);
		if (probe) {
			probeDrainCount = drained;
		}
		return drained;
	}

	private static int drainMessagesWithBudget(final long budgetNanos) {
		if (INBOUND.size() == 0) {
			return 0;
		}
		return INBOUND.drainSlices(ON_MESSAGE_SLICE, budgetNanos, !isInWorker() && chunkPacketYield ? YIELD_AFTER_CHUNK_PACKET : null);
	}

	private static void onMessageSlice(final String channel, final byte[] data, final int offset, final int length) {
		boolean probe = net.minecraft.client.ClientPhaseProbe.enabled && !isInWorker();
		long probeT0 = probe ? System.nanoTime() : 0L;
		if (probe) {
			probeDrainBytes += length;
			net.minecraft.client.ClientPhaseProbe.netMsgStartNanos = probeT0;
		}
		try {
			onMessageSliceBody(channel, data, offset, length);
		} finally {
			if (probe) {
				net.minecraft.client.ClientPhaseProbe.netMsgStartNanos = 0L;
				long probeDt = System.nanoTime() - probeT0;
				if (probeDt >= 2_000_000L) {
					System.out.println("[26.3-web] netMsg " + channel + " len=" + length + " took " + probeDt / 1_000_000L + "ms");
				}
			}
		}
	}

	private static void onMessageSliceBody(final String channel, final byte[] data, final int offset, final int length) {
		if (channel == WebWorkerTransport.CH_PACKET || WebWorkerTransport.CH_PACKET.equals(channel)) {
			WorkerChannelRegistry.deliver(data, offset, length);
			return;
		}
		byte[] exact = data;
		if (offset != 0 || length != data.length) {
			exact = new byte[length];
			System.arraycopy(data, offset, exact, 0, length);
		}
		if (channel == WebWorkerTransport.CH_LOD || WebWorkerTransport.CH_LOD.equals(channel)) {
			if (lodInbound != null) {
				lodInbound.post(exact);
			}
		} else if (channel == WebLifecycleMsg.CHANNEL || WebLifecycleMsg.CHANNEL.equals(channel)) {
			if (lifecycleInbound != null) {
				lifecycleInbound.post(exact);
			}
		} else if (channel == WebSavesIpc.CHANNEL || WebSavesIpc.CHANNEL.equals(channel)) {
			if (savesInbound != null) {
				savesInbound.post(exact);
			}
		} else if (channel == WebWorkerBoot.CHANNEL || WebWorkerBoot.CHANNEL.equals(channel)) {
			if (bootInbound != null) {
				bootInbound.post(exact);
			}
		}
	}

	private static WebLifecycleMsg.Pipe savesInbound;
	private static WebLifecycleMsg.Pipe lifecycleInbound;
	private static WebLifecycleMsg.Pipe bootInbound;
	private static WebLifecycleMsg.Pipe lodInbound;

	@JSFunctor
	private interface TimeoutCallback extends JSObject {
		void run();
	}

	@JSBody(params = {"callback", "millis"}, script = "window.setTimeout(callback, millis);")
	private static native void setTimeout(TimeoutCallback callback, int millis);

	private static void schedulePageDrain() {
		if (!framePacedDrain && !pageDrainScheduled) {
			pageDrainScheduled = true;
			queueMicrotask(PAGE_DRAIN);
		}
	}

	@JSBody(params = {"callback"}, script = "queueMicrotask(callback);")
	private static native void queueMicrotask(TimeoutCallback callback);

	@JSBody(params = {"path"}, script = "return new URL(path, location.href).href;")
	private static native String absoluteUrl(String path);

	@JSBody(script = "return window.__minecraftServerModuleUrl ? window.__minecraftServerModuleUrl : '';")
	private static native String offlineModuleUrl();
}
