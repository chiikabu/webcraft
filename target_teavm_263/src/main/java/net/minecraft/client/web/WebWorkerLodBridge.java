package net.minecraft.client.web;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import net.minecraft.client.web.lod.WebLodEngine;
import org.jspecify.annotations.Nullable;

/**
 * Client-side binary IPC bridge for {@code CH_LOD} ("LOD") between {@link WebLodEngine} on the
 * page thread and {@link WebWorkerLodSampler} running inside the singleplayer server Web Worker.
 *
 * <p>Zero overhead when LOD is disabled: no messages are sent or queued until {@link #sendRequest}
 * receives {@code enabled == true}.
 */
public final class WebWorkerLodBridge {
	static final byte OP_STOP = 0;
	static final byte OP_CONFIG = 1;
	static final byte OP_BATCH = 2;
	static final int FLAG_HAS_WATER = 1;
	static final int FLAG_HAS_MATERIALS = 2;
	static final int FLAG_BILINEAR_5X5 = 4;
	static final int FLAG_BILINEAR_3X3 = 8;

	private static WebLifecycleMsg.@Nullable Pipe clientPipe;
	private static boolean hookInstalled;

	// Last request state for deduplication and replay if worker attaches after LOD was enabled
	private static boolean lastEnabled;
	private static int lastEpoch = -1;
	private static String lastDimKey = "";
	private static int lastCamCx = Integer.MIN_VALUE;
	private static int lastCamCz = Integer.MIN_VALUE;
	private static int lastVanillaRd = -1;
	private static int lastLodDist = -1;
	private static boolean lastLowEnd;
	private static boolean hasPendingConfig;
	private static byte[] lastBatchDimBytes = new byte[0];
	private static String lastBatchDimKey = "";

	// Budgeted RAF-frame batch queue + resumable mid-batch cursor (prevents worker postMessage flood
	// from starving requestAnimationFrame to 1 FPS during 256-chunk streaming while dropping 0 chunks!)
	private static final ArrayDeque<byte[]> PENDING_BATCHES = new ArrayDeque<>(64);
	private static @Nullable byte[] activeBatch;
	private static int activePos;
	private static String activeDimKey = "";
	private static int activeRemaining;

	// Reusable decode scratch arrays (zero per-chunk allocations on the client render thread)
	private static final short[] SCRATCH_CORNER_Y_25 = new short[25];
	private static final short[] SCRATCH_CORNER_Y_9 = new short[9];
	private static final short[] SCRATCH_SY_16 = new short[16];
	private static final int[] SCRATCH_SRGB_16 = new int[16];
	private static final byte[] SCRATCH_MAT_16 = new byte[16];
	private static final short[] SCRATCH_WY_16 = new short[16];
	private static final int[] SCRATCH_WRGB_16 = new int[16];
	private static final short[] SCRATCH_SY_4 = new short[4];
	private static final int[] SCRATCH_SRGB_4 = new int[4];
	private static final byte[] SCRATCH_MAT_4 = new byte[4];
	private static final short[] SCRATCH_WY_4 = new short[4];
	private static final int[] SCRATCH_WRGB_4 = new int[4];
	private static final short[] SCRATCH_SY_1 = new short[1];
	private static final int[] SCRATCH_SRGB_1 = new int[1];
	private static final byte[] SCRATCH_MAT_1 = new byte[1];
	private static final short[] SCRATCH_WY_1 = new short[1];
	private static final int[] SCRATCH_WRGB_1 = new int[1];

	private static String decodeCachedDimKey(final byte[] msg, final int off, final int len) {
		byte[] cached = lastBatchDimBytes;
		if (cached.length == len) {
			boolean match = true;
			for (int i = 0; i < len; i++) {
				if (cached[i] != msg[off + i]) {
					match = false;
					break;
				}
			}
			if (match) {
				return lastBatchDimKey;
			}
		}
		byte[] copy = new byte[len];
		System.arraycopy(msg, off, copy, 0, len);
		String decoded = new String(copy, StandardCharsets.UTF_8);
		lastBatchDimBytes = copy;
		lastBatchDimKey = decoded;
		return decoded;
	}

