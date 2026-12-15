//#if MC >= 1.20.5 && MC < 1.21 || MC >= 26.1 && MC < 26.2
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.WorkerPriority;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
//#if MC >= 26.1
import net.minecraft.client.resources.model.ModelManager;
//#else
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The one place in these versions where the game continues a background worker's future without naming an
 * executor (model loading in 26.1.x, the Create World screen's data packs in 1.20.5-1.20.6): the JDK's common
 * pool then makes its thread on that worker, which would hand it the worker's lowered priority. The future's own
 * default executor is kept (whatever the running Java uses for such a call), only the hand-over happens at normal
 * priority (see WorkerPriority). No other version has such a call.
 */
//#if MC >= 26.1
@Mixin(ModelManager.class)
//#else
@Mixin(CreateWorldScreen.class)
//#endif
abstract class WorkerCommonPoolMixin {
	//#if MC >= 26.1
	@Redirect(method = "reload", require = 0, at = @At(value = "INVOKE", remap = false,
	//#else
	@Redirect(method = "applyNewPackConfig", require = 0, at = @At(value = "INVOKE", remap = false,
	//#endif
			target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;)Ljava/util/concurrent/CompletableFuture;"))
	@SuppressWarnings({"rawtypes", "unchecked"})
	private CompletableFuture arctic$commonPoolAtNormalPriority(CompletableFuture future, Function then) {
		return future.thenApplyAsync(then, WorkerPriority.atNormal(future.defaultExecutor()));
	}
}
//#endif
