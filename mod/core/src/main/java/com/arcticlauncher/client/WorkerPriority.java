package com.arcticlauncher.client;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinPool.ForkJoinWorkerThreadFactory;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.ThreadFactory;

/**
 * Smoother boot: the game's background workers ("Worker-Main", "Worker-Bootstrap") run one step below normal
 * priority, so the main/render thread wins the core when they compete (resource loading on few-core PCs).
 * One step only, and only these CPU pools: workers also mesh chunks and generate terrain, which must not starve.
 * The pool size is untouched (the game already keeps one core free).
 *
 * <p>A Java thread starts with the priority of the thread that makes it, and a worker makes threads for other
 * pools: the first chunk scan sent to the I/O pool makes an "IO-Worker", a future continued without an executor
 * makes a common-pool thread. Those must not end up lowered as well. So a thread that a lowered worker makes for
 * another pool gets the normal priority that worker would have passed on unchanged: {@link #normal} for a pool
 * with its own thread factory, {@link #COMMON_POOL} for the JDK's shared pool (no factory to wrap there).
 * Threads made by any other thread are left exactly as the game makes them (an "IO-Worker" first needed by the
 * render thread has always run at that thread's raised priority).
 */
public final class WorkerPriority {
	public static final int PRIORITY = Thread.NORM_PRIORITY - 1;

	/** The workers lowered here (weakly held): the only threads whose children are corrected. */
	private static final Set<Thread> LOWERED = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<Thread, Boolean>()));

	/**
	 * What a future without an executor runs on (the common pool, or a thread per task when that pool has no
	 * real parallelism, as in the JDK), handed over from a lowered worker as if it were a normal thread. The pool
	 * makes its threads while the task is handed over, on the calling thread; a thread made later is made by a
	 * pool thread, which by then is a normal one.
	 */
	public static final Executor COMMON_POOL = task -> atNormal(() -> {
		if (ForkJoinPool.getCommonPoolParallelism() > 1) {
			ForkJoinPool.commonPool().execute(task);
		} else {
			new Thread(task).start();
		}
	});

	private WorkerPriority() {
	}

	/** The worker pool's own threads: one step below normal. */
	public static ForkJoinWorkerThreadFactory lower(ForkJoinWorkerThreadFactory factory) {
		if (factory == null) {
			return null;
		}
		return pool -> {
			ForkJoinWorkerThread thread = factory.newThread(pool);
			if (thread != null && set(thread, PRIORITY)) {
				LOWERED.add(thread);
			}
			return thread;
		};
	}

	/**
	 * Another pool's threads (I/O, downloads): one made by a lowered worker starts at normal priority instead of
	 * the worker's; one made by any other thread keeps what the game's factory gave it.
	 */
	public static ThreadFactory normal(ThreadFactory factory) {
		if (factory == null) {
			return null;
		}
		return task -> {
			Thread thread = factory.newThread(task);
			if (thread != null && thread.getPriority() < Thread.NORM_PRIORITY && isLowered(Thread.currentThread())) {
				set(thread, Thread.NORM_PRIORITY);
			}
			return thread;
		};
	}

	/** Runs the action with a lowered worker at normal priority for that long, so threads made in it are normal. */
	public static void atNormal(Runnable action) {
		Thread self = Thread.currentThread();
		int before = self.getPriority();
		if (before >= Thread.NORM_PRIORITY || !isLowered(self) || !set(self, Thread.NORM_PRIORITY)) {
			action.run();
			return;
		}
		try {
			action.run();
		} finally {
			set(self, before);
		}
	}

	/** Whether this thread is one of the workers lowered by {@link #lower}. */
	static boolean isLowered(Thread thread) {
		return LOWERED.contains(thread);
	}

	private static boolean set(Thread thread, int priority) {
		try {
			if (thread.getPriority() != priority) {
				thread.setPriority(priority);
			}
			return true;
		} catch (RuntimeException e) {
			// Not allowed here: the thread keeps the priority it has.
			return false;
		}
	}
}
