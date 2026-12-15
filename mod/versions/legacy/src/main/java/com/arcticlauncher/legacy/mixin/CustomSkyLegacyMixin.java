package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyCustomSky;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.resource.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Custom Sky: resource packs' sky layers go in where OptiFine puts them, after the sky's colour and the sunrise and
 * just before the sun (the rain strength is read right there). The End's go over its own sky, and a world without a
 * sky (the Nether) gets them on their own.
 */
@Mixin(WorldRenderer.class)
abstract class CustomSkyLegacyMixin {
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/world/ClientWorld;getRainGradient(F)F", ordinal = 0), require = 0)
	private void arctic$customSky(float tickDelta, int anaglyphFilter, CallbackInfo ci) {
		LegacyCustomSky.draw(tickDelta, true);
	}

	@Inject(method = "renderSky", at = @At("RETURN"), require = 0)
	private void arctic$customSkyElsewhere(float tickDelta, int anaglyphFilter, CallbackInfo ci) {
		LegacyCustomSky.draw(tickDelta, false);
	}

	@Inject(method = "reload(Lnet/minecraft/resource/ResourceManager;)V", at = @At("HEAD"), require = 0)
	private void arctic$customSkyReload(ResourceManager manager, CallbackInfo ci) {
		LegacyCustomSky.reload();
	}
}
