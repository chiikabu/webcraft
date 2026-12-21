// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

public final class WebFrameProbe {
	public static final int FRAME = 0;
	public static final int DEFERRED = 1;
	public static final int CHUNKS = 2;
	public static final int RUNFRAME = 3;
	public static final int POST_FRAME_CHUNKS = 4;
	public static final int SAVES = 5;
	private static final int PHASES = 6;

	static final String[] NAMES = {"frame", "deferred", "chunks", "runFrame", "postFrameChunks", "saves"};

	private static final int[] BUCKET_CEILING_US = {16_700, 25_000, 33_400, 50_000, 100_000};
	static final String[] BUCKET_NAMES = {"le17ms", "le25ms", "le33ms", "le50ms", "le100ms", "gt100ms"};

	private static final int INNER = net.minecraft.client.ClientPhaseProbe.PHASES;
	private static final long[] innerMicros = new long[INNER];
	private static final long[] innerWorst = new long[INNER];
	private static final long[] innerWorstSplit = new long[INNER];
	private static long innerUnattributed;
	private static int innerUnattributedWorst;
	private static int innerWorstSplitUnattributed;

	private static final long[] micros = new long[PHASES];
	private static final long[] worst = new long[PHASES];
	private static final long[] worstSplit = new long[PHASES];
	private static final int[] buckets = new int[BUCKET_NAMES.length];
	private static int frames;
	private static final int[] periodBuckets = new int[10001];
	private static final int[] periodOverflowMsBuckets = new int[2001];
	private static long lastCompletion;
	private static int periods;
	private static int longFramesGt50ms;
	private static int longFramesGt100ms;

	private static int collapses;
	private static int worstFrameCollapses;
	private static int lastCollapseCount;
	private static int worstCleanUs;
	private static int cleanFrames;

	private WebFrameProbe() {
	}

	public static int spikeLogMs;

	public static void record(final long[] t, final int[] inner) {
		long completion = t[PHASES - 1];
		if (lastCompletion != 0 && completion > lastCompletion) {
			long deltaNs = completion - lastCompletion;
			long periodUs = deltaNs / 1000L;
			if (periodUs > 50_000L) {
				longFramesGt50ms++;
			}
			if (periodUs > 100_000L) {
				longFramesGt100ms++;
			}
			long bucket = (deltaNs + 9999L) / 10000L;
			if (bucket < periodBuckets.length - 1) {
				periodBuckets[(int)bucket]++;
			} else {
				periodBuckets[periodBuckets.length - 1]++;
				long overMs = (deltaNs + 999_999L) / 1_000_000L - 100L;
				if (overMs < 0L) {
					overMs = 0L;
				}
				periodOverflowMsBuckets[(int)Math.min(overMs, periodOverflowMsBuckets.length - 1)]++;
			}
			periods++;
		}
		lastCompletion = completion;
		int frameUs = (int)((t[PHASES - 1] - t[0]) / 1000L);
		if (spikeLogMs > 0 && frameUs >= spikeLogMs * 1000) {
			StringBuilder sb = new StringBuilder("[26.3-web] spike ").append(frameUs / 1000).append(" ms:");
			for (int i = 1; i < PHASES; i++) {
				sb.append(' ').append(NAMES[i]).append('=').append((t[i] - t[i - 1]) / 1_000_000L);
			}
			sb.append(" | inner:");
			for (int i = 0; i < inner.length; i++) {
				if (inner[i] >= 1000) {
					sb.append(' ').append(net.minecraft.client.ClientPhaseProbe.NAMES[i]).append('=').append(inner[i] / 1000);
				}
			}
			System.out.println(sb);
		}

		int collapseTotal = org.teavm.classlib.impl.Trampoline.collapseCount();
		int collapsedThisFrame = collapseTotal - lastCollapseCount;
		lastCollapseCount = collapseTotal;
		collapses += collapsedThisFrame;
		boolean clean = collapsedThisFrame == 0;

		accumulate(FRAME, frameUs);
		boolean newWorstFrame = frameUs >= worst[FRAME];
		if (newWorstFrame) {
			worstFrameCollapses = collapsedThisFrame;
		}

		boolean newWorstClean = clean && frameUs >= worstCleanUs;
		if (newWorstClean) {
			worstCleanUs = frameUs;
			worstSplit[FRAME] = frameUs;
		}

		for (int phase = DEFERRED; phase < PHASES; phase++) {
			int phaseUs = (int)((t[phase] - t[phase - 1]) / 1000L);
			accumulate(phase, phaseUs);
			if (newWorstClean) {
				worstSplit[phase] = phaseUs;
			}
		}

		int claimed = 0;
		for (int i = 0; i < INNER; i++) {
			innerMicros[i] += inner[i];
			if (inner[i] > innerWorst[i]) {
				innerWorst[i] = inner[i];
			}
			claimed += inner[i];
			if (newWorstClean) {
				innerWorstSplit[i] = inner[i];
			}
		}
		int unattributed = Math.max(0, (int)((t[RUNFRAME] - t[RUNFRAME - 1]) / 1000L) - claimed);
		innerUnattributed += unattributed;
		if (unattributed > innerUnattributedWorst) {
			innerUnattributedWorst = unattributed;
		}
		if (newWorstClean) {
			innerWorstSplitUnattributed = unattributed;
		}

		if (clean) {
			cleanFrames++;
		}
		buckets[bucketOf(frameUs)]++;
		frames++;
	}

