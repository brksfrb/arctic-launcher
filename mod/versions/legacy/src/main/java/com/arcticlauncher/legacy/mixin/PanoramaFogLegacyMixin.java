package com.arcticlauncher.legacy.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The fog is tinted toward the sunrise/sunset colour by dot(look direction, sun direction), so at dusk each cube
 * face of a panorama gets a different horizon colour and the faces don't join. While a panorama renders (only then)
 * the look direction is one fixed one at a right angle to the sun's path, so the tint is the same on all six faces.
 */
@Mixin(GameRenderer.class)
abstract class PanoramaFogLegacyMixin {
	//#if MC >= 1.8
	@WrapOperation(method = "updateFog", at = @At(value = "INVOKE", target = "Lnet/minecraft/entity/Entity;getRotationVector(F)Lnet/minecraft/util/math/Vec3d;"))
	private Vec3d arctic$fogLook(Entity entity, float tickDelta, Operation<Vec3d> original) {
		return com.arcticlauncher.legacy.LegacyPanorama.capturing ? new Vec3d(0.0D, 1.0D, 0.0D) : original.call(entity, tickDelta);
	}
	//#else
	// 1.7.10 asks the camera's living entity for its look (and has only the pooled Vec3d.of).
	@WrapOperation(method = "updateFog", at = @At(value = "INVOKE", target = "Lnet/minecraft/entity/LivingEntity;method_6146(F)Lnet/minecraft/util/math/Vec3d;"))
	private Vec3d arctic$fogLook(net.minecraft.entity.LivingEntity entity, float tickDelta, Operation<Vec3d> original) {
		return com.arcticlauncher.legacy.LegacyPanorama.capturing ? Vec3d.of(0.0D, 1.0D, 0.0D) : original.call(entity, tickDelta);
	}
	//#endif

	/** No hand in the panorama. */
	@org.spongepowered.asm.mixin.injection.Inject(method = "renderHand", at = @At("HEAD"), cancellable = true)
	private void arctic$noHand(float tickDelta, int pass, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
		if (com.arcticlauncher.legacy.LegacyPanorama.capturing) {
			ci.cancel();
		}
	}
}
