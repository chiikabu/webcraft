// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.authlib.GameProfile;
import com.mojang.serialization.Dynamic;
import java.io.File;
import java.net.Proxy;
import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.SystemReport;
import net.minecraft.commands.Commands;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.Services;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.server.level.progress.LoggingLevelLoadListener;
import net.minecraft.server.level.progress.ChunkLoadStatusView;
import net.minecraft.server.notifications.NotificationManager;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.debugchart.SampleLogger;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PlayerDataStorage;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.core.HolderLookup;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;

public final class WebWorkerServer extends MinecraftServer {

	private static WebWorkerServer current;
	private static boolean pauseBeforeOpen;
	private static boolean backgroundSuspended;
	private static boolean clientTitleKnown;
	private static boolean fallbackPrewarmWanted;
	private static boolean resumePrewarmOnVisible;

	private final SampleLogger sampleLogger = new net.minecraft.util.debugchart.RemoteSampleLogger(
		4, this.debugSubscribers(), net.minecraft.util.debugchart.RemoteDebugSampleType.TICK_TIME);
	private int viewDistance;
	private int simulationDistance;
	private int previousSimulationDistance;
	private boolean published;
	private boolean pauseRequested;
	private boolean paused;
	private boolean worldInitialAllowCommands;
	private GameType gameTypeForOtherPlayers;
	private Boolean commandsAllowedForOtherPlayers;
	private boolean lanForceGameMode = true;

	void applyOtherPlayerSettings(final int gameType, final int commands) {
		GameType type = gameType < 0 ? null : GameType.byId(gameType);
		if (type != null) {
			this.gameTypeForOtherPlayers = type;
			if (!this.isHardcore()) {
				this.setDefaultGameType(type);
			}
			for (net.minecraft.server.level.ServerPlayer player : this.getPlayerList().getPlayers()) {
				if (!this.isSingleplayerOwner(player.nameAndId())) {
					player.setGameMode(type);
				}
			}
		}
		if (commands >= 0) {
			boolean allow = commands != 0;
			this.commandsAllowedForOtherPlayers = allow;
			if (allow) {
				this.getWorldData().setAllowCommands(true);
			} else {
				this.getWorldData().setAllowCommands(this.worldInitialAllowCommands);
			}
			for (net.minecraft.server.level.ServerPlayer player : this.getPlayerList().getPlayers()) {
				this.getPlayerList().sendPlayerPermissionLevel(player);
			}
		}
	}

	void applyHostSelfGameMode(final int gameType) {
		if (gameType < 0 || gameType > 3 || this.isHardcore()) {
			return;
		}
		GameType type = GameType.byId(gameType);
		if (type == null) {
			return;
		}
		for (net.minecraft.server.level.ServerPlayer player : this.getPlayerList().getPlayers()) {
			if (this.isSingleplayerOwner(player.nameAndId())) {
				player.setGameMode(type);
				break;
			}
		}
	}

	@Override
	public GameType getForcedGameType() {
		return this.published && this.lanForceGameMode && !this.isHardcore() && this.gameTypeForOtherPlayers != null
			? this.gameTypeForOtherPlayers : null;
	}

	@Override
	public boolean forceGameMode() {
		return this.published && this.lanForceGameMode && !this.isHardcore() && this.gameTypeForOtherPlayers != null;
	}
	private static JsWispHost lanHost;

	private WebWorkerServer(
		final Thread serverThread,
		final LevelStorageSource.LevelStorageAccess storage,
		final PackRepository packRepository,
		final WorldStem worldStem,
		final Services services,
		final LevelLoadListener loadListener,
		final GameProfile host,
		final int viewDistance,
		final int simulationDistance
	) {
		super(
			serverThread,
			storage,
			packRepository,
			worldStem,
			Optional.empty(),
			Proxy.NO_PROXY,
			DataFixers.getDataFixer(),
			services,
			loadListener,
			false,
			new NotificationManager()
		);
		this.viewDistance = viewDistance;
		this.simulationDistance = simulationDistance;
		this.setSingleplayerProfile(host);
		this.setDemo(false);
		this.setPlayerList(new WorkerPlayerList(this, this.registries(), this.playerDataStorage));
	}

	public static MinecraftServer current() {
		return current;
	}

	@org.teavm.jso.JSFunctor
	private interface ServerTuneFn extends org.teavm.jso.JSObject {
		double set(String name, double value);
	}

	@org.teavm.jso.JSFunctor
	private interface ServerStatsFn extends org.teavm.jso.JSObject {
		String stats();
	}

	// Benchmark hooks of the server worker, called from DevTools on the worker's own console:
	// self.__minecraftServerTune(name, value) flips a candidate switch without a restart,
	// self.__minecraftServerStats() reports the chunk pipeline (cumulative chunks sent, chunks
	// waiting to be sent to players, player tickets in execution, synchronous chunk waits).
	static void installBenchHooks() {
		registerBenchHooks((ServerTuneFn) WebWorkerServer::tune, (ServerStatsFn) WebWorkerServer::benchStats,
			(ServerHashFn) WebWorkerServer::chunkHashes);
	}

	@org.teavm.jso.JSFunctor
	private interface ServerHashFn extends org.teavm.jso.JSObject {
		String hash(int radius);
	}

	// self.__minecraftServerHash(r): one hash of the block states of every full chunk within r chunks of
	// the first player (null where a chunk is not full), so two runs can be compared chunk by chunk.
	@org.teavm.jso.JSBody(params = {"tune", "stats", "hash"}, script = "self.__minecraftServerTune = function(n, v) { return tune(n, +v); };"
		+ "self.__minecraftServerStats = function() { return JSON.parse(stats()); };"
		+ "self.__minecraftServerHash = function(r) { return JSON.parse(hash(r | 0)); };")
	private static native void registerBenchHooks(ServerTuneFn tune, ServerStatsFn stats, ServerHashFn hash);