	private static void accumulate(final int phase, final int us) {
		micros[phase] += us;
		if (us > worst[phase]) {
			worst[phase] = us;
		}
	}

	static int bucketOf(final int us) {
		for (int i = 0; i < BUCKET_CEILING_US.length; i++) {
			if (us <= BUCKET_CEILING_US[i]) {
				return i;
			}
		}
		return BUCKET_CEILING_US.length;
	}

	public static void reset() {
		java.util.Arrays.fill(periodBuckets, 0);
		java.util.Arrays.fill(periodOverflowMsBuckets, 0);
		lastCompletion = 0;
		periods = 0;
		longFramesGt50ms = 0;
		longFramesGt100ms = 0;
		java.util.Arrays.fill(micros, 0);
		java.util.Arrays.fill(worst, 0);
		java.util.Arrays.fill(worstSplit, 0);
		java.util.Arrays.fill(buckets, 0);
		java.util.Arrays.fill(innerMicros, 0);
		java.util.Arrays.fill(innerWorst, 0);
		java.util.Arrays.fill(innerWorstSplit, 0);
		innerUnattributed = 0;
		innerUnattributedWorst = 0;
		innerWorstSplitUnattributed = 0;
		collapses = 0;
		worstFrameCollapses = 0;
		worstCleanUs = 0;
		cleanFrames = 0;
		lastCollapseCount = org.teavm.classlib.impl.Trampoline.collapseCount();
		WebChunkBuildQueue.resetPeak();
		frames = 0;
	}

