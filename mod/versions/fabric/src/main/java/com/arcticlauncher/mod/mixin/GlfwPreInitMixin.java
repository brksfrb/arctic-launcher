//#if MC >= 1.14 && MC < 26.3
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.ArcticMod;
import com.arcticlauncher.mod.startup.PreInitGlfw;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Starting GLFW throws if an error is pending from before: a mod that called GLFW too early (a key's name,
 * a config's keybinds) left "library is not initialized" there and the game exited. Clear them first.
 */
@Mixin(targets = "com.mojang.blaze3d.platform.GLX")
abstract class GlfwPreInitMixin {
	//#if MC >= 1.15
	@Inject(method = "_initGlfw", at = @At("HEAD"))
	//#else
	@Inject(method = "initGlfw", at = @At("HEAD"))
	//#endif
	private static void arctic$clearPending(CallbackInfoReturnable<java.util.function.LongSupplier> cir) {
		PreInitGlfw.drainGlfw(ArcticMod.LOG::warn);
	}
}
//#endif
