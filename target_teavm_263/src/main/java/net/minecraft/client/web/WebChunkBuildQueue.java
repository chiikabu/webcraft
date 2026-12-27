// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;

public final class WebChunkBuildQueue implements Executor {
	private static final WebChunkBuildQueue INSTANCE = new WebChunkBuildQueue();

	public static final double DEFAULT_BUDGET_MS = 8.0;
	public static final double MIN_BUDGET_MS = 2.5;
	public static final double MAX_BUDGET_MS = 12.0;
	public static final double LOW_END_MAX_BUDGET_MS = 6.0;
	public static final double LOADING_BUDGET_MS = 50.0;
	private static double maxBudgetMs = MAX_BUDGET_MS;
	private static double fixedBudgetMs;
	private static final int SAMPLE_FRAMES = 8;
	private static int sampledFrames;
	private static long sampleStart;
	private static int observedRate;
	private static int churnBacklogFrames;
	private static int churnMaxQueueDepth;

	private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

	private static int churnMicros;
	private static int churnTasks;
	private static int churnFrames;

	private WebChunkBuildQueue() {
	}

	public static WebChunkBuildQueue instance() {
		return INSTANCE;
	}

	// Only the chunk work deadline follows the observed cadence. FramePacer still
	// controls presentation. Average several frame starts to absorb timer jitter.
	static int frameBudgetRate(int limit, long startNanos, boolean foreground) {
		boolean capped = limit > 0 && limit < 260;
		if (capped || !foreground || maxBudgetMs == LOW_END_MAX_BUDGET_MS || fixedBudgetMs > 0.0) {
			sampledFrames = 0;
			return capped ? limit : 60;
		}
		if (sampledFrames == 0 || startNanos <= sampleStart) {
			sampleStart = startNanos;
			sampledFrames = 0;
			observedRate = 60;
		} else if (sampledFrames == SAMPLE_FRAMES) {
			long elapsed = startNanos - sampleStart;
			long rate = (SAMPLE_FRAMES * 1_000_000_000L + elapsed / 2) / elapsed;
			// Keep the existing 60 Hz allowance on slow frames and leave at
			// least a 6 ms window even on very fast uncapped clients.
			observedRate = (int)Math.max(60L, Math.min(144L, rate));
			sampleStart = startNanos;
			sampledFrames = 0;
		}
		sampledFrames++;
		return observedRate;
	}

	public static long frameBudgetNanos(final int limit, final long otherNanos) {
		double targetMs = limit > 0 && limit < 260 ? 1000.0 / limit : 1000.0 / 60.0;
		double budgetMs = targetMs * 0.92 - otherNanos / 1_000_000.0;
		return (long)(Math.max(MIN_BUDGET_MS, Math.min(maxBudgetMs, budgetMs)) * 1_000_000.0);
	}

	public static void setLowEnd(final boolean lowEnd) {
		maxBudgetMs = lowEnd ? LOW_END_MAX_BUDGET_MS : MAX_BUDGET_MS;
	}

	public static void setBudgetMs(final double ms) {
		if (ms > 0.0) {
			fixedBudgetMs = ms;
		}
	}

	@Override
	public void execute(final Runnable command) {
		this.queue.add(command);
	}

	public static void drainForFrame(final long budgetNanos, final boolean throughput) {
		ArrayDeque<Runnable> queue = INSTANCE.queue;
		if (queue.isEmpty() || (fixedBudgetMs <= 0.0 && budgetNanos <= 0L)) {
			return;
		}
		int depth = queue.size();
		if (depth > churnMaxQueueDepth) {
			churnMaxQueueDepth = depth;
		}
		if (net.minecraft.client.renderer.chunk.Web263MeshOffload.saturated()) {
			return;
		}
		long start = System.nanoTime();
		long deadline = start + (fixedBudgetMs > 0.0 ? (long)(fixedBudgetMs * 1_000_000.0) : budgetNanos);
		if (throughput) {
			churnBacklogFrames++;
		}
		int ran = 0;
		Runnable task;
		while (!net.minecraft.client.renderer.chunk.Web263MeshOffload.saturated()) {
			if (ran > 0 && System.nanoTime() >= deadline) {
				break;
			}
			task = queue.poll();
			if (task == null) {
				break;
			}
			try {
				task.run();
			} catch (Throwable e) {
				System.out.println("[26.3-web] chunk build task failed: "
						+ task.getClass().getSimpleName() + " -> " + e);
			}
			ran++;
			if (System.nanoTime() >= deadline) {
				break;
			}
		}
		if (ran > 0) {
			churnMicros += (int)((System.nanoTime() - start) / 1000L);
			churnTasks += ran;
			churnFrames++;
		}
	}

	public static void clear() {
		INSTANCE.queue.clear();
	}

	public static void drainPostFrameForWorker(final long maxNanos) {
		ArrayDeque<Runnable> queue = INSTANCE.queue;
		if (queue.isEmpty()) {
			return;
		}
		long start = System.nanoTime();
		long deadline = start + maxNanos;
		int ran = 0;
		while (!queue.isEmpty() && !net.minecraft.client.renderer.chunk.Web263MeshOffload.saturated()) {
			if (ran > 0 && System.nanoTime() >= deadline) {
				break;
			}
			Runnable task = queue.poll();
			if (task == null) {
				break;
			}
			try {
				task.run();
			} catch (Throwable e) {
				System.out.println("[26.3-web] chunk build task failed: "
						+ task.getClass().getSimpleName() + " -> " + e);
			}
			ran++;
			if (System.nanoTime() >= deadline) {
				break;
			}
		}
		if (ran > 0) {
			churnMicros += (int)((System.nanoTime() - start) / 1000L);
			churnTasks += ran;
		}
	}

	public static int[] churnCounters() {
		return new int[] {
			churnMicros, churnTasks, churnFrames, INSTANCE.queue.size(), churnBacklogFrames, churnMaxQueueDepth
		};
	}

	public static void resetPeak() {
		churnMaxQueueDepth = INSTANCE.queue.size();
	}

}
