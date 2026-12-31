// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import io.netty.channel.local.LocalAddress;
import java.net.SocketAddress;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.LevelLoadTracker;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.progress.ChunkLoadStatusView;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.WorldOptions;

public final class WebWorkerLifecycle {

	public static final String CHANNEL = WebLifecycleMsg.CHANNEL;

	private static WebLifecycleMsg.Pipe pipe;

	private static WebLifecycleMsg.OpenSpec pending;

	private static WebLifecycleMsg.OpenSpec current;

	private static boolean stopping;
	private static String stopFailure;
	private static boolean ramOnlyWorld;

	private static LevelLoadTracker loadTracker;

	private static boolean open;
	private static boolean tabHidden;
	private static boolean clientPaused;

	private static WebLifecycleMsg.HostState lanState = new WebLifecycleMsg.HostState();

	private static int pauseSent = -1;

	private WebWorkerLifecycle() {
	}

	public static void attach(final WebLifecycleMsg.Pipe out) {
		pipe = out;
		workerModsRuntimeSent = false;
		if (tabHidden) {
			sendPause(true);
		}
	}

	private static void post(final byte[] message) {
		if (pipe == null) {
			System.out.println("[26.3-web] no worker channel attached; dropping a lifecycle message");
			return;
		}
		pipe.post(message);
	}

	public static final Minecraft.WorkerWorldHost HOST = new Minecraft.WorkerWorldHost() {
		@Override
		public boolean hosted() {
			return WebWorkerLifecycle.hosted();
		}

		@Override
		public boolean active() {
			return WebWorkerLifecycle.active();
		}

		@Override
		public boolean canPause() {
			return WebWorkerLifecycle.canPause();
		}

		@Override
		public void setPaused(final boolean paused) {
			WebWorkerLifecycle.setPaused(paused);
		}

		@Override
		public void openExisting(final String levelId) {
			requestOpen(loadSpec(levelId));
		}

		@Override
		public void createNew(final String levelId, final LevelSettings settings, final WorldOptions options,
				final String preset) {
			requestOpen(createSpec(levelId, settings, options, preset));
		}

		@Override
		public void requestStop(final Screen afterStop) {
			WebWorkerLifecycle.requestStop();
			WebWorkerLifecycle.afterStop = afterStop;
		}
	};

	public static boolean hosted() {
		return true;
	}

	public static void createNewWorld(final String levelId, final LevelSettings settings, final WorldOptions options,
			final String preset) {
		requestOpen(createSpec(levelId, settings, options, preset));
	}

