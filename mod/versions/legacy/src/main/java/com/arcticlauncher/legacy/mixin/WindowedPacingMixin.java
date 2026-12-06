package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyWindowedPacing;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Windowed frame pacing on Windows: after each presented frame (Display.update). */
@Mixin(MinecraftClient.class)
abstract class WindowedPacingMixin {
	@Inject(method = "updateDisplay", at = @At("TAIL"))
	private void arctic$pace(CallbackInfo ci) {
		LegacyWindowedPacing.afterPresent();
	}
}
