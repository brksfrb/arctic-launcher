package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.HiresScreenshot;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A requested high-res screenshot is taken as an extra frame just before the normal one, so the screen never shows it. */
@Mixin(GameRenderer.class)
abstract class HiresFrameMixin {
	//#if MC >= 26.3
	@Inject(method = "render", at = @At("HEAD"))
	private void arctic$hires(CallbackInfo ci) {
		if (HiresScreenshot.state() == HiresScreenshot.State.REQUESTED) {
			GameRenderer self = (GameRenderer) (Object) this;
			net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
			HiresScreenshot.frame(() -> {
				// The frame's state was extracted at the window's size: do it again at the enlarged one.
				self.extract(mc.getDeltaTracker(), false);
				self.render();
			});
		}
	}
	//#elif MC >= 1.21
	@Inject(method = "render", at = @At("HEAD"))
	private void arctic$hires(net.minecraft.client.DeltaTracker tracker, boolean renderLevel, CallbackInfo ci) {
		if (HiresScreenshot.state() == HiresScreenshot.State.REQUESTED) {
			GameRenderer self = (GameRenderer) (Object) this;
			HiresScreenshot.frame(() -> self.render(tracker, renderLevel));
		}
	}
	//#else
	@Inject(method = "render", at = @At("HEAD"))
	private void arctic$hires(float partialTick, long nanoTime, boolean renderLevel, CallbackInfo ci) {
		if (HiresScreenshot.state() == HiresScreenshot.State.REQUESTED) {
			GameRenderer self = (GameRenderer) (Object) this;
			HiresScreenshot.frame(() -> self.render(partialTick, nanoTime, renderLevel));
		}
	}
	//#endif
}
