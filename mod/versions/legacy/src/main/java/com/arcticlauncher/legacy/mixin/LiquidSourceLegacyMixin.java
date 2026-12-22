package com.arcticlauncher.legacy.mixin;

import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Liquid Source on 1.7.10 - 1.12.2: drawn in the world after the terrain and the block outline, just before the weather. */
@Mixin(GameRenderer.class)
abstract class LiquidSourceLegacyMixin {
	//#if MC >= 1.8
	@Inject(method = "renderWorld(IFJ)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/GameRenderer;renderWeather(F)V"), require = 1)
	private void arctic$liquidSource(int pass, float tickDelta, long nanoTime, CallbackInfo ci) {
	//#else
	// 1.7.10 renders the world without the pass number (both anaglyph passes are inside renderWorld).
	@Inject(method = "renderWorld(FJ)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/GameRenderer;renderWeather(F)V"), require = 1)
	private void arctic$liquidSource(float tickDelta, long nanoTime, CallbackInfo ci) {
	//#endif
		com.arcticlauncher.legacy.LegacyLiquidSource.draw(tickDelta);
	}
}
