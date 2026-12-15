//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyVanillaFixes;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A key held while a screen closed stayed released (closing the inventory while holding W stopped walking); 1.9 fixed it. */
@Mixin(MinecraftClient.class)
abstract class HeldKeysMixin {
	@Inject(method = "closeScreen", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
			target = "Lnet/minecraft/client/MinecraftClient;setScreen(Lnet/minecraft/client/gui/screen/Screen;)V"))
	private void arctic$pressHeldKeys(CallbackInfo ci) {
		MinecraftClient client = (MinecraftClient) (Object) this;
		if (LegacyVanillaFixes.on() && client.currentScreen == null) {
			LegacyVanillaFixes.pressHeldKeys(client.options.allKeys);
		}
	}
}
//#endif