	private WebWorkerLodBridge() {
	}

	/** Registers the procedural-terrain request callback on {@link WebLodEngine}. */
	public static void install() {
		if (hookInstalled) {
			return;
		}
		hookInstalled = true;
		WebLodEngine.setProceduralRequestHook(WebWorkerLodBridge::sendRequest);
	}

	/** Clears all queued procedural batches and resets any mid-batch cursor. */
	public static void clearPendingBatches() {
		PENDING_BATCHES.clear();
		activeBatch = null;
		activePos = 0;
		activeDimKey = "";
		activeRemaining = 0;
	}

	/** Number of pending batches (including any partially decoded active batch), for diagnostics/tests. */
	public static int pendingBatchCount() {
		return PENDING_BATCHES.size() + (activeBatch != null ? 1 : 0);
	}

	/** Attaches or detaches the page-side worker transport pipe. */
	static void attachClient(final WebLifecycleMsg.@Nullable Pipe out) {
		clientPipe = out;
		if (out == null) {
			clearPendingBatches();
			return;
		}
		if (hasPendingConfig && lastEnabled) {
			out.post(encodeConfig(lastEpoch, lastDimKey, lastCamCx, lastCamCz, lastVanillaRd, lastLodDist, lastLowEnd));
			hasPendingConfig = false;
		}
	}

	/** Called by {@link WebLodEngine} whenever LOD enablement, world/dimension, camera chunk, or distances change. */
	public static void sendRequest(
		final boolean enabled,
		final int epoch,
		final String dimKey,
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final boolean lowEnd
	) {
		String safeDim = dimKey == null ? "" : dimKey;
		if (!enabled) {
			boolean wasEnabled = lastEnabled;
			lastEnabled = false;
			hasPendingConfig = false;
			lastEpoch = epoch;
			lastDimKey = "";
			clearPendingBatches();
			if (wasEnabled && clientPipe != null) {
				clientPipe.post(encodeStop());
			}
			return;
		}
		if (lastEnabled
			&& epoch == lastEpoch
			&& safeDim.equals(lastDimKey)
			&& camCx == lastCamCx
			&& camCz == lastCamCz
			&& vanillaRd == lastVanillaRd
			&& lodDist == lastLodDist
			&& lowEnd == lastLowEnd) {
			return;
		}
		if (epoch != lastEpoch || !safeDim.equals(lastDimKey)) {
			clearPendingBatches();
		}
		lastEnabled = true;
		lastEpoch = epoch;
		lastDimKey = safeDim;
		lastCamCx = camCx;
		lastCamCz = camCz;
		lastVanillaRd = vanillaRd;
		lastLodDist = lodDist;
		lastLowEnd = lowEnd;
		WebLifecycleMsg.Pipe pipe = clientPipe;
		if (pipe == null) {
			hasPendingConfig = true;
			return;
		}
		hasPendingConfig = false;
		pipe.post(encodeConfig(epoch, safeDim, camCx, camCz, vanillaRd, lodDist, lowEnd));
	}

	/**
	 * O(1) enqueues an incoming worker {@link #OP_BATCH} packet for budgeted decoding inside
	 * {@link #drainPendingBatches(long)} on the next RAF frame (never decodes synchronously inside
	 * {@code worker.onmessage} so heavy 256-chunk bursts cannot starve {@code requestAnimationFrame}).
	 */
	static void receiveOnClient(final byte[] msg) {
		if (msg == null || msg.length < 9 || msg[0] != OP_BATCH) {
			return;
		}
		if (!WebLodEngine.isEnabled() || !WebLodEngine.isProceduralGenEnabled() || !lastEnabled) {
			return;
		}
		int epoch = readInt(msg, 1);
		if (lastEpoch >= 0 && epoch != lastEpoch) {
			// Drop stale in-flight chunks from a previous world/dimension/session
			return;
		}
		PENDING_BATCHES.addLast(msg);
	}

