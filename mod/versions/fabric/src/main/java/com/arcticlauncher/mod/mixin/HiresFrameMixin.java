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
			net.minecraft.client.DeltaTracker tracker = net.minecraft.client.Minecraft.getInstance().getDeltaTracker();
			HiresScreenshot.frame(() -> {
				// The frame's state was extracted at the window's size: do it again at the enlarged one (vanilla passes renderLevel).
				self.extract(tracker, true);
				self.render();
			});
			arctic$reextract(self, tracker, true);
		}
	}
	//#elif MC >= 26.1
	@Inject(method = "render", at = @At("HEAD"))
	private void arctic$hires(net.minecraft.client.DeltaTracker tracker, boolean renderLevel, CallbackInfo ci) {
		if (HiresScreenshot.state() == HiresScreenshot.State.REQUESTED) {
			GameRenderer self = (GameRenderer) (Object) this;
			HiresScreenshot.frame(() -> {
				// render() draws the state extract() made, and resizes the target to its window size: extract at the enlarged size.
				self.extract(tracker, renderLevel);
				self.render(tracker, renderLevel);
			});
			arctic$reextract(self, tracker, renderLevel);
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

	//#if MC >= 26.1
	/** The capture frame overwrote the extracted state with the enlarged one: put the normal frame's back (size already restored). */
	@org.spongepowered.asm.mixin.Unique
	private static void arctic$reextract(GameRenderer self, net.minecraft.client.DeltaTracker tracker, boolean renderLevel) {
		try {
			self.extract(tracker, renderLevel);
		} catch (Throwable e) {
			e.printStackTrace();
		}
	}
	//#endif
}
