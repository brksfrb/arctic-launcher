package com.arcticlauncher.client;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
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
 * with its own thread factory, {@link #atNormal(Executor)} for the JDK's shared pool (no factory to wrap there).
 * Threads made by any other thread are left exactly as the game makes them (an "IO-Worker" first needed by the
 * render thread has always run at that thread's raised priority).
 */
public final class WorkerPriority {
	public static final int PRIORITY = Thread.NORM_PRIORITY - 1;

	/** The workers lowered here (weakly held): the only threads whose children are corrected. */
	private static final Set<Thread> LOWERED = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<Thread, Boolean>()));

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

	/**
	 * The same executor, handed its work by a lowered worker as if by a normal thread. For a future continued
	 * without an executor: pass the future's own default executor, so the work runs exactly where the game would
	 * have run it (the JDK decides that: the common pool, or on some Java versions a thread per task when that
	 * pool has no real parallelism). Nothing is chosen or created here. A pool makes its threads while the task
	 * is handed over, on the calling thread; a thread made later is made by a pool thread, by then a normal one.
	 */
	public static Executor atNormal(Executor executor) {
		if (executor == null) {
			return null;
		}
		return task -> atNormal(() -> executor.execute(task));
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