	private static WebLifecycleMsg.OpenSpec forPlayer(final String levelId) {
		WebLifecycleMsg.OpenSpec spec = new WebLifecycleMsg.OpenSpec();
		spec.levelId = levelId;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft != null) {
			spec.playerName = minecraft.getUser().getName();
			spec.playerId = minecraft.getUser().getProfileId();
			spec.viewDistance = minecraft.options.getEffectiveClientRenderDistance();
			spec.simulationDistance = minecraft.options.simulationDistance().get();
		}
		return spec;
	}

	public static WebLifecycleMsg.OpenSpec loadSpec(final String levelId) {
		WebLifecycleMsg.OpenSpec spec = forPlayer(levelId);
		spec.create = false;
		return spec;
	}

	public static WebLifecycleMsg.OpenSpec createSpec(final String levelId, final LevelSettings settings, final WorldOptions options,
			final String preset) {
		WebLifecycleMsg.OpenSpec spec = forPlayer(levelId);
		spec.create = true;
		spec.levelName = settings.levelName();
		spec.gameType = settings.gameType().getId();
		spec.difficulty = settings.difficultySettings().difficulty().getId();
		spec.hardcore = settings.difficultySettings().hardcore();
		spec.difficultyLocked = settings.difficultySettings().locked();
		spec.allowCommands = settings.allowCommands();
		spec.seed = options.seed();
		spec.generateStructures = options.generateStructures();
		spec.bonusChest = options.generateBonusChest();
		spec.preset = preset == null ? "" : preset;
		net.minecraft.world.level.WorldDataConfiguration dataConfiguration = settings.dataConfiguration();
		spec.enabledPacks.addAll(dataConfiguration.dataPacks().getEnabled());
		spec.disabledPacks.addAll(dataConfiguration.dataPacks().getDisabled());
		for (net.minecraft.resources.Identifier flag
				: net.minecraft.world.flag.FeatureFlags.REGISTRY.toNames(dataConfiguration.enabledFeatures())) {
			spec.features.add(flag.toString());
		}
		return spec;
	}

	/** The data packs chosen in the create world screen: they are gone once that screen is done with the request. */
	private static void collectUserDataPacks(final WebLifecycleMsg.OpenSpec spec) {
		java.nio.file.Path dir = net.minecraft.client.gui.screens.worldselection.CreateWorldScreen.webDataPackDir;
		if (dir != null) {
			String key = dir.toAbsolutePath().normalize().toString();
			org.teavm.runtime.fs.VirtualFile directory = org.teavm.runtime.fs.VirtualFileSystemProvider.getInstance().getFile(key);
			String[] names = directory.isDirectory() ? directory.listFiles() : null;
			if (names != null) {
				long bytes = 0;
				for (String name : names) {
					if (!WebLifecycleMsg.safePackName(name)) {
						continue;
					}
					byte[] data = WebSaves.readFile(key + "/" + name);
					if (data != null) {
						spec.packNames.add(name);
						spec.packData.add(data);
						bytes += data.length;
					}
				}
				if (!spec.packNames.isEmpty()) {
					System.out.println("[26.3-web] sending " + spec.packNames.size() + " data pack(s) to the worker (" + bytes + " bytes): " + spec.packNames);
				}
			}
		}
	}

	private static WebLifecycleMsg.OpenSpec resumedSpec;
	private static WebLifecycleMsg.OpenSpec confirmedSpec;
	private static WebLifecycleMsg.OpenSpec queuedOpen;
	private static WebLifecycleMsg.OpenSpec pendingAfterStop;

	private static boolean hasUserDataPacks() {
		java.nio.file.Path dir = net.minecraft.client.gui.screens.worldselection.CreateWorldScreen.webDataPackDir;
		if (dir == null) {
			return false;
		}
		String key = dir.toAbsolutePath().normalize().toString();
		org.teavm.runtime.fs.VirtualFile directory = org.teavm.runtime.fs.VirtualFileSystemProvider.getInstance().getFile(key);
		String[] names = directory.isDirectory() ? directory.listFiles() : null;
		if (names != null) {
			for (String name : names) {
				if (WebLifecycleMsg.safePackName(name)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Where Java mods start together with the page (WebMods.engineAvailable), a world whose mods are not the ones
	 * that run is opened after a reload that starts with its mods: opening it as things are would lose the blocks
	 * of a mod that is missing, or put a running mod's content into a world that does not list it. Where a reload
	 * would not help, the player is asked whether to open it as things are. True when the world is not opened now.
	 */
	private static boolean engineHoldsWorld(final WebLifecycleMsg.OpenSpec spec) {
		if (spec == confirmedSpec || !net.minecraft.client.web.mods.WebMods.engineAvailable()) {
			return false;
		}
		java.util.Map<String, Boolean> wanted = WorldModProfile.previewClientModsForWorld(spec.levelId);
		if (!net.minecraft.client.web.mods.WebMods.engineWorldDiffers(wanted)) {
			return false;
		}
		String why = null;
		if (spec == resumedSpec) {
			String detail = net.minecraft.client.web.mods.WebMods.engineDetail();
			why = detail.isEmpty() ? "The game was reloaded for this world's mods, and other ones started" : detail;
		} else if ("off".equals(net.minecraft.client.web.mods.WebMods.engineMode())) {
			why = "Mods are switched off by this page's address";
		} else if (spec.create && (!spec.packNames.isEmpty() || hasUserDataPacks())) {
			why = "Starting this world's mods takes a reload, which would lose the data packs you added";
		}
		if (why == null) {
			// Nothing of the player goes into the note; a new world's choice of mods does, should the reload
			// come before it is stored.
			String name = spec.playerName;
			java.util.UUID id = spec.playerId;
			spec.playerName = "";
			spec.playerId = new java.util.UUID(0L, 0L);
			String mods = spec.create ? WorldModProfile.serializeForWorld(spec.levelId) : null;
			spec.worldModsJson = mods == null ? "" : mods;
			String open = java.util.Base64.getEncoder().encodeToString(WebLifecycleMsg.encodeOpen(spec));
			spec.playerName = name;
			spec.playerId = id;
			if (net.minecraft.client.web.mods.WebMods.engineReloadWith(wanted, open)) {
				System.out.println("[26.3-web] reloading to start the mods of " + spec.levelId);
				Minecraft minecraft = Minecraft.getInstance();
				if (minecraft != null) {
					minecraft.setScreenAndShow(new GenericMessageScreen(Component.literal("Reloading to start this world's mods...")));
				}
				return true;
			}
			why = "The reload that starts this world's mods could not be prepared";
		}
		String differing = net.minecraft.client.web.mods.WebMods.engineContentDiffers(wanted);
		if (differing.isEmpty()) {
			// Only mods that leave nothing in a world differ.
			return false;
		}
		System.out.println("[26.3-web] asking before " + spec.levelId + " is opened: " + why + " (" + differing + ")");
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || minecraft.gui == null) {
			return true;
		}
		if (spec.create && spec.packNames.isEmpty()) {
			collectUserDataPacks(spec);
		}
		final Screen back = minecraft.gui.screen();
		minecraft.gui.setScreen(new net.minecraft.client.gui.screens.ConfirmScreen(
			confirmed -> {
				if (!confirmed) {
					spec.packNames.clear();
					spec.packData.clear();
					minecraft.gui.setScreen(back);
					return;
				}
				confirmedSpec = spec;
				try {
					requestOpen(spec);
				} finally {
					confirmedSpec = null;
				}
			},
			Component.literal(spec.create ? "Create this world with the mods that run now?" : "Open this world with the mods that run now?"),
			Component.literal(why + ". Not as this world lists them: " + differing
				+ ". Blocks and items of a mod that is missing can be lost."),
			Component.literal(spec.create ? "Create Anyway" : "Open Anyway"),
			net.minecraft.network.chat.CommonComponents.GUI_CANCEL));
		return true;
	}

	/** After a reload that was made to start a world's mods: goes on to open that world. */
	public static void resumeOpen(final String encoded) {
		WebLifecycleMsg.OpenSpec spec;
		try {
			spec = WebLifecycleMsg.decodeOpen(java.util.Base64.getDecoder().decode(encoded));
		} catch (RuntimeException e) {
			spec = null;
		}
		if (spec == null || !WorldModProfile.isValidWorldFolder(spec.levelId)) {
			System.out.println("[26.3-web] the world to go on with after the reload could not be read");
			return;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft != null) {
			spec.playerName = minecraft.getUser().getName();
			spec.playerId = minecraft.getUser().getProfileId();
			spec.viewDistance = minecraft.options.getEffectiveClientRenderDistance();
			spec.simulationDistance = minecraft.options.simulationDistance().get();
		}
		if (spec.create && spec.worldModsJson != null && !spec.worldModsJson.isEmpty()
				&& !WorldModProfile.loadForWorld(spec.levelId).isModded()) {
			WorldModProfile.saveForWorld(spec.levelId, WorldModProfile.fromJson(spec.worldModsJson));
		}
		spec.worldModsJson = "";
		spec.packNames.clear();
		spec.packData.clear();
		System.out.println("[26.3-web] going on with " + spec.levelId + " after the reload for its mods");
		resumedSpec = spec;
		try {
			requestOpen(spec);
		} finally {
			resumedSpec = null;
		}
	}

	static String formatWorkerUnavailableMessage(final String detail) {
		String clean = WebWorkerBoot.sanitizeDetail(detail);
		if (clean.isEmpty()) {
			return "The integrated server worker failed to start. Check the browser console for details, or reload the page.";
		}
		if (clean.startsWith("The integrated server worker ")) {
			return clean;
		}
		char last = clean.charAt(clean.length() - 1);
		String sep = (last == '.' || last == '!' || last == '?') ? " " : ". ";
		return "The integrated server worker failed to start: " + clean + sep + "Reload the page to retry.";
	}

	private static void showWorkerUnavailable(final String detail) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft != null && minecraft.gui != null) {
			minecraft.gui.setScreen(new AlertScreen(
				() -> minecraft.gui.setScreen(new TitleScreen()),
				Component.literal("Singleplayer Unavailable"),
				Component.literal(formatWorkerUnavailableMessage(detail))
			));
		}
	}

	static void onWorkerReady() {
		WebLifecycleMsg.OpenSpec spec = queuedOpen;
		if (spec == null) {
			return;
		}
		queuedOpen = null;
		System.out.println("[26.3-web] worker is now ready; opening queued world " + spec.levelId);
		requestOpen(spec);
	}

	static void onWorkerFailed(final String detail) {
		WebLifecycleMsg.OpenSpec spec = queuedOpen;
		queuedOpen = null;
		if (spec != null) {
			showWorkerUnavailable(detail);
		}
	}

	static boolean hasPendingOpen() {
		return pending != null && !open && !stopping;
	}

	static void onWorkerCrashed(final String detail) {
		if (hasPendingOpen()) {
			onFatal(detail + " Reload the page to retry.");
		}
	}

	public static void requestOpen(final WebLifecycleMsg.OpenSpec spec) {
		if (net.minecraft.client.web.mods.WebMods.isReloading()) {
			return;
		}
		if (stopping || stopFailure != null) {
			// The creation screen removes its temporary packs as soon as we return.
			if (spec.create && spec.packNames.isEmpty()) {
				collectUserDataPacks(spec);
			}
			pendingAfterStop = spec;
			Minecraft minecraft = Minecraft.getInstance();
			if (minecraft != null) {
				minecraft.setScreenAndShow(new GenericMessageScreen(Component.literal("Finishing saving previous world...")));
			}
			if (!stopping) {
				requestStop();
			}
			return;
		}
		if (WebWorkerNet.hasFailed()) {
			System.out.println("[26.3-web] cannot open a singleplayer world: server worker failed");
			queuedOpen = null;
			showWorkerUnavailable(WebWorkerNet.failureReason());
			return;
		}
		LanServers.endLanModSession(0L);
		resetLanUiDefaults();
		if (engineHoldsWorld(spec)) {
			return;
		}
		if (!WebWorkerNet.pageStarted()) {
			System.out.println("[26.3-web] server worker is still starting; queuing open for " + spec.levelId);
			if (spec.create && spec.packNames.isEmpty()) {
				collectUserDataPacks(spec);
			}
			queuedOpen = spec;
			Minecraft minecraft = Minecraft.getInstance();
			if (minecraft != null) {
				minecraft.setScreenAndShow(new GenericMessageScreen(Component.literal("Waiting for integrated server to finish loading...")));
			}
			return;
		}
		queuedOpen = null;
		WorldModProfile.setActiveWorldProfile(spec.levelId);
		if (spec.create) {
			if (spec.packNames.isEmpty()) {
				collectUserDataPacks(spec);
			}
			net.minecraft.client.web.mods.WebMods.appendDataPacksTo(spec, WorldModProfile.getAllowedDataPackModFiles(spec.levelId));
		} else if (spec.packNames.isEmpty()) {
			net.minecraft.client.web.mods.WebMods.appendDataPacksTo(spec, WorldModProfile.getAllowedDataPackModFiles(spec.levelId));
		}
		String worldMods = WorldModProfile.serializeForWorld(spec.levelId);
		if (worldMods != null && !worldMods.isEmpty()) {
			spec.worldModsJson = worldMods;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft != null) {
			minecraft.disconnectWithProgressScreen();
			loadTracker = new LevelLoadTracker(spec.create ? 500L : 0L);
			minecraft.setScreenAndShow(new LevelLoadingScreen(loadTracker, LevelLoadingScreen.Reason.OTHER));
		}
		pending = spec;
		try {
			pushServerSideModsForWorld(spec.levelId);
			System.out.println("[26.3-web] -> worker: asking the worker to " + (spec.create ? "create " : "open ") + spec.levelId
				+ (spec.packNames.isEmpty() ? "" : " (" + spec.packNames.size() + " data pack(s))"));
			post(WebLifecycleMsg.encodeOpen(spec));
		} catch (Throwable error) {
			onFatal("Could not send the world request to the integrated server. " + error);
			return;
		}
		spec.packData.clear();
		spec.packNames.clear();
	}

	public static void updateDistances(final int viewDistance, final int simulationDistance) {
		if (current == null || stopping
			|| (current.viewDistance == viewDistance && current.simulationDistance == simulationDistance)) {
			return;
		}
		post(WebLifecycleMsg.encodeDistances(viewDistance, simulationDistance));
		current.viewDistance = viewDistance;
		current.simulationDistance = simulationDistance;
	}

	public static void requestStop() {
		if (stopping) {
			return;
		}
		stopFailure = null;
		stopping = true;
		pending = null;
		open = false;
		pauseSent = -1;
		loadTracker = null;
		System.out.println("[26.3-web] ?worker: asking the worker to save and stop");
		if (pipe == null) {
			onFatal("The server worker is unavailable. The world save could not be confirmed.");
			return;
		}
		try {
			// An ordinary quit can retain the world in the worker's filesystem. Reload destroys it.
			post(net.minecraft.client.web.mods.WebMods.isReloading()
				? new byte[]{WebLifecycleMsg.STOP, 1} : WebLifecycleMsg.encodeSimple(WebLifecycleMsg.STOP));
		} catch (Throwable e) {
			onFatal("Could not request a world save. " + e);
		}
	}

	public static boolean active() {
		// Reload may start during an ordinary STOP, or after returning to the menu.
		return pending != null || open || stopping || stopFailure != null
			|| (ramOnlyWorld && net.minecraft.client.web.mods.WebMods.isReloading());
	}

	/** Reload runs on a timer, independent of the GPU frame loop. */
	public static String pollShutdown() {
		WebWorkerNet.drainMessages();
		if (ramOnlyWorld && !stopping && stopFailure == null) {
			return "The world is only in memory. Browser storage is unavailable.";
		}
		return stopFailure;
	}

	public static boolean canPause() {
		return open && !stopping && lanState.state != WebLifecycleMsg.HOST_BOUND;
	}

	private static java.util.Map<net.minecraft.world.level.ChunkPos, String> chunkDebug = java.util.Map.of();

	/** True while this page runs a world in the server worker. */
	public static boolean isLocalWorld() {
		return open && !stopping;
	}

	/** Asks the worker for chunk statuses around a chunk; the answer arrives in {@link #chunkDebugData()}. */
	public static void requestChunkDebug(final int chunkX, final int chunkZ) {
		if (isLocalWorld()) {
			post(WebLifecycleMsg.encodeChunkDebugRequest(chunkX, chunkZ));
		}
	}

	public static java.util.Map<net.minecraft.world.level.ChunkPos, String> chunkDebugData() {
		return chunkDebug;
	}

	public static void setTabHidden(final boolean hidden) {
		tabHidden = hidden;
		sendPause(tabHidden || clientPaused);
	}

	public static void setPaused(final boolean paused) {
		clientPaused = paused;
		if (!open || stopping) {
			pauseSent = -1;
			return;
		}
		sendPause(tabHidden || clientPaused);
	}

	private static void sendPause(final boolean paused) {
		if (pipe == null || stopping) {
			return;
		}
		int next = paused ? 1 : 0;
		if (pauseSent != next) {
			post(WebLifecycleMsg.encodePause(paused));
			pauseSent = next;
		}
	}

	public static String currentWorldName() {
		return current == null || current.levelName == null ? "" : current.levelName;
	}

	public static String currentWorldId() {
		return current == null || current.levelId == null ? "" : current.levelId;
	}

	public static String currentWorldType() {
		if (current == null || current.preset == null) {
			return "remote";
		}
		return current.preset.endsWith(":flat") ? "superflat" : "normal";
	}

	public static int lanGameType = -1;
	public static int lanCommands = -1;
	public static String lanPassword = "";
	public static boolean lanPrivate;
	public static int lanMaxPlayers = 8;
	public static String lanModSyncMode = LanGate.SYNC_REQUIRED;
	public static boolean lanP2pActive;

	public static void resetLanUiDefaults() {
		lanGameType = -1;
		lanCommands = -1;
		lanPassword = "";
		lanPrivate = false;
		lanMaxPlayers = 8;
		lanModSyncMode = LanGate.SYNC_REQUIRED;
		lanP2pActive = false;
		stopP2pHostJs();
	}

	public static LanGate.LanModManifest buildCurrentLanManifest() {
		String worldId = currentWorldId();
		String worldName = currentWorldName();
		WorldModProfile.LanWorldManifest worldManifest = worldId.isEmpty()
			? WorldModProfile.buildActiveLanWorldManifest()
			: WorldModProfile.buildLanWorldManifest(worldId);
		if (worldManifest == null || !worldManifest.modded) {
			return LanGate.LanModManifest.empty(worldName);
		}
		String mode = LanGate.normalizeSyncMode(lanModSyncMode);
		java.util.List<LanGate.LanModItem> items = new java.util.ArrayList<>(worldManifest.mods.size());
		long hostTransferTotal = 0L;
		int hostTransferFiles = 0;
		for (net.minecraft.client.web.mods.WebMods.LanModEntry e : worldManifest.mods) {
			if (e == null || !LanGate.isSafeModFilename(e.filename)) {
				continue;
			}
			boolean serverOnly = e.serverOnly || LanGate.SYNC_SERVER_ONLY.equals(mode);
			boolean clientReq = !serverOnly && e.clientRequired;
			boolean req = clientReq && LanGate.SYNC_REQUIRED.equals(mode);
			String sha512 = e.sha512;
			String sha1 = e.sha1;
			long fileSize = e.fileSize;
			boolean noRemoteSource = (e.downloadUrl == null || e.downloadUrl.isEmpty())
				&& (e.projectId == null || e.projectId.isEmpty())
				&& (e.versionId == null || e.versionId.isEmpty());
			boolean hostTransfer = false;
			if (clientReq && noRemoteSource && hostTransferFiles < LanGate.MAX_HOST_TRANSFER_FILES) {
				byte[] localBytes = net.minecraft.client.web.mods.WebMods.readStoredModBytes(e.filename);
				if (localBytes != null && localBytes.length > 0
						&& localBytes.length <= LanGate.MAX_HOST_TRANSFER_FILE_BYTES
						&& hostTransferTotal + localBytes.length <= LanGate.MAX_HOST_TRANSFER_TOTAL_BYTES) {
					fileSize = localBytes.length;
					if (sha1 == null || sha1.isEmpty()) {
						sha1 = net.minecraft.client.web.mods.ModJarInspector.sha1Hex(localBytes);
					}
					if (sha512 == null || sha512.isEmpty()) {
						sha512 = sha512Hex(localBytes);
					}
					if (!sha512.isEmpty() || !sha1.isEmpty()) {
						hostTransfer = true;
						hostTransferTotal += localBytes.length;
						hostTransferFiles++;
					}
				}
			}
			items.add(new LanGate.LanModItem(
				e.id, e.name, e.version, e.filename, sha512, sha1, fileSize,
				e.projectId, e.versionId, e.downloadUrl, e.environment, req, serverOnly, clientReq, hostTransfer));
		}
		return new LanGate.LanModManifest(
			true, mode, worldName,
			worldManifest.modpackId, worldManifest.modpackSlug, worldManifest.modpackName, worldManifest.modpackVersion,
			items, "", "", 0);
	}

	private static String sha512Hex(final byte[] bytes) {
		try {
			java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-512");
			byte[] digest = md.digest(bytes);
			char[] hex = new char[digest.length * 2];
			final char[] digits = "0123456789abcdef".toCharArray();
			for (int i = 0; i < digest.length; i++) {
				int v = digest[i] & 0xFF;
				hex[i * 2] = digits[v >>> 4];
				hex[i * 2 + 1] = digits[v & 0x0F];
			}
			return new String(hex);
		} catch (Throwable ignored) {
			return "";
		}
	}

	private static void pushHostModBlobsForLan(final LanGate.LanModManifest manifest) {
		java.util.Map<String, byte[]> blobs = new java.util.LinkedHashMap<>();
		if (manifest != null && manifest.modded) {
			long total = 0L;
			for (LanGate.LanModItem item : manifest.mods) {
				if (blobs.size() >= LanGate.MAX_HOST_TRANSFER_FILES) {
					break;
				}
				if (item == null || !item.isHostTransferable()) {
					continue;
				}
				byte[] data = net.minecraft.client.web.mods.WebMods.readStoredModBytes(item.filename);
				if (data == null || data.length == 0 || data.length > LanGate.MAX_HOST_TRANSFER_FILE_BYTES) {
					continue;
				}
				if (total + data.length > LanGate.MAX_HOST_TRANSFER_TOTAL_BYTES) {
					continue;
				}
				total += data.length;
				blobs.put(item.filename, data);
			}
		}
		post(WebLifecycleMsg.encodeHostModBlobs(blobs));
	}

	public static void pushServerSideModsForWorld(final String worldFolder) {
		if (net.minecraft.client.web.mods.WebMods.engineAvailable()) {
			// The worker's engine started with its mods, as the page's did; nothing is loaded into it later.
			post(WebLifecycleMsg.encodeServerMods(new WebLifecycleMsg.ServerModsSpec()));
			return;
		}
		java.util.List<String> files = (worldFolder != null && !worldFolder.isEmpty())
			? WorldModProfile.getActiveServerModFiles(worldFolder)
			: WorldModProfile.getActiveServerModFiles();
		WebLifecycleMsg.ServerModsSpec spec = new WebLifecycleMsg.ServerModsSpec();
		if (files != null && !files.isEmpty()) {
			java.util.Map<String, net.minecraft.client.web.mods.WebMods.InstalledMod> byFile = new java.util.HashMap<>();
			for (net.minecraft.client.web.mods.WebMods.InstalledMod m : net.minecraft.client.web.mods.WebMods.listMods()) {
				if (m != null && m.file != null) {
					byFile.put(m.file, m);
				}
			}
			for (String filename : files) {
				if (!LanGate.isSafeModFilename(filename)) {
					System.out.println("[26.3-web] skipping server mod " + filename + " (rejected by filename safety check)");
					continue;
				}
				byte[] bytes = net.minecraft.client.web.mods.WebMods.readStoredModBytes(filename);
				if (bytes == null || bytes.length == 0 || bytes.length > WebLifecycleMsg.MAX_SERVER_MOD_BYTES) {
					System.out.println("[26.3-web] skipping server mod " + filename
						+ (bytes == null || bytes.length == 0 ? " (missing bytes)" : " (" + bytes.length + " B exceeds limit)"));
					continue;
				}
				net.minecraft.client.web.mods.WebMods.InstalledMod m = byFile.get(filename);
				String modId = m != null && m.info != null ? m.info.id : "";
				String env = m != null && m.info != null ? m.info.environment : "*";
				spec.mods.add(new WebLifecycleMsg.ServerModBlob(filename, modId, env, bytes));
			}
			if (spec.mods.size() > 1) {
				java.util.List<net.minecraft.client.web.mods.ModJarInspector.ModInfo> infos =
					new java.util.ArrayList<>(spec.mods.size());
				for (WebLifecycleMsg.ServerModBlob b : spec.mods) {
					net.minecraft.client.web.mods.WebMods.InstalledMod m = byFile.get(b.filename);
					infos.add(m != null ? m.info : null);
				}
				java.util.List<Integer> order = net.minecraft.client.web.mods.ModJarInspector.topoSortIndices(infos);
				java.util.List<WebLifecycleMsg.ServerModBlob> sorted = new java.util.ArrayList<>(spec.mods.size());
				for (int idx : order) {
					if (idx >= 0 && idx < spec.mods.size()) {
						sorted.add(spec.mods.get(idx));
					}
				}
				if (sorted.size() == spec.mods.size()) {
					spec.mods.clear();
					spec.mods.addAll(sorted);
				}
			}
		}
		if (!spec.mods.isEmpty() && !workerModsRuntimeSent && !isWorkerHttpImportScriptsJs()) {
			spec.translatorSource = readOfflineScriptSourceJs("translator");
			spec.bridgeSource = readOfflineScriptSourceJs("bridge");
			if (!spec.translatorSource.isEmpty() && !spec.bridgeSource.isEmpty()) {
				workerModsRuntimeSent = true;
			}
		}
		post(WebLifecycleMsg.encodeServerMods(spec));
	}

	private static boolean workerModsRuntimeSent;

	@org.teavm.jso.JSBody(script = ""
		+ "try {"
		+ "  if (typeof window === 'undefined' || !window.location) { return false; }"
		+ "  if (window.__minecraftServerRuntimeSource || window.__minecraftOffline || window.__minecraftOfflineMode"
		+ "      || window.__minecraftServerModuleUrl === 'embedded:'"
		+ "      || typeof window.__minecraftReadJvmModSources === 'function') { return false; }"
		+ "  return /^https?:$/i.test(String(window.location.protocol || ''));"
		+ "} catch (e) { return false; }")
	private static native boolean isWorkerHttpImportScriptsJs();

	public static void requestLanSettings() {
		if (open) {
			post(WebLifecycleMsg.encodeHostSettings(lanGameType, lanCommands, LanGate.hash(lanPassword), lanMaxPlayers));
		}
	}

	public static void requestHostSelfGameMode(final int gameType) {
		if (open && gameType >= 0 && gameType <= 3) {
			post(WebLifecycleMsg.encodeHostSelfGameMode(gameType));
		}
	}

	public static void requestLanModManifestUpdate() {
		if (!open) {
			return;
		}
		LanGate.LanModManifest manifest = buildCurrentLanManifest();
		String reqHash = manifest.enforcesClientMods() ? manifest.sha256Prefix : "";
		pushHostModBlobsForLan(manifest);
		post(WebLifecycleMsg.encodeHostModManifest(manifest.canonicalJson, reqHash, manifest.summaryLabel()));
	}

	private static WebLifecycleMsg.HostSpec buildHostSpec(final String socketUrl, final boolean p2p) {
		WebLifecycleMsg.HostSpec spec = new WebLifecycleMsg.HostSpec();
		spec.socketUrl = p2p ? "" : (socketUrl == null ? "" : socketUrl);
		spec.port = 0;
		spec.announce = !p2p && !lanPrivate;
		spec.gameType = lanGameType < 0 ? 0 : lanGameType;
		spec.commands = lanCommands < 0 ? 0 : lanCommands;
		spec.passwordHash = LanGate.hash(lanPassword);
		spec.maxPlayers = lanMaxPlayers;
		spec.icon = WebProfile.faceIcon();
		LanGate.LanModManifest manifest = buildCurrentLanManifest();
		spec.modManifestJson = manifest.canonicalJson;
		spec.requiredModHash = manifest.enforcesClientMods() ? manifest.sha256Prefix : "";
		spec.requiredModsSummary = manifest.summaryLabel();
		spec.p2pMode = p2p;
		return spec;
	}

	public static void requestLanOpen(final String socketUrl) {
		if (!open) {
			setLanError("no local world is open");
			return;
		}
		stopP2pHostJs();
		lanP2pActive = false;
		pushServerSideModsForWorld(currentWorldId());
		LanGate.LanModManifest manifest = buildCurrentLanManifest();
		pushHostModBlobsForLan(manifest);
		WebLifecycleMsg.HostSpec spec = buildHostSpec(socketUrl, false);
		lanState = hostState(WebLifecycleMsg.HOST_OPENING, "", -1, "");
		post(WebLifecycleMsg.encodeHostOpen(spec));
	}

	public static void requestLanP2pOpen() {
		if (!open) {
			setLanError("no local world is open");
			return;
		}
		if (!isP2pSupportedJs()) {
			setLanError("WebRTC P2P is unavailable in this browser");
			return;
		}
		lanP2pActive = true;
		startP2pHostJs(frame -> {
			if (open && lanP2pActive && frame != null) {
				post(WebLifecycleMsg.encodeP2pFrame(frame.copyToJavaArray()));
			}
		});
		pushServerSideModsForWorld(currentWorldId());
		LanGate.LanModManifest manifest = buildCurrentLanManifest();
		pushHostModBlobsForLan(manifest);
		WebLifecycleMsg.HostSpec spec = buildHostSpec("", true);
		lanState = hostState(WebLifecycleMsg.HOST_OPENING, "p2p", LanServers.P2P_PORT, "");
		post(WebLifecycleMsg.encodeHostOpen(spec));
	}

	public static void requestLanClose() {
		lanP2pActive = false;
		stopP2pHostJs();
		post(WebLifecycleMsg.encodeSimple(WebLifecycleMsg.HOST_CLOSE));
	}

	@org.teavm.jso.JSFunctor
	private interface P2pFrameHandler extends org.teavm.jso.JSObject {
		void onFrame(org.teavm.jso.typedarrays.Int8Array frame);
	}

	@org.teavm.jso.JSBody(script = "return !!(globalThis.__minecraftP2pLan && globalThis.__minecraftP2pLan.isSupported());")
	public static native boolean isP2pSupportedJs();

	@org.teavm.jso.JSBody(params = { "cb" }, script = "if (globalThis.__minecraftP2pLan) { globalThis.__minecraftP2pLan.startHost(cb); }")
	private static native void startP2pHostJs(P2pFrameHandler cb);

	@org.teavm.jso.JSBody(script = "if (globalThis.__minecraftP2pLan) { globalThis.__minecraftP2pLan.stopHost(); }")
	private static native void stopP2pHostJs();

	@org.teavm.jso.JSBody(params = { "frame" }, script = "if (globalThis.__minecraftP2pLan) { globalThis.__minecraftP2pLan.sendHostWispFrame(frame); }")
	private static native void sendP2pHostFrameJs(org.teavm.jso.typedarrays.Int8Array frame);

	@org.teavm.jso.JSBody(params = { "kind" }, script = ""
		+ "try {"
		+ "  if (typeof globalThis.__minecraftReadJvmModSources === 'function') {"
		+ "    var src = globalThis.__minecraftReadJvmModSources();"
		+ "    return (src && typeof src[kind] === 'string') ? src[kind] : '';"
		+ "  }"
		+ "} catch (e) {}"
		+ "return '';")
	private static native String readOfflineScriptSourceJs(String kind);

	public static byte lanStatus() {
		return lanState.state;
	}

	public static String lanAddress() {
		return lanState.address;
	}

	public static int lanPort() {
		return lanState.port;
	}

	public static String lanMessage() {
		return lanState.message;
	}

	private static WebLifecycleMsg.HostState hostState(final byte state, final String address,
			final int port, final String message) {
		WebLifecycleMsg.HostState value = new WebLifecycleMsg.HostState();
		value.state = state;
		value.address = address == null ? "" : address;
		value.port = port;
		value.message = message == null ? "" : message;
		return value;
	}

	private static void setLanError(final String message) {
		lanState = hostState(WebLifecycleMsg.HOST_ERROR, "", -1, message);
	}

	private static void onReady() {
		if (stopping || stopFailure != null) {
			return;
		}
		WebLifecycleMsg.OpenSpec spec = pending;
		pending = null;
		open = spec != null;
		current = spec;
		pauseSent = -1;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || spec == null) {
			return;
		}
		System.out.println("[26.3-web] ?worker: worker reports ready; connecting");
		SocketAddress address = new LocalAddress("worker:server");
		minecraft.connectToWorkerServer(address, spec.create);
		if (tabHidden || clientPaused) {
			sendPause(tabHidden || clientPaused);
		}
	}

	private static Screen afterStop;

	private static void onStopped(boolean ramOnly) {
		if (!stopping) {
			return;
		}
		ramOnlyWorld = ramOnly;
		stopFailure = null;
		stopping = false;
		pending = null;
		open = false;
		current = null;
		loadTracker = null;
		lanState = new WebLifecycleMsg.HostState();
		resetLanUiDefaults();
		WorldModProfile.clearActiveWorldProfile();
		pauseSent = -1;
		clientPaused = false;
		sendPause(tabHidden);
		System.out.println("[26.3-web] worker stopped; world kept " + (ramOnly ? "in memory" : "in browser storage"));
		Screen destination = afterStop;
		afterStop = null;
		WebLifecycleMsg.OpenSpec next = pendingAfterStop;
		pendingAfterStop = null;
		if (net.minecraft.client.web.mods.WebMods.isReloading()) {
			return;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (destination != null && minecraft != null && minecraft.gui.screen() instanceof GenericMessageScreen) {
			minecraft.setScreenAndShow(destination);
		}
		if (next != null) {
			requestOpen(next);
		}
	}

	private static void onFatal(final String message) {
		workerModsRuntimeSent = false;
		if (stopping || open) {
			stopFailure = message == null ? "The server could not confirm the save." : message;
		}
		afterStop = null;
		pendingAfterStop = null;
		pending = null;
		current = null;
		stopping = false;
		open = false;
		loadTracker = null;
		lanState = new WebLifecycleMsg.HostState();
		resetLanUiDefaults();
		WorldModProfile.clearActiveWorldProfile();
		pauseSent = -1;
		clientPaused = false;
		org.slf4j.LoggerFactory.getLogger("26.3-web").error("worker server failed: " + message);
		if (net.minecraft.client.web.mods.WebMods.isReloading()) {
			return;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft != null) {
			minecraft.gui.setScreen(new AlertScreen(
				() -> minecraft.gui.setScreen(new TitleScreen()),
				Component.translatableWithFallback("selectWorld.futureworld.error.title", "An error occurred!"),
				Component.literal(message)
			));
		}
	}

	private static void onProgress(final WebLifecycleMsg.ProgressSnapshot snapshot) {
		LevelLoadTracker tracker = loadTracker;
		if (tracker == null || snapshot == null) {
			return;
		}
		ChunkLoadStatusView statusView = tracker.statusView();
		RemoteChunkStatusView remote;
		if (statusView instanceof RemoteChunkStatusView existing && existing.radius() == snapshot.radius) {
			remote = existing;
		} else {
			remote = new RemoteChunkStatusView(snapshot.radius);
			tracker.setServerChunkStatusView(remote);
		}
		remote.update(snapshot.statuses);
		LevelLoadListener.Stage[] stages = LevelLoadListener.Stage.values();
		LevelLoadListener.Stage stage = stages[snapshot.stage];
		switch (snapshot.event) {
			case WebLifecycleMsg.PROGRESS_START:
				tracker.start(stage, snapshot.totalChunks);
				break;
			case WebLifecycleMsg.PROGRESS_UPDATE:
				tracker.update(stage, snapshot.currentChunks, snapshot.totalChunks);
				break;
			case WebLifecycleMsg.PROGRESS_FINISH:
				tracker.finish(stage);
				break;
			default:
				break;
		}
	}

	private static final class RemoteChunkStatusView implements ChunkLoadStatusView {
		private static final java.util.List<ChunkStatus> STATUSES = ChunkStatus.getStatusList();
		private final int radius;
		private byte[] statuses;

		RemoteChunkStatusView(final int radius) {
			this.radius = radius;
			int diameter = radius * 2 + 1;
			this.statuses = new byte[diameter * diameter];
			java.util.Arrays.fill(this.statuses, (byte)-1);
		}

		void update(final byte[] statuses) {
			this.statuses = statuses.clone();
		}

		@Override
		public void moveTo(final ResourceKey<Level> dimension, final ChunkPos centerChunk) {
		}

		@Override
		public ChunkStatus get(final int x, final int z) {
			int diameter = this.radius * 2 + 1;
			int index = this.statuses[z * diameter + x];
			return index < 0 ? null : STATUSES.get(index);
		}

		@Override
		public int radius() {
			return this.radius;
		}
	}

	private static WebLifecycleMsg.Stats serverStats;

	static {
		net.minecraft.client.gui.components.debug.DebugEntrySystemSpecs.serverLines = WebWorkerLifecycle::serverDebugLines;
		net.minecraft.client.renderer.debug.ChunkDebugRenderer.web263RemoteWorld = WebWorkerLifecycle::isLocalWorld;
		net.minecraft.client.renderer.debug.ChunkDebugRenderer.web263Request = WebWorkerLifecycle::requestChunkDebug;
		net.minecraft.client.renderer.debug.ChunkDebugRenderer.web263Response = WebWorkerLifecycle::chunkDebugData;
	}
	private static long serverStatsAtMillis;

	/** F3 lines for the worker-hosted server; empty when no local world is running. */
	public static java.util.List<String> serverDebugLines() {
		WebLifecycleMsg.Stats s = serverStats;
		if (s == null || !open || System.currentTimeMillis() - serverStatsAtMillis > 5000L) {
			return java.util.List.of();
		}
		String tps = s.tps < 0.0F ? "--" : String.format(java.util.Locale.ROOT, "%.1f", s.tps);
		java.util.List<String> lines = new java.util.ArrayList<>();
		lines.add(String.format(java.util.Locale.ROOT, "Server: %s TPS, %.1f ms/tick (worst %.0f ms)", tps, s.msPerTick, s.worstMsPerTick));
		for (String line : s.details.split("\n")) {
			if (!line.isEmpty()) {
				lines.add(line);
			}
		}
		return lines;
	}

	public static void receive(final byte[] message) {
		switch (WebLifecycleMsg.opOf(message)) {
			case WebLifecycleMsg.READY:
				onReady();
				break;
			case WebLifecycleMsg.STOPPED:
				onStopped(message.length > 1 && message[1] != 0);
				break;
			case WebLifecycleMsg.FATAL:
				onFatal(WebLifecycleMsg.decodeFatal(message));
				break;
			case WebLifecycleMsg.PROGRESS:
				onProgress(WebLifecycleMsg.decodeProgress(message));
				break;
			case WebLifecycleMsg.CHUNK_DEBUG: {
				java.util.Map<net.minecraft.world.level.ChunkPos, String> values = WebLifecycleMsg.decodeChunkDebug(message);
				if (values != null) {
					chunkDebug = values;
				}
				break;
			}
			case WebLifecycleMsg.STATS: {
				WebLifecycleMsg.Stats stats = WebLifecycleMsg.decodeStats(message);
				if (stats != null) {
					serverStats = stats;
					serverStatsAtMillis = System.currentTimeMillis();
				}
				break;
			}
			case WebLifecycleMsg.HOST_STATE: {
				WebLifecycleMsg.HostState state = WebLifecycleMsg.decodeHostState(message);
				if (state != null) {
					lanState = state;
					if (state.state == WebLifecycleMsg.HOST_IDLE || state.state == WebLifecycleMsg.HOST_ERROR) {
						lanP2pActive = false;
						stopP2pHostJs();
					}
				}
				break;
			}
			case WebLifecycleMsg.P2P_FRAME: {
				byte[] wispFrame = WebLifecycleMsg.decodeP2pFrame(message);
				if (wispFrame != null && lanP2pActive) {
					sendP2pHostFrameJs(org.teavm.jso.typedarrays.Int8Array.copyFromJavaArray(wispFrame));
				}
				break;
			}
			default:
				break;
		}
	}
}