	/**
	 * Decodes queued procedural {@link #OP_BATCH} packets within {@code budgetNanos} (pass {@code <= 0}
	 * to drain unbounded in tests), checking the deadline between chunks and preserving the exact
	 * mid-batch cursor across frames so zero chunks are ever dropped.
	 */
	public static int drainPendingBatches(final long budgetNanos) {
		if (!WebLodEngine.isEnabled() || !WebLodEngine.isProceduralGenEnabled() || !lastEnabled) {
			clearPendingBatches();
			return 0;
		}
		if (activeBatch == null && PENDING_BATCHES.isEmpty()) {
			return 0;
		}
		final long deadlineNs = budgetNanos > 0L ? (System.nanoTime() + budgetNanos) : Long.MAX_VALUE;
		int processed = 0;

		while (true) {
			if (budgetNanos > 0L && System.nanoTime() >= deadlineNs) {
				return processed;
			}
			if (activeBatch == null) {
				byte[] next = PENDING_BATCHES.pollFirst();
				if (next == null) {
					break;
				}
				if (next.length < 9 || next[0] != OP_BATCH) {
					continue;
				}
				int epoch = readInt(next, 1);
				if (lastEpoch >= 0 && epoch != lastEpoch) {
					continue;
				}
				int dimLen = readUnsignedShort(next, 5);
				if (7 + dimLen + 2 > next.length) {
					continue;
				}
				String dimKey = decodeCachedDimKey(next, 7, dimLen);
				int count = readUnsignedShort(next, 7 + dimLen);
				if (count <= 0) {
					continue;
				}
				activeBatch = next;
				activePos = 9 + dimLen;
				activeDimKey = dimKey;
				activeRemaining = count;
			}

			final byte[] msg = activeBatch;
			final String dimKey = activeDimKey;
			int p = activePos;
			int rem = activeRemaining;

			while (rem > 0) {
				if (budgetNanos > 0L && System.nanoTime() >= deadlineNs) {
					activePos = p;
					activeRemaining = rem;
					return processed;
				}
				if (p + 10 > msg.length) {
					rem = 0;
					break;
				}
				int cx = readInt(msg, p);
				p += 4;
				int cz = readInt(msg, p);
				p += 4;
				int gridN = msg[p++] & 0xFF;
				int flags = msg[p++] & 0xFF;
				if (gridN != 4 && gridN != 2 && gridN != 1) {
					rem = 0;
					break;
				}
				int cells = gridN * gridN;
				boolean hasWater = (flags & FLAG_HAS_WATER) != 0;
				boolean hasMaterials = (flags & FLAG_HAS_MATERIALS) != 0;
				boolean bilinear5x5 = (flags & FLAG_BILINEAR_5X5) != 0 && gridN == 4;
				boolean bilinear3x3 = !bilinear5x5 && (flags & FLAG_BILINEAR_3X3) != 0 && gridN == 2;
				int heightCount = bilinear5x5 ? 25 : (bilinear3x3 ? 9 : cells);
				int needed = heightCount * 2 + cells * 3 + (hasMaterials ? cells : 0) + (hasWater ? cells * 5 : 0);
				if (p + needed > msg.length) {
					rem = 0;
					break;
				}
				short[] sy = bilinear5x5
					? SCRATCH_CORNER_Y_25
					: (bilinear3x3
						? SCRATCH_CORNER_Y_9
						: (gridN == 4 ? SCRATCH_SY_16 : (gridN == 2 ? SCRATCH_SY_4 : SCRATCH_SY_1)));
				int[] sRgb = gridN == 4 ? SCRATCH_SRGB_16 : (gridN == 2 ? SCRATCH_SRGB_4 : SCRATCH_SRGB_1);
				for (int c = 0; c < heightCount; c++) {
					sy[c] = (short) (((msg[p] & 0xFF) << 8) | (msg[p + 1] & 0xFF));
					p += 2;
				}
				for (int c = 0; c < cells; c++) {
					sRgb[c] = ((msg[p] & 0xFF) << 16) | ((msg[p + 1] & 0xFF) << 8) | (msg[p + 2] & 0xFF);
					p += 3;
				}
				byte[] sMat = null;
				if (hasMaterials) {
					sMat = gridN == 4 ? SCRATCH_MAT_16 : (gridN == 2 ? SCRATCH_MAT_4 : SCRATCH_MAT_1);
					System.arraycopy(msg, p, sMat, 0, cells);
					p += cells;
				}
				short[] wy = null;
				int[] wRgb = null;
				if (hasWater) {
					wy = gridN == 4 ? SCRATCH_WY_16 : (gridN == 2 ? SCRATCH_WY_4 : SCRATCH_WY_1);
					wRgb = gridN == 4 ? SCRATCH_WRGB_16 : (gridN == 2 ? SCRATCH_WRGB_4 : SCRATCH_WRGB_1);
					for (int c = 0; c < cells; c++) {
						wy[c] = (short) (((msg[p] & 0xFF) << 8) | (msg[p + 1] & 0xFF));
						p += 2;
					}
					for (int c = 0; c < cells; c++) {
						wRgb[c] = ((msg[p] & 0xFF) << 16) | ((msg[p + 1] & 0xFF) << 8) | (msg[p + 2] & 0xFF);
						p += 3;
					}
				}
				if (bilinear5x5) {
					WebLodEngine.acceptProceduralBilinear5x5(dimKey, cx, cz, sy, sRgb, sMat, wy, wRgb);
				} else if (bilinear3x3) {
					WebLodEngine.acceptProceduralBilinear3x3(dimKey, cx, cz, sy, sRgb, sMat, wy, wRgb);
				} else {
					WebLodEngine.acceptProceduralChunk(dimKey, cx, cz, gridN, sy, sRgb, sMat, wy, wRgb);
				}
				rem--;
				processed++;
			}

			activeBatch = null;
			activePos = 0;
			activeRemaining = 0;
			if (processed > 0 && System.nanoTime() >= deadlineNs) {
				break;
			}
		}
		return processed;
	}

