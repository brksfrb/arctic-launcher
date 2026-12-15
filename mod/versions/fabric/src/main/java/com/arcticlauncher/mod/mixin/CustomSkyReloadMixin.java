package com.arcticlauncher.mod.mixin;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Custom Sky: the layers are read again when resource packs reload (the level renderer hears of every reload). */
@Mixin(LevelRenderer.class)
abstract class CustomSkyReloadMixin {
	@Inject(method = "onResourceManagerReload", at = @At("HEAD"), require = 0)
	private void arctic$customSkyReload(ResourceManager manager, CallbackInfo ci) {
		com.arcticlauncher.client.sky.CustomSky.invalidate();
	}
}
