package com.arcticlauncher.mod.mixin;

//#if MC >= 1.13 && MC < 1.21.9
import com.arcticlauncher.client.SmoothSkies;
import com.arcticlauncher.mod.SkyAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//#if MC >= 1.17
import net.minecraft.world.level.LevelHeightAccessor;
//#endif
//#if MC >= 1.15
import net.minecraft.client.multiplayer.ClientLevel;
//#else
import net.minecraft.client.multiplayer.MultiPlayerLevel;
//#endif
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Smooth Skies on the sky pass of 1.13 to 1.21.8: Remove Sky in the Void (the sky is not drawn with the camera below
 * the world's lowest block) and Lower Sky Void Darkness (the dark disc starts just above that block instead of at the
 * horizon height). The sky is drawn by renderSky up to 1.21.1, by a frame graph pass (addSkyPass) from 1.21.2, and the
 * dark disc test moved into its own method (shouldRenderDarkDisc) there. 1.21.9 moved all of it to SkyRenderer.
 */
@Mixin(LevelRenderer.class)
abstract class SkyLevelRendererMixin {
	//#if MC >= 1.21.2
	@Inject(method = "addSkyPass", at = @At("HEAD"), cancellable = true, require = 1)
	//#else
	@Inject(method = "renderSky", at = @At("HEAD"), cancellable = true, require = 1)
	//#endif
	private void arctic$noSkyInVoid(CallbackInfo ci) {
		if (SmoothSkies.hideSky(SkyAccess.cameraY(), SkyAccess.minY())) {
			ci.cancel();
		}
	}

	//#if MC >= 1.21.2
	@WrapOperation(method = "shouldRenderDarkDisc", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel$ClientLevelData;getHorizonHeight(Lnet/minecraft/world/level/LevelHeightAccessor;)D"), require = 1)
	private double arctic$voidHeight(ClientLevel.ClientLevelData data, LevelHeightAccessor level, Operation<Double> original) {
		return SmoothSkies.voidHorizon(original.call(data, level), level.getMinY());
	}
	//#elif MC >= 1.17
	@WrapOperation(method = "renderSky", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel$ClientLevelData;getHorizonHeight(Lnet/minecraft/world/level/LevelHeightAccessor;)D"), require = 1)
	private double arctic$voidHeight(ClientLevel.ClientLevelData data, LevelHeightAccessor level, Operation<Double> original) {
		return SmoothSkies.voidHorizon(original.call(data, level), level.getMinBuildHeight());
	}
	//#elif MC >= 1.16
	@WrapOperation(method = "renderSky", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel$ClientLevelData;getHorizonHeight()D"), require = 1)
	private double arctic$voidHeight(ClientLevel.ClientLevelData data, Operation<Double> original) {
		return SmoothSkies.voidHorizon(original.call(data), 0);
	}
	//#elif MC >= 1.15
	@WrapOperation(method = "renderSky", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getHorizonHeight()D"), require = 1)
	private double arctic$voidHeight(ClientLevel level, Operation<Double> original) {
		return SmoothSkies.voidHorizon(original.call(level), 0);
	}
	//#else
	@WrapOperation(method = "renderSky", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/MultiPlayerLevel;getHorizonHeight()D"), require = 1)
	private double arctic$voidHeight(MultiPlayerLevel level, Operation<Double> original) {
		return SmoothSkies.voidHorizon(original.call(level), 0);
	}
	//#endif
}
//#endif
