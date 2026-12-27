// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.teavm.classlib.java.nio.file.TVfs;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;
import org.teavm.runtime.fs.VirtualFile;
import org.teavm.runtime.fs.VirtualFileAccessor;
import org.teavm.runtime.fs.VirtualFileSystem;
import org.teavm.runtime.fs.VirtualFileSystemProvider;

public final class WebSaves {
	private static final String DB = "minecraft_web263";

	private static final int SCHEMA = Credits.n(572475321);

	static final String SAVES = "/saves";
	static final String PACKS = "/resourcepacks";
	static final String DOWNLOADS = "/downloads";
	static final String CONFIG = "/config";
	static final String SCHEMATICS = "/schematics";

	// An IndexedDB key range only. Keep files beside the game executable
	// separate from identically named config files, worlds and jar mounts.
	static final String GAME_DATA = "/_game-data";
	private static Predicate<String> gameDataPath;

	public static void trackGameData(Predicate<String> filter) {
		gameDataPath = filter;
	}

	private static boolean tracksGameData() {
		if (gameDataPath != null) {
			for (String root : roots) {
				if (CONFIG.equals(root)) return true;
			}
		}
		return false;
	}

	private static boolean gameData(String path) {
		return gameDataPath != null && path.indexOf('/', 1) < 0 && gameDataPath.test(path) && tracksGameData();
	}

	static String storagePath(String path) {
		return gameData(path) ? GAME_DATA + path : path;
	}

	static String logicalPath(String key) {
		if (key == null || !key.startsWith(GAME_DATA + "/")) return key;
		String path = key.substring(GAME_DATA.length());
		return gameData(path) ? path : null;
	}

	// Unsplit keys are removed on migration and deletion. Piece keys
	// already include the store namespace and must be passed unchanged.
	private static void remove(String key) {
		if (!removeStoredKey(key.startsWith("/") ? storagePath(key) : key)) {
			throw new IllegalStateException("IndexedDB delete failed");
		}
	}

	private static final String[] ROOTS = {CONFIG, SAVES, PACKS, DOWNLOADS, SCHEMATICS};

	private static String[] roots = ROOTS;

	private static boolean split;

	private static final int FLUSH_INTERVAL_FRAMES = 120;

	private static final Map<String, long[]> snapshot = new HashMap<>();

	static final int PIECE = 262144;

	private static final Map<String, int[]> pieceHashes = new HashMap<>();

	private static final Map<String, Integer> mirroredSizes = new HashMap<>();

	private static final Map<String, BitSet> dirtyPieces = new HashMap<>();

	private static final Set<String> fullDirtyPaths = new HashSet<>();

	private static final Map<String, Integer> restoredPieces = new HashMap<>();

	private static boolean enabled;
	private static int sinceFlush;
	private static int restoreState; // 0 = idle, 1 = in-progress, 2 = done
	private static Runnable pendingRestoreNext;
	private static int mutationCounter;
	private static int lastFlushedMutation = -1;
	private static int idleFlushSkips;
	private static final int IDLE_SAFETY_FLUSH_SKIPS = 15;

	interface PieceSink {
		void put(String key, byte[] data, int len);

		void remove(String key);
	}

	private static final PieceSink IDB_SINK = new PieceSink() {
		@Override
		public void put(final String key, final byte[] data, final int len) {
			byte[] exact = len == data.length ? data : java.util.Arrays.copyOf(data, len);
			if (!WebSaves.put(key, Int8Array.copyFromJavaArray(exact))) {
				throw new IllegalStateException("IndexedDB write failed");
			}
		}

		@Override
		public void remove(final String key) {
			WebSaves.remove(key);
		}
	};

	private WebSaves() {
	}

	public static void prefetchRestore() {
		if (restoreState != 0) {
			return;
		}
		restore(null, true);
	}

	public static void restore(final Runnable next) {
		if (restoreState == 2) {
			if (next != null) {
				next.run();
			}
			return;
		}
		if (restoreState == 1) {
			if (next != null) {
				final Runnable prev = pendingRestoreNext;
				pendingRestoreNext = prev == null ? next : () -> {
					prev.run();
					next.run();
				};
			}
			return;
		}
		restore(next, true);
	}

	private static String joinRoots() {
		StringBuilder sb = new StringBuilder();
		if (tracksGameData()) sb.append(GAME_DATA).append('\n');
		for (int i = 0; i < roots.length; i++) {
			if (i > 0) {
				sb.append('\n');
			}
			sb.append(roots[i]);
		}
		return sb.toString();
	}

	private static void restore(final Runnable next, final boolean allowWipe) {
		restoreState = 1;
		pendingRestoreNext = next;
		splitRoots();
		for (String root : ROOTS) {
			mkdirs(root);
		}
		final long start = System.currentTimeMillis();
		final int[] files = {0};
		final boolean[] booted = {false};
		final boolean wipe = allowWipe && wipeRequested() && !split;
		if (wipe) {
			System.out.println("[26.3-web] ?wipe=1: clearing persisted worlds");
		} else if (split && wipeRequested()) {
			System.out.println("[26.3-web] ?wipe=1 ignored: worker mode owns /saves in the other realm");
		}
		openAndRestore(DB, SCHEMA, wipe, joinRoots(), (key, data) -> {
			try {
				int index = pieceIndex(key);
				String path = index < 0 ? key : piecePath(key);
				if (path == null || !mirrored(path)) {
					return;
				}
				if (index < 0) {
					writeFile(key, data.copyToJavaArray());
				} else {
					writePiece(path, index, data.copyToJavaArray());
					Integer seen = restoredPieces.get(path);
					if (seen == null || seen <= index) {
						restoredPieces.put(path, index + 1);
					}
				}
				files[0]++;
			} catch (Throwable e) {
				System.out.println("[26.3-web] could not restore " + key + ": " + e);
			}
		}, ok -> {
			try {
				enabled = ok;
				if (ok) {
					System.out.println("[26.3-web] restored " + files[0] + " persisted entries in "
						+ (System.currentTimeMillis() - start) + "ms");
					takeSnapshot();
				} else {
					System.out.println("[26.3-web] IndexedDB unavailable; worlds will not survive a reload");
				}
				installFsTracker();
				restoreState = 2;
			} catch (Throwable e) {
				enabled = false;
				restoreState = 2;
				System.out.println("[26.3-web] storage initialization failed: " + e);
				if (WebWorkerTransport.inWorker()) {
					booted[0] = true;
					pendingRestoreNext = null;
					WebWorkerNet.announceWorkerFailed("initializing storage", e);
					return;
				}
			}
			if (!booted[0]) {
				booted[0] = true;
				Runnable cont = pendingRestoreNext;
				pendingRestoreNext = null;
				if (cont != null) {
					cont.run();
				}
			}
		});
	}

