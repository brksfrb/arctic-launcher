package com.arcticlauncher.legacy.mixin;

//#if MC >= 1.8
import com.arcticlauncher.client.SmoothSkies;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Smooth Skies on the sky itself: Lower Sky Void Darkness (the dark disc starts at the world's lowest block, y = 0
 * here, instead of sea level), Clear Skies (the sky is drawn without fog, one color to the horizon) and Remove Sky in
 * the Void (nothing drawn with the camera below y = 0). Every hook falls back to the game's own value when off.
 */
@Mixin(WorldRenderer.class)
abstract class SkyRenderLegacyMixin {
	@Inject(method = "renderSky(FI)V", at = @At("HEAD"), cancellable = true, require = 0)
	private void arctic$noSkyInVoid(float tickDelta, int pass, CallbackInfo ci) {
		Entity camera = MinecraftClient.getInstance().getCameraEntity();
		if (camera != null && SmoothSkies.hideSky(camera.y + camera.getEyeHeight(), 0)) {
			ci.cancel();
		}
	}

	@WrapOperation(method = "renderSky(FI)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/world/ClientWorld;getHorizonHeight()D"), require = 0)
	private double arctic$voidHeight(ClientWorld world, Operation<Double> original) {
		return SmoothSkies.voidHorizon(original.call(world), 0);
	}

	/** The first enableFog of renderSky belongs to the sky dome (the second one is for the stars and the void). */
	@WrapOperation(method = "renderSky(FI)V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;enableFog()V", ordinal = 0), require = 0)
	private void arctic$clearSky(Operation<Void> original) {
		if (SmoothSkies.clearSkies()) {
			GlStateManager.disableFog();
		} else {
			original.call();
		}
	}
}
//#endif
