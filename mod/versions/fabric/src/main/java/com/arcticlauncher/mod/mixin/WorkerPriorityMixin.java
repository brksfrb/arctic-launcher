//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.WorkerPriority;
import java.util.concurrent.ForkJoinPool.ForkJoinWorkerThreadFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** The game's background worker threads are made with a lower priority than the main thread (see WorkerPriority). */
//#if MC >= 1.21.11
@Mixin(targets = "net.minecraft.util.Util")
//#else
@Mixin(targets = "net.minecraft.Util")
//#endif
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
}
//#endif
