package com.arcticlauncher.mod.mixin;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A crash in the game loop goes to CrashRecovery first; whatever it doesn't take is thrown on, to
 * the game's own handling around the loop. Optional: where the hook doesn't fit (another mod took
 * the call), crashes are the game's as before. 1.14 and newer.
 */
@Mixin(Minecraft.class)
abstract class CrashRecoveryMixin {
	//#if MC >= 1.14
	@org.spongepowered.asm.mixin.Shadow
	private void runTick(boolean advanceGameTime) {}

	@org.spongepowered.asm.mixin.injection.Redirect(method = "run", at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;runTick(Z)V"), require = 0)
	private void arctic$recoverFromCrash(Minecraft mc, boolean advanceGameTime) {
		try {
			runTick(advanceGameTime);
			com.arcticlauncher.client.CrashRecovery.loopDone();
		} catch (Throwable error) {
			if (!com.arcticlauncher.mod.FabricCrashRecovery.recover(error)) {
				throw error;
			}
		}
	}
	//#endif
}
