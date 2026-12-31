// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.serialization.DynamicOps;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.Web263GenOffload;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

public final class WebGenLane implements Web263GenOffload.Handler {
	private static final long IDLE_SCALE_DOWN_MILLIS = 90_000L;
	private static final long RESPAWN_COOLDOWN_MILLIS = 1_000L;
	// Jobs beyond this ran on the server thread; with one worker (2-core devices) 8 filled while flying
	// and about a third of stages landed on the server thread. Queuing more keeps that thread free.
	private static final int MAX_INFLIGHT_PER_WORKER = 24;
	private static WebGenLane instance;

	private final List<GenWorker> workers = new ArrayList<>();
	private final Map<Integer, Pending> pending = new HashMap<>();
	private final Map<Integer, GenWorker> owed = new HashMap<>();
	private final ArrayDeque<byte[]> results = new ArrayDeque<>();
	private final Map<ResourceKey<Level>, byte[]> dimensionInits = new HashMap<>();
	private final Set<ResourceKey<Level>> dimensionsDeclined = new HashSet<>();
	private final int maxWorkers;
	private final int minWarmWorkers;
	private int nextWorkerIndex;
	private int nextId = 1;
	private boolean disabled;
	private int completed;
	private int fallbacks;
	private int blockedFailovers;
	private long lastReportMillis;
	private long idleSinceMillis;
	private long lastRespawnAttemptMillis;

	private WebGenLane(final int maxWorkers) {
		this.maxWorkers = maxWorkers;
		this.minWarmWorkers = Math.max(1, Math.min(maxWorkers, defaultMinWarmWorkers()));
	}

	private static final int MAX_FAILURE_RESPAWNS = 3;
	private int failureRespawns;

	private static void notice(final String message) {
		System.out.println("[26.3-server] gen lane: " + message);
	}

	public static boolean preSpawn() {
		if (instance != null && !instance.disabled) {
			return false;
		}
		Web263GenOffload.debugState = () -> stats() + " deferred=" + org.teavm.classlib.impl.Trampoline.hasDeferred();
		int dynBlocks = net.minecraft.client.web.mods.WebModDynamicRegistry.registeredBlockCount();
		if (dynBlocks > 0) {
			notice("dynamic mod blocks registered (" + dynBlocks + "); chunks generate on the server thread");
			return false;
		}
		int n = requestedWorkers();
		if (n <= 0) {
			notice("no worker threads (genworkers=" + n + "); chunks generate on the server thread");
			return false;
		}
		WebGenLane lane = new WebGenLane(n);
		for (int i = 0; i < n; i++) {
			if (!lane.spawnOne()) {
				break;
			}
		}
		if (lane.workers.isEmpty()) {
			notice("worker thread could not start; chunks generate on the server thread");
			return false;
		}
		if (instance != null) {
			instance.disable();
		}
		instance = lane;
		System.out.println("[26.3-server] gen lane: " + lane.workers.size() + " worker(s) spawned (shared Wasm module)");
		return true;
	}

	public static void activate() {
		WebGenLane lane = instance;
		if (lane != null && !lane.disabled) {
			Web263GenOffload.handler = lane;
		}
	}

	public static void start() {
		if (instance == null || instance.disabled) {
			preSpawn();
		}
		activate();
	}

	private boolean spawnOne() {
		int idx = nextWorkerIndex++;
		GenWorker w = new GenWorker(idx);
		try {
			w.spawn();
		} catch (Throwable e) {
			System.out.println("[26.3-server] gen worker " + idx + " failed to spawn: " + e);
			return false;
		}
		workers.add(w);
		return true;
	}

	public static void stop() {
		WebGenLane lane = instance;
		if (lane != null && !lane.disabled) {
			System.out.println("[26.3-server] gen lane stopping: " + stats());
			lane.disable();
		}
	}

	public static int inflightCount() {
		WebGenLane lane = instance;
		return lane == null || lane.disabled ? 0 : lane.pending.size();
	}

	private static int requestedWorkers() {
		int override = WebWorkerTransport.pageGenWorkersRequested();
		if (override >= 0) {
			return Math.min(override, 8);
		}
		return Math.min(5, defaultWorkers());
	}

