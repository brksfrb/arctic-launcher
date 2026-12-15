//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.ScreenCloseDebug;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** DEBUG ONLY (fix/263-screen-autoclose): watches every screen change. Never cancels or changes one. */
//#if MC >= 26.2
@Mixin(net.minecraft.client.gui.Gui.class)
//#else
@Mixin(net.minecraft.client.Minecraft.class)
//#endif
abstract class ScreenCloseLogMixin {
	@Inject(method = "setScreen", at = @At("HEAD"))
	private void arctic$beforeScreen(Screen screen, CallbackInfo ci) {
		ScreenCloseDebug.before(screen);
	}

	@Inject(method = "setScreen", at = @At("RETURN"))
	private void arctic$afterScreen(Screen screen, CallbackInfo ci) {
		ScreenCloseDebug.after();
	}
}
//#endif