	public static String toJson() {
		StringBuilder out = new StringBuilder(512);
		out.append("{\"innerProbeEnabled\":").append(net.minecraft.client.ClientPhaseProbe.enabled)
			.append(",\"frames\":").append(frames)
			.append(",\"periodSamples\":").append(periods)
			.append(",\"p50PeriodMicros\":").append(percentilePeriodMicros(0.50))
			.append(",\"p95PeriodMicros\":").append(percentilePeriodMicros(0.95))
			.append(",\"p99PeriodMicros\":").append(percentilePeriodMicros(0.99))
			.append(",\"fps1PctLow\":").append(fps1PctLow())
			.append(",\"longFramesGt50ms\":").append(longFramesGt50ms)
			.append(",\"longFramesGt100ms\":").append(longFramesGt100ms);
		// The worker runs independently. Only format its latest sample when a probe is read.
		java.util.List<String> worker = WebWorkerLifecycle.serverDebugLines();
		out.append(",\"workerTicks\":");
		if (worker.isEmpty()) {
			out.append("null");
		} else {
			out.append('"').append(worker.get(0)).append('"');
		}
		appendGroup(out, ",\"micros\":", micros);
		appendGroup(out, ",\"worstMicros\":", worst);
		appendGroup(out, ",\"worstSplit\":", worstSplit);
		appendNamed(out, ",\"innerMicros\":", innerMicros, net.minecraft.client.ClientPhaseProbe.NAMES,
			"unattributed", innerUnattributed);
		appendNamed(out, ",\"innerWorstMicros\":", innerWorst, net.minecraft.client.ClientPhaseProbe.NAMES,
			"unattributed", innerUnattributedWorst);
		appendNamed(out, ",\"innerWorstSplit\":", innerWorstSplit, net.minecraft.client.ClientPhaseProbe.NAMES,
			"unattributed", innerWorstSplitUnattributed);
		out.append(",\"collapses\":").append(collapses)
			.append(",\"cleanFrames\":").append(cleanFrames)
			.append(",\"worstFrameCollapses\":").append(worstFrameCollapses);
		out.append(",\"buckets\":{");
		for (int i = 0; i < buckets.length; i++) {
			out.append(i == 0 ? "" : ",").append('"').append(BUCKET_NAMES[i]).append("\":").append(buckets[i]);
		}
		return out.append("}}").toString();
	}

	private static int percentilePeriodMicros(final double pct) {
		if (periods <= 0) {
			return -1;
		}
		int rank = (int)Math.ceil(periods * pct);
		if (rank <= 0) {
			rank = 1;
		}
		for (int i = 0; i < periodBuckets.length - 1; i++) {
			rank -= periodBuckets[i];
			if (rank <= 0) {
				return i * 10;
			}
		}
		for (int j = 0; j < periodOverflowMsBuckets.length; j++) {
			rank -= periodOverflowMsBuckets[j];
			if (rank <= 0) {
				return (100 + j) * 1000;
			}
		}
		return (100 + periodOverflowMsBuckets.length - 1) * 1000;
	}

	private static double fps1PctLow() {
		if (periods <= 0) {
			return 0.0;
		}
		int need = Math.max(1, periods / 100);
		int taken = 0;
		long sumMicros = 0L;
		for (int j = periodOverflowMsBuckets.length - 1; j >= 0 && taken < need; j--) {
			int c = periodOverflowMsBuckets[j];
			if (c > 0) {
				int take = Math.min(c, need - taken);
				sumMicros += (long)take * (100 + j) * 1000L;
				taken += take;
			}
		}
		for (int i = periodBuckets.length - 2; i >= 0 && taken < need; i--) {
			int c = periodBuckets[i];
			if (c > 0) {
				int take = Math.min(c, need - taken);
				sumMicros += (long)take * i * 10L;
				taken += take;
			}
		}
		if (taken == 0 || sumMicros <= 0L) {
			return 0.0;
		}
		double avgMicros = (double)sumMicros / (double)taken;
		return Math.round((1_000_000.0 / avgMicros) * 100.0) / 100.0;
	}

	private static void appendNamed(final StringBuilder out, final String key, final long[] values,
			final String[] names, final String extraKey, final long extraValue) {
		out.append(key).append('{');
		for (int i = 0; i < values.length; i++) {
			out.append(i == 0 ? "" : ",").append('"').append(names[i]).append("\":").append(values[i]);
		}
		out.append(",\"").append(extraKey).append("\":").append(extraValue).append('}');
	}

	private static void appendGroup(final StringBuilder out, final String key, final long[] values) {
		out.append(key).append('{');
		for (int i = 0; i < values.length; i++) {
			out.append(i == 0 ? "" : ",").append('"').append(NAMES[i]).append("\":").append(values[i]);
		}
		// Legacy consumers expect a numeric server field. No server work runs on this thread.
		out.append(",\"server\":0}");
	}
}