	// Low-end machines (2 cores, 4 GB, small Chromebooks) get one gen worker instead of none.
	// In a 2-core throttled test, 0 workers made the server pause ticks while it generated chunks
	// itself (~5 chunks/s, TPS dips to 4-12); 1 worker gave ~13 chunks/s at a steady 20 TPS for
	// ~230 MB more memory (measured in a desktop browser throttled to 2 cores and 2 GB).
	// Devices reporting under 4 GB stay at 0, except ChromeOS: navigator.deviceMemory is a coarse,
	// rounded hint, and a 4 GB Chromebook (Celeron N4500) reports 2. At 0 workers it loaded chunks
	// very slowly; with one worker it was much faster. ChromeOS only goes to 0 at 1 GB or less.
	@JSBody(script = "var n = typeof navigator !== 'undefined' ? navigator : {};"
		+ "var cores = n.hardwareConcurrency || 2, memory = n.deviceMemory || 8;"
		+ "var isCrOS = /\\bCrOS\\b/.test(n.userAgent || '');"
		+ "if (memory < 4 && !(isCrOS && memory >= 2)) return 0;"
		+ "if (cores <= 2 || memory <= 4 || (isCrOS && cores <= 4)) return 1;"
		+ "if (cores <= 4 || memory < 6) return 1;"
		+ "if (isCrOS) return 2;"
		+ "if (cores <= 7 || memory < 8) return 2;"
		+ "if (cores >= 16 && memory >= 12) return 5;"
		+ "if (cores >= 10 && memory >= 8) return 4;"
		+ "return 3;")
	private static native int defaultWorkers();

	@JSBody(script = "var n = typeof navigator !== 'undefined' ? navigator : {};"
		+ "var memory = n.deviceMemory || 8;"
		+ "var isCrOS = /\\bCrOS\\b/.test(n.userAgent || '');"
		+ "return (!isCrOS && memory >= 8) ? 2 : 1;")
	private static native int defaultMinWarmWorkers();

	public static void drainResults() {
		WebGenLane lane = instance;
		if (lane != null) {
			lane.drain(0L);
		}
	}

	public static boolean drainResults(final long budgetNanos) {
		WebGenLane lane = instance;
		return lane != null && lane.drain(budgetNanos);
	}

	public static String stats() {
		WebGenLane lane = instance;
		if (lane == null) {
			return "off";
		}
		return (lane.disabled ? "DISABLED " : "") + "workers=" + lane.workers.size() + " done=" + lane.completed
			+ " inflight=" + lane.pending.size() + " fallbacks=" + lane.fallbacks + " blocked=" + lane.blockedFailovers;
	}

	@Override
	public CompletableFuture<ChunkAccess> offload(
		final ChunkStatus stage,
		final WorldGenContext context,
		final ChunkStep step,
		final StaticCache2D<GenerationChunkHolder> cache,
		final WorldGenRegion region,
		final ChunkAccess chunk
	) {
		// BIOMES needs the neighboring noise chunks and runs on the server between these stages.
		if (disabled || (stage != ChunkStatus.NOISE_BIOMES && stage != ChunkStatus.TERRAIN)) {
			return null;
		}
		ServerLevel level = context.level();
		if (!(chunk instanceof ProtoChunk) || chunk.isUpgrading()
			|| Blender.of(region) != Blender.empty()
			|| !(context.generator() instanceof NoiseBasedChunkGenerator)
			|| dimensionsDeclined.contains(level.dimension())) {
			return null;
		}
		byte[] init = dimensionInits.get(level.dimension());
		if (init == null) {
			try {
				init = encodeInit(level);
			} catch (Throwable e) {
				notice("worker can't generate " + level.dimension().identifier() + " (" + e + "); using the server thread");
				dimensionsDeclined.add(level.dimension());
				return null;
			}
			dimensionInits.put(level.dimension(), init);
		}
		GenWorker worker = leastLoaded();
		if (worker == null) {
			maybeRespawnForBacklog();
			return null;
		}
		idleSinceMillis = 0L;
		int id = nextId++;
		FriendlyByteBuf buf = WebGenCodec.buf(stage == ChunkStatus.NOISE_BIOMES ? 128 : 4096);
		buf.writeByte(WebGenCodec.JOB);
		buf.writeInt(id);
		buf.writeUtf(level.dimension().identifier().toString());
		ChunkPos pos = chunk.getPos();
		buf.writeInt(pos.x());
		buf.writeInt(pos.z());
		if (stage == ChunkStatus.NOISE_BIOMES) {
			buf.writeByte(WebGenCodec.KIND_NOISE_BIOMES);
		} else {
			buf.writeByte(WebGenCodec.KIND_TERRAIN);
			Beardifier beardifier = Beardifier.forStructuresInChunk(level.structureManager().forWorldGenRegion(region), pos);
			WebGenCodec.writeBeardifier(buf, beardifier);
			WebGenCodec.writeBiomes(buf, chunk);
		}
		Int8Array job = WebGenCodec.toInt8AndRelease(buf);
		Pending p = new Pending(id, stage, context, step, cache, chunk, worker);
		pending.put(id, p);
		owed.put(id, worker);
		worker.inflight++;
		if (!worker.initialized.contains(level.dimension())) {
			worker.initialized.add(level.dimension());
			worker.post(init);
		}
		worker.post(job);
		maybeRespawnForBacklog();
		return p.future;
	}

