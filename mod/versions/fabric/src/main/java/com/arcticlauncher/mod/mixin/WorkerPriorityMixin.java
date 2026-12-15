//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.WorkerPriority;
import java.util.concurrent.ForkJoinPool.ForkJoinWorkerThreadFactory;
//#if MC >= 1.16
import java.util.concurrent.ThreadFactory;
//#endif
//#if MC >= 1.21.11
import net.minecraft.util.Util;
//#else
import net.minecraft.Util;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * The game's background worker threads are made with a lower priority than the main thread, and the threads of
 * the pools those workers feed stay at normal priority (see WorkerPriority).
 */
@Mixin(Util.class)
abstract class WorkerPriorityMixin {
	//#if MC >= 1.16
	@ModifyArg(method = "makeExecutor", require = 0, index = 1, at = @At(value = "INVOKE", remap = false,
	//#else
	@ModifyArg(method = "makeBackgroundExecutor", require = 0, index = 1, at = @At(value = "INVOKE", remap = false,
	//#endif
			target = "Ljava/util/concurrent/ForkJoinPool;<init>(ILjava/util/concurrent/ForkJoinPool$ForkJoinWorkerThreadFactory;Ljava/lang/Thread$UncaughtExceptionHandler;Z)V"))
	private static ForkJoinWorkerThreadFactory arctic$lowerWorkerPriority(ForkJoinWorkerThreadFactory factory) {
		return WorkerPriority.lower(factory);
	}

	//#if MC >= 1.16
	/**
	 * "IO-Worker" (and "Download" from 1.20.3) threads are made by whichever thread sends the pool work while all
	 * its threads are busy, often a lowered worker (chunk loading): those start at normal priority, not the worker's.
	 * 1.14-1.15 have no such pool.
	 */
	@ModifyArg(method = "makeIoExecutor", require = 0, index = 0, at = @At(value = "INVOKE", remap = false,
			target = "Ljava/util/concurrent/Executors;newCachedThreadPool(Ljava/util/concurrent/ThreadFactory;)Ljava/util/concurrent/ExecutorService;"))
	private static ThreadFactory arctic$normalIoPriority(ThreadFactory factory) {
		return WorkerPriority.normal(factory);
	}
	//#endif
}
//#endif