	private static void splitRoots() {
		boolean inWorker = WebWorkerTransport.inWorker();
		splitRoots(inWorker, !inWorker && WebWorkerNet.savesOwnedByWorker());
	}

	static void splitRoots(boolean inWorker, boolean savesOwnedByWorker) {
		if (inWorker) {
			roots = new String[]{SAVES};
			TVfs.disown(PACKS);
			TVfs.disown(DOWNLOADS);
			TVfs.disown(SCHEMATICS);
			split = true;
		} else if (savesOwnedByWorker) {
			roots = new String[]{CONFIG, PACKS, DOWNLOADS, SCHEMATICS};
			TVfs.disown(SAVES);
			split = true;
		}
	}

	static boolean handSavesToWorker(final boolean workerRequested, final boolean workerSupported,
			final boolean fellBack) {
		return workerRequested && workerSupported && !fellBack;
	}

	public static void reclaimSavesForInProcess() {
		TVfs.reown(SAVES);
		roots = ROOTS;
		split = false;
		installFsTracker();
		markAllFullDirty();
		mutationCounter++;
	}

	public static void restoreReclaimedSaves(final Runnable next) {
		reclaimSavesForInProcess();
		restoreState = 0;
		pendingRestoreNext = null;
		restore(next, false);
	}

	public static boolean isSplit() {
		return split;
	}

	public static boolean persistenceEnabled() {
		return enabled;
	}

	public static boolean restoreComplete() {
		return restoreState == 2;
	}

	static boolean mirrored(final String path) {
		for (String root : roots) {
			if (path.startsWith(root + "/")) {
				return true;
			}
		}
		return gameData(path);
	}

	public static void tick() {
		if (enabled && ++sinceFlush >= FLUSH_INTERVAL_FRAMES) {
			sinceFlush = 0;
			if (fs() instanceof TrackingVirtualFileSystem
					&& mutationCounter == lastFlushedMutation
					&& dirtyPieces.isEmpty()
					&& fullDirtyPaths.isEmpty()
					&& ++idleFlushSkips < IDLE_SAFETY_FLUSH_SKIPS) {
				return;
			}
			idleFlushSkips = 0;
			flush();
		}
	}

	private static int pendingTransactions;
	private static int failedTransactions;
	private static Runnable afterTransactions;
	private static String saveFailure = "";

	public static String saveFailureReason() {
		if (!enabled) return "Browser storage is unavailable.";
		return saveFailure.isEmpty() ? "Check browser storage and free space." : saveFailure;
	}

	public static void flush() {
		if (enabled) {
			flushChanges();
		}
	}

	/** A clean snapshot can still have earlier autosaves in flight. Wait for all of them. */
	public static void flushFinal(boolean requirePersistence, Consumer<Boolean> done) {
		if (!enabled) {
			// Menu recovery still works without IndexedDB. Never claim a RAM-only world was saved.
			done.accept(!requirePersistence);
			return;
		}
		flushPass(failedTransactions, 5, done);
	}

	private static void flushPass(int failures, int remaining, Consumer<Boolean> done) {
		flushChanges();
		whenSettled(() -> {
			if (failedTransactions != failures || !enabled) {
				done.accept(false);
			} else if (mutationCounter == lastFlushedMutation) {
				done.accept(true);
			} else if (remaining > 1) {
				flushPass(failures, remaining - 1, done);
			} else {
				saveFailure = "Files are still changing. Wait a moment and retry.";
				done.accept(false);
			}
		});
	}

	private static void whenSettled(Runnable finish) {
		if (pendingTransactions == 0) {
			finish.run();
		} else {
			Runnable earlier = afterTransactions;
			afterTransactions = earlier == null ? finish : () -> {
				earlier.run();
				// An earlier waiter may have started a follow-up transaction.
				whenSettled(finish);
			};
		}
	}

	private static void flushChanges() {
		flushChanges(true);
	}

	private static void flushChanges(boolean recover) {
		installFsTracker();
		final int seenMutation = mutationCounter;
		Map<String, long[]> current = new HashMap<>();
		for (String root : roots) {
			walk(root, current);
		}
		List<String> changed = new ArrayList<>();
		List<String> gone = new ArrayList<>();
		diff(snapshot, current, changed, gone);
		addTrackedDirtyChanges(current, changed);
		if (changed.isEmpty() && gone.isEmpty()) {
			lastFlushedMutation = seenMutation;
			return;
		}
		final Map<String, long[]> prevGoneSnapshot = new HashMap<>();
		final Map<String, Integer> previousPieces = new HashMap<>();
		for (String path : changed) {
			rememberPieceCount(path, previousPieces);
		}
		for (String path : gone) {
			long[] prevMeta = snapshot.get(path);
			if (prevMeta != null) {
				prevGoneSnapshot.put(path, prevMeta);
			}
			rememberPieceCount(path, previousPieces);
		}
		pendingTransactions++;
		if (!beginTx(DB, recover, (ok, retry, reason) -> {
			if (!ok) {
				onTxFailed(changed, gone, prevGoneSnapshot, previousPieces);
				if (retry) {
					// Rebuild from the current VFS so recovery cannot replay stale
					// bytes over a later save or resurrect a deleted pack.
					try {
						flushChanges(false);
					} catch (RuntimeException e) {
						failedTransactions++;
						saveFailure = "Could not retry the save.";
					}
				} else {
					failedTransactions++;
					saveFailure = "QuotaExceededError".equals(reason)
						? "Browser storage is full. Free up space and try again."
						: "Browser storage failed. Check site permissions and free space.";
				}
			}
			if (--pendingTransactions == 0 && afterTransactions != null) {
				Runnable finish = afterTransactions;
				afterTransactions = null;
				finish.run();
			}
		})) {
			// The open or recovery callback will settle this pending transaction.
			return;
		}
		try {
			for (String path : changed) {
				if (!mirror(path)) {
					// Do not commit a partially readable file or a partial save batch.
					abortTx();
					return;
				}
			}
			for (String path : gone) {
				forget(path);
			}
		} catch (Throwable e) {
			abortTx();
			System.out.println("[26.3-web] could not write save batch: " + e);
			return;
		} finally {
			endTx();
		}
		lastFlushedMutation = seenMutation;
		snapshot.clear();
		snapshot.putAll(current);
	}

	private static void rememberPieceCount(String path, Map<String, Integer> counts) {
		int[] was = pieceHashes.get(path);
		Integer size = mirroredSizes.get(path);
		int count = Math.max(was == null ? 0 : was.length / 2, size == null ? 0 : pieceCount(size));
		count = Math.max(count, restoredPieces.getOrDefault(path, 0));
		if (count > 0) {
			counts.merge(path, count, Math::max);
		}
	}