	private void maybeRespawnForBacklog() {
		if (disabled || failureRespawns >= MAX_FAILURE_RESPAWNS || workers.size() >= maxWorkers) {
			return;
		}
		if (pending.size() < workers.size() * 2) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastRespawnAttemptMillis < RESPAWN_COOLDOWN_MILLIS) {
			return;
		}
		lastRespawnAttemptMillis = now;
		if (spawnOne()) {
			System.out.println("[26.3-server] gen lane: respawned worker on backlog (workers=" + workers.size() + "/" + maxWorkers + ")");
		}
	}

	private GenWorker leastLoaded() {
		GenWorker best = null;
		for (GenWorker w : workers) {
			if (w.ready && (best == null || w.inflight < best.inflight)) {
				best = w;
			}
		}
		return best != null && best.inflight < MAX_INFLIGHT_PER_WORKER ? best : null;
	}

	// The worker loads only built-in packs. A file data pack that changes world generation would make
	// its terrain differ, so it still keeps generation on the server thread; packs without worldgen data
	// (tags, recipes, loot: e.g. a mod's extracted data) are left out of what the worker loads.
	// The worker's biome-registry fingerprint check stays as the safety net.
	private static WorldDataConfiguration workerDataConfiguration(final ServerLevel level) {
		int dynBlocks = net.minecraft.client.web.mods.WebModDynamicRegistry.registeredBlockCount();
		if (dynBlocks > 0) {
			throw new IllegalStateException("dynamic mod blocks registered (" + dynBlocks + ")");
		}
		WorldDataConfiguration config = level.getServer().getWorldData().getDataConfiguration();
		List<String> enabled = config.dataPacks().getEnabled();
		List<String> kept = new ArrayList<>(enabled.size());
		for (String pack : enabled) {
			if (!pack.startsWith("file/")) {
				kept.add(pack);
			} else if (packChangesWorldgen(level, pack)) {
				throw new IllegalStateException("data pack " + pack + " changes world generation");
			}
		}
		if (kept.size() == enabled.size()) {
			return config;
		}
		return new WorldDataConfiguration(
			new net.minecraft.world.level.DataPackConfig(kept, config.dataPacks().getDisabled()), config.enabledFeatures());
	}

	private static final String[] WORLDGEN_DIRS = {"worldgen", "dimension", "dimension_type"};

	private static boolean packChangesWorldgen(final ServerLevel level, final String packId) {
		java.util.Optional<net.minecraft.server.packs.PackResources> found = level.getServer().getResourceManager().listPacks()
			.filter(p -> p.packId().equals(packId)).findFirst();
		if (found.isEmpty()) {
			return true;
		}
		net.minecraft.server.packs.PackResources pack = found.get();
		boolean[] hit = new boolean[1];
		for (String namespace : pack.getNamespaces(net.minecraft.server.packs.PackType.SERVER_DATA)) {
			for (String dir : WORLDGEN_DIRS) {
				pack.listResources(net.minecraft.server.packs.PackType.SERVER_DATA, namespace, dir, (id, stream) -> hit[0] = true);
				if (hit[0]) {
					return true;
				}
			}
		}
		return false;
	}

	private static byte[] encodeInit(final ServerLevel level) {
		WorldDataConfiguration config = workerDataConfiguration(level);
		ChunkGenerator generator = level.getChunkSource().getGenerator();
		DynamicOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE, level.registryAccess());
		Tag generatorTag = ChunkGenerator.CODEC.encodeStart(ops, generator).getOrThrow();
		Tag configTag = WorldDataConfiguration.CODEC.encodeStart(NbtOps.INSTANCE, config).getOrThrow();
		FriendlyByteBuf buf = WebGenCodec.buf();
		buf.writeByte(WebGenCodec.INIT);
		buf.writeVarInt(WebGenCodec.PROTOCOL);
		buf.writeUtf(level.dimension().identifier().toString());
		buf.writeLong(level.getSeed());
		buf.writeInt(level.getMinY());
		buf.writeInt(level.getHeight());
		buf.writeUtf(WebGenCodec.registryFingerprint(WebGenCodec.biomes(level.registryAccess())));
		buf.writeNbt(configTag);
		buf.writeNbt(generatorTag);
		return WebGenCodec.bytes(buf);
	}

	private boolean drain(final long budgetNanos) {
		final long deadline = budgetNanos > 0L ? System.nanoTime() + budgetNanos : Long.MAX_VALUE;
		byte[] msg;
		while ((msg = results.poll()) != null) {
			try {
				handleResult(msg);
			} catch (Throwable e) {
				notice("bad worker result (" + e + "); worker threads off for this session");
				disable();
				break;
			}
			if (System.nanoTime() >= deadline) {
				break;
			}
		}
		long now = System.currentTimeMillis();
		if (!disabled && workers.size() > minWarmWorkers) {
			if (pending.isEmpty()) {
				if (idleSinceMillis == 0L) {
					idleSinceMillis = now;
				} else if (now - idleSinceMillis >= IDLE_SCALE_DOWN_MILLIS) {
					int terminated = 0;
					for (int i = workers.size() - 1; i >= minWarmWorkers; i--) {
						GenWorker w = workers.get(i);
						if (w.inflight == 0) {
							w.terminated = true;
							w.terminate();
							workers.remove(i);
							terminated++;
						}
					}
					if (terminated > 0) {
						System.out.println("[26.3-server] gen lane: scaled down " + terminated
							+ " idle worker(s) (keeping " + workers.size() + " warm)");
					}
					idleSinceMillis = 0L;
				}
			} else {
				idleSinceMillis = 0L;
			}
		} else {
			idleSinceMillis = 0L;
		}
		if (completed > 0 && now - lastReportMillis > 10_000L) {
			lastReportMillis = now;
			System.out.println("[26.3-server] gen lane: " + stats());
		}
		return !results.isEmpty();
	}

	private void handleResult(final byte[] msg) {
		FriendlyByteBuf buf = WebGenCodec.wrap(msg);
		byte tag = buf.readByte();
		if (tag == WebGenCodec.READY) {
			int index = buf.readVarInt();
			System.out.println("[26.3-server] gen worker " + index + " ready");
			for (GenWorker w : workers) {
				if (w.index == index) {
					w.ready = true;
				}
			}
			return;
		}
		if (tag != WebGenCodec.RESULT) {
			throw new IllegalStateException("unknown gen message " + tag);
		}
		int id = buf.readInt();
		boolean ok = buf.readBoolean();
		GenWorker owner = owed.remove(id);
		if (owner != null) {
			owner.inflight--;
		}
		// Keep the job available to disable() for inline recovery if its result cannot be decoded.
		Pending p = pending.get(id);
		if (p == null) {
			return;
		}
		if (!ok) {
			String reason = buf.readUtf();
			boolean permanent = reason.startsWith("registry fingerprint ")
				|| reason.startsWith("worldgen registries ")
				|| reason.startsWith("generator ");
			ResourceKey<Level> dim = p.context.level().dimension();
			if (permanent) {
				if (dimensionsDeclined.add(dim)) {
					notice("worker declined " + dim.identifier() + " (" + reason + "); using the server thread");
				}
			} else {
				System.out.println("[26.3-server] gen worker declined job " + id + " (" + reason + "); running inline");
			}
			pending.remove(id);
			fallbacks++;
			runInline(p);
			return;
		}
		if (p.stage == ChunkStatus.NOISE_BIOMES) {
			WebGenCodec.readNoiseBiomes(buf, (ProtoChunk) p.chunk, p.context.level().palettedContainerFactory());
		} else {
			WebGenCodec.readTerrain(buf, p.chunk);
		}
		pending.remove(id);
		completed++;
		p.future.complete(p.chunk);
	}

	private void runInline(final Pending p) {
		Web263GenOffload.Handler saved = Web263GenOffload.handler;
		Web263GenOffload.handler = null;
		try {
			CompletableFuture<ChunkAccess> inline = p.stage == ChunkStatus.NOISE_BIOMES
				? ChunkStatusTasks.generateNoiseBiomes(p.context, p.step, p.cache, p.chunk)
				: ChunkStatusTasks.buildTerrain(p.context, p.step, p.cache, p.chunk);
			inline.whenComplete((c, t) -> {
				if (t != null) {
					p.future.completeExceptionally(t);
				} else {
					p.future.complete(c);
				}
			});
		} catch (Throwable t) {
			p.future.completeExceptionally(t);
		} finally {
			Web263GenOffload.handler = saved;
		}
	}

	@Override
	public void onBlockingWait() {
		// Drain any already-completed worker results without aborting unrelated in-flight jobs;
		// BlockableEventLoop.managedBlock calls runOnePendingInline() only if pollTask() runs dry.
		drain(0L);
	}

	@Override
	public boolean runOnePendingInline() {
		drain(0L);
		if (pending.isEmpty()) {
			return false;
		}
		int bestId = Integer.MIN_VALUE;
		for (Integer id : pending.keySet()) {
			if (id > bestId) {
				bestId = id;
			}
		}
		Pending p = pending.remove(bestId);
		if (p == null) {
			return false;
		}
		blockedFailovers++;
		fallbacks++;
		runInline(p);
		return true;
	}

	private void disable() {
		if (disabled) {
			return;
		}
		disabled = true;
		if (Web263GenOffload.handler == this) {
			Web263GenOffload.handler = null;
		}
		List<Pending> orphans = new ArrayList<>(pending.values());
		pending.clear();
		owed.clear();
		results.clear();
		dimensionInits.clear();
		dimensionsDeclined.clear();
		for (GenWorker w : workers) {
			w.terminated = true;
			w.terminate();
		}
		workers.clear();
		System.out.println("[26.3-server] gen lane disabled; " + orphans.size() + " stage(s) run inline");
		for (Pending p : orphans) {
			fallbacks++;
			runInline(p);
		}
	}

	// A crashed worker (often low memory on small devices) is replaced a few times before the lane
	// gives up; previously one failure sent every chunk to the server thread until a page reload.
	private void onWorkerFailed(final GenWorker w, final String reason) {
		System.out.println("[26.3-server] gen worker " + w.index + " failed: " + reason);
		if (disabled) {
			return;
		}
		w.terminated = true;
		w.terminate();
		workers.remove(w);
		List<Pending> orphans = new ArrayList<>();
		for (Map.Entry<Integer, GenWorker> e : new ArrayList<>(owed.entrySet())) {
			if (e.getValue() == w) {
				owed.remove(e.getKey());
				Pending p = pending.remove(e.getKey());
				if (p != null) {
					orphans.add(p);
				}
			}
		}
		for (Pending p : orphans) {
			fallbacks++;
			runInline(p);
		}
		if (failureRespawns < MAX_FAILURE_RESPAWNS) {
			failureRespawns++;
			if (spawnOne()) {
				System.out.println("[26.3-server] gen lane: replaced failed worker (" + failureRespawns + "/" + MAX_FAILURE_RESPAWNS + ")");
				return;
			}
		}
		if (workers.isEmpty()) {
			notice("worker thread failed (" + reason + "); chunks generate on the server thread until reload");
			disable();
		}
	}

	private record Pending(
		int id, ChunkStatus stage, WorldGenContext context, ChunkStep step, StaticCache2D<GenerationChunkHolder> cache,
		ChunkAccess chunk, GenWorker worker, CompletableFuture<ChunkAccess> future
	) {
		Pending(int id, ChunkStatus stage, WorldGenContext context, ChunkStep step, StaticCache2D<GenerationChunkHolder> cache,
			ChunkAccess chunk, GenWorker worker) {
			this(id, stage, context, step, cache, chunk, worker, new CompletableFuture<>());
		}
	}

	private final class GenWorker {
		final int index;
		final Set<ResourceKey<Level>> initialized = new HashSet<>();
		JSObject handle;
		int inflight;
		boolean ready;
		boolean terminated;

		GenWorker(final int index) {
			this.index = index;
		}

		void spawn() {
			handle = WebWorkerTransport.startGeneration();
			attach(handle, data -> {
				if (this.terminated) {
					return;
				}
				results.add(data.copyToJavaArray());
				WebServerMain.wake();
			}, reason -> {
				if (this.terminated) {
					return;
				}
				onWorkerFailed(this, reason);
			});
			if (!sendInit(handle, index)) {
				throw new IllegalStateException("compiled server module/URL unavailable for gen worker");
			}
		}

		void post(final byte[] bytes) {
			postBytes(handle, Int8Array.copyFromJavaArray(bytes));
		}

		void post(final Int8Array bytes) {
			postBytes(handle, bytes);
		}

		void terminate() {
			if (handle != null) {
				WebWorkerTransport.terminate(handle);
				handle = null;
			}
		}
	}

	@JSFunctor
	private interface DataHandler extends JSObject {
		void data(Int8Array data);
	}

	@JSFunctor
	private interface FailHandler extends JSObject {
		void failed(String reason);
	}

	@JSBody(params = {"w", "index"}, script =
		"var gen = self.__minecraftGenModule && self.__minecraftGenRuntimeSource;"
		+ "var mod = gen ? self.__minecraftGenModule : (self.__minecraftServerModule || null),"
		+ "    rt = gen ? self.__minecraftGenRuntimeSource : (self.__minecraftServerRuntimeSource || null),"
		+ "    url = self.__minecraftServerModuleUrl || null;"
		+ "if (!(mod || url)) return false;"
		+ "if (!self.__minecraftGenSliced && self.__minecraftGenAssets && self.__minecraftGenIndex) {"
		+ "  try {"
		+ "    var raw = self.__minecraftGenAssets;"
		+ "    var u8 = raw instanceof Uint8Array ? raw : new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength);"
		+ "    var parsed = typeof self.__minecraftGenIndex === 'string' ? JSON.parse(self.__minecraftGenIndex) : self.__minecraftGenIndex;"
		+ "    var keys = Object.keys(parsed), kept = [], keptOff = [], keptLen = [], total = 0, cur = 0;"
		+ "    for (var i = 0; i < keys.length; i++) {"
		+ "      var k = keys[i], e = parsed[k], o0, l0;"
		+ "      if (Array.isArray(e)) { o0 = e[0] | 0; l0 = e[1] | 0; }"
		+ "      else { o0 = cur; l0 = e | 0; cur += l0; }"
		+ "      if (k.indexOf('data/minecraft/worldgen/') === 0"
		+ "          || k.indexOf('data/minecraft/dimension') === 0"
		+ "          || k.indexOf('data/minecraft/tags/') === 0"
		+ "          || k.indexOf('data/minecraft/datapacks/') === 0"
		+ "          || k === 'version.json'"
		+ "          || k === 'pack.mcmeta') {"
		+ "        kept.push(k); keptOff.push(o0); keptLen.push(l0);"
		+ "        total += l0;"
		+ "      }"
		+ "    }"
		+ "    var useSab = typeof SharedArrayBuffer === 'function' && !!self.crossOriginIsolated;"
		+ "    var compact = useSab ? new Uint8Array(new SharedArrayBuffer(total)) : new Uint8Array(total), outIdx = {}, pos = 0;"
		+ "    for (var j = 0; j < kept.length; j++) {"
		+ "      var k2 = kept[j], off = keptOff[j], len = keptLen[j];"
		+ "      compact.set(u8.subarray(off, off + len), pos);"
		+ "      outIdx[k2] = len;"
		+ "      pos += len;"
		+ "    }"
		+ "    self.__minecraftGenAssets = compact;"
		+ "    self.__minecraftGenIndex = outIdx;"
		+ "  } catch (e) {}"
		+ "  self.__minecraftGenSliced = true;"
		+ "}"
		+ "w.postMessage({__minecraftGenInit: true, index: self.__minecraftGenIndex || null, assets: self.__minecraftGenAssets || null,"
		+ "  workerIndex: index, module: mod, runtime: rt, moduleUrl: url, assetUrls: self.__minecraftAssetUrls || null});"
		+ "return true;")
	private static native boolean sendInit(JSObject w, int index);

	@JSBody(params = {"w", "dat"}, script = "w.postMessage(dat.buffer, [dat.buffer]);")
	private static native void postBytes(JSObject w, Int8Array dat);

	@JSBody(params = {"w", "onData", "onFail"}, script =
		"w.onmessage = function(e) { if (e.data && e.data.__minecraftGenLog) { console.log(e.data.__minecraftGenLog); return; } onData(new Int8Array(e.data)); };"
		+ "w.onerror = function(e) { onFail(String((e && e.message) || e)); };"
		+ "w.onmessageerror = function() { onFail('messageerror'); };")
	private static native void attach(JSObject w, DataHandler onData, FailHandler onFail);
}