	private static String chunkHashes(final int radius) {
		MinecraftServer server = current;
		if (server == null || server.getPlayerList().getPlayers().isEmpty()) {
			return "null";
		}
		net.minecraft.server.level.ServerPlayer player = server.getPlayerList().getPlayers().get(0);
		net.minecraft.server.level.ServerChunkCache chunks = player.level().getChunkSource();
		ChunkPos at = player.chunkPosition();
		int r = Math.max(0, Math.min(12, radius));
		StringBuilder out = new StringBuilder(32 + (2 * r + 1) * (2 * r + 1) * 12);
		out.append("{\"x\":").append(at.x()).append(",\"z\":").append(at.z()).append(",\"r\":").append(r).append(",\"h\":[");
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				if (dx != -r || dz != -r) {
					out.append(',');
				}
				net.minecraft.world.level.chunk.LevelChunk chunk = chunks.getChunkNow(at.x() + dx, at.z() + dz);
				if (chunk == null) {
					out.append("null");
					continue;
				}
				long h = 0xcbf29ce484222325L;
				for (net.minecraft.world.level.chunk.LevelChunkSection section : chunk.getSections()) {
					if (section.hasOnlyAir()) {
						h = (h ^ 0xffffL) * 0x100000001b3L;
						continue;
					}
					for (int y = 0; y < 16; y++) {
						for (int z = 0; z < 16; z++) {
							for (int x = 0; x < 16; x++) {
								h = (h ^ net.minecraft.world.level.block.Block.getId(section.getBlockState(x, y, z))) * 0x100000001b3L;
							}
						}
					}
				}
				out.append((int)(h ^ (h >>> 32)));
			}
		}
		return out.append("]}").toString();
	}

	private static double tune(final String name, final double value) {
		switch (name) {
			case "ticketSlots":
				net.minecraft.server.Web263Lan.localTicketSlots = Math.max(0, Math.min(64, (int)value));
				return net.minecraft.server.Web263Lan.localTicketSlots;
			case "tickHold":
				WebServerPump.tickHold = value != 0;
				return value != 0 ? 1 : 0;
			case "releaseOnSend":
				net.minecraft.server.Web263Lan.localReleaseOnSend = value != 0;
				return value != 0 ? 1 : 0;
			case "eagerSaveDelayMs":
				net.minecraft.server.Web263ServerLoad.eagerSaveDelayMs = Math.max(0, Math.min(60_000, (int)value));
				return net.minecraft.server.Web263ServerLoad.eagerSaveDelayMs;
			default:
				return Double.NaN;
		}
	}

	private static String benchStats() {
		MinecraftServer server = current;
		int pending = 0;
		int players = 0;
		if (server != null) {
			for (net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
				if (player.connection != null) {
					pending += player.connection.chunkSender.web263PendingCount();
					players++;
				}
			}
		}
		return "{\"sent\":" + net.minecraft.server.Web263ServerTickProbe.totalSent
			+ ",\"pending\":" + pending
			+ ",\"players\":" + players
			+ ",\"inExecution\":" + net.minecraft.server.Web263Lan.ticketsInExecution
			+ ",\"ticks\":" + (server == null ? 0 : server.getTickCount())
			+ ",\"chunkWaits\":" + net.minecraft.server.Web263Lan.chunkWaits
			+ ",\"chunkWaitMs\":" + net.minecraft.server.Web263Lan.chunkWaitNanos / 1_000_000L
			+ ",\"ticketSlots\":" + net.minecraft.server.Web263Lan.localTicketSlots
			+ ",\"tickHold\":" + WebServerPump.tickHold
			+ ",\"holds\":" + WebServerPump.holds
			+ ",\"holdMs\":" + WebServerPump.holdNanos / 1_000_000L
			+ ",\"releaseOnSend\":" + net.minecraft.server.Web263Lan.localReleaseOnSend
			+ ",\"eagerSaveDelayMs\":" + net.minecraft.server.Web263ServerLoad.eagerSaveDelayMs
			+ ",\"saves\":" + net.minecraft.server.Web263ServerLoad.savesTotal
			+ ",\"savesEager\":" + net.minecraft.server.Web263ServerLoad.savesEager
			+ ",\"savesUnload\":" + net.minecraft.server.Web263ServerLoad.savesUnload
			+ ",\"busyMs\":" + WebServerMain.busyNanos / 1_000_000L
			+ ",\"gen\":\"" + WebGenLane.stats() + "\"}";
	}

	private static final class PendingOpen {
		final int generation;
		final WebLifecycleMsg.OpenSpec spec;
		final LevelStorageSource.LevelStorageAccess access;
		final PackRepository packRepository;
		final WorldStem stem;

		PendingOpen(
			final int generation,
			final WebLifecycleMsg.OpenSpec spec,
			final LevelStorageSource.LevelStorageAccess access,
			final PackRepository packRepository,
			final WorldStem stem
		) {
			this.generation = generation;
			this.spec = spec;
			this.access = access;
			this.packRepository = packRepository;
			this.stem = stem;
		}
	}

	private static PendingOpen pendingOpen;
	private static int openGeneration;

	@org.teavm.jso.JSFunctor
	private interface YieldCallback extends org.teavm.jso.JSObject {
		void run();
	}

	private static final YieldCallback COMPLETE_PENDING_OPEN = WebWorkerServer::completePendingOpen;

	// Engine mods start with the worker. WebWorkerLifecycle sends an empty
	// server mod list in this mode, so the legacy tick dispatcher stays off.
	// Bind once per server. A vanilla server has no callback or JS tick cost.
	@org.teavm.jso.JSBody(script = "var site = typeof self !== 'undefined' && self.__minecraftEngineSite;"
		+ "var rt = site && site.engine && site.engine.runtime;"
		+ "return rt && typeof rt.__stepEngineThreads === 'function' ? rt.__stepEngineThreads : null;")
	private static native org.teavm.jso.JSObject jsEngineThreadStep();

	// TeaVM converts a JSFunctor return through functionAsObject before Java
	// can check for null. Keep the optional reference raw until it is present.
	@org.teavm.jso.JSBody(params = {"step"}, script = "step();")
	private static native void runEngineThreadStep(org.teavm.jso.JSObject step);

	private final org.teavm.jso.JSObject engineThreadStep = jsEngineThreadStep();

	@org.teavm.jso.JSBody(params = {"cb"}, script = "self.setTimeout(function() { cb(); }, 0);")
	private static native void yieldOnce(YieldCallback cb);

	private static java.util.Set<String> enginePackNames;

	/**
	 * True for the data pack the page extracted from a mod that this worker's mod loader runs together with a
	 * mod that hands every mod's data to the game (the resource loader of Fabric API; for the pack of shared
	 * tags, its convention tags). The real files are loaded then, as on an install of Fabric, and the extracted
	 * copy, which is trimmed for mods that do not run, would lie on top of them. {@code ?modpacks=0} keeps it.
	 */
	private static boolean engineServesPack(final String packName) {
		if (WebWorkerTransport.queryInt("modpacks", 1) == 0) {
			return false;
		}
		if (enginePackNames == null) {
			java.util.Set<String> names = new java.util.HashSet<>();
			String raw = jsEngineRunsWithPacks();
			if (raw != null && !raw.isEmpty()) {
				for (String file : raw.split("\n")) {
					if (file.equals("?tags")) {
						names.add(net.minecraft.client.web.mods.WebModConventionalTags.PACK_FILE_NAME);
					} else if (!file.isEmpty()) {
						names.add(net.minecraft.client.web.mods.ModJarInspector.dataPackFileNameFor(file));
					}
				}
			}
			enginePackNames = names;
		}
		return enginePackNames.contains(packName);
	}

	// The files of the mods that run here, when a mod is among them that loads their data: one name a line, and
	// "?tags" (no file can be called that) when the convention tags of Fabric API are there too.
	@org.teavm.jso.JSBody(script = "var s = typeof self !== 'undefined' ? self.__minecraftEngineSite : null;"
		+ "if (!s || s.mode !== 'engine' || s.packs !== true || !s.runs) { return ''; }"
		+ "var out = [];"
		+ "for (var k in s.runs) { if (Object.prototype.hasOwnProperty.call(s.runs, k) && s.runs[k] === true) { out.push(k); } }"
		+ "if (s.tags === true) { out.push('?tags'); }"
		+ "return out.join('\\n');")
	private static native String jsEngineRunsWithPacks();

	private static int dataPackMajor() {
		try {
			net.minecraft.server.packs.metadata.pack.PackFormat format =
				net.minecraft.SharedConstants.getCurrentVersion().packVersion(net.minecraft.server.packs.PackType.SERVER_DATA);
			return format != null ? format.major() : 121;
		} catch (Throwable e) {
			return 121;
		}
	}

	// Dispatch points for server launcher injections. The worker has no CLI
	// or dedicated-server Main stack. The mod engine weaves these methods
	// before linking. The plain engine needs no launcher callbacks.
	private static void beforeWorldStorage() {
	}

	private static LevelStorageSource.LevelStorageAccess worldAccess(final LevelStorageSource.LevelStorageAccess access) {
		return access;
	}

	private static Exception packLoadFailure(final Exception failure) {
		return failure;
	}

	private static PendingOpen prepareOpen(final WebLifecycleMsg.OpenSpec spec) throws Exception {
		if (current != null || pendingOpen != null) {
			throw new IllegalStateException("a world is already open in this worker");
		}
		if (spec.create && WebSaves.readFile(WebSaves.SAVES + "/" + spec.levelId + "/level.dat") != null) {
			// The page picks the folder from its copy of the list of worlds. A new world never starts inside a saved one.
			WebServerMain.pushWorldList();
			throw new IllegalStateException("A world is already saved in the folder \"" + spec.levelId
				+ "\". Nothing was changed: please create the world again");
		}
		final Path savesPath = Path.of(WebSaves.SAVES);
		beforeWorldStorage();
		LevelStorageSource levelSource = LevelStorageSource.createDefault(savesPath);
		final LevelStorageSource.LevelStorageAccess opened = levelSource.createAccess(spec.levelId);
		final LevelStorageSource.LevelStorageAccess access;
		try {
			access = java.util.Objects.requireNonNull(worldAccess(opened), "Missing world storage");
		} catch (Throwable failure) {
			opened.safeClose();
			throw failure;
		}
		if (!spec.packNames.isEmpty()) {
			try {
				String dir = access.getLevelPath(net.minecraft.world.level.storage.LevelResource.DATAPACK_DIR)
					.toAbsolutePath().normalize().toString();
				WebSaves.mkdirs(dir);
				int left = 0;
				for (int i = 0; i < spec.packNames.size(); i++) {
					String name = spec.packNames.get(i);
					byte[] data = spec.packData.get(i);
					if (engineServesPack(name)) {
						// The mod loader hands this mod's own data to the world here: the copy the page extracted stays out.
						byte[] none = net.minecraft.client.web.mods.ModJarInspector.buildPlaceholderPackZip(null, true, dataPackMajor());
						if (none != null) {
							data = none;
							left++;
						}
					}
					WebSaves.writeFile(dir + "/" + name, data);
				}
				System.out.println("[26.3-server] stored " + spec.packNames.size() + " data pack(s) in " + dir
					+ (left > 0 ? ", " + left + " left empty for mods that bring their own data" : ""));
				spec.packData.clear();
				spec.packNames.clear();
			} catch (Exception e) {
				access.safeClose();
				throw e;
			}
		}
		preparePendingServerMods();
		PackRepository packRepository = ServerPacksSource.createPackRepository(access);
		WorldStem stem;
		try {
			stem = spec.create ? createStem(access, spec, packRepository) : openStem(access, spec, packRepository);
		} catch (Exception e) {
			try {
				throw packLoadFailure(e);
			} finally {
				access.safeClose();
			}
		}
		try {
			java.nio.file.Path worldModsPath = access.getLevelPath(net.minecraft.world.level.storage.LevelResource.ROOT)
				.toAbsolutePath().normalize().resolve("webcraft-world-mods.json");
			if (spec.worldModsJson != null && !spec.worldModsJson.isEmpty()) {
				WebSaves.writeFile(worldModsPath.toString(),
					spec.worldModsJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			} else {
				java.nio.file.Files.deleteIfExists(worldModsPath);
			}
		} catch (Throwable ignored) {
		}
		if (spec.create) {
			try {
				access.saveDataTag(stem.worldDataAndGenSettings().data());
			} catch (Exception e) {
				try {
					stem.close();
				} catch (Throwable ignored) {
				}
				access.safeClose();
				throw e;
			}
		}
		return new PendingOpen(++openGeneration, spec, access, packRepository, stem);
	}

	private static void finishOpen(final PendingOpen prepared, final boolean preSpawnAttempted) {
		GameProfile host = new GameProfile(prepared.spec.playerId, prepared.spec.playerName);
		ServerProgressRelay listener = new ServerProgressRelay(LoggingLevelLoadListener.forSingleplayer());
		applyLanFlags(false);
		WebServerPump.install();
		try {
			current = MinecraftServer.spin(thread -> {
				WebWorkerServer server = new WebWorkerServer(thread, prepared.access, prepared.packRepository, prepared.stem, offlineServices(), listener, host,
					prepared.spec.viewDistance, prepared.spec.simulationDistance);
				listener.bind(server);
				server.pauseRequested = pauseBeforeOpen;
				resumePrewarmOnVisible = false;
				current = server;
				return server;
			});
		} catch (RuntimeException | Error e) {
			current = null;
			WebGenLane.stop();
			throw e;
		}
		if (preSpawnAttempted) {
			WebGenLane.activate();
		} else {
			WebGenLane.start();
		}
	}

	private static void closePendingOpen(final PendingOpen prepared) {
		try {
			prepared.stem.close();
		} catch (Throwable ignored) {
		}
		prepared.access.safeClose();
	}

	private static void completeOpen(final PendingOpen prepared, final boolean preSpawnAttempted) {
		finishOpen(prepared, preSpawnAttempted);
		MinecraftServer server = current;
		if (server == null) {
			reply(WebLifecycleMsg.encodeFatal("the server did not start"));
			return;
		}
		server.getConnection().startMemoryChannel();
		reply(WebLifecycleMsg.encodeSimple(WebLifecycleMsg.READY));
	}

	private static void completePendingOpen() {
		PendingOpen prepared = pendingOpen;
		if (prepared == null) {
			return;
		}
		pendingOpen = null;
		if (prepared.generation != openGeneration) {
			closePendingOpen(prepared);
			return;
		}
		try {
			completeOpen(prepared, true);
		} catch (Throwable e) {
			pendingServerMods = null;
			unloadServerMods();
			org.slf4j.LoggerFactory.getLogger("26.3-server").error("world open failed", e);
			reply(WebLifecycleMsg.encodeFatal(String.valueOf(e)));
		} finally {
			WebServerMain.wake();
		}
	}

	public static void open(final WebLifecycleMsg.OpenSpec spec) throws Exception {
		PendingOpen prepared = prepareOpen(spec);
		finishOpen(prepared, false);
	}

	// MinecraftServer.exitServerLoop logs and catches exceptions from stopServer.
	// Keep the result across halt() so a failed stop can never be acknowledged as saved.
	private Throwable shutdownFailure;
	private static String stopError;
	private static boolean waitingForFlush;

	@Override
	protected void stopServer() {
		try {
			super.stopServer();
		} catch (Throwable failure) {
			shutdownFailure = failure;
			throw failure;
		}
	}

	public static void stop() {
		openGeneration++;
		awaitingOpenStructures = null;
		PendingOpen pending = pendingOpen;
		pendingOpen = null;
		if (pending != null) {
			closePendingOpen(pending);
		}
		WebWorkerServer server = current;
		pendingServerMods = null;
		pendingHostModBlobs = java.util.Collections.emptyMap();
		unloadServerMods();
		closeLan();
		current = null;
		WebWorkerLodSampler.reset();
		WebGenLane.stop();
		if (server != null) {
			server.halt(false);
			if (server.shutdownFailure != null || !server.isShutdown()) {
				throw new IllegalStateException("World shutdown did not finish", server.shutdownFailure);
			}
		}
		net.minecraft.server.Web263SpawnBiomes.clear();
		net.minecraft.util.profiling.metrics.MetricsRegistry.INSTANCE.clear();
		net.minecraft.world.level.levelgen.feature.FeatureCountTracker.clearCounts();
		net.minecraft.world.level.block.RedstoneTorchBlock.web263ClearRecentToggles();
		net.minecraft.world.level.chunk.storage.SerializableChunkData.web263ClearBiomeLookupCache();
		WebSimdKernels.releaseTransientArenas();
		clearFallbackPrewarmTimer();
		discardPrewarm();
		startPrewarm();
	}

	static boolean drainLan() {
		JsWispHost host = lanHost;
		if (host != null) {
			host.drain();
			return true;
		}
		return false;
	}

	private static final int LAN_COMPRESSION_ANNOUNCED = 1 << 20;
	private static boolean lanCompress = true;
	private static int lanGenSharePercent = 25;

	static int lanGenShare() {
		return net.minecraft.server.Web263Lan.remoteGuests > 0 && lanGenSharePercent < 100 ? lanGenSharePercent : 0;
	}

	private static void applyLanFlags(final boolean hosting) {
		boolean weakHost = WebWorkerTransport.pageCores() <= 2;
		lanCompress = WebWorkerTransport.queryInt("lancompress", 1) != 0;
		JsWispHost.deflateBytes = lanCompress ? Math.max(256, WebWorkerTransport.queryInt("landeflate", 2048)) : 0;
		io.netty.channel.relay.RelayHostChannel.largePacketBytes = Math.max(256, JsWispHost.deflateBytes);
		WispHostSession.batchFrames = WebWorkerTransport.queryInt("lanbatch", 1) != 0;
		net.minecraft.server.Web263Lan.holdMode = Math.max(0, Math.min(2, WebWorkerTransport.queryInt("lanhold", 2)));
		net.minecraft.server.Web263Lan.loadedMode = Math.max(0, Math.min(2, WebWorkerTransport.queryInt("lanloaded", 1)));
		net.minecraft.server.Web263Lan.chunkWindowMax = Math.max(2, Math.min(256, WebWorkerTransport.queryInt("lanwindow", 24)));
		net.minecraft.server.Web263Lan.chunkWindowStart = Math.min(8, net.minecraft.server.Web263Lan.chunkWindowMax);
		net.minecraft.server.Web263Lan.chunkBudgetPerTick = Math.max(1, Math.min(64, WebWorkerTransport.queryInt("lanchunks", weakHost ? 2 : 8)));
		net.minecraft.server.Web263Lan.ticketSlots = Math.max(1, Math.min(4, WebWorkerTransport.queryInt("lanslots", weakHost ? 1 : 4)));
		net.minecraft.server.Web263Lan.ticketTurnNanos = Math.max(1, Math.min(120, WebWorkerTransport.queryInt("lanturn", 15))) * 1_000_000_000L;
		lanGenSharePercent = Math.max(5, Math.min(100, WebWorkerTransport.queryInt("langenshare", 25)));
		playerSaveSeconds = Math.max(0, Math.min(300, WebWorkerTransport.queryInt("playersave", 30)));
		int raise = WebWorkerTransport.queryInt("srvraise", 0);
		int lower = WebWorkerTransport.queryInt("srvlower", 0);
		if (raise > 0) {
			net.minecraft.server.Web263ServerLoad.RAISE_MS = raise;
		}
		if (lower > 0) {
			net.minecraft.server.Web263ServerLoad.LOWER_MS = lower;
		}
		if (!hosting) {
			return;
		}
		System.out.println("[26.3-lan] hosting: compress=" + lanCompress + " (over " + JsWispHost.deflateBytes + " B) batch=" + WispHostSession.batchFrames
			+ " hold=" + net.minecraft.server.Web263Lan.holdMode + " loaded=" + net.minecraft.server.Web263Lan.loadedMode
			+ " chunkWindow=" + net.minecraft.server.Web263Lan.chunkWindowStart + ".." + net.minecraft.server.Web263Lan.chunkWindowMax
			+ " chunksPerTick=" + net.minecraft.server.Web263Lan.chunkBudgetPerTick + " genShare=" + lanGenSharePercent + " ticketSlots=" + net.minecraft.server.Web263Lan.ticketSlots
			+ " cores=" + WebWorkerTransport.pageCores());
	}

	private static void openLan(final WebLifecycleMsg.HostSpec spec) {
		WebWorkerServer server = current;
		if (server == null) {
			replyHostState(WebLifecycleMsg.HOST_ERROR, "", -1, "no integrated server is running");
			return;
		}
		closeLan();
		applyLanFlags(true);
		server.applyOtherPlayerSettings(spec.gameType, spec.commands);
		server.lanMaxPlayers = spec.maxPlayers;
		server.lanIcon = spec.icon.length > 0 ? new net.minecraft.network.protocol.status.ServerStatus.Favicon(spec.icon) : null;
		String motd = spec.motd.isEmpty() ? server.getMotd() : spec.motd;
		boolean isModded = spec.modManifestJson != null && spec.modManifestJson.contains("\"modded\":true");
		if (isModded && !motd.contains(LanServers.MODDED_SUFFIX)) {
			motd = motd + LanServers.MODDED_SUFFIX;
		}
		if (!spec.passwordHash.isEmpty()) {
			motd = motd + LanServers.LOCKED_SUFFIX;
		}
		JsWispHost.Listener stateCb = (state, address, port, message) -> {
			if (current != server) {
				return;
			}
			server.published = state == WebLifecycleMsg.HOST_BOUND;
			server.setPort(server.published ? port : -1);
			replyHostState(state, address, port, message);
		};
		if (spec.p2pMode) {
			WispHostSession.Socket p2pSocket = new WispHostSession.Socket() {
				@Override
				public void send(final byte[] frame) {
					reply(WebLifecycleMsg.encodeP2pFrame(frame));
				}

				@Override
				public void close() {
				}
			};
			lanHost = JsWispHost.createP2p(
				channel -> channel.pipeline().addLast(server.getConnection().newRemoteChildHandler()),
				motd, spec.passwordHash, p2pSocket, stateCb);
		} else {
			lanHost = new JsWispHost(spec.socketUrl,
				channel -> channel.pipeline().addLast(server.getConnection().newRemoteChildHandler()),
				spec.port, motd, spec.announce, spec.passwordHash, stateCb);
		}
		lanHost.setMaxPlayersHint(spec.maxPlayers);
		lanHost.setModManifest(spec.modManifestJson, spec.requiredModHash, spec.requiredModsSummary);
		if (!pendingHostModBlobs.isEmpty()) {
			lanHost.setHostModBlobs(pendingHostModBlobs);
		}
	}

	private static void closeLan() {
		JsWispHost host = lanHost;
		lanHost = null;
		if (host != null) {
			host.close();
		} else if (current != null && current.published) {
			current.published = false;
			current.setPort(-1);
			replyHostState(WebLifecycleMsg.HOST_IDLE, "", -1, "");
		}
	}

	private static void replyHostState(final byte state, final String address, final int port, final String message) {
		WebLifecycleMsg.HostState value = new WebLifecycleMsg.HostState();
		value.state = state;
		value.address = address == null ? "" : address;
		value.port = port;
		value.message = message == null ? "" : message;
		reply(WebLifecycleMsg.encodeHostState(value));
	}

	private static WebLifecycleMsg.Pipe pipe;

	public static void attach(final WebLifecycleMsg.Pipe out) {
		pipe = out;
	}

	private boolean f3Requested;
	private static long statsLastNanos;
	private static int statsLastTick = -1;

	/**
	 * The F3 lines vanilla reads straight from the integrated server. The page cannot see this worker's
	 * levels, so they are formatted here (same wording as the vanilla debug entries), one per "\n".
	 */
	private static String serverF3Lines(final MinecraftServer server) {
		StringBuilder out = new StringBuilder();
		try {
			if (server.getPlayerList().getPlayers().isEmpty()) {
				return "";
			}
			net.minecraft.server.level.ServerPlayer player = server.getPlayerList().getPlayers().get(0);
			net.minecraft.server.level.ServerLevel level = (net.minecraft.server.level.ServerLevel)player.level();
			net.minecraft.core.BlockPos pos = player.blockPosition();
			net.minecraft.server.level.ServerChunkCache chunks = level.getChunkSource();
			net.minecraft.world.level.chunk.LevelChunk chunk = chunks.getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);

			net.minecraft.world.level.NaturalSpawner.SpawnState spawn = chunks.getLastSpawnState();
			if (spawn != null) {
				out.append("\nSC: ").append(spawn.getSpawnableChunkCount());
				for (net.minecraft.world.entity.MobCategory category : net.minecraft.world.entity.MobCategory.values()) {
					if (spawn.getMobCategoryCounts().containsKey(category)) {
						out.append(", ").append(Character.toUpperCase(category.getName().charAt(0))).append(": ")
							.append(spawn.getMobCategoryCounts().getInt(category));
					}
				}
			}
			out.append("\n").append(level.gatherChunkSourceStats());
			if (chunk == null || !level.isInsideBuildHeight(pos.getY())) {
				return out.toString();
			}
			out.append("\nServer Biome: ").append(level.getBiome(pos).unwrapKey().map(k -> k.identifier().toString()).orElse("?"));
			out.append("\nServer Light: (")
				.append(level.getLightEngine().getLayerListener(net.minecraft.world.level.LightLayer.SKY).getLightValue(pos))
				.append(" sky, ")
				.append(level.getLightEngine().getLayerListener(net.minecraft.world.level.LightLayer.BLOCK).getLightValue(pos))
				.append(" block)");

			net.minecraft.world.DifficultyInstance difficulty = new net.minecraft.world.DifficultyInstance(
				level.getDifficulty(), level.getOverworldClockTime(), chunk.getInhabitedTime(), level.getMoonBrightness(pos));
			out.append("\n").append(String.format(java.util.Locale.ROOT, "Local Difficulty: %.2f // %.2f",
				difficulty.getEffectiveDifficulty(), difficulty.getSpecialMultiplier()));

			out.append("\nSH");
			appendHeight(out, "S", chunk, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, pos);
			appendHeight(out, "O", chunk, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR, pos);
			appendHeight(out, "M", chunk, net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, pos);
			appendHeight(out, "ML", chunk, net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos);

			java.util.List<String> gen = new java.util.ArrayList<>();
			net.minecraft.world.level.levelgen.densityfunction.SamplerContext context =
				net.minecraft.world.level.levelgen.densityfunction.SamplerContext.builder().enableCaches().build();
			chunks.getGenerator().addDebugScreenInfo(gen, chunks.randomState(), pos, context);
			chunks.getGenerator().getBiomeSource().addDebugInfo(gen, pos, chunks.randomState().createClimateSampler(context));
			if (chunk.isOldNoiseGeneration()) {
				gen.add("Blending: Old");
			}
			for (String line : gen) {
				out.append("\n").append(line);
			}
		} catch (Throwable t) {
			out.append("\nServer F3 info failed: ").append(t);
		}
		return out.toString();
	}

	private static void appendHeight(final StringBuilder out, final String name,
			final net.minecraft.world.level.chunk.LevelChunk chunk,
			final net.minecraft.world.level.levelgen.Heightmap.Types type, final net.minecraft.core.BlockPos pos) {
		out.append(" ").append(name).append(": ").append(chunk.getHeight(type, pos.getX(), pos.getZ()));
	}

	/** Sends tick stats and the server-side F3 lines to the page about once a second, for the F3 screen. */
	public static void publishStats(final MinecraftServer server) {
		if (pipe == null || server == null) {
			return;
		}
		long now = System.nanoTime();
		if (statsLastTick >= 0 && now - statsLastNanos < 1_000_000_000L) {
			return;
		}
		int tick = server.getTickCount();
		WebLifecycleMsg.Stats stats = new WebLifecycleMsg.Stats();
		stats.tps = statsLastTick >= 0 ? (float)Math.max(0.0, (tick - statsLastTick) / ((now - statsLastNanos) / 1e9)) : -1.0F;
		stats.details = current != null && current.f3Requested ? serverF3Lines(server) : "";
		stats.msPerTick = server.getAverageTickTimeNanos() / 1_000_000.0F;
		long worst = 0L;
		for (long t : server.getTickTimesNanos()) {
			worst = Math.max(worst, t);
		}
		stats.worstMsPerTick = worst / 1_000_000.0F;
		statsLastNanos = now;
		statsLastTick = tick;
		reply(WebLifecycleMsg.encodeStats(stats));
	}

	private static void reply(final byte[] message) {
		if (pipe == null) {
			System.out.println("[26.3-server] no page channel attached; dropping a lifecycle reply");
			return;
		}
		pipe.post(message);
	}

	private static final class ServerProgressRelay implements LevelLoadListener {
		private static final int RADIUS = 11;
		private static final int DIAMETER = RADIUS * 2 + 1;
		private static final long PROGRESS_UPDATE_INTERVAL_NANOS = 33_000_000L;
		private final LevelLoadListener delegate;
		private final WebLifecycleMsg.ProgressSnapshot snapshot = new WebLifecycleMsg.ProgressSnapshot();
		private final byte[] statuses = new byte[DIAMETER * DIAMETER];
		private ChunkLoadStatusView statusView;
		private Stage stage = Stage.START_SERVER;
		private int currentChunks;
		private int totalChunks;
		private long lastProgressSendNanos;

		ServerProgressRelay(final LevelLoadListener delegate) {
			this.delegate = delegate;
			this.snapshot.radius = RADIUS;
			this.snapshot.statuses = this.statuses;
		}

		void bind(final MinecraftServer server) {
			this.statusView = server.createChunkLoadStatusView(RADIUS);
		}

		@Override
		public void start(final Stage stage, final int totalChunks) {
			this.delegate.start(stage, totalChunks);
			this.stage = stage;
			this.currentChunks = 0;
			this.totalChunks = totalChunks;
			send(WebLifecycleMsg.PROGRESS_START);
		}

		@Override
		public void update(final Stage stage, final int currentChunks, final int totalChunks) {
			this.delegate.update(stage, currentChunks, totalChunks);
			this.stage = stage;
			this.currentChunks = currentChunks;
			this.totalChunks = totalChunks;
			send(WebLifecycleMsg.PROGRESS_UPDATE);
		}

		@Override
		public void finish(final Stage stage) {
			this.delegate.finish(stage);
			this.stage = stage;
			send(WebLifecycleMsg.PROGRESS_FINISH);
		}

		@Override
		public void updateFocus(final ResourceKey<net.minecraft.world.level.Level> dimension, final ChunkPos chunkPos) {
			this.delegate.updateFocus(dimension, chunkPos);
			if (this.statusView != null) {
				this.statusView.moveTo(dimension, chunkPos);
			}
			send(WebLifecycleMsg.PROGRESS_UPDATE);
		}

		private void send(final byte event) {
			if (this.statusView == null) {
				return;
			}
			long now = System.nanoTime();
			if (event == WebLifecycleMsg.PROGRESS_UPDATE
				&& this.lastProgressSendNanos != 0L
				&& (now - this.lastProgressSendNanos) < PROGRESS_UPDATE_INTERVAL_NANOS) {
				return;
			}
			this.lastProgressSendNanos = now;
			WebLifecycleMsg.ProgressSnapshot snap = this.snapshot;
			snap.event = event;
			snap.stage = (byte)this.stage.ordinal();
			snap.currentChunks = this.currentChunks;
			snap.totalChunks = this.totalChunks;
			byte[] grid = this.statuses;
			for (int z = 0; z < DIAMETER; z++) {
				int row = z * DIAMETER;
				for (int x = 0; x < DIAMETER; x++) {
					ChunkStatus status = this.statusView.get(x, z);
					grid[row + x] = status == null ? -1 : (byte)status.getIndex();
				}
			}
			reply(WebLifecycleMsg.encodeProgress(snap));
		}
	}

	// Keep the pack payload out of timer and Promise closures, even if the fetch never resolves.
	private static WebLifecycleMsg.OpenSpec awaitingOpenStructures;
	private static final int OPEN_STRUCTURES_TIMEOUT_MS = 15000;

	@org.teavm.jso.JSBody(params = {"cb", "ms"}, script = "self.setTimeout(function() { cb(); }, ms);")
	private static native void scheduleStructureTimeout(YieldCallback cb, int ms);

	private static void finishStructureWait(final int generation, final boolean timedOut) {
		WebLifecycleMsg.OpenSpec spec = awaitingOpenStructures;
		if (generation != openGeneration || spec == null) {
			return;
		}
		awaitingOpenStructures = null;
		if (timedOut || WebPackResources.structuresPending()) {
			WebPackResources.allowStructureRetry();
			pendingServerMods = null;
			reply(WebLifecycleMsg.encodeFatal(timedOut
				? "Timed out waiting for world structures. Check your connection and try again."
				: "Could not load world structures. Check your connection and try again."));
		} else {
			handleOpenSpec(spec);
		}
		WebServerMain.wake();
	}

	private static void handleOpenSpec(final WebLifecycleMsg.OpenSpec spec) {
		try {
			PendingOpen prepared = prepareOpen(spec);
			boolean earlyGen = WebWorkerTransport.queryInt("earlygen", 1) != 0;
			if (earlyGen) {
				if (WebGenLane.preSpawn()) {
					pendingOpen = prepared;
					yieldOnce(COMPLETE_PENDING_OPEN);
					return;
				}
				completeOpen(prepared, true);
			} else {
				completeOpen(prepared, false);
			}
		} catch (Throwable e) {
			pendingServerMods = null;
			unloadServerMods();
			org.slf4j.LoggerFactory.getLogger("26.3-server").error("world open failed", e);
			reply(WebLifecycleMsg.encodeFatal(String.valueOf(e)));
		}
	}

	private static void saveAndStop(boolean requirePersistence) {
		if (stopError != null) {
			reply(WebLifecycleMsg.encodeFatal(stopError));
			return;
		}
		if (!waitingForFlush) {
			try {
				stop();
				waitingForFlush = true;
			} catch (Throwable e) {
				org.slf4j.LoggerFactory.getLogger("26.3-server").error("shutdown failed", e);
				stopError = "World shutdown failed. Keep this tab open. " + e;
				reply(WebLifecycleMsg.encodeFatal(stopError));
				return;
			}
		}
		try {
			WebSaves.flushFinal(requirePersistence, saved -> {
				if (!saved) {
					reply(WebLifecycleMsg.encodeFatal("World save failed. Check browser storage and free space, then retry."));
					return;
				}
				waitingForFlush = false;
				try {
					WebServerMain.pushWorldList();
				} catch (Throwable e) {
					org.slf4j.LoggerFactory.getLogger("26.3-server").error("could not refresh saved world list", e);
				}
				// The worker stays alive at the menu. Flag a RAM-only stop so a late reload
				// cannot mistake it for a durable save.
				reply(WebSaves.persistenceEnabled() ? WebLifecycleMsg.encodeSimple(WebLifecycleMsg.STOPPED)
					: new byte[]{WebLifecycleMsg.STOPPED, 1});
			});
		} catch (Throwable e) {
			org.slf4j.LoggerFactory.getLogger("26.3-server").error("final save failed", e);
			reply(WebLifecycleMsg.encodeFatal("World save failed. Keep this tab open and retry. " + e));
		}
	}

	public static void serve(final byte[] message) {
		switch (WebLifecycleMsg.opOf(message)) {
			case WebLifecycleMsg.OPEN: {
				if (waitingForFlush || stopError != null) {
					reply(WebLifecycleMsg.encodeFatal("The previous world has not finished saving."));
					return;
				}
				WebLifecycleMsg.OpenSpec spec = WebLifecycleMsg.decodeOpen(message);
				if (spec == null) {
					reply(WebLifecycleMsg.encodeFatal("malformed world open request"));
					return;
				}
				pendingHostModBlobs = java.util.Collections.emptyMap();
				if (WebPackResources.structuresPending()) {
					final int gen = ++openGeneration;
					awaitingOpenStructures = spec;
					scheduleStructureTimeout(() -> finishStructureWait(gen, true), OPEN_STRUCTURES_TIMEOUT_MS);
					WebPackResources.awaitStructures(() -> finishStructureWait(gen, false));
					return;
				}
				handleOpenSpec(spec);
				break;
			}
			case WebLifecycleMsg.STOP:
				saveAndStop(message.length > 1 && message[1] != 0);
				break;
			case WebLifecycleMsg.HOST_OPEN:
			case WebLifecycleMsg.P2P_HOST_OPEN: {
				WebLifecycleMsg.HostSpec spec = WebLifecycleMsg.decodeHostOpen(message);
				if (spec == null) {
					replyHostState(WebLifecycleMsg.HOST_ERROR, "", -1, "malformed relay host request");
					return;
				}
				try {
					openLan(spec);
				} catch (Throwable e) {
					org.slf4j.LoggerFactory.getLogger("26.3-server").error("relay hosting failed", e);
					replyHostState(WebLifecycleMsg.HOST_ERROR, "", -1, String.valueOf(e));
				}
				break;
			}
			case WebLifecycleMsg.HOST_CLOSE:
				closeLan();
				replyHostState(WebLifecycleMsg.HOST_IDLE, "", -1, "");
				break;
			case WebLifecycleMsg.HOST_SETTINGS: {
				WebLifecycleMsg.HostSpec settings = WebLifecycleMsg.decodeHostSettings(message);
				if (settings != null && current != null) {
					current.applyOtherPlayerSettings(settings.gameType, settings.commands);
					current.lanMaxPlayers = settings.maxPlayers;
					if (lanHost != null) {
						lanHost.setPasswordHash(settings.passwordHash);
						lanHost.setMaxPlayersHint(settings.maxPlayers);
					}
				}
				break;
			}
			case WebLifecycleMsg.HOST_SELF_GAMEMODE: {
				int selfMode = WebLifecycleMsg.decodeHostSelfGameMode(message);
				if (selfMode >= 0 && current != null) {
					current.applyHostSelfGameMode(selfMode);
				}
				break;
			}
			case WebLifecycleMsg.HOST_MOD_MANIFEST: {
				String[] manifest = WebLifecycleMsg.decodeHostModManifest(message);
				if (manifest != null && lanHost != null) {
					lanHost.setModManifest(manifest[0], manifest[1], manifest[2]);
				}
				break;
			}
			case WebLifecycleMsg.P2P_FRAME: {
				byte[] p2pFrame = WebLifecycleMsg.decodeP2pFrame(message);
				if (p2pFrame != null && lanHost != null && lanHost.isP2p()) {
					lanHost.enqueueRawFrame(p2pFrame);
				}
				break;
			}
			case WebLifecycleMsg.HOST_MOD_BLOBS: {
				java.util.Map<String, byte[]> blobs = WebLifecycleMsg.decodeHostModBlobs(message);
				if (blobs != null) {
					pendingHostModBlobs = blobs;
					if (lanHost != null) {
						lanHost.setHostModBlobs(blobs);
					}
				}
				break;
			}
			case WebLifecycleMsg.SERVER_MODS: {
				WebLifecycleMsg.ServerModsSpec modsSpec = WebLifecycleMsg.decodeServerMods(message);
				if (modsSpec != null) {
					applyServerMods(modsSpec);
				}
				break;
			}
			case WebLifecycleMsg.DISTANCES: {
				int[] distances = WebLifecycleMsg.decodeDistances(message);
				if (distances != null && current != null) {
					current.viewDistance = distances[0];
					current.simulationDistance = distances[1];
				}
				break;
			}
			case WebLifecycleMsg.CHUNK_DEBUG_REQUEST: {
				int[] center = WebLifecycleMsg.decodeChunkDebugRequest(message);
				if (center != null && center[0] == WebServerMain.F3_CONTROL) {
					if (current != null) {
						current.f3Requested = center[1] == 1;
					}
					break;
				}
				if (center != null && current != null && !current.getPlayerList().getPlayers().isEmpty()) {
					net.minecraft.server.level.ServerChunkCache chunks =
						((net.minecraft.server.level.ServerLevel)current.getPlayerList().getPlayers().get(0).level()).getChunkSource();
					int r = WebLifecycleMsg.CHUNK_DEBUG_RADIUS;
					java.util.List<String> values = new java.util.ArrayList<>();
					for (int x = center[0] - r; x <= center[0] + r; x++) {
						for (int z = center[1] - r; z <= center[1] + r; z++) {
							values.add("Server: " + chunks.getChunkDebugData(new net.minecraft.world.level.ChunkPos(x, z)));
						}
					}
					reply(WebLifecycleMsg.encodeChunkDebug(center[0], center[1], values));
				}
				break;
			}
			case WebLifecycleMsg.PAUSE: {
				Boolean requested = WebLifecycleMsg.decodePause(message);
				if (requested != null) {
					pauseBeforeOpen = requested.booleanValue();
					if (current != null) {
						current.pauseRequested = pauseBeforeOpen;
					}
					setBackgroundSuspended(pauseBeforeOpen);
				}
				break;
			}
			default:
				break;
		}
	}

	private static WorldStem createStem(
			final LevelStorageSource.LevelStorageAccess access,
			final WebLifecycleMsg.OpenSpec spec,
			final PackRepository packRepository) throws Exception {
		WorldDataConfiguration dataConfiguration = dataConfigurationOf(spec);
		LevelSettings settings = new LevelSettings(
			spec.levelName,
			GameType.byId(spec.gameType),
			new LevelSettings.DifficultySettings(Difficulty.byId(spec.difficulty), spec.hardcore, spec.difficultyLocked),
			spec.allowCommands,
			dataConfiguration
		);
		long seed = spec.seed;
		String fixed = WebWorkerTransport.pageFixedSeed();
		if (!fixed.isEmpty()) {
			seed = Long.parseLong(fixed);
			System.out.println("[26.3-server] using fixed seed " + seed);
		}
		WorldOptions options = new WorldOptions(seed, spec.generateStructures, spec.bonusChest);
		return loadWithModPackRecovery(
			access,
			new WorldLoader.PackConfig(packRepository, dataConfiguration, false, false),
			context -> {
				WorldDimensions baseDimensions = dimensionsFor(spec.preset, context.datapackWorldRegistries());
				WorldDimensions activeDimensions = applyModBiomeRegions(baseDimensions, options.seed(), context.datapackWorldRegistries());
				WorldDimensions.Complete complete = activeDimensions.bake(context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM));
				return new WorldLoader.DataLoadOutput<>(
					new LevelDataAndDimensions.WorldDataAndGenSettings(
						new PrimaryLevelData(settings.withDataConfiguration(context.dataConfiguration()),
							complete.specialWorldProperty(), complete.lifecycle()),
						new WorldGenSettings(options, baseDimensions)
					),
					complete.dimensionsRegistryAccess()
				);
			},
			true
		);
	}

	private static WorldDataConfiguration dataConfigurationOf(final WebLifecycleMsg.OpenSpec spec) {
		if (spec.enabledPacks.isEmpty() && spec.features.isEmpty()) {
			return WorldDataConfiguration.DEFAULT;
		}
		List<Identifier> flags = new java.util.ArrayList<>();
		for (String name : spec.features) {
			Identifier id = Identifier.tryParse(name);
			if (id != null) {
				flags.add(id);
			}
		}
		net.minecraft.world.flag.FeatureFlagSet features = flags.isEmpty()
			? net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS
			: net.minecraft.world.flag.FeatureFlags.REGISTRY.fromNames(flags);
		net.minecraft.world.level.DataPackConfig packs = spec.enabledPacks.isEmpty()
			? net.minecraft.world.level.DataPackConfig.DEFAULT
			: new net.minecraft.world.level.DataPackConfig(List.copyOf(spec.enabledPacks), List.copyOf(spec.disabledPacks));
		System.out.println("[26.3-server] creating with data packs " + packs.getEnabled() + ", features " + spec.features);
		return new WorldDataConfiguration(packs, features);
	}

	private static WorldLoader.PackConfig withAdditionalEnabledModPacks(
			final WorldLoader.PackConfig base, final List<String> extraEnabled) {
		if (extraEnabled == null || extraEnabled.isEmpty()) {
			return base;
		}
		base.packRepository().reload();
		WorldDataConfiguration cfg = base.initialDataConfig();
		List<String> enabled = new java.util.ArrayList<>(cfg.dataPacks().getEnabled());
		List<String> disabled = new java.util.ArrayList<>(cfg.dataPacks().getDisabled());
		boolean changed = false;
		for (String packId : extraEnabled) {
			if (!isAutoModDataPackId(packId) || base.packRepository().getPack(packId) == null) {
				continue;
			}
			if (disabled.remove(packId)) {
				changed = true;
			}
			if (!enabled.contains(packId)) {
				enabled.add(packId);
				changed = true;
			}
		}
		if (!changed) {
			return base;
		}
		WorldDataConfiguration nextCfg = new WorldDataConfiguration(
			new net.minecraft.world.level.DataPackConfig(List.copyOf(enabled), List.copyOf(disabled)),
			cfg.enabledFeatures());
		return new WorldLoader.PackConfig(base.packRepository(), nextCfg, base.safeMode(), base.initMode());
	}

	private static WorldStem openStem(
			final LevelStorageSource.LevelStorageAccess access,
			final WebLifecycleMsg.OpenSpec spec,
			final PackRepository packRepository) throws Exception {
		Dynamic<?> levelDataTag = access.getUnfixedDataTag(false);
		WorldLoader.PackConfig packConfig = withAdditionalEnabledModPacks(
			LevelStorageSource.getPackConfig(levelDataTag, packRepository, false),
			spec != null ? spec.enabledPacks : null
		);
		return loadWithModPackRecovery(
			access,
			packConfig,
			context -> {
				Registry<LevelStem> datapackDimensions = context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM);
				LevelDataAndDimensions data = LevelStorageSource.getLevelDataAndDimensions(
					access, levelDataTag, context.dataConfiguration(), datapackDimensions, context.datapackWorldRegistries()
				);
				WorldGenSettings savedGen = data.worldDataAndGenSettings().genSettings();
				WorldDimensions activeDimensions = applyModBiomeRegions(
					savedGen.dimensions(), savedGen.options().seed(), context.datapackWorldRegistries()
				);
				net.minecraft.core.RegistryAccess.Frozen finalDims = activeDimensions != savedGen.dimensions()
					? activeDimensions.bake(datapackDimensions).dimensionsRegistryAccess()
					: data.dimensions().dimensionsRegistryAccess();
				return new WorldLoader.DataLoadOutput<>(data.worldDataAndGenSettings(), finalDims);
			},
			false
		);
	}

	private static boolean isAutoModDataPackId(final String packId) {
		return packId != null
			&& ((packId.startsWith("file/mod_") && packId.endsWith("_data.zip"))
				|| packId.equals("file/" + net.minecraft.client.web.mods.WebModConventionalTags.PACK_FILE_NAME));
	}

	private static String collectErrorDiagnostic(final Throwable root) {
		StringBuilder sb = new StringBuilder();
		java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		Throwable cur = root;
		while (cur != null && seen.add(cur)) {
			if (sb.length() > 0) {
				sb.append('\n');
			}
			sb.append(cur.toString());
			if (cur instanceof net.minecraft.ReportedException re && re.getReport() != null) {
				try {
					sb.append('\n').append(re.getReport().getFriendlyReport(net.minecraft.ReportType.CRASH));
				} catch (Throwable ignored) {
				}
			}
			cur = cur.getCause();
		}
		return sb.toString();
	}

	private static java.util.Set<String> packDataNamespaces(final PackRepository repo, final String packId) {
		java.util.Set<String> out = new java.util.LinkedHashSet<>();
		try {
			net.minecraft.server.packs.repository.Pack pack = repo.getPack(packId);
			if (pack != null) {
				try (java.util.stream.Stream<net.minecraft.server.packs.PackResources> stream = pack.open()) {
					stream.forEach(res -> {
						try (res) {
							for (String ns : res.getNamespaces(net.minecraft.server.packs.PackType.SERVER_DATA)) {
								if (!"minecraft".equals(ns) && !"c".equals(ns)) {
									out.add(ns);
								}
							}
						} catch (Throwable ignored) {
						}
					});
				}
			}
		} catch (Throwable ignored) {
		}
		return out;
	}

	private static WorldLoader.PackConfig withoutModPacks(
			final WorldLoader.PackConfig base, final java.util.Set<String> dropPackIds) {
		WorldDataConfiguration cfg = base.initialDataConfig();
		List<String> enabled = new java.util.ArrayList<>();
		List<String> disabled = new java.util.ArrayList<>(cfg.dataPacks().getDisabled());
		for (String id : cfg.dataPacks().getEnabled()) {
			if (dropPackIds.contains(id)) {
				if (!disabled.contains(id)) {
					disabled.add(id);
				}
			} else {
				enabled.add(id);
			}
		}
		if (enabled.isEmpty()) {
			enabled.add("vanilla");
		}
		WorldDataConfiguration nextCfg = new WorldDataConfiguration(
			new net.minecraft.world.level.DataPackConfig(List.copyOf(enabled), List.copyOf(disabled)),
			cfg.enabledFeatures());
		return new WorldLoader.PackConfig(base.packRepository(), nextCfg, base.safeMode(), base.initMode());
	}

	private static void deleteIsolatedModPackFiles(
			final LevelStorageSource.LevelStorageAccess access, final java.util.Collection<String> droppedIds) {
		if (access == null || droppedIds.isEmpty()) {
			return;
		}
		try {
			String dir = access.getLevelPath(net.minecraft.world.level.storage.LevelResource.DATAPACK_DIR)
				.toAbsolutePath().normalize().toString();
			for (String id : droppedIds) {
				if (id.startsWith("file/")) {
					String fn = id.substring("file/".length());
					if (WebLifecycleMsg.safePackName(fn)) {
						new File(dir + "/" + fn).delete();
					}
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private static WorldStem loadWithModPackRecovery(
			final LevelStorageSource.LevelStorageAccess access,
			final WorldLoader.PackConfig packConfig,
			final WorldLoader.WorldDataSupplier<LevelDataAndDimensions.WorldDataAndGenSettings> supplier,
			final boolean removeFailedFiles) throws Exception {
		try {
			return load(packConfig, supplier);
		} catch (Exception firstErr) {
			List<String> enabledModPacks = new java.util.ArrayList<>();
			for (String id : packConfig.initialDataConfig().dataPacks().getEnabled()) {
				if (isAutoModDataPackId(id)) {
					enabledModPacks.add(id);
				}
			}
			if (enabledModPacks.isEmpty()) {
				throw firstErr;
			}

			String diag = collectErrorDiagnostic(firstErr);
			java.util.Set<String> implicated = new java.util.LinkedHashSet<>();
			for (String packId : enabledModPacks) {
				for (String ns : packDataNamespaces(packConfig.packRepository(), packId)) {
					if (diag.contains(ns + ":") || diag.contains("/" + ns + "/")) {
						implicated.add(packId);
						break;
					}
				}
			}

			if (!implicated.isEmpty() && implicated.size() < enabledModPacks.size()) {
				System.out.println("[26.3-server] isolating incompatible mod data pack(s) after registry error: " + implicated);
				try {
					WorldStem recovered = load(withoutModPacks(packConfig, implicated), supplier);
					if (removeFailedFiles) {
						deleteIsolatedModPackFiles(access, implicated);
					}
					return recovered;
				} catch (Exception secondErr) {
					System.out.println("[26.3-server] partial mod data pack recovery failed (" + secondErr + "); isolating remaining mod data packs");
				}
			}

			java.util.Set<String> allModPacks = new java.util.LinkedHashSet<>(enabledModPacks);
			System.out.println("[26.3-server] skipping incompatible auto-attached mod data pack(s) after registry error: " + allModPacks);
			WorldStem recovered = load(withoutModPacks(packConfig, allModPacks), supplier);
			if (removeFailedFiles) {
				deleteIsolatedModPackFiles(access, allModPacks);
			}
			return recovered;
		}
	}

	private static final java.util.ArrayDeque<Runnable> prewarmQueue = new java.util.ArrayDeque<>();
	private static PrewarmState prewarm;

	private static final class PrewarmState {
		net.minecraft.server.packs.resources.CloseableResourceManager resources;
		LayeredRegistryAccess<RegistryLayer> initial;
		List<Registry.PendingTags<?>> staticTags;
		net.minecraft.core.RegistryAccess.Frozen worldgen;
		HolderLookup.Provider worldProvider;
		net.minecraft.core.RegistryAccess.Frozen datapackDimensions;
		net.minecraft.core.RegistryAccess.Frozen normalDimensions;
		net.minecraft.server.ReloadableServerResources dataPackResources;
		boolean done;
		boolean cancelled;
		Throwable failed;
		long startMillis;

		void closeResources() {
			if (this.resources != null) {
				try {
					this.resources.close();
				} catch (Throwable ignored) {
				}
				this.resources = null;
			}
		}
	}

	private static boolean prewarmAwaitingStructures;

	private static final YieldCallback FALLBACK_PREWARM = () -> {
		clearFallbackPrewarmTimer();
		startPrewarm();
		WebServerMain.wake();
	};

	@org.teavm.jso.JSBody(params = {"cb", "ms"}, script =
		"if (self.__minecraftPrewarmTimer) { self.clearTimeout(self.__minecraftPrewarmTimer); }"
		+ "self.__minecraftPrewarmTimer = self.setTimeout(function() { self.__minecraftPrewarmTimer = 0; cb(); }, ms | 0);")
	private static native void setFallbackPrewarmTimer(YieldCallback cb, int ms);

	@org.teavm.jso.JSBody(script =
		"if (self.__minecraftPrewarmTimer) { self.clearTimeout(self.__minecraftPrewarmTimer); self.__minecraftPrewarmTimer = 0; }")
	private static native void clearFallbackPrewarmTimer();

	static void scheduleFallbackPrewarm(final int delayMs) {
		if (current != null || pendingOpen != null || awaitingOpenStructures != null || prewarm != null) {
			return;
		}
		if (WebWorkerTransport.queryInt("prewarm", 1) == 0) {
			return;
		}
		fallbackPrewarmWanted = true;
		if (backgroundSuspended) {
			resumePrewarmOnVisible = true;
			return;
		}
		setFallbackPrewarmTimer(FALLBACK_PREWARM, delayMs);
	}

	static void onClientTitle() {
		clientTitleKnown = true;
		fallbackPrewarmWanted = false;
		clearFallbackPrewarmTimer();
		if (backgroundSuspended) {
			resumePrewarmOnVisible = true;
			return;
		}
		startPrewarm();
		WebServerMain.wake();
	}

	static boolean backgroundInactive() {
		if (!backgroundSuspended) {
			return false;
		}
		WebWorkerServer srv = current;
		return srv == null || srv.isPaused();
	}

	private static void setBackgroundSuspended(final boolean suspended) {
		if (backgroundSuspended == suspended) {
			return;
		}
		if (suspended) {
			boolean hadPrewarm = prewarm != null || prewarmAwaitingStructures || fallbackPrewarmWanted || clientTitleKnown;
			backgroundSuspended = true;
			clearFallbackPrewarmTimer();
			discardPrewarm();
			if (hadPrewarm) {
				resumePrewarmOnVisible = true;
			}
			if (current == null) {
				WebSimdKernels.releaseTransientArenas();
			}
		} else {
			backgroundSuspended = false;
			if (current == null && pendingOpen == null && awaitingOpenStructures == null && resumePrewarmOnVisible) {
				resumePrewarmOnVisible = false;
				if (clientTitleKnown) {
					startPrewarm();
				} else if (fallbackPrewarmWanted) {
					scheduleFallbackPrewarm(4000);
				} else {
					startPrewarm();
				}
			}
		}
		WebServerMain.wake();
	}

	static void startPrewarm() {
		if (current != null || pendingOpen != null || awaitingOpenStructures != null || prewarm != null) {
			return;
		}
		if (backgroundSuspended) {
			resumePrewarmOnVisible = true;
			return;
		}
		if (WebWorkerTransport.queryInt("prewarm", 1) == 0) {
			return;
		}
		fallbackPrewarmWanted = false;
		// The trusted vanilla repository cannot resolve tags or registry entries
		// supplied by the running mods. Their built-in packs are added by the
		// world repository, whose selection also fails isVanillaDefault below.
		// Wait for that repository before binding any of those holders.
		if (!jsEngineRunsWithPacks().isEmpty()) {
			return;
		}
		if (WebPackResources.structuresPending()) {
			if (!prewarmAwaitingStructures) {
				prewarmAwaitingStructures = true;
				WebPackResources.awaitStructures(() -> {
					prewarmAwaitingStructures = false;
					if (!WebPackResources.structuresPending()) {
						startPrewarm();
					}
					WebServerMain.wake();
				});
			}
			return;
		}
		clearFallbackPrewarmTimer();
		PrewarmState p = new PrewarmState();
		p.startMillis = System.currentTimeMillis();
		prewarm = p;
		prewarmQueue.clear();
		java.util.concurrent.Executor exec = r -> {
			if (!p.cancelled) {
				prewarmQueue.add(r);
			}
		};
		exec.execute(() -> {
			if (p.cancelled) {
				return;
			}
			try {
				PackRepository vanillaRepo = ServerPacksSource.createVanillaTrustedRepository();
				WorldLoader.PackConfig packConfig = new WorldLoader.PackConfig(vanillaRepo, WorldDataConfiguration.DEFAULT, false, false);
				com.mojang.datafixers.util.Pair<WorldDataConfiguration, net.minecraft.server.packs.resources.CloseableResourceManager> opened =
					packConfig.createResourceManager();
				WorldDataConfiguration configured = opened.getFirst();
				p.resources = opened.getSecond();
				p.initial = RegistryLayer.createRegistryAccess();
				p.staticTags = net.minecraft.tags.TagLoader.loadTagsForExistingRegistries(p.resources, p.initial.getLayer(RegistryLayer.STATIC));
				net.minecraft.core.RegistryAccess.Frozen loadContext = p.initial.getAccessForLoading(RegistryLayer.WORLD);
				List<HolderLookup.RegistryLookup<?>> lookups = net.minecraft.tags.TagLoader.buildUpdatedLookups(loadContext, p.staticTags);
				net.minecraft.resources.RegistryDataLoader.load(
					p.resources, lookups, net.minecraft.resources.RegistryDataLoader.WORLD_REGISTRIES, exec
				).thenComposeAsync(worldgen -> {
					if (p.cancelled) {
						return CompletableFuture.completedFuture(null);
					}
					p.worldgen = worldgen;
					List<HolderLookup.RegistryLookup<?>> worldLookups = java.util.stream.Stream.concat(
						lookups.stream(), worldgen.listRegistries()
					).toList();
					p.worldProvider = HolderLookup.Provider.create(worldLookups.stream());
					return net.minecraft.resources.RegistryDataLoader.load(
						p.resources, worldLookups, net.minecraft.resources.RegistryDataLoader.DIMENSION_REGISTRIES, exec
					);
				}, exec).thenComposeAsync(datapackDims -> {
					if (p.cancelled || datapackDims == null) {
						return CompletableFuture.completedFuture(null);
					}
					p.datapackDimensions = datapackDims;
					WorldDimensions normalDims = net.minecraft.world.level.levelgen.presets.WorldPresets.createNormalWorldDimensions(p.worldProvider);
					WorldDimensions.Complete complete = normalDims.bake(datapackDims.lookupOrThrow(Registries.LEVEL_STEM));
					p.normalDimensions = complete.dimensionsRegistryAccess();
					LayeredRegistryAccess<RegistryLayer> registries = p.initial.replaceFrom(RegistryLayer.WORLD, p.worldgen, p.normalDimensions);
					return net.minecraft.server.ReloadableServerResources.loadResources(
						p.resources,
						registries,
						p.staticTags,
						configured.enabledFeatures(),
						Commands.CommandSelection.INTEGRATED,
						LevelBasedPermissionSet.GAMEMASTER,
						exec,
						exec
					);
				}, exec).whenComplete((managers, err) -> {
					if (p.cancelled) {
						p.closeResources();
						return;
					}
					if (err != null) {
						p.failed = err;
						p.closeResources();
						System.out.println("[26.3-server] vanilla prewarm failed (" + err + "); will load on demand");
					} else if (managers != null) {
						p.dataPackResources = managers;
						p.done = true;
						System.out.println("[26.3-server] vanilla registries & data packs pre-warmed in "
							+ (System.currentTimeMillis() - p.startMillis) + "ms");
					}
				});
			} catch (Throwable e) {
				p.failed = e;
				p.closeResources();
				System.out.println("[26.3-server] vanilla prewarm failed (" + e + "); will load on demand");
			}
		});
	}

	static boolean tickPrewarm(final long budgetNanos) {
		PrewarmState p = prewarm;
		if (p == null || p.done || p.failed != null || p.cancelled || prewarmQueue.isEmpty()) {
			return false;
		}
		long deadline = System.nanoTime() + budgetNanos;
		while (!p.done && p.failed == null && !p.cancelled) {
			Runnable task = prewarmQueue.poll();
			if (task == null) {
				return false;
			}
			task.run();
			if (System.nanoTime() >= deadline) {
				break;
			}
		}
		return !p.done && p.failed == null && !p.cancelled && !prewarmQueue.isEmpty();
	}

	private static void discardPrewarm() {
		PrewarmState p = prewarm;
		prewarm = null;
		prewarmQueue.clear();
		if (p != null) {
			p.cancelled = true;
			p.closeResources();
		}
	}

	private static void drainPrewarmBlocking(final PrewarmState p) {
		while (!p.done && p.failed == null && !p.cancelled) {
			Runnable task = prewarmQueue.poll();
			if (task != null) {
				task.run();
			} else if (org.teavm.classlib.impl.Trampoline.hasWork()) {
				org.teavm.classlib.impl.Trampoline.drainUntil(System.nanoTime() + 50_000_000L);
			} else {
				break;
			}
		}
	}

	private static boolean isVanillaDefault(final WorldDataConfiguration config, final PackRepository packRepository) {
		List<String> enabled = config.dataPacks().getEnabled();
		java.util.Collection<String> selected = packRepository.getSelectedIds();
		return enabled.size() == 1 && "vanilla".equals(enabled.get(0))
			&& selected.size() == 1 && selected.contains("vanilla")
			&& net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS.equals(config.enabledFeatures());
	}

	private static boolean sameDimensionKeys(
		final net.minecraft.core.RegistryAccess.Frozen a,
		final net.minecraft.core.RegistryAccess.Frozen b
	) {
		return a.lookupOrThrow(Registries.LEVEL_STEM).registryKeySet()
			.equals(b.lookupOrThrow(Registries.LEVEL_STEM).registryKeySet());
	}

	private static WorldStem load(
		final WorldLoader.PackConfig packConfig,
		final WorldLoader.WorldDataSupplier<LevelDataAndDimensions.WorldDataAndGenSettings> supplier
	) throws Exception {
		PrewarmState p = prewarm;
		if (p != null && p.failed == null && !p.cancelled) {
			WorldDataConfiguration actualConfig = MinecraftServer.configurePackRepository(
				packConfig.packRepository(), packConfig.initialDataConfig(), packConfig.initMode(), packConfig.safeMode());
			if (isVanillaDefault(actualConfig, packConfig.packRepository())) {
				prewarm = null;
				long t0 = System.currentTimeMillis();
				drainPrewarmBlocking(p);
				if (p.done && p.failed == null && !p.cancelled && p.resources != null) {
					try {
						WorldLoader.DataLoadContext context = new WorldLoader.DataLoadContext(
							p.resources, actualConfig, p.worldProvider, p.datapackDimensions);
						WorldLoader.DataLoadOutput<LevelDataAndDimensions.WorldDataAndGenSettings> output = supplier.get(context);
						LayeredRegistryAccess<RegistryLayer> registries = p.initial.replaceFrom(
							RegistryLayer.WORLD, p.worldgen, output.finalDimensions());
						net.minecraft.server.ReloadableServerResources managers;
						if (sameDimensionKeys(p.normalDimensions, output.finalDimensions())) {
							managers = p.dataPackResources;
						} else {
							managers = net.minecraft.server.ReloadableServerResources.loadResources(
								p.resources,
								registries,
								p.staticTags,
								actualConfig.enabledFeatures(),
								Commands.CommandSelection.INTEGRATED,
								LevelBasedPermissionSet.GAMEMASTER,
								net.minecraft.util.Util.backgroundExecutor(),
								Runnable::run
							).join();
						}
						managers.updateComponentsAndStaticRegistryTags();
						net.minecraft.server.packs.resources.CloseableResourceManager resources = p.resources;
						p.resources = null;
						System.out.println("[26.3-server] reused pre-warmed vanilla stem in " + (System.currentTimeMillis() - t0) + "ms");
						return new WorldStem(resources, managers, registries, output.cookie());
					} catch (Throwable e) {
						p.closeResources();
						System.out.println("[26.3-server] pre-warmed stem reuse failed (" + e + "); falling back to full load");
					}
				} else {
					p.closeResources();
				}
			} else {
				discardPrewarm();
			}
		} else {
			discardPrewarm();
		}

		WorldLoader.InitConfig config = new WorldLoader.InitConfig(
			packConfig, Commands.CommandSelection.INTEGRATED, LevelBasedPermissionSet.GAMEMASTER);
		CompletableFuture<WorldStem> future = WorldLoader.load(
			config, supplier, WorldStem::new, net.minecraft.util.Util.backgroundExecutor(), Runnable::run);
		return future.join();
	}

	private static WorldDimensions dimensionsFor(final String preset, final HolderLookup.Provider registries) {
		Identifier id = Identifier.tryParse(preset);
		if (id != null) {
			ResourceKey<WorldPreset> key = ResourceKey.create(Registries.WORLD_PRESET, id);
			Optional<WorldDimensions> dimensions = registries.lookup(Registries.WORLD_PRESET)
				.flatMap(lookup -> lookup.get(key))
				.map(holder -> holder.value().createWorldDimensions());
			if (dimensions.isPresent()) {
				return dimensions.get();
			}
			System.out.println("[26.3-server] unknown world preset " + preset + "; falling back to normal");
		}
		return net.minecraft.world.level.levelgen.presets.WorldPresets.createNormalWorldDimensions(registries);
	}

	private static Services offlineServices() {
		return Services.create(com.mojang.authlib.services.MinecraftServicesDiscoveryService.createOffline(Proxy.NO_PROXY), new File("/"));
	}

	@Override
	protected boolean initServer() {
		this.setUsesAuthentication(false);
		this.loadLevel();
		this.worldInitialAllowCommands = this.getWorldData().isAllowCommands();
		GameProfile host = this.getSingleplayerProfile();
		String levelName = this.getWorldData().getLevelName();
		this.setMotd(host != null ? host.name() + " - " + levelName : levelName);
		// Persist level.dat (spawn, initialized flag, host UUID) without blocking READY on a full chunk NBT flush;
		// spawn chunks remain marked unsaved and flush asynchronously via eagerSaveDelayMs, pause, autosave, and stopServer().
		this.storageSource.saveDataTag(this.getWorldData(), host == null ? null : host.id());
		this.getDataStorage().scheduleSave();
		activatePendingServerMods(this);
		return true;
	}

	@Override
	protected void tickServer(final java.util.function.BooleanSupplier haveTime) {
		boolean wasPaused = this.paused;
		this.paused = shouldPause(this.pauseRequested, this.published);
		if (!wasPaused && this.paused) {
			net.minecraft.util.profiling.ProfilerFiller profiler = net.minecraft.util.profiling.Profiler.get();
			profiler.push("autoSave");
			this.saveEverything(false, false, false);
			profiler.pop();
		}
		if (this.paused) {
			this.tickPaused();
		} else {
			if (wasPaused) {
				this.forceGameTimeSynchronization();
			}
			super.tickServer(haveTime);
			if (serverModsActive) {
				int tc = this.getTickCount();
				if (this.getCommands().getDispatcher() != lastBoundDispatcher
						|| (tc % 20 == 0 && getServerCommandCountJs() != lastBoundServerCmdCount)) {
					bindServerModCommands(this);
				}
				WebWorkerServerHostV2.tickServerFast(this, tc);
			} else if (this.engineThreadStep != null) {
				runEngineThreadStep(this.engineThreadStep);
			}
			this.tickLan();
			this.savePlayersInTurn();
			if (this.viewDistance != this.getPlayerList().getViewDistance()) {
				this.getPlayerList().setViewDistance(this.viewDistance);
			}
			if (this.simulationDistance != this.previousSimulationDistance) {
				this.getPlayerList().setSimulationDistance(this.simulationDistance);
				this.previousSimulationDistance = this.simulationDistance;
			}
		}
	}

	static boolean shouldPause(final boolean requested, final boolean published) {
		return requested && !published;
	}

	private static int playerSaveSeconds = 30;
	private int playerSaveTicks;
	private int playerSaveNext;

	private void savePlayersInTurn() {
		if (playerSaveSeconds <= 0) {
			return;
		}
		java.util.List<net.minecraft.server.level.ServerPlayer> players = this.getPlayerList().getPlayers();
		if (players.isEmpty()) {
			this.playerSaveTicks = 0;
			return;
		}
		if (++this.playerSaveTicks < Math.max(20, playerSaveSeconds * 20 / players.size())) {
			return;
		}
		this.playerSaveTicks = 0;
		if (this.playerSaveNext >= players.size()) {
			this.playerSaveNext = 0;
		}
		this.playerDataStorage.save(players.get(this.playerSaveNext++));
	}

	private static final int LAN_REPORT_TICKS = 200;
	private int lanReportTick;
	private long lanReportNanos;
	private double[] lanReportCounters = new double[7];
	private int lanReportPackets;
	private int lanReportHolds;
	private int lanReportChunks;
	private int lanReportAcks;
	private int lanReportAckMillis;
	private int lanReportWaits;
	private long lanReportWaitNanos;
	private int waitReportTick;
	private int waitReportWaits;
	private long waitReportNanos;
	private int waitReportSkips;
	private int lanReportSkips;
	private int lanReportSlices;
	private int lanReportTurnsDone;
	private int lanReportTurnsCut;
	private static int chunkWaitReportFlag = -1;

	private static boolean chunkWaitReport() {
		if (chunkWaitReportFlag < 0) {
			chunkWaitReportFlag = WebWorkerTransport.queryInt("chunkwaits", 0) != 0 ? 1 : 0;
		}
		return chunkWaitReportFlag == 1;
	}

	private void tickLan() {
		int guests = 0;
		java.util.List<net.minecraft.server.level.ServerPlayer> players = this.getPlayerList().getPlayers();
		for (int i = 0; i < players.size(); i++) {
			if (!this.isSingleplayerOwner(players.get(i).nameAndId())) {
				guests++;
			}
		}
		net.minecraft.server.Web263Lan.remoteGuests = guests;
		if (chunkWaitReport() && ++this.waitReportTick >= LAN_REPORT_TICKS) {
			this.waitReportTick = 0;
			System.out.println("[26.3-wait] chunkWaits=" + (net.minecraft.server.Web263Lan.chunkWaits - this.waitReportWaits)
				+ " ms=" + (net.minecraft.server.Web263Lan.chunkWaitNanos - this.waitReportNanos) / 1000000L
				+ " notWaited=" + (net.minecraft.server.Web263Lan.chunkSkips - this.waitReportSkips) + " in " + LAN_REPORT_TICKS + " ticks");
			this.waitReportSkips = net.minecraft.server.Web263Lan.chunkSkips;
			this.waitReportWaits = net.minecraft.server.Web263Lan.chunkWaits;
			this.waitReportNanos = net.minecraft.server.Web263Lan.chunkWaitNanos;
		}
		JsWispHost host = lanHost;
		if (host == null || guests == 0 && this.lanReportNanos == 0L) {
			return;
		}
		if (++this.lanReportTick < LAN_REPORT_TICKS && this.lanReportNanos != 0L) {
			return;
		}
		this.lanReportTick = 0;
		long now = System.nanoTime();
		double[] counters = new double[7];
		String[] parts = WebRelayRpc.lanCounters().split(",");
		for (int i = 0; i < counters.length && i < parts.length; i++) {
			try {
				counters[i] = Double.parseDouble(parts[i]);
			} catch (NumberFormatException e) {
				counters[i] = 0.0;
			}
		}
		int packets = host.session().packetsOut();
		if (this.lanReportNanos != 0L) {
			double seconds = Math.max(0.001, (now - this.lanReportNanos) / 1.0E9);
			double[] last = this.lanReportCounters;
			int acks = net.minecraft.server.Web263Lan.acks - this.lanReportAcks;
			StringBuilder line = new StringBuilder("[26.3-lan] guests=").append(guests)
				.append(" wire=").append(oneDecimal((counters[0] - last[0]) / 1024.0 / seconds)).append("KB/s")
				.append(" raw=").append(oneDecimal((counters[1] - last[1]) / 1024.0 / seconds)).append("KB/s")
				.append(" frames=").append(oneDecimal((counters[2] - last[2]) / seconds)).append("/s")
				.append(" packets=").append(oneDecimal((packets - this.lanReportPackets) / seconds)).append("/s")
				.append(" deflated=").append((int)(counters[3] - last[3]))
				.append(" (").append((int)((counters[4] - last[4]) / 1024.0)).append("->").append((int)((counters[5] - last[5]) / 1024.0)).append("KB)")
				.append(" socketBuffered=").append((int)(counters[6] / 1024.0)).append("KB")
				.append(" chunks=").append(oneDecimal((net.minecraft.server.Web263Lan.chunksSent - this.lanReportChunks) / seconds)).append("/s")
				.append(" ackMs=").append(acks > 0 ? (net.minecraft.server.Web263Lan.ackMillis - this.lanReportAckMillis) / acks : 0)
				.append(" holds=").append(net.minecraft.server.Web263Lan.holds - this.lanReportHolds)
				.append(" chunkWaits=").append(net.minecraft.server.Web263Lan.chunkWaits - this.lanReportWaits)
				.append("/").append((net.minecraft.server.Web263Lan.chunkWaitNanos - this.lanReportWaitNanos) / 1000000L).append("ms")
				.append(" notWaited=").append(net.minecraft.server.Web263Lan.chunkSkips - this.lanReportSkips)
				.append(" ticksFirst=").append(net.minecraft.server.Web263Lan.genSlicesSkipped - this.lanReportSlices)
				.append(" turns=").append(net.minecraft.server.Web263Lan.ticketTurnsDone - this.lanReportTurnsDone)
				.append("+").append(net.minecraft.server.Web263Lan.ticketTurnsCut - this.lanReportTurnsCut)
				.append("cut,").append(net.minecraft.server.Web263Lan.ticketsInExecution).append("now")
				.append(" batched=").append(host.session().batchedPeers()).append("/").append(host.session().peerCount());
			for (int i = 0; i < players.size(); i++) {
				net.minecraft.server.level.ServerPlayer player = players.get(i);
				if (!this.isSingleplayerOwner(player.nameAndId())) {
					line.append(" ").append(player.getGameProfile().name())
						.append(":ping=").append(player.connection.latency())
						.append(",window=").append(player.connection.chunkSender.web263InFlight()).append("/").append(player.connection.chunkSender.web263Window());
				}
			}
			System.out.println(line);
		}
		this.lanReportNanos = guests == 0 ? 0L : now;
		this.lanReportCounters = counters;
		this.lanReportPackets = packets;
		this.lanReportHolds = net.minecraft.server.Web263Lan.holds;
		this.lanReportChunks = net.minecraft.server.Web263Lan.chunksSent;
		this.lanReportAcks = net.minecraft.server.Web263Lan.acks;
		this.lanReportAckMillis = net.minecraft.server.Web263Lan.ackMillis;
		this.lanReportWaits = net.minecraft.server.Web263Lan.chunkWaits;
		this.lanReportWaitNanos = net.minecraft.server.Web263Lan.chunkWaitNanos;
		this.lanReportSkips = net.minecraft.server.Web263Lan.chunkSkips;
		this.lanReportSlices = net.minecraft.server.Web263Lan.genSlicesSkipped;
		this.lanReportTurnsDone = net.minecraft.server.Web263Lan.ticketTurnsDone;
		this.lanReportTurnsCut = net.minecraft.server.Web263Lan.ticketTurnsCut;
	}

	private static String oneDecimal(final double value) {
		long tenths = Math.round(value * 10.0);
		return (tenths / 10L) + "." + Math.abs(tenths % 10L);
	}

	private void tickPaused() {
		this.tickConnection();
		for (net.minecraft.server.level.ServerPlayer player : this.getPlayerList().getPlayers()) {
			player.awardStat(net.minecraft.stats.Stats.TOTAL_WORLD_TIME);
		}
	}

	@Override
	protected SampleLogger getTickTimeLogger() {
		return this.sampleLogger;
	}

	@Override
	public boolean isTickTimeLoggingEnabled() {
		return this.debugSubscribers().hasAnySubscriberFor(net.minecraft.util.debug.DebugSubscriptions.DEDICATED_SERVER_TICK_TIME);
	}

	@Override
	public SystemReport fillServerSystemReport(final SystemReport systemReport) {
		systemReport.setDetail("Type", "Worker integrated server");
		return systemReport;
	}

	@Override
	public LevelBasedPermissionSet getProfilePermissions(final net.minecraft.server.players.NameAndId nameAndId) {
		if (this.isSingleplayerOwner(nameAndId)) {
			boolean hostCheats = this.getWorldData().isAllowCommands()
				|| Boolean.TRUE.equals(this.commandsAllowedForOtherPlayers)
				|| this.getPlayerList().getOps().get(nameAndId) != null;
			return hostCheats ? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.ALL;
		}
		net.minecraft.server.players.ServerOpListEntry opEntry = this.getPlayerList().getOps().get(nameAndId);
		if (opEntry != null) {
			return opEntry.permissions();
		}
		if (this.commandsAllowedForOtherPlayers != null) {
			return this.commandsAllowedForOtherPlayers ? LevelBasedPermissionSet.GAMEMASTER : LevelBasedPermissionSet.ALL;
		}
		return super.getProfilePermissions(nameAndId);
	}

	@Override
	public LevelBasedPermissionSet operatorUserPermissions() {
		return LevelBasedPermissionSet.GAMEMASTER;
	}

	@Override
	public PermissionSet getFunctionCompilationPermissions() {
		return LevelBasedPermissionSet.GAMEMASTER;
	}

	@Override
	public boolean shouldRconBroadcast() {
		return true;
	}

	@Override
	public boolean shouldInformAdmins() {
		return true;
	}

	@Override
	public boolean isDedicatedServer() {
		return false;
	}

	@Override
	public int getRateLimitPacketsPerSecond() {
		return 300;
	}

	@Override
	public int getCommandSpamThresholdSeconds() {
		return this.published ? 10 : 0;
	}

	@Override
	public int getChatSpamThresholdSeconds() {
		return this.published ? 10 : 0;
	}

	@Override
	public boolean useNativeTransport() {
		return false;
	}

	@Override
	public boolean isPublished() {
		return this.published;
	}

	@Override
	public boolean isPaused() {
		return this.paused;
	}

	@Override
	public boolean forceSynchronousWrites() {
		return false;
	}

	int lanMaxPlayers = 8;
	net.minecraft.network.protocol.status.ServerStatus.@org.jspecify.annotations.Nullable Favicon lanIcon;

	@Override
	public int getCompressionThreshold() {
		return lanCompress ? LAN_COMPRESSION_ANNOUNCED : -1;
	}

	@Override
	public net.minecraft.network.protocol.status.@org.jspecify.annotations.Nullable ServerStatus getStatus() {
		net.minecraft.network.protocol.status.ServerStatus status = super.getStatus();
		if (status == null || !this.published) {
			return status;
		}
		return new net.minecraft.network.protocol.status.ServerStatus(
			net.minecraft.network.chat.Component.literal(this.getWorldData().getLevelName()), status.players(), status.version(),
			this.lanIcon != null ? java.util.Optional.of(this.lanIcon) : status.favicon(), status.enforcesSecureChat());
	}

	@Override
	public int getMaxPlayers() {
		return this.lanMaxPlayers;
	}

	@Override
	public boolean isSingleplayerOwner(final NameAndId nameAndId) {
		GameProfile host = this.getSingleplayerProfile();
		return host != null && (host.id().equals(nameAndId.id()) || nameAndId.name().equalsIgnoreCase(host.name()));
	}

	// ---- Server-Side Fabric/Common Mods in Integrated Server Worker ----
	private static WebLifecycleMsg.ServerModsSpec pendingServerMods;
	private static java.util.Map<String, byte[]> pendingHostModBlobs = java.util.Collections.emptyMap();
	private static final java.util.List<String> loadedServerModKeys = new java.util.ArrayList<>();
	private static final java.util.Set<String> registeredServerCmds = new java.util.HashSet<>();
	private static com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> lastBoundDispatcher;
	private static int lastBoundServerCmdCount = -1;
	private static net.minecraft.commands.CommandSourceStack activeModCommandSource;
	private static int activeModCommandDepth;
	private static final int MAX_MOD_CMD_RECURSION = 8;
	private static final int MAX_CMD_ROOTS = 256;
	private static final int MAX_CMD_TREE_DEPTH = 6;
	private static final int MAX_CMD_TREE_NODES = 128;
	private static final int MAX_CMD_SUGGESTIONS = 64;
	private static final java.util.Map<java.util.UUID, double[]> serverCmdRateTokens = new java.util.HashMap<>();
	private static final double SERVER_MOD_CMD_RATE_PER_SEC = 8.0;
	private static final double SERVER_MOD_CMD_BURST = 16.0;
	private static final int SERVER_MOD_CMD_MAX_ARGS = 512;
	private static boolean serverModsActive;
	private static boolean serverModsStartedOnServer;
	private static String loadedServerModsFingerprint = "";
	private static boolean serverHostHooksInstalled;

	private static String computeServerModsFingerprint(final WebLifecycleMsg.ServerModsSpec spec) {
		if (spec == null || spec.mods.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(spec.mods.size() * 48);
		for (WebLifecycleMsg.ServerModBlob mod : spec.mods) {
			if (mod == null || mod.bytes == null || mod.bytes.length == 0) {
				continue;
			}
			sb.append(mod.filename).append(':').append(mod.bytes.length).append(':')
				.append(java.util.Arrays.hashCode(mod.bytes)).append('\n');
		}
		return sb.toString();
	}

	private static void applyServerMods(final WebLifecycleMsg.ServerModsSpec spec) {
		if (spec == null || spec.mods.isEmpty()) {
			pendingServerMods = null;
			unloadServerMods();
			return;
		}
		pendingServerMods = spec;
		WebWorkerServer srv = current;
		if (srv != null) {
			activatePendingServerMods(srv);
		}
	}

	private static void preparePendingServerMods() {
		WebLifecycleMsg.ServerModsSpec spec = pendingServerMods;
		if (spec == null) {
			return;
		}
		pendingServerMods = null;
		String nextFingerprint = computeServerModsFingerprint(spec);
		if (nextFingerprint.isEmpty()) {
			unloadServerMods();
			return;
		}
		if (serverModsActive && nextFingerprint.equals(loadedServerModsFingerprint)) {
			// Preserve running server-side mod runtime state (e.g. clicking "Start LAN" on an already-open world).
			return;
		}
		unloadServerMods();
		if (!ensureServerModRuntimeJs(spec.translatorSource, spec.bridgeSource)) {
			System.out.println("[26.3-server] server-side mod runtime unavailable in worker; skipping " + spec.mods.size() + " mod(s)");
			return;
		}
		ensureServerHostCallbacks();
		WebWorkerServerHostV2.installExpandedHost();
		if (!installServerBridgeJs()) {
			System.out.println("[26.3-server] failed to initialize server-side mod bridge");
			return;
		}
		java.util.List<WebLifecycleMsg.ServerModBlob> orderedMods = spec.mods;
		if (spec.mods.size() > 1) {
			try {
				java.util.List<net.minecraft.client.web.mods.ModJarInspector.ModInfo> infos =
					new java.util.ArrayList<>(spec.mods.size());
				for (WebLifecycleMsg.ServerModBlob b : spec.mods) {
					infos.add((b != null && b.bytes != null && b.bytes.length > 0)
						? net.minecraft.client.web.mods.ModJarInspector.inspect(b.filename, b.bytes) : null);
				}
				java.util.List<Integer> order = net.minecraft.client.web.mods.ModJarInspector.topoSortIndices(infos);
				java.util.List<WebLifecycleMsg.ServerModBlob> sorted = new java.util.ArrayList<>(spec.mods.size());
				for (int idx : order) {
					if (idx >= 0 && idx < spec.mods.size()) {
						sorted.add(spec.mods.get(idx));
					}
				}
				if (sorted.size() == spec.mods.size()) {
					orderedMods = sorted;
				}
			} catch (Throwable t) {
				System.err.println("[26.3-server] server mod topo-sort warning: " + t.getMessage());
			}
		}
		java.util.List<WebLifecycleMsg.ServerModBlob> validMods = new java.util.ArrayList<>(orderedMods.size());
		for (WebLifecycleMsg.ServerModBlob mod : orderedMods) {
			if (mod != null && mod.bytes != null && mod.bytes.length > 0) {
				net.minecraft.client.web.mods.WebModDynamicRegistry.recordBlockstatePropertiesFromJar(mod.bytes);
				validMods.add(mod);
			}
		}
		int loaded = 0;
		if (validMods.size() > 1 && hasServerLoadJarBatchJs()) {
			beginServerModBatchJs();
			for (WebLifecycleMsg.ServerModBlob mod : validMods) {
				pushServerModBatchJs(mod.filename, org.teavm.jso.typedarrays.Int8Array.copyFromJavaArray(mod.bytes));
			}
			runServerModBatchJs();
			for (WebLifecycleMsg.ServerModBlob mod : validMods) {
				if (wasServerModBatchOkJs(mod.filename)) {
					loadedServerModKeys.add(mod.filename);
					if (!mod.modId.isEmpty()) {
						loadedServerModKeys.add(mod.modId);
					}
					loaded++;
				}
			}
		} else {
			for (WebLifecycleMsg.ServerModBlob mod : validMods) {
				boolean ok = loadServerModJarJs(mod.filename, org.teavm.jso.typedarrays.Int8Array.copyFromJavaArray(mod.bytes));
				if (ok) {
					loadedServerModKeys.add(mod.filename);
					if (!mod.modId.isEmpty()) {
						loadedServerModKeys.add(mod.modId);
					}
					loaded++;
				}
			}
		}
		if (loaded > 0) {
			net.minecraft.client.web.mods.WebModDynamicRegistry.drainAndRegisterFromBridge(true);
			serverModsActive = true;
			serverModsStartedOnServer = false;
			loadedServerModsFingerprint = nextFingerprint;
			WebWorkerServerHostV2.refreshServerHookFlags(true);
			System.out.println("[26.3-server] loaded " + loaded + " server-side mod(s) in worker");
		}
	}

	private static void activatePendingServerMods(final WebWorkerServer server) {
		if (pendingServerMods != null) {
			preparePendingServerMods();
		}
		if (!serverModsActive) {
			return;
		}
		if (serverModsStartedOnServer) {
			bindServerModCommands(server);
			return;
		}
		serverModsStartedOnServer = true;
		bindServerModCommands(server);
		dispatchServerModStartJs(server.serverMetaJson());
		net.minecraft.client.web.mods.WebModDynamicRegistry.drainAndRegisterFromBridge(true);
		WebWorkerServerHostV2.refreshServerHookFlags(true);
		// Re-bind in case any mod registered commands during SERVER_STARTING/SERVER_STARTED hooks.
		bindServerModCommands(server);
		for (net.minecraft.server.level.ServerPlayer p : server.getPlayerList().getPlayers()) {
			server.getPlayerList().sendPlayerPermissionLevel(p);
			onServerModPlayerJoin(p);
		}
	}

	private static void unloadServerMods() {
		serverCmdRateTokens.clear();
		loadedServerModsFingerprint = "";
		serverModsStartedOnServer = false;
		if (!serverModsActive && loadedServerModKeys.isEmpty()) {
			return;
		}
		serverModsActive = false;
		WebWorkerServerHostV2.clearServerHooks();
		registeredServerCmds.clear();
		lastBoundDispatcher = null;
		lastBoundServerCmdCount = -1;
		activeModCommandSource = null;
		activeModCommandDepth = 0;
		try {
			dispatchServerModStopJs();
		} catch (Throwable ignored) {
		}
		if (!loadedServerModKeys.isEmpty()) {
			String joined = String.join("\n", loadedServerModKeys);
			loadedServerModKeys.clear();
			try {
				unloadServerModsJs(joined);
			} catch (Throwable ignored) {
			}
		}
	}

	// ---- TerraBlender / Mod Worldgen Biome Injection ----
	private static final int MAX_TB_REGIONS = 64;
	private static final int MAX_TB_PALETTE = 4096;
	private static final int MAX_TB_POINTS_PER_REGION = 16384;
	private static final int TB_POINT_STRIDE = 14;
	private static final String TB_DEFERRED_PLACEHOLDER = "terrablender:deferred_placeholder";

	private static final class SixAxisKey {
		final long t0, t1, h0, h1, c0, c1, e0, e1, d0, d1, w0, w1;
		final int hash;

		SixAxisKey(final net.minecraft.world.level.biome.Climate.ParameterPoint pt) {
			this.t0 = pt.temperature().min();
			this.t1 = pt.temperature().max();
			this.h0 = pt.humidity().min();
			this.h1 = pt.humidity().max();
			this.c0 = pt.continentalness().min();
			this.c1 = pt.continentalness().max();
			this.e0 = pt.erosion().min();
			this.e1 = pt.erosion().max();
			this.d0 = pt.depth().min();
			this.d1 = pt.depth().max();
			this.w0 = pt.weirdness().min();
			this.w1 = pt.weirdness().max();
			long h = 0x9E3779B97F4A7C15L;
			h = mix64(h ^ t0);
			h = mix64(h ^ t1);
			h = mix64(h ^ h0);
			h = mix64(h ^ h1);
			h = mix64(h ^ c0);
			h = mix64(h ^ c1);
			h = mix64(h ^ e0);
			h = mix64(h ^ e1);
			h = mix64(h ^ d0);
			h = mix64(h ^ d1);
			h = mix64(h ^ w0);
			h = mix64(h ^ w1);
			this.hash = (int)(h ^ (h >>> 32));
		}

		@Override
		public int hashCode() {
			return this.hash;
		}

		@Override
		public boolean equals(final Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof SixAxisKey k)) {
				return false;
			}
			return t0 == k.t0 && t1 == k.t1 && h0 == k.h0 && h1 == k.h1
				&& c0 == k.c0 && c1 == k.c1 && e0 == k.e0 && e1 == k.e1
				&& d0 == k.d0 && d1 == k.d1 && w0 == k.w0 && w1 == k.w1;
		}
	}

	private static final class ParsedTerraBlenderRegion {
		final String name;
		final int weight;
		final java.util.List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> pointEntries = new java.util.ArrayList<>();
		final java.util.Map<SixAxisKey, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> pointMap = new java.util.HashMap<>();
		final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> replacements = new java.util.HashMap<>();
		net.minecraft.world.level.biome.Climate.ParameterList<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> lookupTree;
		boolean fullGrid;

		ParsedTerraBlenderRegion(final String name, final int weight) {
			this.name = name;
			this.weight = weight;
		}
	}

	private static final class ParsedTerraBlenderPayload {
		int vanillaWeight = 10;
		final java.util.List<ParsedTerraBlenderRegion> regions = new java.util.ArrayList<>();
	}

	private static long mix64(long z) {
		z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
		z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
		return z ^ (z >>> 31);
	}

	private static long mixClimatePointHash(final long worldSeed, final net.minecraft.world.level.biome.Climate.ParameterPoint pt) {
		long h = mix64(worldSeed ^ 0x517CC1B727220A95L);
		h = mix64(h ^ pt.temperature().min() ^ (pt.temperature().max() << 17));
		h = mix64(h ^ pt.humidity().min() ^ (pt.humidity().max() << 17));
		h = mix64(h ^ pt.continentalness().min() ^ (pt.continentalness().max() << 17));
		h = mix64(h ^ pt.erosion().min() ^ (pt.erosion().max() << 17));
		h = mix64(h ^ pt.depth().min() ^ (pt.depth().max() << 17));
		h = mix64(h ^ pt.weirdness().min() ^ (pt.weirdness().max() << 17));
		return h;
	}

	private static net.minecraft.world.level.biome.Climate.TargetPoint midpointOf(
			final net.minecraft.world.level.biome.Climate.ParameterPoint pt) {
		return new net.minecraft.world.level.biome.Climate.TargetPoint(
			pt.temperature().min() + ((pt.temperature().max() - pt.temperature().min()) >> 1),
			pt.humidity().min() + ((pt.humidity().max() - pt.humidity().min()) >> 1),
			pt.continentalness().min() + ((pt.continentalness().max() - pt.continentalness().min()) >> 1),
			pt.erosion().min() + ((pt.erosion().max() - pt.erosion().min()) >> 1),
			pt.depth().min() + ((pt.depth().max() - pt.depth().min()) >> 1),
			pt.weirdness().min() + ((pt.weirdness().max() - pt.weirdness().min()) >> 1)
		);
	}

	private static boolean containsTarget(
			final net.minecraft.world.level.biome.Climate.ParameterPoint pt,
			final net.minecraft.world.level.biome.Climate.TargetPoint target) {
		return pt.temperature().distance(target.temperature()) == 0L
			&& pt.humidity().distance(target.humidity()) == 0L
			&& pt.continentalness().distance(target.continentalness()) == 0L
			&& pt.erosion().distance(target.erosion()) == 0L
			&& pt.depth().distance(target.depth()) == 0L
			&& pt.weirdness().distance(target.weirdness()) == 0L;
	}

	private static String holderIdOf(final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> holder) {
		if (holder == null) {
			return "";
		}
		Optional<ResourceKey<net.minecraft.world.level.biome.Biome>> key = holder.unwrapKey();
		return key.isPresent() ? key.get().identifier().toString() : "";
	}

	private static net.minecraft.world.level.biome.Climate.Parameter makeParam(final long a, final long b) {
		return a <= b
			? new net.minecraft.world.level.biome.Climate.Parameter(a, b)
			: new net.minecraft.world.level.biome.Climate.Parameter(b, a);
	}

	private static ParsedTerraBlenderPayload parseTerraBlenderPayload(
			final String regionsJson,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById) {
		if (regionsJson == null || regionsJson.isEmpty() || biomesById == null || biomesById.isEmpty()) {
			return null;
		}
		com.google.gson.JsonElement rootEl;
		try {
			rootEl = com.google.gson.JsonParser.parseString(regionsJson);
		} catch (Throwable e) {
			System.out.println("[26.3-server] failed to parse TerraBlender regions JSON: " + e);
			return null;
		}
		if (rootEl == null || !rootEl.isJsonObject()) {
			return null;
		}
		com.google.gson.JsonObject root = rootEl.getAsJsonObject();
		ParsedTerraBlenderPayload payload = new ParsedTerraBlenderPayload();
		if (root.has("vanillaWeight") && root.get("vanillaWeight").isJsonPrimitive()) {
			try {
				payload.vanillaWeight = Math.max(1, Math.min(1000, root.get("vanillaWeight").getAsInt()));
			} catch (Throwable ignored) {
			}
		}

		@SuppressWarnings("unchecked")
		net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] paletteHolders =
			(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[]) new net.minecraft.core.Holder<?>[0];
		if (root.has("palette") && root.get("palette").isJsonArray()) {
			com.google.gson.JsonArray palArr = root.getAsJsonArray("palette");
			int palLen = Math.min(palArr.size(), MAX_TB_PALETTE);
			@SuppressWarnings("unchecked")
			net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] tmp =
				(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[]) new net.minecraft.core.Holder<?>[palLen];
			for (int i = 0; i < palLen; i++) {
				com.google.gson.JsonElement el = palArr.get(i);
				if (el != null && el.isJsonPrimitive()) {
					String id = el.getAsString();
					if (id != null && !id.isEmpty() && !TB_DEFERRED_PLACEHOLDER.equals(id)) {
						tmp[i] = biomesById.get(id);
					}
				}
			}
			paletteHolders = tmp;
		}

		if (!root.has("regions") || !root.get("regions").isJsonArray()) {
			return null;
		}
		com.google.gson.JsonArray regArr = root.getAsJsonArray("regions");
		int regCount = Math.min(regArr.size(), MAX_TB_REGIONS);
		for (int i = 0; i < regCount; i++) {
			com.google.gson.JsonElement rEl = regArr.get(i);
			if (rEl == null || !rEl.isJsonObject()) {
				continue;
			}
			com.google.gson.JsonObject rObj = rEl.getAsJsonObject();
			String name = rObj.has("name") && rObj.get("name").isJsonPrimitive()
				? rObj.get("name").getAsString() : ("region_" + i);
			int weight = 10;
			if (rObj.has("weight") && rObj.get("weight").isJsonPrimitive()) {
				try {
					weight = Math.max(0, Math.min(1000, rObj.get("weight").getAsInt()));
				} catch (Throwable ignored) {
				}
			}
			if (weight <= 0) {
				continue;
			}
			ParsedTerraBlenderRegion reg = new ParsedTerraBlenderRegion(name, weight);

			if (rObj.has("replacements") && rObj.get("replacements").isJsonObject()) {
				com.google.gson.JsonObject repObj = rObj.getAsJsonObject("replacements");
				for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : repObj.entrySet()) {
					String fromId = e.getKey();
					com.google.gson.JsonElement v = e.getValue();
					if (fromId == null || fromId.isEmpty() || v == null || !v.isJsonPrimitive()) {
						continue;
					}
					String toId = v.getAsString();
					if (toId == null || toId.isEmpty() || TB_DEFERRED_PLACEHOLDER.equals(toId)) {
						continue;
					}
					net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> target = biomesById.get(toId);
					if (target != null) {
						reg.replacements.put(fromId, target);
					}
				}
			}

			if (rObj.has("points") && rObj.get("points").isJsonArray()) {
				com.google.gson.JsonArray pts = rObj.getAsJsonArray("points");
				int count = Math.min(pts.size() / TB_POINT_STRIDE, MAX_TB_POINTS_PER_REGION);
				for (int p = 0; p < count; p++) {
					int base = p * TB_POINT_STRIDE;
					int palIdx;
					try {
						palIdx = pts.get(base + 13).getAsInt();
					} catch (Throwable ignored) {
						continue;
					}
					if (palIdx < 0 || palIdx >= paletteHolders.length) {
						continue;
					}
					net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> holder = paletteHolders[palIdx];
					if (holder == null) {
						continue;
					}
					long t0, t1, h0, h1, c0, c1, e0, e1, d0, d1, w0, w1, off;
					try {
						t0 = pts.get(base).getAsLong();
						t1 = pts.get(base + 1).getAsLong();
						h0 = pts.get(base + 2).getAsLong();
						h1 = pts.get(base + 3).getAsLong();
						c0 = pts.get(base + 4).getAsLong();
						c1 = pts.get(base + 5).getAsLong();
						e0 = pts.get(base + 6).getAsLong();
						e1 = pts.get(base + 7).getAsLong();
						d0 = pts.get(base + 8).getAsLong();
						d1 = pts.get(base + 9).getAsLong();
						w0 = pts.get(base + 10).getAsLong();
						w1 = pts.get(base + 11).getAsLong();
						off = pts.get(base + 12).getAsLong();
					} catch (Throwable ignored) {
						continue;
					}
					net.minecraft.world.level.biome.Climate.ParameterPoint pt =
						new net.minecraft.world.level.biome.Climate.ParameterPoint(
							makeParam(t0, t1), makeParam(h0, h1), makeParam(c0, c1),
							makeParam(e0, e1), makeParam(d0, d1), makeParam(w0, w1), off);
					reg.pointEntries.add(com.mojang.datafixers.util.Pair.of(pt, holder));
					reg.pointMap.put(new SixAxisKey(pt), holder);
				}
			}

			if (!reg.pointEntries.isEmpty() || !reg.replacements.isEmpty()) {
				payload.regions.add(reg);
			}
		}
		return payload.regions.isEmpty() ? null : payload;
	}

	private static net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>
			mergeNetherTerraBlenderBiomes(
				final net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> baseList,
				final ParsedTerraBlenderPayload payload,
				final long worldSeed) {
		List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> baseEntries =
			baseList.values();
		List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> out =
			new java.util.ArrayList<>(baseEntries.size() + 16);
		java.util.List<long[]> placedCoords = new java.util.ArrayList<>(baseEntries.size() + 16);
		java.util.Set<String> presentIds = new java.util.HashSet<>();
		for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> pair : baseEntries) {
			out.add(pair);
			String id = holderIdOf(pair.getSecond());
			if (!id.isEmpty()) {
				presentIds.add(id);
			}
			net.minecraft.world.level.biome.Climate.ParameterPoint pt = pair.getFirst();
			placedCoords.add(new long[] {
				pt.temperature().min() + ((pt.temperature().max() - pt.temperature().min()) >> 1),
				pt.humidity().min() + ((pt.humidity().max() - pt.humidity().min()) >> 1)
			});
		}

		// Collect unique non-vanilla Nether biomes from all regions with their highest weight and requested (t, h)
		java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> modHolders = new java.util.LinkedHashMap<>();
		java.util.Map<String, long[]> modReqCoords = new java.util.HashMap<>();
		java.util.Map<String, Integer> modBestWeight = new java.util.HashMap<>();
		for (ParsedTerraBlenderRegion r : payload.regions) {
			for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> entry : r.pointEntries) {
				String id = holderIdOf(entry.getSecond());
				if (id.isEmpty() || id.startsWith("minecraft:") || presentIds.contains(id)) {
					continue;
				}
				Integer prevW = modBestWeight.get(id);
				if (prevW == null || r.weight > prevW) {
					modHolders.put(id, entry.getSecond());
					modBestWeight.put(id, r.weight);
					net.minecraft.world.level.biome.Climate.ParameterPoint pt = entry.getFirst();
					modReqCoords.put(id, new long[] {
						pt.temperature().min() + ((pt.temperature().max() - pt.temperature().min()) >> 1),
						pt.humidity().min() + ((pt.humidity().max() - pt.humidity().min()) >> 1)
					});
				}
			}
			for (net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> target : r.replacements.values()) {
				String id = holderIdOf(target);
				if (id.isEmpty() || id.startsWith("minecraft:") || presentIds.contains(id)) {
					continue;
				}
				if (!modHolders.containsKey(id)) {
					modHolders.put(id, target);
					modBestWeight.put(id, r.weight);
					modReqCoords.put(id, new long[] { 0L, 0L });
				}
			}
		}

		if (modHolders.isEmpty()) {
			return null;
		}

		final long[][] candidateSlots = new long[][] {
			{ -3500L, -3500L }, {  3500L,  3500L }, { -3500L,  3500L }, {  3500L, -3500L },
			{ -2500L, -1800L }, {  2500L,  1800L }, { -2500L,  1800L }, {  2500L, -1800L },
			{ -4500L, -2200L }, {  4500L,  2200L }, { -2200L,  4500L }, {  2200L, -4500L },
			{ -4500L,  2200L }, {  4500L, -2200L }, { -2200L, -4500L }, {  2200L,  4500L }
		};
		net.minecraft.world.level.biome.Climate.Parameter zero = net.minecraft.world.level.biome.Climate.Parameter.point(0.0F);
		int injected = 0;
		for (java.util.Map.Entry<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> e : modHolders.entrySet()) {
			String id = e.getKey();
			long[] req = modReqCoords.get(id);
			int weight = modBestWeight.getOrDefault(id, 10);
			long bestT = req[0];
			long bestH = req[1];
			long minDistSqAtReq = minSqDist2D(bestT, bestH, placedCoords);
			if (minDistSqAtReq < 2200L * 2200L) {
				long bestScore = Long.MIN_VALUE;
				int start = (int) Long.remainderUnsigned(mix64(worldSeed ^ id.hashCode()), candidateSlots.length);
				for (int s = 0; s < candidateSlots.length; s++) {
					long[] cand = candidateSlots[(start + s) % candidateSlots.length];
					long dPlaced = minSqDist2D(cand[0], cand[1], placedCoords);
					long dReq = (cand[0] - req[0]) * (cand[0] - req[0]) + (cand[1] - req[1]) * (cand[1] - req[1]);
					// Prefer unoccupied spots well separated from existing points, secondarily close to requested (t, h)
					long score = Math.min(dPlaced, 3200L * 3200L) * 4L - dReq;
					if (score > bestScore) {
						bestScore = score;
						bestT = cand[0];
						bestH = cand[1];
					}
				}
			}
			long off = weight >= 8 ? 500L : (weight >= 4 ? 1200L : 2000L);
			net.minecraft.world.level.biome.Climate.ParameterPoint pt =
				new net.minecraft.world.level.biome.Climate.ParameterPoint(
					new net.minecraft.world.level.biome.Climate.Parameter(bestT, bestT),
					new net.minecraft.world.level.biome.Climate.Parameter(bestH, bestH),
					zero, zero, zero, zero, off);
			out.add(com.mojang.datafixers.util.Pair.of(pt, e.getValue()));
			placedCoords.add(new long[] { bestT, bestH });
			injected++;
		}
		if (injected == 0) {
			return null;
		}
		System.out.println("[26.3-server] TerraBlender injected " + injected + " Nether mod biome(s) from " + payload.regions.size() + " region(s)");
		return new net.minecraft.world.level.biome.Climate.ParameterList<>(out);
	}

	private static long minSqDist2D(final long t, final long h, final java.util.List<long[]> coords) {
		long min = Long.MAX_VALUE;
		for (long[] c : coords) {
			long dt = t - c[0];
			long dh = h - c[1];
			long d2 = dt * dt + dh * dh;
			if (d2 < min) {
				min = d2;
			}
		}
		return min;
	}

	private static boolean anyRegionCovers(
			final java.util.List<ParsedTerraBlenderRegion> regions,
			final net.minecraft.world.level.biome.Climate.TargetPoint target) {
		for (int i = 0; i < regions.size(); i++) {
			ParsedTerraBlenderRegion r = regions.get(i);
			if (r.lookupTree == null) {
				continue;
			}
			com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> hit =
				r.lookupTree.findValue(target);
			if (hit != null && containsTarget(hit.getFirst(), target)) {
				return true;
			}
		}
		return false;
	}

	static net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>
			mergeTerraBlenderParameterList(
				final net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> baseList,
				final String regionsJson,
				final long worldSeed,
				final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById,
				final boolean isNether) {
		if (baseList == null) {
			return null;
		}
		ParsedTerraBlenderPayload payload = parseTerraBlenderPayload(regionsJson, biomesById);
		if (payload == null) {
			return null;
		}
		List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> baseEntries =
			baseList.values();
		if (baseEntries.isEmpty()) {
			return null;
		}
		if (isNether || baseEntries.size() < 32) {
			return mergeNetherTerraBlenderBiomes(baseList, payload, worldSeed);
		}

		// Build per-region spatial RTree lookup indexes and identify full-grid regions (if any)
		java.util.List<ParsedTerraBlenderRegion> fullGridRegions = new java.util.ArrayList<>();
		int maxFullPoints = 0;
		for (ParsedTerraBlenderRegion r : payload.regions) {
			if (!r.pointEntries.isEmpty()) {
				List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint,
					com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>>> wrapped =
					new java.util.ArrayList<>(r.pointEntries.size());
				for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> e : r.pointEntries) {
					wrapped.add(com.mojang.datafixers.util.Pair.of(e.getFirst(), e));
				}
				r.lookupTree = new net.minecraft.world.level.biome.Climate.ParameterList<>(wrapped);
				r.fullGrid = r.pointEntries.size() >= 100;
				if (r.fullGrid) {
					fullGridRegions.add(r);
					if (r.pointEntries.size() > maxFullPoints) {
						maxFullPoints = r.pointEntries.size();
					}
				}
			}
		}

		java.util.Map<SixAxisKey, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> baseByKey =
			new java.util.HashMap<>(baseEntries.size() * 2);
		for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> pair : baseEntries) {
			baseByKey.putIfAbsent(new SixAxisKey(pair.getFirst()), pair.getSecond());
		}

		// Build the non-overlapping climate partition grid: union of all full-grid regions (preserving BoP's
		// COMMON/RARE weirdness splits even when Primary defers a cell that Secondary/Rare fills) + any
		// uncovered vanilla cells or weirdness slices, else vanilla's own base grid.
		List<net.minecraft.world.level.biome.Climate.ParameterPoint> grid = new java.util.ArrayList<>(
			!fullGridRegions.isEmpty() ? maxFullPoints + 512 : baseEntries.size());
		if (!fullGridRegions.isEmpty()) {
			java.util.Set<SixAxisKey> seen = new java.util.HashSet<>(maxFullPoints * 2);
			for (ParsedTerraBlenderRegion fg : fullGridRegions) {
				for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> e : fg.pointEntries) {
					if (seen.add(new SixAxisKey(e.getFirst()))) {
						grid.add(e.getFirst());
					}
				}
			}
			for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> pair : baseEntries) {
				net.minecraft.world.level.biome.Climate.ParameterPoint bPt = pair.getFirst();
				SixAxisKey bKey = new SixAxisKey(bPt);
				if (seen.contains(bKey)) {
					continue;
				}
				net.minecraft.world.level.biome.Climate.TargetPoint center = midpointOf(bPt);
				if (!anyRegionCovers(fullGridRegions, center)) {
					if (seen.add(bKey)) {
						grid.add(bPt);
					}
				} else if (bPt.weirdness().min() < 3500L && bPt.weirdness().max() > 3500L) {
					// Check if BoP's RARE_RARENESS_RANGE [0.35, max] half was deferred by all full-grid regions
					long rareW = 3500L + ((bPt.weirdness().max() - 3500L) >> 1);
					net.minecraft.world.level.biome.Climate.TargetPoint rareProbe = new net.minecraft.world.level.biome.Climate.TargetPoint(
						center.temperature(), center.humidity(), center.continentalness(),
						center.erosion(), center.depth(), rareW);
					if (!anyRegionCovers(fullGridRegions, rareProbe)) {
						net.minecraft.world.level.biome.Climate.ParameterPoint rareSlice =
							new net.minecraft.world.level.biome.Climate.ParameterPoint(
								bPt.temperature(), bPt.humidity(), bPt.continentalness(),
								bPt.erosion(), bPt.depth(), makeParam(3500L, bPt.weirdness().max()), bPt.offset());
						if (seen.add(new SixAxisKey(rareSlice))) {
							grid.add(rareSlice);
						}
					}
				}
			}
		} else {
			for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> pair : baseEntries) {
				grid.add(pair.getFirst());
			}
		}

		int maxCandidates = payload.regions.size() + 1;
		@SuppressWarnings("unchecked")
		net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] candHolders =
			(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[]) new net.minecraft.core.Holder<?>[maxCandidates];
		int[] candWeights = new int[maxCandidates];

		List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> merged =
			new java.util.ArrayList<>(grid.size() + 32);
		java.util.Set<String> presentBiomeIds = new java.util.HashSet<>();
		java.util.Set<String> injectedModBiomes = new java.util.HashSet<>();
		int replacedCount = 0;

		for (net.minecraft.world.level.biome.Climate.ParameterPoint pt : grid) {
			SixAxisKey key = new SixAxisKey(pt);
			net.minecraft.world.level.biome.Climate.TargetPoint center = midpointOf(pt);
			net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> vanillaHolder = baseByKey.get(key);
			if (vanillaHolder == null) {
				vanillaHolder = baseList.findValue(center);
			}
			if (vanillaHolder == null) {
				continue;
			}
			String vanillaId = holderIdOf(vanillaHolder);

			int candCount = 1;
			candHolders[0] = vanillaHolder;
			candWeights[0] = payload.vanillaWeight;
			int totalWeight = payload.vanillaWeight;
			boolean anyDifferent = false;

			for (int rIdx = 0; rIdx < payload.regions.size(); rIdx++) {
				ParsedTerraBlenderRegion r = payload.regions.get(rIdx);
				net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> regHolder = r.pointMap.get(key);
				if (regHolder == null && r.lookupTree != null) {
					com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> hit =
						r.lookupTree.findValue(center);
					if (hit != null && containsTarget(hit.getFirst(), center)) {
						regHolder = hit.getSecond();
					}
				}
				if (regHolder == null && !vanillaId.isEmpty() && !r.replacements.isEmpty()) {
					regHolder = r.replacements.get(vanillaId);
				}
				if (regHolder != null) {
					candHolders[candCount] = regHolder;
					candWeights[candCount] = r.weight;
					candCount++;
					totalWeight += r.weight;
					if (!regHolder.equals(vanillaHolder)) {
						anyDifferent = true;
					}
				}
			}

			net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> winner = vanillaHolder;
			if (anyDifferent && totalWeight > 0) {
				long h = mixClimatePointHash(worldSeed, pt);
				int pick = (int) Long.remainderUnsigned(h, totalWeight);
				for (int c = 0; c < candCount; c++) {
					if (pick < candWeights[c]) {
						winner = candHolders[c];
						break;
					}
					pick -= candWeights[c];
				}
				if (!winner.equals(vanillaHolder)) {
					replacedCount++;
				}
			}

			merged.add(com.mojang.datafixers.util.Pair.of(pt, winner));
			String winId = holderIdOf(winner);
			if (!winId.isEmpty()) {
				presentBiomeIds.add(winId);
				if (!winId.startsWith("minecraft:")) {
					injectedModBiomes.add(winId);
				}
			}
		}

		// Ensure sparse custom Region.addBiome(...) entries that did not overlap any grid midpoint are still reachable
		for (ParsedTerraBlenderRegion r : payload.regions) {
			if (r.fullGrid || r.pointEntries.isEmpty()) {
				continue;
			}
			for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> e : r.pointEntries) {
				String id = holderIdOf(e.getSecond());
				if (!id.isEmpty() && !id.startsWith("minecraft:") && presentBiomeIds.add(id)) {
					merged.add(e);
					injectedModBiomes.add(id);
					replacedCount++;
				}
			}
		}

		if (replacedCount == 0) {
			return null;
		}
		System.out.println("[26.3-server] TerraBlender injected " + injectedModBiomes.size()
			+ " mod biome(s) across " + replacedCount + "/" + merged.size()
			+ " overworld climate cells from " + payload.regions.size() + " region(s)");
		return new net.minecraft.world.level.biome.Climate.ParameterList<>(merged);
	}

	private static WorldDimensions applyModBiomeRegions(
			final WorldDimensions dimensions,
			final long worldSeed,
			final HolderLookup.Provider registries) {
		if (!serverModsActive || dimensions == null || registries == null) {
			return dimensions;
		}
		try {
			Optional<? extends HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome>> biomeLookupOpt =
				registries.lookup(Registries.BIOME);
			Optional<? extends HolderLookup.RegistryLookup<net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList>> paramLookupOpt =
				registries.lookup(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);
			HolderLookup.RegistryLookup<net.minecraft.world.level.levelgen.synth.NormalNoise> noiseLookup =
				registries.lookup(Registries.NOISE).orElse(null);
			if (biomeLookupOpt.isEmpty() || paramLookupOpt.isEmpty()) {
				return dimensions;
			}
			HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome> biomeLookup = biomeLookupOpt.get();
			HolderLookup.RegistryLookup<net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList> paramLookup = paramLookupOpt.get();

			java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById = new java.util.HashMap<>();
			StringBuilder knownCsv = new StringBuilder(4096);
			biomeLookup.listElements().forEach(ref -> {
				String id = ref.key().identifier().toString();
				biomesById.put(id, ref);
				if (knownCsv.length() > 0) {
					knownCsv.append('\n');
				}
				knownCsv.append(id);
			});
			if (biomesById.isEmpty()) {
				return dimensions;
			}
			String knownBiomesStr = knownCsv.toString();

			java.util.Map<ResourceKey<LevelStem>, LevelStem> updated = null;
			updated = maybePatchDimensionBiomes(dimensions, updated, LevelStem.OVERWORLD,
				net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists.OVERWORLD,
				"overworld", false, knownBiomesStr, biomeLookup, noiseLookup, biomesById, paramLookup, worldSeed);
			updated = maybePatchDimensionBiomes(dimensions, updated, LevelStem.NETHER,
				net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists.NETHER,
				"nether", true, knownBiomesStr, biomeLookup, noiseLookup, biomesById, paramLookup, worldSeed);
			updated = maybePatchEndDimensionBiomes(dimensions, updated, knownBiomesStr, biomeLookup, noiseLookup, biomesById, worldSeed);
			return updated != null ? new WorldDimensions(updated) : dimensions;
		} catch (Throwable e) {
			System.out.println("[26.3-server] TerraBlender biome injection failed (falling back to vanilla): " + e);
			return dimensions;
		}
	}

	private static java.util.Map<ResourceKey<LevelStem>, LevelStem> maybePatchDimensionBiomes(
			final WorldDimensions original,
			java.util.Map<ResourceKey<LevelStem>, LevelStem> updated,
			final ResourceKey<LevelStem> dimKey,
			final ResourceKey<net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList> presetKey,
			final String dimName,
			final boolean isNether,
			final String knownBiomesStr,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome> biomeLookup,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.levelgen.synth.NormalNoise> noiseLookup,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList> paramLookup,
			final long worldSeed) {
		Optional<LevelStem> stemOpt = original.get(dimKey);
		if (stemOpt.isEmpty()) {
			return updated;
		}
		LevelStem stem = stemOpt.get();
		if (!(stem.generator() instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator noiseGen)) {
			return updated;
		}
		if (!(noiseGen.getBiomeSource() instanceof net.minecraft.world.level.biome.MultiNoiseBiomeSource multiNoise)) {
			return updated;
		}
		if (!multiNoise.stable(presetKey)) {
			return updated;
		}
		String regionsJson = getTerraBlenderRegionsJsonJs(dimName, knownBiomesStr);
		net.minecraft.world.level.biome.BiomeSource nextSource = null;
		if (regionsJson != null && !regionsJson.isEmpty()) {
			Optional<net.minecraft.core.Holder.Reference<net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList>> presetHolder =
				paramLookup.get(presetKey);
			if (presetHolder.isPresent()) {
				net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> baseParams =
					presetHolder.get().value().parameters();
				nextSource = buildRegionBiomeSource(baseParams, regionsJson, worldSeed, biomesById, isNether);
			}
		}
		net.minecraft.core.Holder<net.minecraft.world.level.levelgen.NoiseGeneratorSettings> settingsHolder =
			injectModMaterialRules(noiseGen.generatorSettings(), dimName, knownBiomesStr, biomeLookup, noiseLookup, biomesById);
		if (nextSource == null && settingsHolder == noiseGen.generatorSettings()) {
			return updated;
		}
		net.minecraft.world.level.biome.BiomeSource finalSource = nextSource != null ? nextSource : noiseGen.getBiomeSource();
		net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator moddedGen =
			new net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator(finalSource, settingsHolder);
		if (updated == null) {
			updated = new java.util.LinkedHashMap<>(original.dimensions());
		}
		updated.put(dimKey, new LevelStem(stem.type(), moddedGen));
		return updated;
	}

	@org.teavm.jso.JSBody(params = { "dimType", "knownBiomesCsv" }, script = ""
		+ "try {"
		+ "  var b = self.EaglerJvmBridge;"
		+ "  if (b && typeof b.getTerraBlenderRegionsJson === 'function') {"
		+ "    var out = b.getTerraBlenderRegionsJson(String(dimType || 'overworld'), String(knownBiomesCsv || ''));"
		+ "    return typeof out === 'string' ? out : '';"
		+ "  }"
		+ "} catch (e) { try { console.warn('[26.3-server] getTerraBlenderRegionsJson failed:', e); } catch (e2) {} }"
		+ "return '';")
	private static native String getTerraBlenderRegionsJsonJs(String dimType, String knownBiomesCsv);

	private static java.util.Map<ResourceKey<LevelStem>, LevelStem> maybePatchEndDimensionBiomes(
			final WorldDimensions original,
			java.util.Map<ResourceKey<LevelStem>, LevelStem> updated,
			final String knownBiomesStr,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome> biomeLookup,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.levelgen.synth.NormalNoise> noiseLookup,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById,
			final long worldSeed) {
		Optional<LevelStem> stemOpt = original.get(LevelStem.END);
		if (stemOpt.isEmpty()) {
			return updated;
		}
		LevelStem stem = stemOpt.get();
		if (!(stem.generator() instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator noiseGen)) {
			return updated;
		}
		if (!(noiseGen.getBiomeSource() instanceof net.minecraft.world.level.biome.TheEndBiomeSource)) {
			return updated;
		}
		net.minecraft.core.Holder<net.minecraft.world.level.levelgen.NoiseGeneratorSettings> settingsHolder =
			injectModMaterialRules(noiseGen.generatorSettings(), "end", knownBiomesStr, biomeLookup, noiseLookup, biomesById);
		String endJson = getModEndBiomesJsonJs(knownBiomesStr);
		WebModEndBiomeSource moddedEnd = null;
		if (endJson != null && !endJson.isEmpty()) {
			com.google.gson.JsonElement rootEl = null;
			try {
				rootEl = com.google.gson.JsonParser.parseString(endJson);
			} catch (Throwable e) {
				System.out.println("[26.3-server] failed to parse mod End biomes JSON: " + e);
			}
			if (rootEl != null && rootEl.isJsonObject()) {
				com.google.gson.JsonObject root = rootEl.getAsJsonObject();
				net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> vEnd = biomesById.get("minecraft:the_end");
				net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> vHighlands = biomesById.get("minecraft:end_highlands");
				net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> vMidlands = biomesById.get("minecraft:end_midlands");
				net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> vIslands = biomesById.get("minecraft:small_end_islands");
				net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> vBarrens = biomesById.get("minecraft:end_barrens");
				if (vEnd != null && vHighlands != null && vMidlands != null && vIslands != null && vBarrens != null) {
					WeightedEndZone highlands = parseEndZone(root, "highlands", vHighlands, 10, biomesById);
					WeightedEndZone midlands = parseEndZone(root, "midlands", vMidlands, 10, biomesById);
					WeightedEndZone barrens = parseEndZone(root, "barrens", vBarrens, 10, biomesById);
					WeightedEndZone islands = parseEndZone(root, "islands", vIslands, 10, biomesById);
					int totalMod = highlands.modCount + midlands.modCount + barrens.modCount + islands.modCount;
					if (totalMod > 0) {
						moddedEnd = new WebModEndBiomeSource(vEnd, highlands, midlands, islands, barrens, worldSeed);
						System.out.println("[26.3-server] injected " + totalMod + " mod End biome(s) (highlands="
							+ highlands.modCount + ", midlands=" + midlands.modCount + ", barrens=" + barrens.modCount
							+ ", islands=" + islands.modCount + ")");
					}
				}
			}
		}
		if (moddedEnd == null && settingsHolder == noiseGen.generatorSettings()) {
			return updated;
		}
		net.minecraft.world.level.biome.BiomeSource finalSource = moddedEnd != null ? moddedEnd : noiseGen.getBiomeSource();
		net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator moddedGen =
			new net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator(finalSource, settingsHolder);
		if (updated == null) {
			updated = new java.util.LinkedHashMap<>(original.dimensions());
		}
		updated.put(LevelStem.END, new LevelStem(stem.type(), moddedGen));
		return updated;
	}
	private static final class WeightedEndZone {
		final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] holders;
		final int[] cumWeights;
		final int totalWeight;
		final int modCount;

		WeightedEndZone(
				final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] holders,
				final int[] cumWeights,
				final int totalWeight,
				final int modCount) {
			this.holders = holders;
			this.cumWeights = cumWeights;
			this.totalWeight = totalWeight;
			this.modCount = modCount;
		}

		net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> pick(final long hash) {
			if (holders.length <= 1 || totalWeight <= 0) {
				return holders[0];
			}
			int r = (int) Long.remainderUnsigned(hash, totalWeight);
			for (int i = 0; i < cumWeights.length; i++) {
				if (r < cumWeights[i]) {
					return holders[i];
				}
			}
			return holders[0];
		}
	}

	@SuppressWarnings("unchecked")
	private static WeightedEndZone parseEndZone(
			final com.google.gson.JsonObject root,
			final String key,
			final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> vanillaHolder,
			final int vanillaWeight,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById) {
		java.util.List<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> hs = new java.util.ArrayList<>();
		java.util.List<Integer> ws = new java.util.ArrayList<>();
		hs.add(vanillaHolder);
		ws.add(vanillaWeight);
		int modCount = 0;
		if (root.has(key) && root.get(key).isJsonArray()) {
			com.google.gson.JsonArray arr = root.getAsJsonArray(key);
			for (int i = 0; i < arr.size(); i++) {
				com.google.gson.JsonElement el = arr.get(i);
				if (el == null || !el.isJsonObject()) {
					continue;
				}
				com.google.gson.JsonObject o = el.getAsJsonObject();
				String id = o.has("id") && o.get("id").isJsonPrimitive() ? o.get("id").getAsString() : "";
				int w = o.has("weight") && o.get("weight").isJsonPrimitive() ? Math.max(1, Math.min(1000, o.get("weight").getAsInt())) : 1;
				net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> h = biomesById.get(id);
				if (h != null) {
					hs.add(h);
					ws.add(w);
					modCount++;
				}
			}
		}
		net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] hArr =
			(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[]) new net.minecraft.core.Holder<?>[hs.size()];
		int[] cw = new int[hs.size()];
		int acc = 0;
		for (int i = 0; i < hs.size(); i++) {
			hArr[i] = hs.get(i);
			acc += ws.get(i);
			cw[i] = acc;
		}
		return new WeightedEndZone(hArr, cw, acc, modCount);
	}

	private static final class WebModEndBiomeSource extends net.minecraft.world.level.biome.BiomeSource {
		private static final int CELL_QUARTS = 64; // ~256-block coherent End biome regions
		private final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> end;
		private final WeightedEndZone highlands;
		private final WeightedEndZone midlands;
		private final WeightedEndZone islands;
		private final WeightedEndZone barrens;
		private final long seed;

		WebModEndBiomeSource(
				final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> end,
				final WeightedEndZone highlands,
				final WeightedEndZone midlands,
				final WeightedEndZone islands,
				final WeightedEndZone barrens,
				final long seed) {
			this.end = end;
			this.highlands = highlands;
			this.midlands = midlands;
			this.islands = islands;
			this.barrens = barrens;
			this.seed = seed;
		}

		@Override
		protected com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.biome.BiomeSource> codec() {
			return net.minecraft.world.level.biome.TheEndBiomeSource.CODEC;
		}

		@Override
		protected java.util.stream.Stream<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> collectPossibleBiomes() {
			java.util.List<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> all = new java.util.ArrayList<>();
			all.add(this.end);
			for (net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> h : highlands.holders) all.add(h);
			for (net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> h : midlands.holders) all.add(h);
			for (net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> h : islands.holders) all.add(h);
			for (net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> h : barrens.holders) all.add(h);
			return all.stream();
		}

		private long voronoiCellHash(final int quartX, final int quartZ, final long salt) {
			int cx = Math.floorDiv(quartX, CELL_QUARTS);
			int cz = Math.floorDiv(quartZ, CELL_QUARTS);
			long bestDist = Long.MAX_VALUE;
			long bestHash = 0L;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					int nx = cx + dx;
					int nz = cz + dz;
					long h = mix64(seed ^ salt ^ ((long) nx * 341873128712L) ^ ((long) nz * 132897987541L));
					int jx = nx * CELL_QUARTS + (int) Long.remainderUnsigned(h, CELL_QUARTS);
					int jz = nz * CELL_QUARTS + (int) Long.remainderUnsigned(mix64(h ^ 0x9E3779B97F4A7C15L), CELL_QUARTS);
					long ddx = (long) quartX - jx;
					long ddz = (long) quartZ - jz;
					long d2 = ddx * ddx + ddz * ddz;
					if (d2 < bestDist) {
						bestDist = d2;
						bestHash = h;
					}
				}
			}
			return bestHash;
		}

		@Override
		public net.minecraft.world.level.biome.BiomeResolver createResolver(
				final net.minecraft.world.level.biome.Climate.Sampler sampler) {
			return (quartX, quartY, quartZ) -> {
				int blockX = net.minecraft.core.QuartPos.toBlock(quartX);
				int blockY = net.minecraft.core.QuartPos.toBlock(quartY);
				int blockZ = net.minecraft.core.QuartPos.toBlock(quartZ);
				int chunkX = net.minecraft.core.SectionPos.blockToSectionCoord(blockX);
				int chunkZ = net.minecraft.core.SectionPos.blockToSectionCoord(blockZ);
				if ((long) chunkX * chunkX + (long) chunkZ * chunkZ <= 4096L) {
					return this.end;
				}
				int weirdBlockX = (chunkX * 2 + 1) * 8;
				int weirdBlockZ = (chunkZ * 2 + 1) * 8;
				double heightValue = sampler.erosion().sampleValue(weirdBlockX, blockY, weirdBlockZ);
				if (heightValue > 0.25) {
					return highlands.pick(voronoiCellHash(quartX, quartZ, 0x1111111111111111L));
				}
				if (heightValue >= -0.0625) {
					if (midlands.modCount > 0) {
						return midlands.pick(voronoiCellHash(quartX, quartZ, 0x2222222222222222L));
					}
					// When mods only register End highlands (e.g. TerraBlender EndBiomeRegistry),
					// keep the entire outer island coherent with its highlands biome so surface rules
					// and features cover the whole island instead of a tiny peak surrounded by vanilla stone.
					net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> hi =
						highlands.pick(voronoiCellHash(quartX, quartZ, 0x1111111111111111L));
					return hi == highlands.holders[0] ? midlands.holders[0] : hi;
				}
				if (heightValue < -0.21875) {
					return islands.pick(voronoiCellHash(quartX, quartZ, 0x3333333333333333L));
				}
				return barrens.pick(voronoiCellHash(quartX, quartZ, 0x4444444444444444L));
			};
		}
	}

	private static WebModRegionBiomeSource buildRegionBiomeSource(
			final net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> baseList,
			final String regionsJson,
			final long worldSeed,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById,
			final boolean isNether) {
		ParsedTerraBlenderPayload payload = parseTerraBlenderPayload(regionsJson, biomesById);
		if (payload == null || payload.regions.isEmpty()) {
			return null;
		}
		java.util.List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> baseEntries =
			baseList.values();
		java.util.List<net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> regionLists = new java.util.ArrayList<>();
		java.util.List<Integer> regionWeights = new java.util.ArrayList<>();
		int totalModWeight = 0;
		java.util.Set<String> uniqueModBiomes = new java.util.HashSet<>();
		for (ParsedTerraBlenderRegion r : payload.regions) {
			java.util.List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> entries;
			if (isNether || r.pointEntries.size() >= Math.max(32, baseEntries.size() / 2)) {
				entries = r.pointEntries;
			} else if (!r.replacements.isEmpty() || !r.pointEntries.isEmpty()) {
				entries = new java.util.ArrayList<>(baseEntries.size() + r.pointEntries.size());
				for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> be : baseEntries) {
					String baseId = holderIdOf(be.getSecond());
					net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> rep = r.replacements.get(baseId);
					entries.add(rep != null ? com.mojang.datafixers.util.Pair.of(be.getFirst(), rep) : be);
				}
				entries.addAll(r.pointEntries);
			} else {
				continue;
			}
			if (entries.isEmpty()) {
				continue;
			}
			boolean hasMod = false;
			for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> entry : entries) {
				String bid = holderIdOf(entry.getSecond());
				if (!bid.isEmpty() && !bid.startsWith("minecraft:")) {
					hasMod = true;
					uniqueModBiomes.add(bid);
				}
			}
			if (!hasMod) {
				continue;
			}
			regionLists.add(new net.minecraft.world.level.biome.Climate.ParameterList<>(entries));
			int w = Math.max(2, r.weight);
			regionWeights.add(w);
			totalModWeight += w;
		}
		if (regionLists.isEmpty()) {
			return null;
		}
		// Add vanilla region with balanced weight so modded regions (including rare regions)
		// are never drowned out when mod configs default to low weights.
		int vanillaW = Math.max(2, Math.min(payload.vanillaWeight, Math.max(4, totalModWeight)));
		regionLists.add(0, baseList);
		regionWeights.add(0, vanillaW);
		int cellQuarts = isNether ? 56 : 128;
		System.out.println("[26.3-server] TerraBlender Voronoi " + (isNether ? "Nether" : "Overworld") + " source: "
			+ uniqueModBiomes.size() + " mod biome(s) across " + (regionLists.size() - 1)
			+ " mod region(s) (vanillaW=" + vanillaW + ", modW=" + totalModWeight + ", cellQuarts=" + cellQuarts + ")");
		return new WebModRegionBiomeSource(regionLists, regionWeights, worldSeed, cellQuarts);
	}

	private static final class WebModRegionBiomeSource extends net.minecraft.world.level.biome.BiomeSource {
		private final java.util.List<net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> regions;
		private final int[] cumWeights;
		private final int totalWeight;
		private final long seed;
		private final int cellQuarts;

		WebModRegionBiomeSource(
				final java.util.List<net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> regions,
				final java.util.List<Integer> weights,
				final long seed,
				final int cellQuarts) {
			this.regions = regions;
			this.cumWeights = new int[regions.size()];
			int acc = 0;
			for (int i = 0; i < regions.size(); i++) {
				acc += Math.max(1, weights.get(i));
				this.cumWeights[i] = acc;
			}
			this.totalWeight = Math.max(1, acc);
			this.seed = seed;
			this.cellQuarts = Math.max(16, cellQuarts);
		}

		@Override
		protected com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.biome.BiomeSource> codec() {
			return net.minecraft.world.level.biome.MultiNoiseBiomeSource.CODEC;
		}

		@Override
		protected java.util.stream.Stream<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> collectPossibleBiomes() {
			java.util.List<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> all = new java.util.ArrayList<>();
			for (net.minecraft.world.level.biome.Climate.ParameterList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> pl : regions) {
				for (com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> p : pl.values()) {
					all.add(p.getSecond());
				}
			}
			return all.stream();
		}

		private int pickRegionIndex(final int quartX, final int quartZ) {
			int cx = Math.floorDiv(quartX, cellQuarts);
			int cz = Math.floorDiv(quartZ, cellQuarts);
			long bestDist = Long.MAX_VALUE;
			long bestHash = 0L;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					int nx = cx + dx;
					int nz = cz + dz;
					long h = mix64(seed ^ 0x517CC1B727220A95L ^ ((long) nx * 341873128712L) ^ ((long) nz * 132897987541L));
					int jx = nx * cellQuarts + (int) Long.remainderUnsigned(h, cellQuarts);
					int jz = nz * cellQuarts + (int) Long.remainderUnsigned(mix64(h ^ 0x9E3779B97F4A7C15L), cellQuarts);
					long ddx = (long) quartX - jx;
					long ddz = (long) quartZ - jz;
					long d2 = ddx * ddx + ddz * ddz;
					if (d2 < bestDist) {
						bestDist = d2;
						bestHash = h;
					}
				}
			}
			int r = (int) Long.remainderUnsigned(bestHash, totalWeight);
			for (int i = 0; i < cumWeights.length; i++) {
				if (r < cumWeights[i]) {
					return i;
				}
			}
			return 0;
		}

		@Override
		public net.minecraft.world.level.biome.BiomeResolver createResolver(
				final net.minecraft.world.level.biome.Climate.Sampler sampler) {
			return (quartX, quartY, quartZ) -> {
				int rIdx = pickRegionIndex(quartX, quartZ);
				return regions.get(rIdx).findValue(sampler.sample(quartX, quartY, quartZ));
			};
		}
	}

	private static net.minecraft.core.Holder<net.minecraft.world.level.levelgen.NoiseGeneratorSettings> injectModMaterialRules(
			final net.minecraft.core.Holder<net.minecraft.world.level.levelgen.NoiseGeneratorSettings> baseHolder,
			final String dimName,
			final String knownBiomesStr,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome> biomeLookup,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.levelgen.synth.NormalNoise> noiseLookup,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById) {
		if (baseHolder == null || !baseHolder.isBound()) {
			return baseHolder;
		}
		String rulesJson = getModMaterialRulesJsonJs(dimName, knownBiomesStr);
		if (rulesJson == null || rulesJson.isEmpty()) {
			return baseHolder;
		}
		try {
			com.google.gson.JsonElement rootEl = com.google.gson.JsonParser.parseString(rulesJson);
			if (rootEl == null || !rootEl.isJsonArray()) {
				return baseHolder;
			}
			com.google.gson.JsonArray arr = rootEl.getAsJsonArray();
			java.util.List<net.minecraft.world.level.levelgen.material.rule.MaterialRule> modRules = new java.util.ArrayList<>();
			for (int i = 0; i < arr.size(); i++) {
				com.google.gson.JsonElement el = arr.get(i);
				if (el == null || !el.isJsonObject()) {
					continue;
				}
				com.google.gson.JsonObject entry = el.getAsJsonObject();
				String modId = entry.has("modId") && entry.get("modId").isJsonPrimitive() ? entry.get("modId").getAsString() : "";
				if (modId.isEmpty() || !entry.has("rule") || !entry.get("rule").isJsonObject()) {
					continue;
				}
				net.minecraft.world.level.levelgen.material.rule.MaterialRule built =
					rebuildMaterialRule(entry.getAsJsonObject("rule"), biomeLookup, noiseLookup, biomesById);
				if (built == null) {
					continue;
				}
				// Guard each mod's rule to ONLY apply inside biomes owned by that mod's namespace,
				// matching TerraBlender's namespaced rule dispatch so catch-all fallbacks (like NETHERRACK)
				// never overwrite vanilla biomes.
				java.util.List<ResourceKey<net.minecraft.world.level.biome.Biome>> nsKeys = new java.util.ArrayList<>();
				String prefix = modId + ":";
				for (String bid : biomesById.keySet()) {
					if (bid.startsWith(prefix)) {
						Identifier loc = Identifier.tryParse(bid);
						if (loc != null) {
							nsKeys.add(ResourceKey.create(Registries.BIOME, loc));
						}
					}
				}
				if (nsKeys.isEmpty()) {
					continue;
				}
				@SuppressWarnings("unchecked")
				ResourceKey<net.minecraft.world.level.biome.Biome>[] keyArr =
					(ResourceKey<net.minecraft.world.level.biome.Biome>[]) nsKeys.toArray(new ResourceKey<?>[0]);
				modRules.add(net.minecraft.world.level.levelgen.material.MaterialRules.ifTrue(
					net.minecraft.world.level.levelgen.material.MaterialRules.isBiome(biomeLookup, keyArr), built));
			}
			if (modRules.isEmpty()) {
				return baseHolder;
			}
			net.minecraft.world.level.levelgen.NoiseGeneratorSettings base = baseHolder.value();
			modRules.add(base.materialRule().value());
			net.minecraft.world.level.levelgen.material.rule.MaterialRule combined =
				net.minecraft.world.level.levelgen.material.MaterialRules.sequence(modRules);
			net.minecraft.world.level.levelgen.NoiseGeneratorSettings next = new net.minecraft.world.level.levelgen.NoiseGeneratorSettings(
				base.noiseSettings(),
				base.defaultBlock(),
				base.defaultFluid(),
				base.noiseRouter(),
				net.minecraft.core.Holder.direct(combined),
				base.spawnTarget(),
				base.seaLevel(),
				base.disableMobGeneration(),
				base.aquifers(),
				base.useLegacyRandomSource(),
				base.debugFunctions()
			);
			System.out.println("[26.3-server] TerraBlender injected " + (modRules.size() - 1)
				+ " mod MaterialRule set(s) into " + dimName);
			return net.minecraft.core.Holder.direct(next);
		} catch (Throwable t) {
			System.out.println("[26.3-server] MaterialRule injection failed for " + dimName + ": " + t);
			return baseHolder;
		}
	}

	private static net.minecraft.world.level.levelgen.material.rule.MaterialRule rebuildMaterialRule(
			final com.google.gson.JsonObject obj,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome> biomeLookup,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.levelgen.synth.NormalNoise> noiseLookup,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById) {
		if (obj == null || !obj.has("t") || !obj.get("t").isJsonPrimitive()) {
			return null;
		}
		String t = obj.get("t").getAsString();
		return switch (t) {
			case "state" -> {
				String bid = obj.has("id") && obj.get("id").isJsonPrimitive() ? obj.get("id").getAsString() : "";
				Identifier loc = Identifier.tryParse(bid);
				if (loc == null || !net.minecraft.core.registries.BuiltInRegistries.BLOCK.containsKey(loc)) {
					yield null;
				}
				net.minecraft.world.level.block.Block blk = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(loc);
				net.minecraft.world.level.block.state.BlockState st = blk.defaultBlockState();
				yield net.minecraft.world.level.levelgen.material.MaterialRules.state(st);
			}
			case "seq" -> {
				if (!obj.has("rules") || !obj.get("rules").isJsonArray()) {
					yield null;
				}
				com.google.gson.JsonArray arr = obj.getAsJsonArray("rules");
				java.util.List<net.minecraft.world.level.levelgen.material.rule.MaterialRule> kids = new java.util.ArrayList<>(arr.size());
				for (int i = 0; i < arr.size(); i++) {
					com.google.gson.JsonElement ke = arr.get(i);
					if (ke != null && ke.isJsonObject()) {
						net.minecraft.world.level.levelgen.material.rule.MaterialRule sub =
							rebuildMaterialRule(ke.getAsJsonObject(), biomeLookup, noiseLookup, biomesById);
						if (sub != null) {
							kids.add(sub);
						}
					}
				}
				if (kids.isEmpty()) yield null;
				if (kids.size() == 1) yield kids.get(0);
				yield net.minecraft.world.level.levelgen.material.MaterialRules.sequence(kids);
			}
			case "if" -> {
				if (!obj.has("c") || !obj.get("c").isJsonObject() || !obj.has("r") || !obj.get("r").isJsonObject()) {
					yield null;
				}
				net.minecraft.world.level.levelgen.material.condition.MaterialCondition c =
					rebuildMaterialCondition(obj.getAsJsonObject("c"), biomeLookup, noiseLookup, biomesById);
				net.minecraft.world.level.levelgen.material.rule.MaterialRule r =
					rebuildMaterialRule(obj.getAsJsonObject("r"), biomeLookup, noiseLookup, biomesById);
				if (c == null || r == null) yield null;
				yield net.minecraft.world.level.levelgen.material.MaterialRules.ifTrue(c, r);
			}
			case "bandlands" -> net.minecraft.world.level.levelgen.material.MaterialRules.bandlands();
			default -> null;
		};
	}

	private static net.minecraft.world.level.levelgen.material.condition.MaterialCondition rebuildMaterialCondition(
			final com.google.gson.JsonObject obj,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome> biomeLookup,
			final HolderLookup.RegistryLookup<net.minecraft.world.level.levelgen.synth.NormalNoise> noiseLookup,
			final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomesById) {
		if (obj == null || !obj.has("t") || !obj.get("t").isJsonPrimitive()) {
			return null;
		}
		String t = obj.get("t").getAsString();
		return switch (t) {
			case "not" -> {
				if (!obj.has("c") || !obj.get("c").isJsonObject()) yield null;
				net.minecraft.world.level.levelgen.material.condition.MaterialCondition inner =
					rebuildMaterialCondition(obj.getAsJsonObject("c"), biomeLookup, noiseLookup, biomesById);
				yield inner != null ? net.minecraft.world.level.levelgen.material.MaterialRules.not(inner) : null;
			}
			case "biome" -> {
				if (!obj.has("ids") || !obj.get("ids").isJsonArray()) yield null;
				com.google.gson.JsonArray arr = obj.getAsJsonArray("ids");
				java.util.List<ResourceKey<net.minecraft.world.level.biome.Biome>> keys = new java.util.ArrayList<>();
				for (int i = 0; i < arr.size(); i++) {
					com.google.gson.JsonElement je = arr.get(i);
					if (je != null && je.isJsonPrimitive()) {
						String bid = je.getAsString();
						if (biomesById.containsKey(bid)) {
							Identifier loc = Identifier.tryParse(bid);
							if (loc != null) {
								keys.add(ResourceKey.create(Registries.BIOME, loc));
							}
						}
					}
				}
				if (keys.isEmpty()) yield null;
				@SuppressWarnings("unchecked")
				ResourceKey<net.minecraft.world.level.biome.Biome>[] keyArr =
					(ResourceKey<net.minecraft.world.level.biome.Biome>[]) keys.toArray(new ResourceKey<?>[0]);
				yield net.minecraft.world.level.levelgen.material.MaterialRules.isBiome(biomeLookup, keyArr);
			}
			case "stone_depth" -> {
				int off = obj.has("off") ? obj.get("off").getAsInt() : 0;
				boolean add = obj.has("add") && obj.get("add").getAsBoolean();
				int sec = obj.has("sec") ? obj.get("sec").getAsInt() : 0;
				String surf = obj.has("surf") ? obj.get("surf").getAsString() : "FLOOR";
				net.minecraft.world.level.levelgen.placement.CaveSurface cs =
					"CEILING".equalsIgnoreCase(surf)
						? net.minecraft.world.level.levelgen.placement.CaveSurface.CEILING
						: net.minecraft.world.level.levelgen.placement.CaveSurface.FLOOR;
				yield net.minecraft.world.level.levelgen.material.MaterialRules.stoneDepthCheck(off, add, sec, cs);
			}
			case "above_prelim" -> net.minecraft.world.level.levelgen.material.MaterialRules.abovePreliminarySurface();
			case "steep" -> net.minecraft.world.level.levelgen.material.MaterialRules.steep();
			case "hole" -> net.minecraft.world.level.levelgen.material.MaterialRules.hole();
			case "temp" -> net.minecraft.world.level.levelgen.material.MaterialRules.temperature();
			case "y_block" -> net.minecraft.world.level.levelgen.material.MaterialRules.yBlockCheck(
				parseVerticalAnchor(obj.getAsJsonObject("a")), obj.has("m") ? obj.get("m").getAsInt() : 0);
			case "y_start" -> net.minecraft.world.level.levelgen.material.MaterialRules.yStartCheck(
				parseVerticalAnchor(obj.getAsJsonObject("a")), obj.has("m") ? obj.get("m").getAsInt() : 0);
			case "water_block" -> net.minecraft.world.level.levelgen.material.MaterialRules.waterBlockCheck(
				obj.has("off") ? obj.get("off").getAsInt() : 0, obj.has("m") ? obj.get("m").getAsInt() : 0);
			case "water_start" -> net.minecraft.world.level.levelgen.material.MaterialRules.waterStartCheck(
				obj.has("off") ? obj.get("off").getAsInt() : 0, obj.has("m") ? obj.get("m").getAsInt() : 0);
			case "vgrad" -> {
				String name = obj.has("name") ? obj.get("name").getAsString() : "gradient";
				yield net.minecraft.world.level.levelgen.material.MaterialRules.verticalGradient(
					name, parseVerticalAnchor(obj.getAsJsonObject("lo")), parseVerticalAnchor(obj.getAsJsonObject("hi")));
			}
			case "noise2d", "noise3d" -> {
				String nid = obj.has("noise") ? obj.get("noise").getAsString() : "minecraft:surface";
				if ("minecraft:swamp".equals(nid)) nid = "minecraft:surface_swamp";
				else if ("minecraft:shift".equals(nid)) nid = "minecraft:offset";
				else if ("minecraft:temperature_nether".equals(nid)) nid = "minecraft:nether/temperature";
				else if ("minecraft:vegetation_nether".equals(nid)) nid = "minecraft:nether/vegetation";
				Identifier nLoc = Identifier.tryParse(nid);
				if (nLoc == null) nLoc = Identifier.withDefaultNamespace("surface");
				ResourceKey<net.minecraft.world.level.levelgen.synth.NormalNoise> nk =
					ResourceKey.create(Registries.NOISE, nLoc);
				if (noiseLookup != null && noiseLookup.get(nk).isEmpty()) {
					nk = net.minecraft.world.level.levelgen.Noises.SURFACE;
				}
				double lo = obj.has("min") ? obj.get("min").getAsDouble() : 0.0;
				double hi = obj.has("max") ? obj.get("max").getAsDouble() : Double.MAX_VALUE;
				yield "noise3d".equals(t)
					? net.minecraft.world.level.levelgen.material.MaterialRules.noiseCondition3d(nk, lo, hi)
					: net.minecraft.world.level.levelgen.material.MaterialRules.noiseCondition2d(nk, lo, hi);
			}
			default -> null;
		};
	}

	private static net.minecraft.world.level.levelgen.VerticalAnchor parseVerticalAnchor(final com.google.gson.JsonObject a) {
		if (a == null) {
			return net.minecraft.world.level.levelgen.VerticalAnchor.absolute(0);
		}
		String k = a.has("k") ? a.get("k").getAsString() : "abs";
		int v = a.has("v") ? a.get("v").getAsInt() : 0;
		if ("bot".equals(k)) return net.minecraft.world.level.levelgen.VerticalAnchor.aboveBottom(v);
		if ("top".equals(k)) return net.minecraft.world.level.levelgen.VerticalAnchor.belowTop(v);
		return net.minecraft.world.level.levelgen.VerticalAnchor.absolute(v);
	}

	@org.teavm.jso.JSBody(params = { "knownBiomesCsv" }, script = ""
		+ "try {"
		+ "  var b = self.EaglerJvmBridge;"
		+ "  if (b && typeof b.getModEndBiomesJson === 'function') {"
		+ "    var out = b.getModEndBiomesJson(String(knownBiomesCsv || ''));"
		+ "    return typeof out === 'string' ? out : '';"
		+ "  }"
		+ "} catch (e) { try { console.warn('[26.3-server] getModEndBiomesJson failed:', e); } catch (e2) {} }"
		+ "return '';")
	private static native String getModEndBiomesJsonJs(String knownBiomesCsv);

	@org.teavm.jso.JSBody(params = { "dimType", "knownBiomesCsv" }, script = ""
		+ "try {"
		+ "  var b = self.EaglerJvmBridge;"
		+ "  if (b && typeof b.getModMaterialRulesJson === 'function') {"
		+ "    var out = b.getModMaterialRulesJson(String(dimType || 'overworld'), String(knownBiomesCsv || ''));"
		+ "    return typeof out === 'string' ? out : '';"
		+ "  }"
		+ "} catch (e) { try { console.warn('[26.3-server] getModMaterialRulesJson failed:', e); } catch (e2) {} }"
		+ "return '';")
	private static native String getModMaterialRulesJsonJs(String dimType, String knownBiomesCsv);
	static int permissionLevelOf(final PermissionSet perms) {
		if (perms == null) {
			return 0;
		}
		if (perms.hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_OWNER)) {
			return 4;
		}
		if (perms.hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_ADMIN)) {
			return 3;
		}
		if (perms.hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER)) {
			return 2;
		}
		if (perms.hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_MODERATOR)) {
			return 1;
		}
		return 0;
	}

	private static String sanitizeCommandToken(final String raw) {
		if (raw == null) {
			return "";
		}
		String s = raw.trim();
		// Brigadier literals may themselves begin with a slash.
		if (s.isEmpty() || s.length() > 64) {
			return "";
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c <= 0x20 || c >= 0x7F) {
				return "";
			}
		}
		return s;
	}

	private static String rewriteLeadingAlias(final String rawInput, final String aliasToken, final String canonicalRoot) {
		String s = rawInput == null ? "" : rawInput.trim();
		if (aliasToken == null || canonicalRoot == null || aliasToken.equals(canonicalRoot)) {
			return s;
		}
		if (s.equals(aliasToken)) {
			return canonicalRoot;
		}
		if (s.startsWith(aliasToken) && s.length() > aliasToken.length() && Character.isWhitespace(s.charAt(aliasToken.length()))) {
			return canonicalRoot + s.substring(aliasToken.length());
		}
		return s;
	}

	private static <S> void attachModCommandChildren(
			final com.mojang.brigadier.builder.ArgumentBuilder<S, ?> parent,
			final com.google.gson.JsonArray children,
			final int depth,
			final int[] nodeBudget,
			final String aliasToken,
			final String canonicalRoot,
			final java.util.function.Supplier<java.util.List<String>> onlinePlayersFn,
			final java.util.function.BiFunction<String, S, Integer> executor) {
		boolean addedArgChild = false;
		boolean addedGreedyChild = false;
		java.util.Set<String> seenNames = new java.util.HashSet<>();
		if (children != null && depth < MAX_CMD_TREE_DEPTH && nodeBudget[0] > 0) {
			for (int i = 0; i < children.size() && nodeBudget[0] > 0; i++) {
				com.google.gson.JsonElement el = children.get(i);
				if (el == null || !el.isJsonObject()) {
					continue;
				}
				com.google.gson.JsonObject obj = el.getAsJsonObject();
				String name = obj.has("name") && obj.get("name").isJsonPrimitive()
					? sanitizeCommandToken(obj.get("name").getAsString()) : "";
				if (name.isEmpty() || !seenNames.add(name)) {
					continue;
				}
				String type = obj.has("type") && obj.get("type").isJsonPrimitive()
					? obj.get("type").getAsString().trim().toLowerCase(java.util.Locale.ROOT) : "literal";
				com.google.gson.JsonArray subChildren = obj.has("children") && obj.get("children").isJsonArray()
					? obj.getAsJsonArray("children") : null;
				nodeBudget[0]--;
				if ("literal".equals(type)) {
					com.mojang.brigadier.builder.LiteralArgumentBuilder<S> lit =
						com.mojang.brigadier.builder.LiteralArgumentBuilder.<S>literal(name)
							.executes(ctx -> executor.apply(rewriteLeadingAlias(ctx.getInput(), aliasToken, canonicalRoot), ctx.getSource()));
					attachModCommandChildren(lit, subChildren, depth + 1, nodeBudget, aliasToken, canonicalRoot, onlinePlayersFn, executor);
					parent.then(lit);
				} else {
					boolean isGreedy = "greedy".equals(type) || "greedy_string".equals(type) || "message".equals(type);
					if (isGreedy && addedGreedyChild) {
						continue;
					}
					com.mojang.brigadier.arguments.ArgumentType<?> argType = switch (type) {
						case "greedy", "greedy_string", "message" -> com.mojang.brigadier.arguments.StringArgumentType.greedyString();
						case "string" -> com.mojang.brigadier.arguments.StringArgumentType.string();
						case "bool", "boolean" -> com.mojang.brigadier.arguments.BoolArgumentType.bool();
						case "int", "integer" -> com.mojang.brigadier.arguments.IntegerArgumentType.integer();
						case "float", "double", "number" -> com.mojang.brigadier.arguments.DoubleArgumentType.doubleArg();
						default -> com.mojang.brigadier.arguments.StringArgumentType.word();
					};
					com.mojang.brigadier.builder.RequiredArgumentBuilder<S, ?> arg =
						com.mojang.brigadier.builder.RequiredArgumentBuilder.<S, Object>argument(name, castArgType(argType))
							.executes(ctx -> executor.apply(rewriteLeadingAlias(ctx.getInput(), aliasToken, canonicalRoot), ctx.getSource()));
					java.util.List<String> staticOpts = null;
					if (obj.has("suggestions") && obj.get("suggestions").isJsonArray()) {
						com.google.gson.JsonArray sArr = obj.getAsJsonArray("suggestions");
						int lim = Math.min(sArr.size(), MAX_CMD_SUGGESTIONS);
						staticOpts = new java.util.ArrayList<>(lim);
						for (int si = 0; si < lim; si++) {
							com.google.gson.JsonElement se = sArr.get(si);
							if (se != null && se.isJsonPrimitive()) {
								String sv = se.getAsString();
								if (sv != null && !sv.isEmpty() && sv.length() <= 64) {
									staticOpts.add(sv);
								}
							}
						}
					}
					if ("player".equals(type) || "entity".equals(type) || "players".equals(type) || "entities".equals(type)) {
						final java.util.List<String> extraOpts = staticOpts;
						arg.suggests((ctx, builder) -> {
							String rem = builder.getRemaining().toLowerCase(java.util.Locale.ROOT);
							if (onlinePlayersFn != null) {
								java.util.List<String> players = onlinePlayersFn.get();
								if (players != null) {
									for (String pn : players) {
										if (pn != null && pn.toLowerCase(java.util.Locale.ROOT).startsWith(rem)) {
											builder.suggest(pn);
										}
									}
								}
							}
							if (extraOpts != null) {
								for (String opt : extraOpts) {
									if (opt.toLowerCase(java.util.Locale.ROOT).startsWith(rem)) {
										builder.suggest(opt);
									}
								}
							}
							return builder.buildFuture();
						});
					} else if (staticOpts != null && !staticOpts.isEmpty()) {
						final java.util.List<String> opts = staticOpts;
						arg.suggests((ctx, builder) -> {
							String rem = builder.getRemaining().toLowerCase(java.util.Locale.ROOT);
							for (String opt : opts) {
								if (opt.toLowerCase(java.util.Locale.ROOT).startsWith(rem)) {
									builder.suggest(opt);
								}
							}
							return builder.buildFuture();
						});
					}
					if (!isGreedy) {
						attachModCommandChildren(arg, subChildren, depth + 1, nodeBudget, aliasToken, canonicalRoot, onlinePlayersFn, executor);
					} else {
						addedGreedyChild = true;
					}
					parent.then(arg);
					addedArgChild = true;
				}
			}
		}
		// Always keep a greedy fallback on non-greedy branches so any exotic/overloaded mod syntax
		// (selectors, ~ coordinates, NBT, extra flags) still reaches JS Brigadier intact while
		// preserving authentic literal & argument tab-completion suggestions on the sibling nodes!
		if (!addedGreedyChild) {
			String fallbackName = addedArgChild ? "rawArgs" : "args";
			while (seenNames.contains(fallbackName)) {
				fallbackName = "_" + fallbackName;
			}
			parent.then(
				com.mojang.brigadier.builder.RequiredArgumentBuilder.<S, String>argument(
						fallbackName, com.mojang.brigadier.arguments.StringArgumentType.greedyString())
					.executes(ctx -> executor.apply(rewriteLeadingAlias(ctx.getInput(), aliasToken, canonicalRoot), ctx.getSource()))
			);
		}
	}

	@SuppressWarnings("unchecked")
	private static com.mojang.brigadier.arguments.ArgumentType<Object> castArgType(
			final com.mojang.brigadier.arguments.ArgumentType<?> argType) {
		return (com.mojang.brigadier.arguments.ArgumentType<Object>) argType;
	}

	public static <S> int bindModCommandsToDispatcher(
			final com.mojang.brigadier.CommandDispatcher<S> dispatcher,
			final String treeJson,
			final String flatNames,
			final java.util.Set<String> registered,
			final java.util.function.ToIntFunction<S> permLevelFn,
			final java.util.function.Supplier<java.util.List<String>> onlinePlayersFn,
			final java.util.function.BiFunction<String, S, Integer> executor) {
		if (dispatcher == null || registered == null || executor == null) {
			return 0;
		}
		int added = 0;
		if (treeJson != null && !treeJson.isEmpty()) {
			try {
				com.google.gson.JsonElement rootEl = com.google.gson.JsonParser.parseString(treeJson);
				if (rootEl != null && rootEl.isJsonArray()) {
					com.google.gson.JsonArray arr = rootEl.getAsJsonArray();
					int lim = Math.min(arr.size(), MAX_CMD_ROOTS);
					for (int i = 0; i < lim && registered.size() < MAX_CMD_ROOTS; i++) {
						com.google.gson.JsonElement el = arr.get(i);
						if (el == null || !el.isJsonObject()) {
							continue;
						}
						com.google.gson.JsonObject obj = el.getAsJsonObject();
						String cmd = obj.has("name") && obj.get("name").isJsonPrimitive()
							? sanitizeCommandToken(obj.get("name").getAsString()) : "";
						if (cmd.isEmpty()) {
							continue;
						}
						int minPerm = 0;
						if (obj.has("minPerm") && obj.get("minPerm").isJsonPrimitive()) {
							try {
								minPerm = Math.max(0, Math.min(4, obj.get("minPerm").getAsInt()));
							} catch (Throwable ignored) {
							}
						}
						com.google.gson.JsonArray children = obj.has("children") && obj.get("children").isJsonArray()
							? obj.getAsJsonArray("children") : null;
						added += registerSingleRootCommand(dispatcher, cmd, cmd, minPerm, children, registered, permLevelFn, onlinePlayersFn, executor);
						if (obj.has("aliases") && obj.get("aliases").isJsonArray()) {
							com.google.gson.JsonArray aliases = obj.getAsJsonArray("aliases");
							int aLim = Math.min(aliases.size(), 16);
							for (int ai = 0; ai < aLim && registered.size() < MAX_CMD_ROOTS; ai++) {
								com.google.gson.JsonElement ae = aliases.get(ai);
								if (ae != null && ae.isJsonPrimitive()) {
									String alias = sanitizeCommandToken(ae.getAsString());
									if (!alias.isEmpty() && !alias.equals(cmd)) {
										added += registerSingleRootCommand(dispatcher, alias, cmd, minPerm, children, registered, permLevelFn, onlinePlayersFn, executor);
									}
								}
							}
						}
					}
				}
			} catch (Throwable e) {
				System.out.println("[26.3-server] ignoring malformed server command tree JSON: " + e);
			}
		}
		if (flatNames != null && !flatNames.isEmpty()) {
			for (String line : flatNames.split("\n")) {
				if (registered.size() >= MAX_CMD_ROOTS) {
					break;
				}
				String cmd = sanitizeCommandToken(line);
				if (cmd.isEmpty()) {
					continue;
				}
				added += registerSingleRootCommand(dispatcher, cmd, cmd, 0, null, registered, permLevelFn, onlinePlayersFn, executor);
			}
		}
		return added;
	}

	private static <S> int registerSingleRootCommand(
			final com.mojang.brigadier.CommandDispatcher<S> dispatcher,
			final String rootToken,
			final String canonicalRoot,
			final int minPerm,
			final com.google.gson.JsonArray children,
			final java.util.Set<String> registered,
			final java.util.function.ToIntFunction<S> permLevelFn,
			final java.util.function.Supplier<java.util.List<String>> onlinePlayersFn,
			final java.util.function.BiFunction<String, S, Integer> executor) {
		if (dispatcher.getRoot().getChild(rootToken) != null) {
			registered.add(rootToken);
			return 0;
		}
		if (!registered.add(rootToken)) {
			return 0;
		}
		com.mojang.brigadier.builder.LiteralArgumentBuilder<S> root =
			com.mojang.brigadier.builder.LiteralArgumentBuilder.<S>literal(rootToken);
		if (minPerm > 0 && permLevelFn != null) {
			final int req = minPerm;
			root.requires(src -> permLevelFn.applyAsInt(src) >= req);
		}
		root.executes(ctx -> executor.apply(rewriteLeadingAlias(ctx.getInput(), rootToken, canonicalRoot), ctx.getSource()));
		int[] budget = new int[] { MAX_CMD_TREE_NODES };
		attachModCommandChildren(root, children, 0, budget, rootToken, canonicalRoot, onlinePlayersFn, executor);
		dispatcher.register(root);
		return 1;
	}

	private static void bindServerModCommands(final WebWorkerServer server) {
		if (server == null) {
			return;
		}
		com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> dispatcher =
			server.getCommands().getDispatcher();
		if (dispatcher != lastBoundDispatcher) {
			// Fresh dispatcher (initial boot or after /reload): re-bind all mod commands!
			registeredServerCmds.clear();
			lastBoundDispatcher = dispatcher;
			lastBoundServerCmdCount = -1;
		}
		String treeJson = getRegisteredServerCommandTreeJsonJs();
		String raw = listRegisteredServerCommandsJs();
		lastBoundServerCmdCount = getServerCommandCountJs();
		if ((treeJson == null || treeJson.isEmpty()) && (raw == null || raw.isEmpty())) {
			return;
		}
		int added = bindModCommandsToDispatcher(
			dispatcher,
			treeJson,
			raw,
			registeredServerCmds,
			src -> permissionLevelOf(src.permissions()),
			() -> {
				WebWorkerServer s = current;
				if (s == null) {
					return java.util.Collections.emptyList();
				}
				java.util.List<net.minecraft.server.level.ServerPlayer> ps = s.getPlayerList().getPlayers();
				java.util.List<String> names = new java.util.ArrayList<>(ps.size());
				for (int i = 0; i < ps.size(); i++) {
					names.add(ps.get(i).getGameProfile().name());
				}
				return names;
			},
			WebWorkerServer::invokeRawServerModCommand
		);
		if (added > 0) {
			System.out.println("[26.3-server] bound " + added + " server mod command(s) (total=" + registeredServerCmds.size() + ")");
			for (net.minecraft.server.level.ServerPlayer p : server.getPlayerList().getPlayers()) {
				server.getCommands().sendCommands(p);
			}
		}
	}

	private static boolean allowServerModCommand(final net.minecraft.server.level.ServerPlayer player) {
		WebWorkerServer srv = current;
		if (player == null || (srv != null && srv.isSingleplayerOwner(player.nameAndId()))) {
			return true;
		}
		if (serverCmdRateTokens.size() > 256) {
			serverCmdRateTokens.clear();
		}
		long nowMs = System.currentTimeMillis();
		double[] state = serverCmdRateTokens.get(player.getUUID());
		if (state == null) {
			state = new double[] { SERVER_MOD_CMD_BURST, nowMs };
			serverCmdRateTokens.put(player.getUUID(), state);
		} else if (nowMs > state[1]) {
			state[0] = Math.min(SERVER_MOD_CMD_BURST, state[0] + ((nowMs - state[1]) / 1000.0) * SERVER_MOD_CMD_RATE_PER_SEC);
			state[1] = nowMs;
		}
		if (state[0] < 1.0) {
			player.sendSystemMessage(Component.literal("Rate limited: please wait before running more mod commands."));
			return false;
		}
		state[0] -= 1.0;
		return true;
	}

	private static int invokeRawServerModCommand(final String rawInput,
			final net.minecraft.commands.CommandSourceStack source) {
		net.minecraft.server.level.ServerPlayer player = source.getPlayer();
		if (!allowServerModCommand(player)) {
			return 0;
		}
		String full = rawInput == null ? "" : rawInput.trim();
		if (full.isEmpty()) {
			return 0;
		}
		int maxLen = SERVER_MOD_CMD_MAX_ARGS + 64;
		if (full.length() > maxLen) {
			full = full.substring(0, maxLen);
		}
		if (activeModCommandDepth >= MAX_MOD_CMD_RECURSION) {
			source.sendFailure(Component.literal("Mod command recursion limit exceeded."));
			return 0;
		}
		String senderJson = commandSourceJson(source);
		net.minecraft.commands.CommandSourceStack prevSrc = activeModCommandSource;
		activeModCommandSource = source;
		activeModCommandDepth++;
		try {
			// getInput() is a command body. The public bridge takes chat input.
			String packed = dispatchServerModCommandExJs("/" + full, senderJson);
			if (packed == null || packed.isEmpty()) {
				return 0;
			}
			int sep = packed.indexOf('|');
			int code = 0;
			String err = "";
			try {
				code = Integer.parseInt(sep >= 0 ? packed.substring(0, sep) : packed);
			} catch (NumberFormatException ignored) {
			}
			if (sep >= 0 && sep + 1 < packed.length()) {
				err = packed.substring(sep + 1);
			}
			if (!err.isEmpty()) {
				source.sendFailure(Component.literal(err));
				System.out.println("[26.3-server] mod command '/" + full + "' error: " + err);
			}
			return code;
		} finally {
			activeModCommandSource = prevSrc;
			activeModCommandDepth--;
		}
	}

	private static void onServerModPlayerJoin(final net.minecraft.server.level.ServerPlayer player) {
		if (serverModsActive && player != null) {
			try {
				dispatchServerModPlayerJoinJs(playerInfoJson(player));
			} catch (Throwable ignored) {
			}
		}
	}

	private static void onServerModPlayerLeave(final net.minecraft.server.level.ServerPlayer player) {
		if (player != null) {
			serverCmdRateTokens.remove(player.getUUID());
		}
		if (serverModsActive && player != null) {
			try {
				dispatchServerModPlayerLeaveJs(playerInfoJson(player));
			} catch (Throwable ignored) {
			}
		}
	}

	private String serverMetaJson() {
		net.minecraft.server.level.ServerLevel ow = this.overworld();
		long seed = 0L;
		try {
			seed = this.getWorldGenSettings().options().seed();
		} catch (Throwable ignored) {
		}
		long dayTime = ow != null ? ow.getOverworldClockTime() : 0L;
		long gameTime = this.getWorldData().overworldData().getGameTime();
		boolean raining = ow != null && ow.isRaining();
		boolean thundering = ow != null && ow.isThundering();
		StringBuilder sb = new StringBuilder(280);
		sb.append("{\"levelName\":\"").append(escapeJsonStr(this.getWorldData().getLevelName()))
			.append("\",\"published\":").append(this.published)
			.append(",\"tickCount\":").append(this.getTickCount())
			.append(",\"maxPlayers\":").append(this.getMaxPlayers())
			.append(",\"defaultGameMode\":\"").append(this.getDefaultGameType().getName())
			.append("\",\"allowCommands\":").append(this.getWorldData().isAllowCommands())
			.append(",\"playerCount\":").append(this.getPlayerList().getPlayerCount())
			.append(",\"seed\":\"").append(seed)
			.append("\",\"dayTime\":").append(dayTime)
			.append(",\"gameTime\":").append(gameTime)
			.append(",\"difficulty\":\"").append(this.getWorldData().getDifficulty().getSerializedName())
			.append("\",\"hardcore\":").append(this.isHardcore())
			.append(",\"raining\":").append(raining)
			.append(",\"thundering\":").append(thundering)
			.append(",\"dimensions\":[");
		boolean firstDim = true;
		for (net.minecraft.server.level.ServerLevel lvl : this.getAllLevels()) {
			if (!firstDim) {
				sb.append(',');
			}
			firstDim = false;
			sb.append('"').append(escapeJsonStr(lvl.dimension().identifier().toString())).append('"');
		}
		sb.append("]}");
		return sb.toString();
	}

	static String heldItemIdOf(final net.minecraft.server.level.ServerPlayer p) {
		net.minecraft.world.item.ItemStack held = p.getMainHandItem();
		if (held == null || held.isEmpty()) {
			return "minecraft:air";
		}
		Identifier key = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(held.getItem());
		return key != null ? key.toString() : "minecraft:air";
	}

	private static String playerInfoJson(final net.minecraft.server.level.ServerPlayer p) {
		String dim = p.level() != null ? p.level().dimension().identifier().toString() : "minecraft:overworld";
		int permLevel = permissionLevelOf(p.permissions());
		boolean isOp = permLevel >= 2;
		return "{\"name\":\"" + escapeJsonStr(p.getGameProfile().name())
			+ "\",\"uuid\":\"" + p.getUUID()
			+ "\",\"x\":" + p.getX() + ",\"y\":" + p.getY() + ",\"z\":" + p.getZ()
			+ ",\"yaw\":" + p.getYRot() + ",\"pitch\":" + p.getXRot()
			+ ",\"dim\":\"" + escapeJsonStr(dim)
			+ "\",\"gamemode\":\"" + p.gameMode().getName()
			+ "\",\"permissionLevel\":" + permLevel
			+ ",\"isOp\":" + isOp
			+ ",\"console\":false"
			+ ",\"health\":" + p.getHealth()
			+ ",\"maxHealth\":" + p.getMaxHealth()
			+ ",\"isCreative\":" + p.isCreative()
			+ ",\"isSpectator\":" + p.isSpectator()
			+ ",\"isSneaking\":" + p.isShiftKeyDown()
			+ ",\"selectedSlot\":" + p.getInventory().getSelectedSlot()
			+ ",\"heldItem\":\"" + escapeJsonStr(heldItemIdOf(p)) + "\"}";
	}

	private static String commandSourceJson(final net.minecraft.commands.CommandSourceStack source) {
		net.minecraft.server.level.ServerPlayer p = source.getPlayer();
		net.minecraft.world.phys.Vec3 pos = source.getPosition();
		net.minecraft.world.phys.Vec2 rot = source.getRotation();
		String dim = source.getLevel() != null
			? source.getLevel().dimension().identifier().toString()
			: "minecraft:overworld";
		int permLevel = permissionLevelOf(source.permissions());
		boolean isOp = permLevel >= 2;
		if (p != null) {
			return "{\"name\":\"" + escapeJsonStr(p.getGameProfile().name())
				+ "\",\"uuid\":\"" + p.getUUID()
				+ "\",\"x\":" + pos.x() + ",\"y\":" + pos.y() + ",\"z\":" + pos.z()
				+ ",\"yaw\":" + rot.y + ",\"pitch\":" + rot.x
				+ ",\"dim\":\"" + escapeJsonStr(dim)
				+ "\",\"gamemode\":\"" + p.gameMode().getName()
				+ "\",\"permissionLevel\":" + permLevel
				+ ",\"isOp\":" + isOp
				+ ",\"console\":false"
				+ ",\"health\":" + p.getHealth()
				+ ",\"maxHealth\":" + p.getMaxHealth()
				+ ",\"isCreative\":" + p.isCreative()
				+ ",\"isSpectator\":" + p.isSpectator()
				+ ",\"isSneaking\":" + p.isShiftKeyDown()
				+ ",\"selectedSlot\":" + p.getInventory().getSelectedSlot()
				+ ",\"heldItem\":\"" + escapeJsonStr(heldItemIdOf(p)) + "\"}";
		}
		return "{\"name\":\"" + escapeJsonStr(source.getTextName())
			+ "\",\"uuid\":\"\""
			+ ",\"x\":" + pos.x() + ",\"y\":" + pos.y() + ",\"z\":" + pos.z()
			+ ",\"yaw\":" + rot.y + ",\"pitch\":" + rot.x
			+ ",\"dim\":\"" + escapeJsonStr(dim)
			+ "\",\"permissionLevel\":" + permLevel
			+ ",\"isOp\":" + isOp
			+ ",\"console\":true}";
	}

	static WebWorkerServer currentPublic() {
		return current;
	}

	static net.minecraft.server.level.ServerLevel resolveServerLevelPublic(final String dimId) {
		return resolveServerLevel(current, dimId, null);
	}

	static String escapeJsonStrPublic(final String s) {
		return escapeJsonStr(s);
	}

	void dispatchServerModTickLegacy(final int tickCount) {
		dispatchServerModTick(tickCount, this.serverMetaJson());
	}

	private static net.minecraft.server.level.ServerLevel resolveServerLevel(
			final WebWorkerServer s, final String dimId, final net.minecraft.server.level.ServerLevel fallback) {
		if (s == null) {
			return fallback;
		}
		if (dimId != null && !dimId.isEmpty()) {
			Identifier id = Identifier.tryParse(dimId.trim());
			if (id != null) {
				net.minecraft.server.level.ServerLevel found =
					s.getLevel(ResourceKey.create(Registries.DIMENSION, id));
				if (found != null) {
					return found;
				}
			}
		}
		return fallback != null ? fallback : s.overworld();
	}

	private static String escapeJsonStr(final String s) {
		if (s == null || s.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(s.length() + 4);
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '\\' || c == '"') {
				sb.append('\\').append(c);
			} else if (c >= 0x20) {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	private static void ensureServerHostCallbacks() {
		if (serverHostHooksInstalled) {
			return;
		}
		serverHostHooksInstalled = true;
		installServerHostJs(
			text -> {
				WebWorkerServer s = current;
				if (s != null && text != null) {
					s.getPlayerList().broadcastSystemMessage(Component.literal(text), false);
				}
			},
			(playerName, text) -> {
				WebWorkerServer s = current;
				if (s == null || text == null) {
					return;
				}
				net.minecraft.server.level.ServerPlayer p =
					(playerName != null && !playerName.isEmpty())
						? s.getPlayerList().getPlayerByName(playerName) : null;
				if (p != null) {
					p.sendSystemMessage(Component.literal(text));
				} else if (activeModCommandSource != null) {
					activeModCommandSource.sendSystemMessage(Component.literal(text));
				}
			},
			(text, isError, broadcast) -> {
				WebWorkerServer s = current;
				if (s == null || text == null) {
					return;
				}
				net.minecraft.commands.CommandSourceStack src = activeModCommandSource;
				if (src != null) {
					if (isError) {
						src.sendFailure(Component.literal(text));
					} else {
						src.sendSuccess(() -> Component.literal(text), broadcast);
					}
				} else if (broadcast) {
					s.getPlayerList().broadcastSystemMessage(Component.literal(text), false);
				}
			},
			(cmd, senderName) -> {
				WebWorkerServer s = current;
				if (s == null || cmd == null || cmd.isEmpty() || cmd.length() > 2048) {
					return 0;
				}
				if (activeModCommandDepth >= MAX_MOD_CMD_RECURSION) {
					return 0;
				}
				net.minecraft.commands.CommandSourceStack execSrc = null;
				if (senderName != null && !senderName.isEmpty()) {
					net.minecraft.server.level.ServerPlayer p = s.getPlayerList().getPlayerByName(senderName);
					if (p != null) {
						PermissionSet elev = p.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_OWNER)
							? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.GAMEMASTER;
						execSrc = (activeModCommandSource != null && activeModCommandSource.getPlayer() == p)
							? activeModCommandSource.withPermission(elev)
							: p.createCommandSourceStack().withPermission(elev);
					}
				}
				if (execSrc == null) {
					if (activeModCommandSource != null) {
						PermissionSet elev = activeModCommandSource.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_OWNER)
							? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.GAMEMASTER;
						execSrc = activeModCommandSource.withPermission(elev);
					} else {
						execSrc = s.createCommandSourceStack();
					}
				}
				activeModCommandDepth++;
				try {
					s.getCommands().performPrefixedCommand(execSrc, cmd);
					return 1;
				} catch (Throwable e) {
					System.out.println("[26.3-server] runVanillaCommand failed for '" + cmd + "': " + e);
					return 0;
				} finally {
					activeModCommandDepth--;
				}
			},
			() -> {
				WebWorkerServer s = current;
				if (s == null) {
					return "[]";
				}
				StringBuilder sb = new StringBuilder("[");
				java.util.List<net.minecraft.server.level.ServerPlayer> list = s.getPlayerList().getPlayers();
				for (int i = 0; i < list.size(); i++) {
					if (i > 0) {
						sb.append(',');
					}
					sb.append(playerInfoJson(list.get(i)));
				}
				return sb.append(']').toString();
			},
			() -> current == null ? "{}" : current.serverMetaJson(),
			(playerName, modeName) -> {
				WebWorkerServer s = current;
				if (s == null || playerName == null || modeName == null) {
					return false;
				}
				net.minecraft.server.level.ServerPlayer p = s.getPlayerList().getPlayerByName(playerName);
				GameType mode = GameType.byName(modeName.trim().toLowerCase(java.util.Locale.ROOT), null);
				return p != null && mode != null && p.setGameMode(mode);
			},
			(playerName, dimId, x, y, z, yaw, pitch) -> {
				WebWorkerServer s = current;
				if (s == null || playerName == null || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
					return false;
				}
				net.minecraft.server.level.ServerPlayer p = s.getPlayerList().getPlayerByName(playerName);
				if (p == null) {
					return false;
				}
				net.minecraft.server.level.ServerLevel target = resolveServerLevel(s, dimId, p.level());
				if (target == null) {
					return false;
				}
				double cx = Math.max(-30_000_000.0, Math.min(30_000_000.0, x));
				double cy = Math.max(-2048.0, Math.min(4096.0, y));
				double cz = Math.max(-30_000_000.0, Math.min(30_000_000.0, z));
				float fyaw = Double.isFinite(yaw) ? (float) yaw : p.getYRot();
				float fpitch = Double.isFinite(pitch) ? Math.max(-90.0F, Math.min(90.0F, (float) pitch)) : p.getXRot();
				return p.teleportTo(target, cx, cy, cz, java.util.Set.of(), fyaw, fpitch, true);
			},
			(playerName, itemId, count) -> {
				WebWorkerServer s = current;
				if (s == null || playerName == null || itemId == null || count <= 0) {
					return false;
				}
				net.minecraft.server.level.ServerPlayer p = s.getPlayerList().getPlayerByName(playerName);
				Identifier id = Identifier.tryParse(itemId.trim());
				if (p == null || id == null) {
					return false;
				}
				Optional<net.minecraft.world.item.Item> itemOpt =
					net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(id);
				if (itemOpt.isEmpty() || itemOpt.get() == net.minecraft.world.item.Items.AIR) {
					return false;
				}
				net.minecraft.world.item.Item item = itemOpt.get();
				int remaining = Math.min(count, 2304);
				int maxStack = Math.max(1, item.getDefaultMaxStackSize());
				while (remaining > 0) {
					int batch = Math.min(remaining, maxStack);
					net.minecraft.world.item.ItemStack stack = new net.minecraft.world.item.ItemStack(item, batch);
					if (!p.getInventory().add(stack) && !stack.isEmpty() && p.level() != null) {
						p.level().addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
							p.level(), p.getX(), p.getY() + 0.5, p.getZ(), stack));
					}
					remaining -= batch;
				}
				return true;
			},
			(dimId, x, y, z) -> {
				WebWorkerServer s = current;
				net.minecraft.server.level.ServerLevel lvl = resolveServerLevel(s, dimId, null);
				if (lvl == null) {
					return "";
				}
				net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(x, y, z);
				if (!lvl.isInWorldBounds(pos) || !lvl.isLoaded(pos)) {
					return "";
				}
				Identifier key = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(lvl.getBlockState(pos).getBlock());
				return key != null ? key.toString() : "";
			},
			(dimId, x, y, z, blockId) -> {
				WebWorkerServer s = current;
				net.minecraft.server.level.ServerLevel lvl = resolveServerLevel(s, dimId, null);
				Identifier id = blockId == null ? null : Identifier.tryParse(blockId.trim());
				if (lvl == null || id == null) {
					return false;
				}
				net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(x, y, z);
				if (!lvl.isInWorldBounds(pos) || !lvl.isLoaded(pos)) {
					return false;
				}
				Optional<net.minecraft.world.level.block.Block> blkOpt =
					net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(id);
				if (blkOpt.isEmpty()) {
					return false;
				}
				return lvl.setBlockAndUpdate(pos, blkOpt.get().defaultBlockState());
			}
		);
	}

	@org.teavm.jso.JSFunctor
	private interface StrConsumerFn extends org.teavm.jso.JSObject {
		void call(String a);
	}

	@org.teavm.jso.JSFunctor
	private interface BiStrConsumerFn extends org.teavm.jso.JSObject {
		void call(String a, String b);
	}

	@org.teavm.jso.JSFunctor
	private interface CmdFeedbackFn extends org.teavm.jso.JSObject {
		void call(String text, boolean isError, boolean broadcast);
	}

	@org.teavm.jso.JSFunctor
	private interface RunVanillaCmdFn extends org.teavm.jso.JSObject {
		int call(String cmd, String senderName);
	}

	@org.teavm.jso.JSFunctor
	private interface BiStrBoolFn extends org.teavm.jso.JSObject {
		boolean call(String a, String b);
	}

	@org.teavm.jso.JSFunctor
	private interface TeleportPlayerFn extends org.teavm.jso.JSObject {
		boolean call(String name, String dimId, double x, double y, double z, double yaw, double pitch);
	}

	@org.teavm.jso.JSFunctor
	private interface GiveItemFn extends org.teavm.jso.JSObject {
		boolean call(String name, String itemId, int count);
	}

	@org.teavm.jso.JSFunctor
	private interface GetBlockFn extends org.teavm.jso.JSObject {
		String call(String dimId, int x, int y, int z);
	}

	@org.teavm.jso.JSFunctor
	private interface SetBlockFn extends org.teavm.jso.JSObject {
		boolean call(String dimId, int x, int y, int z, String blockId);
	}

	@org.teavm.jso.JSFunctor
	private interface StrSupplierFn extends org.teavm.jso.JSObject {
		String get();
	}

	@org.teavm.jso.JSBody(params = { "broadcast", "sendTo", "feedback", "runCmd", "getPlayers", "getMeta", "setMode", "tp", "give", "getBlk", "setBlk" }, script = ""
		+ "function _logHostErr(m, e) { try { console.warn('[26.3-server] host.' + m + ' error:', e); } catch (e2) {} }"
		+ "self.__webcraftServerHost = {"
		+ "  broadcastChat: function(t) { try { broadcast(String(t == null ? '' : t)); } catch (e) { _logHostErr('broadcastChat', e); } },"
		+ "  sendPlayerMessage: function(n, t) { try { sendTo(String(n || ''), String(t == null ? '' : t)); } catch (e) { _logHostErr('sendPlayerMessage', e); } },"
		+ "  sendCommandFeedback: function(t, isErr, bc) { try { feedback(String(t == null ? '' : t), !!isErr, !!bc); } catch (e) { _logHostErr('sendCommandFeedback', e); } },"
		+ "  runVanillaCommand: function(c, sender) { try { return runCmd(String(c || ''), String(sender || '')) | 0; } catch (e) { _logHostErr('runVanillaCommand', e); return 0; } },"
		+ "  getPlayersJson: function() { try { return String(getPlayers() || '[]'); } catch (e) { _logHostErr('getPlayersJson', e); return '[]'; } },"
		+ "  getServerMetaJson: function() { try { return String(getMeta() || '{}'); } catch (e) { _logHostErr('getServerMetaJson', e); return '{}'; } },"
		+ "  setPlayerGameMode: function(n, m) { try { return !!setMode(String(n || ''), String(m || '')); } catch (e) { _logHostErr('setPlayerGameMode', e); return false; } },"
		+ "  teleportPlayer: function(n, dim, x, y, z, yaw, pitch) { try { return !!tp(String(n || ''), String(dim || ''), +x, +y, +z, yaw == null ? NaN : +yaw, pitch == null ? NaN : +pitch); } catch (e) { _logHostErr('teleportPlayer', e); return false; } },"
		+ "  givePlayerItem: function(n, item, cnt) { try { return !!give(String(n || ''), String(item || ''), (cnt == null ? 1 : cnt) | 0); } catch (e) { _logHostErr('givePlayerItem', e); return false; } },"
		+ "  getBlockId: function(dim, x, y, z) { try { return String(getBlk(String(dim || ''), x | 0, y | 0, z | 0) || ''); } catch (e) { _logHostErr('getBlockId', e); return ''; } },"
		+ "  setBlockId: function(dim, x, y, z, blk) { try { return !!setBlk(String(dim || ''), x | 0, y | 0, z | 0, String(blk || '')); } catch (e) { _logHostErr('setBlockId', e); return false; } }"
		+ "};")
	private static native void installServerHostJs(StrConsumerFn broadcast, BiStrConsumerFn sendTo,
			CmdFeedbackFn feedback, RunVanillaCmdFn runCmd, StrSupplierFn getPlayers, StrSupplierFn getMeta,
			BiStrBoolFn setMode, TeleportPlayerFn tp, GiveItemFn give, GetBlockFn getBlk, SetBlockFn setBlk);

	@org.teavm.jso.JSBody(params = { "translatorSrc", "bridgeSrc" }, script = ""
		+ "try {"
		+ "  if (self.EaglerJvmTranslator && self.EaglerJvmBridge) { return true; }"
		+ "  if (translatorSrc && translatorSrc.length > 0 && !self.EaglerJvmTranslator) { (0, eval)(translatorSrc); }"
		+ "  if (bridgeSrc && bridgeSrc.length > 0 && !self.EaglerJvmBridge) { (0, eval)(bridgeSrc); }"
		+ "  if (self.EaglerJvmTranslator && self.EaglerJvmBridge) { return true; }"
		+ "  if (self.__minecraftBase && !self.__minecraftServerRuntimeSource && /^https?:/i.test(String(self.__minecraftBase))) {"
		+ "    var aUrls = self.__minecraftAssetUrls;"
		+ "    var tPath = (aUrls && typeof aUrls['minecraft-web-jvm-translator.js'] === 'string') ? aUrls['minecraft-web-jvm-translator.js'] : 'minecraft-web-jvm-translator.js';"
		+ "    var bPath = (aUrls && typeof aUrls['minecraft-web-jvm-bridge.js'] === 'string') ? aUrls['minecraft-web-jvm-bridge.js'] : 'minecraft-web-jvm-bridge.js';"
		+ "    var tUrl = new URL(tPath, self.__minecraftBase).href;"
		+ "    var bUrl = new URL(bPath, self.__minecraftBase).href;"
		+ "    for (var tryNo = 1; ; tryNo++) {"
		+ "      try { if (!self.EaglerJvmTranslator) { importScripts(tUrl); } importScripts(bUrl); break; }"
		+ "      catch (eImp) { if (tryNo >= 3) { throw eImp; } }"
		+ "    }"
		+ "  }"
		+ "  return !!(self.EaglerJvmTranslator && self.EaglerJvmBridge);"
		+ "} catch (e) { try { console.warn('[26.3-server] ensureServerModRuntimeJs failed:', e); } catch (e2) {} return false; }")
	private static native boolean ensureServerModRuntimeJs(String translatorSrc, String bridgeSrc);

	@org.teavm.jso.JSBody(script = ""
		+ "try {"
		+ "  if (!self.EaglerJvmTranslator || !self.EaglerJvmBridge) { return false; }"
		+ "  var host = self.__webcraftServerHost || null;"
		+ "  var rt = (typeof self.EaglerJvmTranslator.getServerRuntime === 'function')"
		+ "    ? self.EaglerJvmTranslator.getServerRuntime({ host: host })"
		+ "    : (typeof self.EaglerJvmTranslator.getSharedRuntime === 'function'"
		+ "      ? self.EaglerJvmTranslator.getSharedRuntime() : null);"
		+ "  if (typeof self.EaglerJvmBridge.setServerHost === 'function') {"
		+ "    self.EaglerJvmBridge.setServerHost(host, rt);"
		+ "  }"
		+ "  if (rt && !rt.__bridgeInstalled && typeof self.EaglerJvmBridge.install === 'function') {"
		+ "    self.EaglerJvmBridge.install(rt, { side: 'SERVER', host: host });"
		+ "  }"
		+ "  if (typeof self.EaglerJvmBridge.setServerHost === 'function') {"
		+ "    self.EaglerJvmBridge.setServerHost(host, rt);"
		+ "  }"
		+ "  return !!rt;"
		+ "} catch (e) { try { console.warn('[26.3-server] installServerBridgeJs failed:', e); } catch (e2) {} return false; }")
	private static native boolean installServerBridgeJs();

	@org.teavm.jso.JSBody(script = "return !!(self.EaglerJvmTranslator && typeof self.EaglerJvmTranslator.loadJarBatch === 'function');")
	private static native boolean hasServerLoadJarBatchJs();

	@org.teavm.jso.JSBody(script = "self.__webcraftServerModBatch = []; self.__webcraftServerBatchOk = {};")
	private static native void beginServerModBatchJs();

	@org.teavm.jso.JSBody(params = { "filename", "bytes" }, script = ""
		+ "var batch = self.__webcraftServerModBatch || (self.__webcraftServerModBatch = []);"
		+ "var u8 = (bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength)"
		+ "  ? new Uint8Array(bytes.buffer)"
		+ "  : new Uint8Array(bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength));"
		+ "batch.push({ filename: filename, bytes: u8 });")
	private static native void pushServerModBatchJs(String filename, org.teavm.jso.typedarrays.Int8Array bytes);

	@org.teavm.jso.JSBody(script = ""
		+ "var batch = self.__webcraftServerModBatch || [];"
		+ "self.__webcraftServerModBatch = null;"
		+ "var okMap = {};"
		+ "self.__webcraftServerBatchOk = okMap;"
		+ "try {"
		+ "  var t = self.EaglerJvmTranslator;"
		+ "  if (!t || typeof t.loadJarBatch !== 'function') { return; }"
		+ "  var host = self.__webcraftServerHost || null;"
		+ "  var rt = (typeof t.getServerRuntime === 'function') ? t.getServerRuntime({ host: host }) : null;"
		+ "  var opts = { side: 'server', host: host };"
		+ "  if (rt) { opts.runtime = rt; }"
		+ "  var recs = t.loadJarBatch(batch, opts) || [];"
		+ "  for (var i = 0; i < batch.length; i++) {"
		+ "    var fn = batch[i].filename;"
		+ "    var res = recs[i] || null;"
		+ "    if (res && res.errors && res.errors.length) {"
		+ "      try { console.warn('[26.3-server] mod ' + fn + ' errors:', res.errors); } catch (e2) {}"
		+ "    }"
		+ "    okMap[fn] = !!(res && res.ok !== false && !res.error);"
		+ "  }"
		+ "} catch (e) { try { console.warn('[26.3-server] loadJarBatch failed:', e); } catch (e2) {} }")
	private static native void runServerModBatchJs();

	@org.teavm.jso.JSBody(params = { "filename" }, script = "return !!(self.__webcraftServerBatchOk && self.__webcraftServerBatchOk[filename]);")
	private static native boolean wasServerModBatchOkJs(String filename);

	@org.teavm.jso.JSBody(params = { "filename", "bytes" }, script = ""
		+ "try {"
		+ "  if (!self.EaglerJvmTranslator) { return false; }"
		+ "  var u8 = new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength);"
		+ "  var opts = { side: 'server', host: self.__webcraftServerHost || null };"
		+ "  var res;"
		+ "  if (typeof self.EaglerJvmTranslator.loadServerJar === 'function') {"
		+ "    res = self.EaglerJvmTranslator.loadServerJar(filename, u8, opts);"
		+ "  } else if (typeof self.EaglerJvmTranslator.loadJar === 'function') {"
		+ "    res = self.EaglerJvmTranslator.loadJar(filename, u8, opts);"
		+ "  }"
		+ "  if (res && res.errors && res.errors.length) {"
		+ "    try { console.warn('[26.3-server] mod ' + filename + ' errors:', res.errors); } catch (e2) {}"
		+ "  }"
		+ "  return !!(res && res.ok !== false && !res.error);"
		+ "} catch (e) { try { console.warn('[26.3-server] loadServerModJarJs failed for ' + filename + ':', e); } catch (e2) {} return false; }")
	private static native boolean loadServerModJarJs(String filename, org.teavm.jso.typedarrays.Int8Array bytes);

	@org.teavm.jso.JSBody(script = ""
		+ "try {"
		+ "  var b = self.EaglerJvmBridge;"
		+ "  if (b && typeof b.getRegisteredServerCommands === 'function') {"
		+ "    var arr = b.getRegisteredServerCommands();"
		+ "    if (Array.isArray(arr) && arr.length) { return arr.join('\\n'); }"
		+ "  }"
		+ "} catch (e) {}"
		+ "return '';")
	private static native String listRegisteredServerCommandsJs();

	@org.teavm.jso.JSBody(script = ""
		+ "try {"
		+ "  var b = self.EaglerJvmBridge;"
		+ "  if (b && typeof b.getRegisteredServerCommands === 'function') {"
		+ "    var arr = b.getRegisteredServerCommands();"
		+ "    return Array.isArray(arr) ? (arr.length | 0) : 0;"
		+ "  }"
		+ "} catch (e) {}"
		+ "return 0;")
	private static native int getServerCommandCountJs();

	@org.teavm.jso.JSBody(script = ""
		+ "try {"
		+ "  var b = self.EaglerJvmBridge;"
		+ "  if (b && typeof b.getRegisteredServerCommandTreeJson === 'function') {"
		+ "    var s = b.getRegisteredServerCommandTreeJson();"
		+ "    return typeof s === 'string' ? s : '';"
		+ "  }"
		+ "} catch (e) {}"
		+ "return '';")
	private static native String getRegisteredServerCommandTreeJsonJs();

	@org.teavm.jso.JSBody(params = { "metaJson" }, script = ""
		+ "try { var b = self.EaglerJvmBridge; if (b && typeof b.dispatchServerStart === 'function') { b.dispatchServerStart(JSON.parse(metaJson)); } } catch (e) { try { console.warn('[26.3-server] dispatchServerStart failed:', e); } catch (e2) {} }")
	private static native void dispatchServerModStartJs(String metaJson);

	@org.teavm.jso.JSBody(params = { "tick", "metaJson" }, script = ""
		+ "try { var b = self.EaglerJvmBridge; if (b && typeof b.dispatchServerTick === 'function') { b.dispatchServerTick(tick | 0, JSON.parse(metaJson)); } } catch (e) { try { console.warn('[26.3-server] dispatchServerTick failed:', e); } catch (e2) {} }")
	private static native void dispatchServerModTick(int tick, String metaJson);

	@org.teavm.jso.JSBody(params = { "rawCmd", "senderJson" }, script = ""
		+ "try {"
		+ "  var b = self.EaglerJvmBridge;"
		+ "  var meta = JSON.parse(senderJson);"
		+ "  if (b && typeof b.dispatchServerCommandEx === 'function') {"
		+ "    var rEx = b.dispatchServerCommandEx(rawCmd, meta);"
		+ "    if (rEx && typeof rEx === 'object') {"
		+ "      var code = typeof rEx.result === 'number' ? (rEx.result | 0) : (rEx.ok ? 1 : 0);"
		+ "      var err = rEx.error ? String(rEx.error) : '';"
		+ "      return String(code) + (err ? ('|' + err.slice(0, 300)) : '');"
		+ "    }"
		+ "    return String(typeof rEx === 'number' ? (rEx | 0) : (rEx ? 1 : 0));"
		+ "  }"
		+ "  if (b && typeof b.dispatchServerCommand === 'function') {"
		+ "    var r = b.dispatchServerCommand(rawCmd, meta);"
		+ "    return String(typeof r === 'number' ? (r | 0) : (r ? 1 : 0));"
		+ "  }"
		+ "} catch (e) {"
		+ "  var msg = (e && e.message) ? String(e.message) : String(e || 'Command execution failed');"
		+ "  return '0|Command error: ' + msg.slice(0, 280);"
		+ "}"
		+ "return '0|';")
	private static native String dispatchServerModCommandExJs(String rawCmd, String senderJson);

	@org.teavm.jso.JSBody(params = { "infoJson" }, script = ""
		+ "try { var b = self.EaglerJvmBridge; if (b && typeof b.dispatchServerPlayerJoin === 'function') { b.dispatchServerPlayerJoin(JSON.parse(infoJson)); } } catch (e) { try { console.warn('[26.3-server] dispatchServerPlayerJoin failed:', e); } catch (e2) {} }")
	private static native void dispatchServerModPlayerJoinJs(String infoJson);

	@org.teavm.jso.JSBody(params = { "infoJson" }, script = ""
		+ "try { var b = self.EaglerJvmBridge; if (b && typeof b.dispatchServerPlayerLeave === 'function') { b.dispatchServerPlayerLeave(JSON.parse(infoJson)); } } catch (e) { try { console.warn('[26.3-server] dispatchServerPlayerLeave failed:', e); } catch (e2) {} }")
	private static native void dispatchServerModPlayerLeaveJs(String infoJson);

	@org.teavm.jso.JSBody(script = ""
		+ "try { var b = self.EaglerJvmBridge; if (b && typeof b.dispatchServerStop === 'function') { b.dispatchServerStop(); } } catch (e) { try { console.warn('[26.3-server] dispatchServerStop failed:', e); } catch (e2) {} }")
	private static native void dispatchServerModStopJs();

	@org.teavm.jso.JSBody(params = { "keysCsv" }, script = ""
		+ "try {"
		+ "  var keys = keysCsv ? keysCsv.split('\\n') : [];"
		+ "  if (self.EaglerJvmTranslator && typeof self.EaglerJvmTranslator.unloadMods === 'function') {"
		+ "    self.EaglerJvmTranslator.unloadMods(keys);"
		+ "  } else if (self.EaglerJvmTranslator && typeof self.EaglerJvmTranslator.unloadMod === 'function') {"
		+ "    for (var i = 0; i < keys.length; i++) { self.EaglerJvmTranslator.unloadMod(keys[i]); }"
		+ "  }"
		+ "  if (self.EaglerJvmBridge && typeof self.EaglerJvmBridge.onModsUnloaded === 'function') {"
		+ "    self.EaglerJvmBridge.onModsUnloaded(keys);"
		+ "  }"
		+ "} catch (e) { try { console.warn('[26.3-server] unloadServerModsJs failed:', e); } catch (e2) {} }")
	private static native void unloadServerModsJs(String keysCsv);

	@Override
	public void reportChunkLoadFailure(final Throwable throwable, final RegionStorageInfo storageInfo, final ChunkPos pos) {
		org.slf4j.LoggerFactory.getLogger("26.3-server").error("failed to load chunk " + pos, throwable);
	}

	@Override
	public void reportChunkSaveFailure(final Throwable throwable, final RegionStorageInfo storageInfo, final ChunkPos pos) {
		if (isStopped()) {
			shutdownFailure = throwable;
		}
		org.slf4j.LoggerFactory.getLogger("26.3-server").error("failed to save chunk " + pos, throwable);
	}

	@Override
	public void sendLowDiskSpaceWarning() {
	}

	private static final class WorkerPlayerList extends PlayerList {
		WorkerPlayerList(
			final MinecraftServer server,
			final LayeredRegistryAccess<RegistryLayer> registries,
			final PlayerDataStorage playerDataStorage
		) {
			super(server, registries, playerDataStorage, server.notificationManager());
			this.setViewDistance(10);
		}

		@Override
		public Component canPlayerLogin(final SocketAddress address, final NameAndId nameAndId) {
			return this.getServer().isSingleplayerOwner(nameAndId) && this.getPlayerByName(nameAndId.name()) != null
				? Component.translatable("multiplayer.disconnect.name_taken")
				: super.canPlayerLogin(address, nameAndId);
		}

		@Override
		public void placeNewPlayer(final net.minecraft.network.Connection connection,
				final net.minecraft.server.level.ServerPlayer player,
				final net.minecraft.server.network.CommonListenerCookie cookie) {
			super.placeNewPlayer(connection, player, cookie);
			WebWorkerServer srv = (WebWorkerServer)this.getServer();
			boolean isOwner = srv.isSingleplayerOwner(player.nameAndId());
			if (!isOwner && srv.isPublished() && srv.lanForceGameMode && !srv.isHardcore()
					&& srv.gameTypeForOtherPlayers != null && player.gameMode() != srv.gameTypeForOtherPlayers) {
				player.setGameMode(srv.gameTypeForOtherPlayers);
			}
			this.sendPlayerPermissionLevel(player);
			onServerModPlayerJoin(player);
		}

		@Override
		public void remove(final net.minecraft.server.level.ServerPlayer player) {
			onServerModPlayerLeave(player);
			super.remove(player);
		}
	}
}
