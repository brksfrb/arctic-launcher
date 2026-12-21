package com.arcticlauncher.mod.mixin;

//#if MC >= 26.1
import com.arcticlauncher.client.SmoothSkies;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Slice;

/**
 * Smooth Skies, Fix Skybox Clipping: the camera's far plane is the render distance times 64 blocks (or the cloud
 * range), which at a low render distance ends inside the 512-block sky disc and tears holes in the sky. It never
 * drops below the sky's reach now. The slice starts at the cloud range read that feeds that Math.max, so the hook
 * can only ever land on that one call (26.1 to 26.4 have exactly one Math.max(float, float) in update).
 */
@Mixin(Camera.class)
abstract class SkyCameraMixin {
	@ModifyExpressionValue(method = "update(Lnet/minecraft/client/DeltaTracker;)V",
			slice = @Slice(from = @At(value = "INVOKE", target = "Lnet/minecraft/client/Options;cloudRange()Lnet/minecraft/client/OptionInstance;")),
			at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(FF)F", ordinal = 0), require = 1)
	private float arctic$skyFar(float far) {
		return SmoothSkies.farPlane(far);
	}
}
//#endif
