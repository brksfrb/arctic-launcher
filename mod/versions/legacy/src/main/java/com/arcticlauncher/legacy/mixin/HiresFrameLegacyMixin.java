package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.HiresScreenshot;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A requested high-res screenshot is taken as an extra frame just before the normal one, so the screen never shows it. */
@Mixin(GameRenderer.class)
abstract class HiresFrameLegacyMixin {
	//#if MC >= 1.8
	@Inject(method = "render(FJ)V", at = @At("HEAD"))
	private void arctic$hires(float tickDelta, long nanoTime, CallbackInfo ci) {
		if (HiresScreenshot.state() == HiresScreenshot.State.REQUESTED) {
			GameRenderer self = (GameRenderer) (Object) this;
			HiresScreenshot.frame(() -> self.render(tickDelta, nanoTime));
		}
	}
	//#else
	@Inject(method = "renderGui(F)V", at = @At("HEAD"))
	private void arctic$hires(float tickDelta, CallbackInfo ci) {
		if (HiresScreenshot.state() == HiresScreenshot.State.REQUESTED) {
			GameRenderer self = (GameRenderer) (Object) this;
			HiresScreenshot.frame(() -> self.renderGui(tickDelta));
		}
	}
	//#endif
}
