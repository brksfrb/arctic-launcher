//#if MC < 1.11
package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyVanillaFixes;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.ClientPlayerEntity;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The crosshair target (what a click hits) used last tick's head yaw, so it lagged behind the mouse between
 * ticks. The client player looks along its own yaw and pitch, as 1.11 and newer do.
 */
@Mixin(LivingEntity.class)
abstract class ClientPlayerLookMixin extends Entity {
	ClientPlayerLookMixin(World world) {
		super(world);
	}

	@Inject(method = "getRotationVector(F)Lnet/minecraft/util/math/Vec3d;", at = @At("HEAD"), cancellable = true)
	private void arctic$lookWithCamera(float tickDelta, CallbackInfoReturnable<Vec3d> cir) {
		if (LegacyVanillaFixes.on() && (Object) this instanceof ClientPlayerEntity) {
			cir.setReturnValue(super.getRotationVector(tickDelta));
		}
	}
}
//#endif