	private static void onTxFailed(
			final List<String> batchChanged,
			final List<String> batchGone,
			final Map<String, long[]> prevGoneSnapshot,
			final Map<String, Integer> previousPieces) {
		mutationCounter++;
		for (String path : batchChanged) {
			// Also retry a deletion if this file disappeared while the transaction was pending.
			snapshot.put(path, new long[]{-1L, -1L});
			// A later transaction may already have extended this file. Keep its tail for forget().
			rememberPieceCount(path, restoredPieces);
			pieceHashes.remove(path);
			mirroredSizes.remove(path);
			fullDirtyPaths.add(path);
			dirtyPieces.remove(path);
		}
		for (String path : batchGone) {
			if (!snapshot.containsKey(path)) {
				long[] prevMeta = prevGoneSnapshot.get(path);
				snapshot.put(path, prevMeta != null ? prevMeta : new long[]{-1L, -1L});
			}
		}
		// Retain the old tail length too, in case a truncation has to be retried.
		for (Map.Entry<String, Integer> entry : previousPieces.entrySet()) {
			restoredPieces.merge(entry.getKey(), entry.getValue(), Math::max);
		}
	}

	private static final byte[] pieceBuffer = new byte[PIECE];

	private static boolean mirror(final String path) {
		return mirror(path, IDB_SINK);
	}

	static boolean mirror(final String path, final PieceSink sink) {
		VirtualFileAccessor accessor = fs().getFile(path).createAccessor(true, false, false);
		if (accessor == null) {
			return false;
		}
		try {
			int size;
			try {
				size = accessor.size();
			} catch (IOException e) {
				return false;
			}
			int pieces = pieceCount(size);
			int[] was = pieceHashes.get(path);
			if (was == null) {
				sink.remove(path);
			}
			int prevPieces = was == null ? 0 : was.length / 2;
			Integer prevSize = mirroredSizes.get(path);
			boolean shrank = prevSize != null && size < prevSize;
			BitSet dirty = dirtyPieces.get(path);
			boolean incremental = (fs() instanceof TrackingVirtualFileSystem)
					&& !shrank
					&& !fullDirtyPaths.contains(path)
					&& was != null
					&& prevPieces > 0
					&& pieces >= prevPieces
					&& dirty != null
					&& !dirty.isEmpty();

			int[] now = new int[pieces * 2];
			if (incremental) {
				System.arraycopy(was, 0, now, 0, prevPieces * 2);
				for (int i = dirty.nextSetBit(0); i >= 0 && i < pieces; i = dirty.nextSetBit(i + 1)) {
					if (!mirrorPiece(accessor, path, size, i, was, now, sink)) {
						return false;
					}
				}
				for (int i = prevPieces; i < pieces; i++) {
					if (!dirty.get(i)) {
						if (!mirrorPiece(accessor, path, size, i, was, now, sink)) {
							return false;
						}
					}
				}
			} else {
				for (int i = 0; i < pieces; i++) {
					if (!mirrorPiece(accessor, path, size, i, was, now, sink)) {
						return false;
					}
				}
			}
			Integer restored = restoredPieces.remove(path);
			int had = Math.max(prevPieces, restored == null ? 0 : restored);
			for (int i = pieces; i < had; i++) {
				sink.remove(pieceKey(path, i));
			}
			pieceHashes.put(path, now);
			mirroredSizes.put(path, size);
			dirtyPieces.remove(path);
			fullDirtyPaths.remove(path);
			return true;
		} finally {
			close(accessor);
		}
	}

	private static boolean mirrorPiece(
			final VirtualFileAccessor accessor,
			final String path,
			final int size,
			final int i,
			final int[] was,
			final int[] now,
			final PieceSink sink) {
		int len = Math.min(PIECE, Math.max(0, size - i * PIECE));
		if (!readInto(accessor, i * PIECE, len)) {
			return false;
		}
		hashPiece(pieceBuffer, len, now, i);
		if (pieceChanged(was, now, i)) {
			sink.put(pieceKey(path, i), pieceBuffer, len);
		}
		return true;
	}

