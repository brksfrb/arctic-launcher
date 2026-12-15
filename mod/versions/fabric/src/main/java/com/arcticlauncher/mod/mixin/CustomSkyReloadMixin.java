package com.arcticlauncher.mod.mixin;

//#if MC >= 26.2
import net.minecraft.client.renderer.extract.LevelExtractor;
//#else
import net.minecraft.client.renderer.LevelRenderer;
//#endif
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Listen to pack reloads directly. A hidden sky can skip renderer reconstruction, and a visible
 * one can reconstruct after the frame's textures have already been prepared.
 */
//#if MC >= 26.2
@Mixin(LevelExtractor.class)
//#else
@Mixin(LevelRenderer.class)
//#endif
abstract class CustomSkyReloadMixin {
	@Inject(method = "onResourceManagerReload", at = @At("HEAD"), require = 0)
	private void arctic$customSkyReload(ResourceManager manager, CallbackInfo ci) {
		com.arcticlauncher.client.sky.CustomSky.invalidate();
	}
}
