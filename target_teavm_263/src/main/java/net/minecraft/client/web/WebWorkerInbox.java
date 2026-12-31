// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

public final class WebWorkerInbox {
	@FunctionalInterface
	public interface Sink {
		void message(String channel, byte[] data);
	}

	@FunctionalInterface
	public interface SliceSink {
		void message(String channel, byte[] data, int offset, int length);
	}

	@FunctionalInterface
	public interface YieldCheck {
		boolean shouldYield();
	}

	private static final long STARVE_LOG_MS = 250L;
	private static final long LOG_EVERY_MS = 1000L;
	private static final int INITIAL_CAPACITY = 64;
	private static final int MAX_RETAIN_CAPACITY = 4096;

	static long clockMsForTest = -1L;

	private String[] channels = new String[INITIAL_CAPACITY];
	private byte[][] payloads = new byte[INITIAL_CAPACITY][];
	private int[] offsets = new int[INITIAL_CAPACITY];
	private int[] lengths = new int[INITIAL_CAPACITY];
	private long[] arrivals = new long[INITIAL_CAPACITY];
	private int head;
	private int tail;
	private int count;
	private Runnable wakeup;
	private long maxDwellMs;
	private long lastLogMs = -LOG_EVERY_MS;

	private static long now() {
		return clockMsForTest >= 0L ? clockMsForTest : System.currentTimeMillis();
	}

	private void ensureCapacity(final int needed) {
		int oldCap = this.channels.length;
		if (needed <= oldCap) {
			return;
		}
		int newCap = oldCap;
		while (newCap < needed) {
			newCap <<= 1;
			if (newCap <= 0) {
				throw new OutOfMemoryError("WebWorkerInbox capacity overflow: " + needed);
			}
		}
		String[] newCh = new String[newCap];
		byte[][] newPayloads = new byte[newCap][];
		int[] newOffsets = new int[newCap];
		int[] newLengths = new int[newCap];
		long[] newArrivals = new long[newCap];
		int n = this.count;
		if (n > 0) {
			int first = Math.min(n, oldCap - this.head);
			System.arraycopy(this.channels, this.head, newCh, 0, first);
			System.arraycopy(this.payloads, this.head, newPayloads, 0, first);
			System.arraycopy(this.offsets, this.head, newOffsets, 0, first);
			System.arraycopy(this.lengths, this.head, newLengths, 0, first);
			System.arraycopy(this.arrivals, this.head, newArrivals, 0, first);
			int rem = n - first;
			if (rem > 0) {
				System.arraycopy(this.channels, 0, newCh, first, rem);
				System.arraycopy(this.payloads, 0, newPayloads, first, rem);
				System.arraycopy(this.offsets, 0, newOffsets, first, rem);
				System.arraycopy(this.lengths, 0, newLengths, first, rem);
				System.arraycopy(this.arrivals, 0, newArrivals, first, rem);
			}
		}
		this.channels = newCh;
		this.payloads = newPayloads;
		this.offsets = newOffsets;
		this.lengths = newLengths;
		this.arrivals = newArrivals;
		this.head = 0;
		this.tail = n;
	}

	private void enqueue(final String channel, final byte[] data, final int offset, final int length, final long arrivalMs) {
		if (this.count == this.channels.length) {
			ensureCapacity(this.count + 1);
		}
		int idx = this.tail;
		this.channels[idx] = channel;
		this.payloads[idx] = data;
		this.offsets[idx] = offset;
		this.lengths[idx] = length;
		this.arrivals[idx] = arrivalMs;
		this.tail = (idx + 1) & (this.channels.length - 1);
		this.count++;
	}

	public void offer(final String channel, final byte[] data) {
		if (channel != null && data != null) {
			boolean wasEmpty = this.count == 0;
			enqueue(channel, data, 0, data.length, now());
			if (wasEmpty && this.wakeup != null) {
				this.wakeup.run();
			}
		}
	}