	private static boolean readInto(final VirtualFileAccessor accessor, final int offset, final int len) {
		try {
			accessor.seek(offset);
			int at = 0;
			while (at < len) {
				int n = accessor.read(pieceBuffer, at, len - at);
				if (n <= 0) {
					return false;
				}
				at += n;
			}
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	private static void forget(final String path) {
		forget(path, IDB_SINK);
	}

	static void forget(final String path, final PieceSink sink) {
		sink.remove(path);
		int[] was = pieceHashes.remove(path);
		mirroredSizes.remove(path);
		dirtyPieces.remove(path);
		fullDirtyPaths.remove(path);
		Integer restored = restoredPieces.remove(path);
		int pieces = Math.max(was == null ? 0 : was.length / 2, restored == null ? 0 : restored);
		for (int i = 0; i < pieces; i++) {
			sink.remove(pieceKey(path, i));
		}
	}

	/** Explicit removal must also reach files a timed-out restore never saw. */
	public static void deleteIndexedDbPath(final String path) {
		snapshot.remove(path);
		pieceHashes.remove(path);
		mirroredSizes.remove(path);
		dirtyPieces.remove(path);
		fullDirtyPaths.remove(path);
		restoredPieces.remove(path);
		deleteStoredPath(DB, storagePath(path));
	}

	@JSBody(params = {"name", "path"}, script = ""
		+ "if (!path || typeof IDBKeyRange === 'undefined') { return; }"
		+ "var erase = function(db) {"
		+ "  var prefix = '\\u0001' + path;"
		+ "  var range = IDBKeyRange.bound(prefix + '\\u0001', prefix + '\\u0002', false, true);"
		+ "  var tx = db.transaction('files', 'readwrite');"
		+ "  tx.onabort = function() { console.error('[webmods] Could not delete ' + path, tx.error); };"
		+ "  var files = tx.objectStore('files');"
		+ "  files.delete(path); files.delete(range);"
		+ "};"
		+ "try { if (globalThis.__minecraftDb) { erase(globalThis.__minecraftDb); return; } } catch (e) {}"
		+ "try {"
		+ "  var rq = globalThis.indexedDB.open(name);"
		+ "  rq.onupgradeneeded = function() { rq.transaction.abort(); };"
		+ "  rq.onerror = function() { console.error('[webmods] Could not open storage for deletion', rq.error); };"
		+ "  rq.onsuccess = function() {"
		+ "    try { erase(rq.result); } catch (e) { console.error(e); } finally { rq.result.close(); }"
		+ "  };"
		+ "} catch (e) { console.error(e); }")
	private static native void deleteStoredPath(String name, String path);

	static String pieceKey(final String path, final int index) {
		return new StringBuilder().append('\u0001').append(storagePath(path)).append('\u0001')
				.append(index).toString();
	}

	static String piecePath(final String key) {
		if (key.startsWith(GAME_DATA + "/")) return logicalPath(key);
		if (key.isEmpty() || key.charAt(0) != '\u0001') {
			return null;
		}
		int split = key.lastIndexOf('\u0001');
		return split <= 1 ? null : logicalPath(key.substring(1, split));
	}

	static int pieceIndex(final String key) {
		// Game data is written as pieces. A whole value in this range
		// is a single first piece and must go through the same filter.
		if (key.startsWith(GAME_DATA + "/")) return 0;
		if (key.isEmpty() || key.charAt(0) != '\u0001') {
			return -1;
		}
		int split = key.lastIndexOf('\u0001');
		if (split <= 1 || split + 1 >= key.length()) {
			return -1;
		}
		int out = 0;
		for (int i = split + 1; i < key.length(); i++) {
			char c = key.charAt(i);
			if (c < '0' || c > '9') {
				return -1;
			}
			out = out * 10 + (c - '0');
		}
		return out;
	}

	static int pieceCount(final int size) {
		return Math.max(1, (size + PIECE - 1) / PIECE);
	}

	static void hashPiece(final byte[] buf, final int len, final int[] out, final int index) {
		int h1 = 0x811c9dc5 ^ len;
		int h2 = 0x01000193 + len * 0x9e3779b1;
		int at = 0;
		int limit8 = len & ~7;
		while (at < limit8) {
			int w0 = (buf[at] & 0xFF)
				| ((buf[at + 1] & 0xFF) << 8)
				| ((buf[at + 2] & 0xFF) << 16)
				| ((buf[at + 3] & 0xFF) << 24);
			int w1 = (buf[at + 4] & 0xFF)
				| ((buf[at + 5] & 0xFF) << 8)
				| ((buf[at + 6] & 0xFF) << 16)
				| ((buf[at + 7] & 0xFF) << 24);
			h1 = Integer.rotateLeft(h1 ^ (w0 * 0x85ebca6b), 13) * 0xc2b2ae35 + 0xe6546b64;
			h2 = Integer.rotateLeft(h2 ^ (w1 * 0xc2b2ae35), 15) * 0x85ebca6b + 0x27d4eb2f;
			h1 += h2;
			h2 ^= h1 >>> 11;
			at += 8;
		}
		if (at + 4 <= len) {
			int w = (buf[at] & 0xFF)
				| ((buf[at + 1] & 0xFF) << 8)
				| ((buf[at + 2] & 0xFF) << 16)
				| ((buf[at + 3] & 0xFF) << 24);
			h1 = Integer.rotateLeft(h1 ^ (w * 0x85ebca6b), 13) * 0xc2b2ae35;
			h2 = Integer.rotateLeft(h2 ^ (w * 0xc2b2ae35), 15) * 0x85ebca6b;
			at += 4;
		}
		while (at < len) {
			int b = buf[at++] & 0xFF;
			h1 = (h1 ^ b) * 0x01000193;
			h2 = (h2 + b) * 0x85ebca6b ^ (h2 >>> 15);
		}
		h1 ^= h1 >>> 16;
		h1 *= 0x85ebca6b;
		h1 ^= h1 >>> 13;
		h1 *= 0xc2b2ae35;
		h1 ^= h1 >>> 16;
		h2 ^= h2 >>> 16;
		h2 *= 0xc2b2ae35;
		h2 ^= h2 >>> 13;
		h2 *= 0x85ebca6b;
		h2 ^= h2 >>> 16;
		out[index * 2] = h1 ^ (h2 >>> 1);
		out[index * 2 + 1] = h2 ^ (h1 >>> 1);
	}

	static void installFsTracker() {
		VirtualFileSystem current = VirtualFileSystemProvider.getInstance();
		if (current != null && !(current instanceof TrackingVirtualFileSystem)) {
			VirtualFileSystemProvider.setInstance(new TrackingVirtualFileSystem(current));
		}
	}

	public static void markDirtyRange(final String path, final int offset, final int length) {
		if (path == null || length <= 0) {
			return;
		}
		int start = Math.max(0, offset);
		markDirtyBounds(path, start, (long) start + (long) length);
	}

	private static void markDirtyBounds(final String path, final int startOffset, final long endOffsetExclusive) {
		if (path == null || endOffsetExclusive <= startOffset) {
			return;
		}
		String norm = normalizePath(path);
		if (!mirrored(norm)) {
			return;
		}
		mutationCounter++;
		if (fullDirtyPaths.contains(norm)) {
			return;
		}
		int firstPiece = startOffset / PIECE;
		int lastPiece = (int) ((endOffsetExclusive - 1L) / PIECE);
		BitSet bits = dirtyPieces.get(norm);
		if (bits == null) {
			bits = new BitSet(lastPiece + 1);
			dirtyPieces.put(norm, bits);
		}
		bits.set(firstPiece, lastPiece + 1);
	}

	public static void markFullDirty(final String path) {
		if (path == null) {
			return;
		}
		String norm = normalizePath(path);
		if (!mirrored(norm)) {
			return;
		}
		mutationCounter++;
		fullDirtyPaths.add(norm);
		dirtyPieces.remove(norm);
	}

	static void markAllFullDirty() {
		mutationCounter++;
		fullDirtyPaths.addAll(dirtyPieces.keySet());
		dirtyPieces.clear();
		fullDirtyPaths.addAll(pieceHashes.keySet());
	}

	static void resetTrackingForTest() {
		snapshot.clear();
		pieceHashes.clear();
		mirroredSizes.clear();
		dirtyPieces.clear();
		fullDirtyPaths.clear();
		restoredPieces.clear();
		mutationCounter = 0;
		lastFlushedMutation = -1;
		idleFlushSkips = 0;
		pendingTransactions = 0;
		failedTransactions = 0;
		saveFailure = "";
		afterTransactions = null;
		restoreState = 0;
		pendingRestoreNext = null;
	}

	private static void addTrackedDirtyChanges(final Map<String, long[]> current, final List<String> changed) {
		if (dirtyPieces.isEmpty() && fullDirtyPaths.isEmpty()) {
			return;
		}
		Set<String> already = changed.size() > 8 ? new HashSet<>(changed) : null;
		List<String> stale = null;
		for (String path : dirtyPieces.keySet()) {
			if (current.containsKey(path)) {
				if (already != null ? already.add(path) : !changed.contains(path)) {
					changed.add(path);
				}
			} else if (mirrored(path) && !snapshot.containsKey(path)) {
				if (stale == null) {
					stale = new ArrayList<>();
				}
				stale.add(path);
			}
		}
		if (stale != null) {
			for (String path : stale) {
				dirtyPieces.remove(path);
			}
			stale.clear();
		}
		for (String path : fullDirtyPaths) {
			if (current.containsKey(path)) {
				if (already != null ? already.add(path) : !changed.contains(path)) {
					changed.add(path);
				}
			} else if (mirrored(path) && !snapshot.containsKey(path)) {
				if (stale == null) {
					stale = new ArrayList<>();
				}
				stale.add(path);
			}
		}
		if (stale != null) {
			for (String path : stale) {
				fullDirtyPaths.remove(path);
			}
		}
	}

	static boolean isCandidateRoot(final String path) {
		for (String root : ROOTS) {
			if (path.startsWith(root + "/")) {
				return true;
			}
		}
		return gameData(path);
	}

	static String normalizePath(final String path) {
		if (path == null || path.isEmpty()) {
			return "/";
		}
		int len = path.length();
		if (path.charAt(0) == '/' && (len == 1 || path.charAt(len - 1) != '/') && path.indexOf("//") < 0) {
			return path;
		}
		StringBuilder sb = new StringBuilder(len + 1);
		sb.append('/');
		boolean prevSlash = true;
		for (int i = 0; i < len; i++) {
			char c = path.charAt(i);
			if (c == '/') {
				if (!prevSlash) {
					sb.append('/');
					prevSlash = true;
				}
			} else {
				sb.append(c);
				prevSlash = false;
			}
		}
		int outLen = sb.length();
		if (outLen > 1 && sb.charAt(outLen - 1) == '/') {
			sb.setLength(outLen - 1);
		}
		return sb.toString();
	}

	private static String childPath(final String dir, final String name) {
		if (name == null || name.isEmpty()) {
			return dir;
		}
		return dir.equals("/") ? "/" + name : dir + "/" + name;
	}

	private static final class TrackingVirtualFileSystem implements VirtualFileSystem {
		private final VirtualFileSystem delegate;

		TrackingVirtualFileSystem(final VirtualFileSystem delegate) {
			this.delegate = delegate;
		}

		@Override
		public String getUserDir() {
			return this.delegate.getUserDir();
		}

		@Override
		public VirtualFile getFile(final String path) {
			VirtualFile inner = this.delegate.getFile(path);
			return inner == null ? null : new TrackingVirtualFile(inner, normalizePath(path));
		}

		@Override
		public boolean isWindows() {
			return this.delegate.isWindows();
		}

		@Override
		public String canonicalize(final String path) {
			return this.delegate.canonicalize(path);
		}
	}

	private static final class TrackingVirtualFile implements VirtualFile {
		final VirtualFile delegate;
		final String path;

		TrackingVirtualFile(final VirtualFile delegate, final String path) {
			this.delegate = delegate;
			this.path = path;
		}

		@Override
		public String getName() {
			return this.delegate.getName();
		}

		@Override
		public boolean isDirectory() {
			return this.delegate.isDirectory();
		}

		@Override
		public boolean isFile() {
			return this.delegate.isFile();
		}

		@Override
		public String[] listFiles() {
			return this.delegate.listFiles();
		}

		@Override
		public VirtualFileAccessor createAccessor(final boolean readable, final boolean writable, final boolean append) {
			VirtualFileAccessor inner = this.delegate.createAccessor(readable, writable, append);
			if (inner == null || !writable || !isCandidateRoot(this.path)) {
				return inner;
			}
			if (!append) {
				markFullDirty(this.path);
			}
			return new TrackingVirtualFileAccessor(inner, this.path);
		}

		@Override
		public boolean createFile(final String name) throws IOException {
			boolean created = this.delegate.createFile(name);
			if (created) {
				markFullDirty(childPath(this.path, name));
			}
			return created;
		}

		@Override
		public boolean createDirectory(final String name) {
			return this.delegate.createDirectory(name);
		}

		@Override
		public boolean delete() {
			boolean deleted = this.delegate.delete();
			if (deleted) {
				markFullDirty(this.path);
			}
			return deleted;
		}

		@Override
		public boolean adopt(final VirtualFile file, final String newName) {
			VirtualFile raw = file instanceof TrackingVirtualFile ? ((TrackingVirtualFile) file).delegate : file;
			boolean isDir = raw != null && raw.isDirectory();
			boolean adopted = this.delegate.adopt(raw, newName);
			if (adopted) {
				if (isDir) {
					markAllFullDirty();
				} else {
					markFullDirty(childPath(this.path, newName));
					if (file instanceof TrackingVirtualFile) {
						markFullDirty(((TrackingVirtualFile) file).path);
					}
				}
			}
			return adopted;
		}

		@Override
		public boolean canRead() {
			return this.delegate.canRead();
		}

		@Override
		public boolean canWrite() {
			return this.delegate.canWrite();
		}

		@Override
		public long lastModified() {
			return this.delegate.lastModified();
		}

		@Override
		public boolean setLastModified(final long time) {
			return this.delegate.setLastModified(time);
		}

		@Override
		public boolean setReadOnly(final boolean readOnly) {
			return this.delegate.setReadOnly(readOnly);
		}

		@Override
		public int length() {
			return this.delegate.length();
		}
	}

	private static final class TrackingVirtualFileAccessor implements VirtualFileAccessor {
		private final VirtualFileAccessor delegate;
		private final String path;

		TrackingVirtualFileAccessor(final VirtualFileAccessor delegate, final String path) {
			this.delegate = delegate;
			this.path = path;
		}

		@Override
		public int read(final byte[] buffer, final int offset, final int length) throws IOException {
			return this.delegate.read(buffer, offset, length);
		}

		@Override
		public void write(final byte[] buffer, final int offset, final int length) throws IOException {
			int start = this.delegate.tell();
			int prevSize = this.delegate.size();
			this.delegate.write(buffer, offset, length);
			if (length > 0) {
				int rangeStart = Math.max(0, Math.min(start, prevSize));
				long rangeEnd = (long) start + (long) length;
				markDirtyBounds(this.path, rangeStart, rangeEnd);
			} else if (start > prevSize) {
				markDirtyBounds(this.path, Math.max(0, prevSize), (long) start);
			}
		}

		@Override
		public int tell() throws IOException {
			return this.delegate.tell();
		}

		@Override
		public void seek(final int pos) throws IOException {
			this.delegate.seek(pos);
		}

		@Override
		public void skip(final int amount) throws IOException {
			this.delegate.skip(amount);
		}

		@Override
		public int size() throws IOException {
			return this.delegate.size();
		}

		@Override
		public void resize(final int size) throws IOException {
			int prevSize = this.delegate.size();
			this.delegate.resize(size);
			if (size < prevSize) {
				if (size <= 0) {
					markFullDirty(this.path);
				} else {
					markDirtyBounds(this.path, Math.max(0, size - 1), (long) prevSize);
				}
			} else if (size > prevSize) {
				markDirtyBounds(this.path, Math.max(0, prevSize), (long) size);
			}
		}

		@Override
		public void close() throws IOException {
			this.delegate.close();
		}

		@Override
		public void flush() throws IOException {
			this.delegate.flush();
		}
	}

	static boolean pieceChanged(final int[] was, final int[] now, final int i) {
		if (was == null || i * 2 + 1 >= was.length) {
			return true;
		}
		return was[i * 2] != now[i * 2] || was[i * 2 + 1] != now[i * 2 + 1];
	}

	static void diff(final Map<String, long[]> was, final Map<String, long[]> now,
			final List<String> changed, final List<String> gone) {
		for (Map.Entry<String, long[]> entry : now.entrySet()) {
			long[] before = was.get(entry.getKey());
			long[] after = entry.getValue();
			if (before == null || before[0] != after[0] || before[1] != after[1]) {
				changed.add(entry.getKey());
			}
		}
		for (String path : was.keySet()) {
			if (!now.containsKey(path)) {
				gone.add(path);
			}
		}
	}

	private static void takeSnapshot() {
		snapshot.clear();
		dirtyPieces.clear();
		fullDirtyPaths.clear();
		for (String root : roots) {
			walk(root, snapshot);
		}
		lastFlushedMutation = mutationCounter;
		idleFlushSkips = 0;
	}

	static void walk(final String path, final Map<String, long[]> out) {
		// The page owns this small set of files. Never recurse from the
		// root or walk the worker's saves to discover them.
		if (CONFIG.equals(path) && tracksGameData()) {
			String[] children = fs().getFile("/").listFiles();
			if (children != null) {
				for (String child : children) {
					String key = "/" + child;
					if (gameData(key) && fs().getFile(key).isFile()) walk(key, out);
				}
			}
		}
		VirtualFile file = fs().getFile(path);
		if (file.isFile()) {
			out.put(path, new long[]{file.length(), file.lastModified()});
			return;
		}
		if (!file.isDirectory()) {
			return;
		}
		String[] names = file.listFiles();
		if (names == null) {
			return;
		}
		for (String name : names) {
			walk(path + "/" + name, out);
		}
	}

	private static VirtualFileSystem fs() {
		return VirtualFileSystemProvider.getInstance();
	}

	public static byte[] readFile(final String path) {
		VirtualFile file = fs().getFile(path);
		VirtualFileAccessor accessor = file.createAccessor(true, false, false);
		if (accessor == null) {
			return null;
		}
		try {
			byte[] out = new byte[accessor.size()];
			int off = 0;
			while (off < out.length) {
				int n = accessor.read(out, off, out.length - off);
				if (n <= 0) {
					break;
				}
				off += n;
			}
			return out;
		} catch (IOException e) {
			return null;
		} finally {
			close(accessor);
		}
	}

	public static void writeFile(final String path, final byte[] bytes) throws IOException {
		VirtualFileAccessor accessor = openForWrite(path);
		try {
			accessor.resize(0);
			accessor.seek(0);
			accessor.write(bytes, 0, bytes.length);
		} finally {
			close(accessor);
		}
	}

	public static void deleteFile(final String path) {
		if (path == null || path.isEmpty()) {
			return;
		}
		VirtualFile file = fs().getFile(path);
		if (file.isFile()) {
			file.delete();
		}
		deleteIndexedDbPath(path);
	}

	public static void trimFiles(final String path, final int maxFiles) {
		VirtualFile directory = fs().getFile(path);
		String[] names = directory.listFiles();
		if (names == null) {
			return;
		}
		List<VirtualFile> files = new ArrayList<>();
		for (String name : names) {
			VirtualFile file = fs().getFile(path + "/" + name);
			if (file.isFile()) {
				files.add(file);
			}
		}
		files.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
		for (int i = Math.max(0, maxFiles); i < files.size(); i++) {
			files.get(i).delete();
		}
	}

	static void writePiece(final String path, final int index, final byte[] bytes) throws IOException {
		VirtualFileAccessor accessor = openForWrite(path);
		try {
			int offset = index * PIECE;
			int need = offset + bytes.length;
			if (accessor.size() < need) {
				accessor.resize(need);
			}
			accessor.seek(offset);
			accessor.write(bytes, 0, bytes.length);
		} finally {
			close(accessor);
		}
	}

	private static VirtualFileAccessor openForWrite(final String path) throws IOException {
		int slash = path.lastIndexOf('/');
		VirtualFile dir = mkdirs(slash <= 0 ? "/" : path.substring(0, slash));
		String name = path.substring(slash + 1);
		if (!fs().getFile(path).isFile()) {
			dir.createFile(name);
		}
		VirtualFileAccessor accessor = fs().getFile(path).createAccessor(false, true, true);
		if (accessor == null) {
			throw new IOException("cannot open " + path);
		}
		return accessor;
	}

	public static VirtualFile mkdirs(final String path) {
		VirtualFile file = fs().getFile(path);
		if (file.isDirectory()) {
			return file;
		}
		List<String> missing = new ArrayList<>();
		String at = path;
		while (!at.equals("/") && !fs().getFile(at).isDirectory()) {
			int slash = at.lastIndexOf('/');
			missing.add(at.substring(slash + 1));
			at = slash <= 0 ? "/" : at.substring(0, slash);
		}
		VirtualFile dir = fs().getFile(at);
		for (int i = missing.size() - 1; i >= 0; i--) {
			dir.createDirectory(missing.get(i));
			at = at.equals("/") ? "/" + missing.get(i) : at + "/" + missing.get(i);
			dir = fs().getFile(at);
		}
		return dir;
	}

	private static void close(final VirtualFileAccessor accessor) {
		try {
			accessor.close();
		} catch (IOException e) {
		}
	}

	// Vanilla starts without the JVM bridge. Give the shell access to the same tracked files in that case.
	static void bindDirectoryManager() {
		bindFiles(path -> {
			if (!TVfs.owns(path)) return -1;
			VirtualFile file = TVfs.at(path);
			return file.isDirectory() ? -2 : file.isFile() ? file.length() : -1;
		}, path -> TVfs.owns(path) ? String.join("\n", TVfs.children(TVfs.at(path))) : "", path -> {
			if (!TVfs.owns(path)) return null;
			byte[] data = readFile(path);
			return data == null ? null : Int8Array.copyFromJavaArray(data);
		}, (path, data) -> {
			if (!TVfs.owns(path)) return false;
			try {
				writeFile(path, data.copyToJavaArray());
				return true;
			} catch (IOException e) {
				return false;
			}
		}, path -> TVfs.owns(path) && TVfs.at(path).isFile() && TVfs.at(path).delete(), WebSaves::flush);
	}

	// Nonnegative byte length, -2 for directories, -1 for missing or unavailable entries.
	@JSFunctor private interface StatFile extends JSObject { int stat(String path); }
	@JSFunctor private interface ListFiles extends JSObject { String list(String path); }
	@JSFunctor private interface ReadFile extends JSObject { Int8Array read(String path); }
	@JSFunctor private interface WriteFile extends JSObject { boolean write(String path, Int8Array data); }
	@JSFunctor private interface DeleteFile extends JSObject { boolean remove(String path); }
	@JSFunctor private interface FlushFiles extends JSObject { void flush(); }

	@JSBody(params = {"stat", "list", "read", "write", "remove", "flush"}, script = ""
		+ "var web = window.MinecraftWeb;"
		+ "if (web && web.bindVfs) { web.bindVfs(stat, list, read, write, remove, flush); }")
	private static native void bindFiles(StatFile stat, ListFiles list, ReadFile read, WriteFile write,
			DeleteFile remove, FlushFiles flush);

	@JSFunctor
	private interface EntryHandler extends JSObject {
		void entry(String path, Int8Array data);
	}

	@JSFunctor
	private interface DoneHandler extends JSObject {
		void done(boolean ok);
	}

	@JSBody(params = {"name", "schema", "wipe", "rootsSpec", "onEntry", "onDone"}, script = ""
		+ "var settled = false;"
		+ "var timerId = 0;"
		// Overlap the open with synchronous bootstrap. Rebase the deadline
		// once, when the event loop can actually deliver the pending open.
		+ "var firstTurn = setTimeout(function() {"
		+ "  firstTurn = 0;"
		+ "  if (settled) { return; }"
		+ "  startedAt = Date.now();"
		+ "  clearTimeout(timerId);"
		+ "  timerId = setTimeout(deadline, openTimeoutMs);"
		+ "}, 0);"
		+ "var finish = function(ok) { if (settled) { return; }"
		+ " if (firstTurn) { clearTimeout(firstTurn); firstTurn = 0; }"
		+ " settled = true; if (timerId) { clearTimeout(timerId); timerId = 0; }"
		+ " try { onDone(ok); } catch (e) {} };"
		+ "var fail = function() { finish(false); };"
		+ "var rq = null;"
		+ "var isFileOrigin = false;"
		+ "try { isFileOrigin = !!(globalThis.location && globalThis.location.protocol === 'file:'); } catch (e) {}"
		+ "var openTimeoutMs = isFileOrigin ? 1200 : 5000;"
		+ "var hardCapMs = isFileOrigin ? 30000 : 60000;"
		+ "var stallTimeoutMs = isFileOrigin ? 4000 : 8000;"
		+ "var scanning = false;"
		+ "var startedAt = Date.now();"
		// Keep a stalled offline scan short while allowing a large, active restore.
		+ "var lastProgress = startedAt;"
		+ "var deadline = function() {"
		+ "  if (settled) { return; }"
		+ "  var elapsed = Date.now() - startedAt;"
		+ "  var idle = Date.now() - Math.max(startedAt, lastProgress);"
		// Allow a cold hosted cursor to start before applying the inter-entry timeout.
		+ "  var idleLimit = !isFileOrigin && !scanning ? 15000 : stallTimeoutMs;"
		+ "  if (rq && rq.readyState === 'done' && elapsed < hardCapMs && idle < idleLimit) {"
		+ "    timerId = setTimeout(deadline, Math.min(1000, hardCapMs - elapsed)); return;"
		+ "  }"
		+ "  console.error('[26.3-web] IndexedDB timed out after ' + elapsed + 'ms'"
		+ "    + (isFileOrigin ? ' (file:// origin)' : '') + '; continuing without persistence');"
		+ "  finish(false);"
		+ "};"
		+ "timerId = setTimeout(deadline, openTimeoutMs);"
		+ "try {"
		+ "  if (!globalThis.indexedDB) { fail(); return; }"
		+ "  if (wipe) { globalThis.indexedDB.deleteDatabase(name); }"
		+ "  var open = function(retry) {"
		+ "  if (settled) { return; }"
		+ "  try { rq = retry ? globalThis.indexedDB.open(name) : globalThis.indexedDB.open(name, schema); }"
		+ "  catch (err) { if (typeof console !== 'undefined' && console.warn) { console.warn('[26.3-web] IndexedDB open threw:', err); } fail(); return; }"
		+ "  rq.onerror = function() {"
		+ "    if (!retry && rq.error && rq.error.name === 'VersionError') { open(true); } else { if (typeof console !== 'undefined' && console.warn) { console.warn('[26.3-web] IndexedDB open failed:', rq.error && rq.error.name, rq.error && rq.error.message); } fail(); }"
		+ "  };"
		+ "  rq.onblocked = function() { if (typeof console !== 'undefined' && console.warn) { console.warn('[26.3-web] IndexedDB open blocked'); } fail(); };"
		+ "  rq.onupgradeneeded = function() {"
		+ "    if (retry) { rq.transaction.abort(); return; }"
		+ "    var db = rq.result;"
		+ "    if (db.objectStoreNames.contains('files')) { db.deleteObjectStore('files'); }"
		+ "    db.createObjectStore('files');"
		+ "  };"
		+ "  rq.onsuccess = function() {"
		+ "    var db = rq.result;"
		+ "    if (settled) { try { db.close(); } catch (e) {} return; }"
		+ "    db.onclose = function() { if (globalThis.__minecraftDb === db) { globalThis.__minecraftDb = null; } };"
		+ "    db.onversionchange = function() { db.onclose(); db.close(); };"
		+ "    globalThis.__minecraftDb = db;"
		+ "    lastProgress = Date.now();"
		+ "    try {"
		+ "      var tx = db.transaction('files', 'readonly');"
		+ "      tx.onerror = tx.onabort = function() {"
		+ "        console.error('[26.3-web] IndexedDB restore', tx.error && tx.error.name, tx.error && tx.error.message);"
		+ "        fail();"
		+ "      };"
		+ "      var os = tx.objectStore('files');"
		+ "      var ranges = [];"
		+ "      if (rootsSpec && typeof IDBKeyRange !== 'undefined' && typeof IDBKeyRange.bound === 'function') {"
		+ "        var list = rootsSpec.split('\\n');"
		+ "        for (var i = 0; i < list.length; i++) {"
		+ "          var r = list[i]; if (!r) { continue; }"
		+ "          var p1 = r + '/';"
		+ "          var p2 = '\\u0001' + p1;"
		+ "          ranges.push(IDBKeyRange.bound(p1, r + '0', false, true));"
		+ "          ranges.push(IDBKeyRange.bound(p2, '\\u0001' + r + '0', false, true));"
		+ "        }"
		+ "      }"
		+ "      var scanIndex = 0;"
		+ "      var scanNext = function() {"
		+ "        if (settled) { return; }"
		+ "        var cur;"
		+ "        if (ranges.length) {"
		+ "          if (scanIndex >= ranges.length) { finish(true); return; }"
		+ "          cur = os.openCursor(ranges[scanIndex++]);"
		+ "        } else {"
		+ "          cur = os.openCursor();"
		+ "        }"
		+ "        cur.onerror = fail;"
		+ "        cur.onsuccess = function() {"
		+ "          if (settled) { return; }"
		+ "          scanning = true;"
		+ "          lastProgress = Date.now();"
		+ "          var c = cur.result;"
		+ "          if (!c) { if (ranges.length && scanIndex < ranges.length) { scanNext(); } else { finish(true); } return; }"
		+ "          try { onEntry(c.key, new Int8Array(c.value)); } catch (e) { console.error(e); }"
		+ "          c.continue();"
		+ "        };"
		+ "      };"
		+ "      scanNext();"
		+ "    } catch (e) {"
		+ "      if (!retry && e.name === 'InvalidStateError') { db.onversionchange(); open(true); } else { fail(); }"
		+ "    }"
		+ "  };"
		+ "  };"
		+ "  open(false);"
		+ "} catch (e) { fail(); }")
	private static native void openAndRestore(String name, int schema, boolean wipe, String rootsSpec, EntryHandler onEntry, DoneHandler onDone);

	@JSFunctor
	private interface TransactionHandler extends JSObject {
		void done(boolean ok, boolean retry, String error);
	}

	@JSBody(params = {"name", "recover", "onDone"}, script = """
		var db = globalThis.__minecraftDb;
		var settled = false;
		var timer = 0;
		function finish(ok, retry, error) {
			if (settled) { return; }
			settled = true;
			if (timer) { clearTimeout(timer); }
			onDone(ok, retry, error || '');
		}
		function log(where, err) {
			console.error('[26.3-web] IndexedDB ' + where, err && err.name, err && err.message);
		}
		function reopen() {
			if (globalThis.__minecraftDb === db) { globalThis.__minecraftDb = null; }
			try { if (db) { db.close(); } } catch (e) {}
			if (!recover) { finish(false, false, 'InvalidStateError'); return; }
			timer = setTimeout(function() { finish(false, false, 'TimeoutError'); }, 3000);
			try {
				var req = globalThis.indexedDB.open(name);
				req.onupgradeneeded = function() { req.transaction.abort(); };
				req.onerror = function() { log('reopen', req.error); finish(false, false, req.error && req.error.name); };
				req.onsuccess = function() {
					var opened = req.result;
					if (settled || globalThis.__minecraftDb) {
						opened.close();
					} else {
						opened.onclose = function() {
							if (globalThis.__minecraftDb === opened) { globalThis.__minecraftDb = null; }
						};
						opened.onversionchange = function() { opened.onclose(); opened.close(); };
						globalThis.__minecraftDb = opened;
					}
					finish(false, true, 'InvalidStateError');
				};
			} catch (e) { log('reopen', e); finish(false, false, e.name); }
		}
		function failed(err) {
			var reason = err && err.name;
			if (reason === 'InvalidStateError') { reopen(); return; }
			if (!recover || reason !== 'QuotaExceededError') { finish(false, false, reason); return; }
			// Only discard translated programs. Pack archives live in the files store.
			var retry = function() { finish(false, true, reason); };
			timer = setTimeout(retry, 2500);
			try {
				var cache = globalThis.__minecraftShaderCacheDb;
				globalThis.__minecraftShaderCacheDb = null;
				if (cache) { cache.close(); }
				var drop = globalThis.indexedDB.deleteDatabase('minecraft-web-shader-cache');
				drop.onsuccess = drop.onerror = retry;
			} catch (e) { retry(); }
		}
		globalThis.__minecraftTx = null;
		if (!db) { setTimeout(reopen, 0); return false; }
		try {
			var tx = db.transaction('files', 'readwrite');
			var batch = { tx: tx, error: null };
			tx.onerror = function(ev) {
				batch.error = (ev && ev.target && ev.target.error) || tx.error || batch.error;
				log('error', tx.error || batch.error);
			};
			tx.onabort = function() {
				log('abort', tx.error || batch.error);
				failed(batch.error && batch.error.name === 'QuotaExceededError' ? batch.error : tx.error || batch.error);
			};
			tx.oncomplete = function() {
				if (batch.error) { failed(batch.error); } else { finish(true, false, ''); }
			};
			globalThis.__minecraftTx = batch;
			return true;
		} catch (e) {
			log('transaction', e);
			setTimeout(function() { failed(e); }, 0);
			return false;
		}
		""")
	private static native boolean beginTx(String name, boolean recover, TransactionHandler onDone);

	@JSBody(script = "try { globalThis.__minecraftTx.tx.abort(); } catch (e) {}")
	private static native void abortTx();

	@JSBody(params = {}, script = "globalThis.__minecraftTx = null;")
	private static native void endTx();

	@JSBody(params = {"path", "data"}, script = ""
		+ "try {"
		+ "  var buf = (data.byteOffset === 0 && data.byteLength === data.buffer.byteLength)"
		+ "    ? data.buffer : data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength);"
		+ "  globalThis.__minecraftTx.tx.objectStore('files').put(buf, path);"
		+ "  return true;"
		+ "} catch (e) { globalThis.__minecraftTx.error = e; return false; }")
	private static native boolean put(String path, Int8Array data);

	@JSBody(params = {"path"}, script = ""
		+ "try { globalThis.__minecraftTx.tx.objectStore('files').delete(path); return true; }"
		+ "catch (e) { globalThis.__minecraftTx.error = e; return false; }")
	private static native boolean removeStoredKey(String path);

	@JSBody(params = {}, script = "try { var s = globalThis.location && globalThis.location.search;"
		+ " return !!s && /[?&]wipe=1/.test(s); } catch (e) { return false; }")
	private static native boolean wipeRequested();
}
