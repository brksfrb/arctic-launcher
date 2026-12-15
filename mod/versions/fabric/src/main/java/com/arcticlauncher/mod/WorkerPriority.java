//#if MC >= 1.14
package com.arcticlauncher.mod;

import java.util.concurrent.ForkJoinPool.ForkJoinWorkerThreadFactory;
import java.util.concurrent.ForkJoinWorkerThread;

/**
 * Smoother boot: the game's background workers ("Worker-Main", "Worker-Bootstrap") run one step below normal
 * priority, so the main/render thread wins the core when they compete (resource loading on few-core PCs).
 * One step only, and only these CPU pools: workers also mesh chunks and generate terrain, which must not starve,
 * and the IO pool is left as it is. The pool size is untouched (the game already keeps one core free).
 */
public final class WorkerPriority {
	static final int PRIORITY = Thread.NORM_PRIORITY - 1;

	private WorkerPriority() {
	}

	public static ForkJoinWorkerThreadFactory lower(ForkJoinWorkerThreadFactory factory) {
		if (factory == null) {
			return null;
		}
		return pool -> {
			ForkJoinWorkerThread thread = factory.newThread(pool);
			if (thread != null) {
				try {
					thread.setPriority(PRIORITY);
				} catch (RuntimeException e) {
					// Not allowed here: the worker keeps the normal priority.
				}
			}
			return thread;
		};
	}
}
//#endif
