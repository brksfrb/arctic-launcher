package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.CrashRecovery;
import com.arcticlauncher.legacy.LegacyCrashRecovery;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * A crash in the game loop goes to {@link CrashRecovery} first; whatever it doesn't take is thrown
 * on, to the game's own handling around the loop. Optional: where the hook doesn't fit (another
 * mod took the call), crashes are the game's as before.
 */
@Mixin(MinecraftClient.class)
abstract class CrashRecoveryMixin {
	@Shadow
	private void runGameLoop() throws java.io.IOException {}

	@Redirect(method = "run", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/MinecraftClient;runGameLoop()V"), require = 0)
	private void arctic$recoverFromCrash(MinecraftClient mc) throws java.io.IOException {
		try {
			runGameLoop();
			CrashRecovery.loopDone();
		} catch (Throwable error) {
			if (!LegacyCrashRecovery.recover(error)) {
				throw error;
			}
		}
	}
}
