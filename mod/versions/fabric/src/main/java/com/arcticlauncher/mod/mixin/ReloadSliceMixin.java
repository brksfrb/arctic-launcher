//#if MC >= 1.18
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.LoadingRun;
import net.minecraft.client.Minecraft;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Time-slices Minecraft's main-thread task drain while LoadingOverlay is active (startup and
 * resource-pack reloads). Without this, a heavy modpack's reload apply tasks run back-to-back
 * for 5+ seconds without pumping GLFW/SDL window events, causing Windows to mark the game
 * "(Not Responding)" and freezing the loading animation.
 */
@Mixin(BlockableEventLoop.class)
abstract class ReloadSliceMixin {
	private static final long RELOAD_SLICE_NS = 32_000_000L;

	@Shadow
	protected abstract boolean pollTask();

	@Inject(method = "runAllTasks", at = @At("HEAD"), cancellable = true)
	private void arctic$sliceReloadTasks(CallbackInfo ci) {
		if ((Object) this != Minecraft.getInstance() || !LoadingRun.isOverlayActive()) {
			return;
		}
		ci.cancel();
		long deadline = System.nanoTime() + RELOAD_SLICE_NS;
		while (pollTask()) {
			if (System.nanoTime() >= deadline) {
				LoadingRun.yieldedReloadTasks = true;
				break;
			}
		}
	}
}
//#endif