	public void offerBatch(final String channel, final byte[] frame) {
		if (channel == null || frame == null) {
			return;
		}
		int at = 0;
		int batchCount = 0;
		while (at + 4 <= frame.length) {
			int length = (frame[at] & 255) << 24 | (frame[at + 1] & 255) << 16 | (frame[at + 2] & 255) << 8 | frame[at + 3] & 255;
			at += 4;
			if (length < 0 || length > frame.length - at) {
				at = -1;
				break;
			}
			at += length;
			batchCount++;
		}
		if (at != frame.length) {
			System.out.println("[26.3-inbox] dropped a malformed packet batch of " + frame.length + " bytes");
			return;
		}
		if (batchCount == 0) {
			return;
		}
		boolean wasEmpty = this.count == 0;
		ensureCapacity(this.count + batchCount);
		long now = now();
		at = 0;
		int mask = this.channels.length - 1;
		for (int i = 0; i < batchCount; i++) {
			int length = (frame[at] & 255) << 24 | (frame[at + 1] & 255) << 16 | (frame[at + 2] & 255) << 8 | frame[at + 3] & 255;
			int off = at + 4;
			at = off + length;
			int idx = this.tail;
			this.channels[idx] = channel;
			this.payloads[idx] = frame;
			this.offsets[idx] = off;
			this.lengths[idx] = length;
			this.arrivals[idx] = now;
			this.tail = (idx + 1) & mask;
		}
		this.count += batchCount;
		if (wasEmpty && this.wakeup != null) {
			this.wakeup.run();
		}
	}

	public void wakeOnOffer(final Runnable wakeup) {
		this.wakeup = wakeup;
	}

	public int drain(final Sink sink) {
		return this.drain(sink, 0L);
	}

	public int drain(final Sink sink, final long budgetNanos) {
		return this.drainSlices((ch, data, off, len) -> {
			if (off == 0 && len == data.length) {
				sink.message(ch, data);
			} else {
				byte[] copy = new byte[len];
				System.arraycopy(data, off, copy, 0, len);
				sink.message(ch, copy);
			}
		}, budgetNanos);
	}

	public int drainSlices(final SliceSink sink, final long budgetNanos) {
		return this.drainSlices(sink, budgetNanos, null);
	}

	public int drainSlices(final SliceSink sink, final long budgetNanos, final YieldCheck yieldCheck) {
		int limit = this.count;
		if (limit == 0) {
			return 0;
		}
		long now = now();
		long worst = 0L;
		String worstChannel = null;
		long start = budgetNanos > 0L ? System.nanoTime() : 0L;
		int drained = 0;
		for (int i = 0; i < limit && this.count > 0; i++) {
			if (budgetNanos > 0L && System.nanoTime() - start >= budgetNanos) {
				break;
			}
			int idx = this.head;
			String ch = this.channels[idx];
			byte[] data = this.payloads[idx];
			int off = this.offsets[idx];
			int len = this.lengths[idx];
			long arr = this.arrivals[idx];
			this.channels[idx] = null;
			this.payloads[idx] = null;
			this.head = (idx + 1) & (this.channels.length - 1);
			this.count--;
			long dwell = now - arr;
			if (dwell > worst) {
				worst = dwell;
				worstChannel = ch;
			}
			drained++;
			sink.message(ch, data, off, len);
			if (yieldCheck != null && yieldCheck.shouldYield()) {
				break;
			}
		}
		recordDwell(worst, worstChannel, drained, now);
		return drained;
	}

	private void recordDwell(final long worst, final String worstChannel, final int drained, final long now) {
		if (worst > this.maxDwellMs) {
			this.maxDwellMs = worst;
		}
		if (worst >= STARVE_LOG_MS && now - this.lastLogMs >= LOG_EVERY_MS) {
			this.lastLogMs = now;
			System.out.println("[26.3-inbox] receive loop starved ~" + worst + "ms: a '" + worstChannel
				+ "' message waited that long to be drained (" + drained + " this turn). Interactive"
				+ " round-trip latency is bounded by this; a ~1s dwell is a timer-throttled owner loop.");
		}
	}

	public long maxDwellMs() {
		return this.maxDwellMs;
	}

	public int size() {
		return this.count;
	}

	public void clear() {
		if (this.channels.length > MAX_RETAIN_CAPACITY) {
			this.channels = new String[INITIAL_CAPACITY];
			this.payloads = new byte[INITIAL_CAPACITY][];
			this.offsets = new int[INITIAL_CAPACITY];
			this.lengths = new int[INITIAL_CAPACITY];
			this.arrivals = new long[INITIAL_CAPACITY];
		} else {
			int mask = this.channels.length - 1;
			for (int i = 0; i < this.count; i++) {
				int idx = (this.head + i) & mask;
				this.channels[idx] = null;
				this.payloads[idx] = null;
			}
		}
		this.head = 0;
		this.tail = 0;
		this.count = 0;
	}
}
