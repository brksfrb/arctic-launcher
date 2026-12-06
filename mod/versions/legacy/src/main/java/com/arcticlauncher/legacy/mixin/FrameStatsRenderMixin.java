package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyFrameStats;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** -Darctic.frameStats=true: the render pass (world, HUD and screens). */
@Mixin(GameRenderer.class)
abstract class FrameStatsRenderMixin {
	@Inject(method = "render(FJ)V", at = @At("HEAD"))
	private void arctic$statsRenderStart(float tickDelta, long nanoTime, CallbackInfo ci) {
		LegacyFrameStats.begin(LegacyFrameStats.RENDER);
	}

	@Inject(method = "render(FJ)V", at = @At("RETURN"))
	private void arctic$statsRenderEnd(float tickDelta, long nanoTime, CallbackInfo ci) {
		LegacyFrameStats.end(LegacyFrameStats.RENDER);
	}
}