	static byte[] encodeStop() {
		return new byte[]{OP_STOP};
	}

	static byte[] encodeConfig(
		final int epoch,
		final String dimKey,
		final int camCx,
		final int camCz,
		final int vanillaRd,
		final int lodDist,
		final boolean lowEnd
	) {
		byte[] dimBytes = (dimKey == null ? "" : dimKey).getBytes(StandardCharsets.UTF_8);
		int dimLen = Math.min(dimBytes.length, 0xFFFF);
		byte[] out = new byte[1 + 4 + 4 + 4 + 2 + 2 + 1 + 2 + dimLen];
		int p = 0;
		out[p++] = OP_CONFIG;
		writeInt(out, p, epoch);
		p += 4;
		writeInt(out, p, camCx);
		p += 4;
		writeInt(out, p, camCz);
		p += 4;
		writeShort(out, p, vanillaRd);
		p += 2;
		writeShort(out, p, lodDist);
		p += 2;
		out[p++] = (byte) (lowEnd ? 1 : 0);
		writeShort(out, p, dimLen);
		p += 2;
		System.arraycopy(dimBytes, 0, out, p, dimLen);
		return out;
	}

	static void writeInt(final byte[] dst, final int off, final int v) {
		dst[off] = (byte) (v >>> 24);
		dst[off + 1] = (byte) (v >>> 16);
		dst[off + 2] = (byte) (v >>> 8);
		dst[off + 3] = (byte) v;
	}

	static void writeShort(final byte[] dst, final int off, final int v) {
		dst[off] = (byte) (v >>> 8);
		dst[off + 1] = (byte) v;
	}

	static int readInt(final byte[] src, final int off) {
		return ((src[off] & 0xFF) << 24)
			| ((src[off + 1] & 0xFF) << 16)
			| ((src[off + 2] & 0xFF) << 8)
			| (src[off + 3] & 0xFF);
	}

	static int readUnsignedShort(final byte[] src, final int off) {
		return ((src[off] & 0xFF) << 8) | (src[off + 1] & 0xFF);
	}
}
