package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.Features;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
//#if MC >= 1.21.11
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
//#elif MC >= 1.21.2
import net.minecraft.world.entity.vehicle.AbstractBoat;
//#else
import net.minecraft.world.entity.vehicle.Boat;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#if MC >= 26.3
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//#endif

/**
 * Boat rotation: vanilla keeps a rider's yaw within 105 degrees either side of the boat
 * (clampRotation, from onPassengerTurned and when the rider is positioned). For the local
 * player, with the setting on, that clamp is lifted, so the real yaw follows the mouse all the way round.
 * The boat's own steering reads the keys, not the yaw, so it is unchanged.
 * A chainable wrap, not an exclusive redirect, so other mods can hook the same call;
 * {@link com.arcticlauncher.mod.GlassRenderMixinPlugin} still steps aside for BoatView360, whose
 * required redirect on that call would otherwise be skipped.
 */
//#if MC >= 1.21.2
@Mixin(AbstractBoat.class)
//#else
@Mixin(Boat.class)
//#endif
abstract class BoatRotationMixin {
	/** The passenger clampRotation is working on (the clamp call below can't see its arguments). */
	@Unique
	private Entity arctic$rider;

	//#if MC >= 26.3
	@Inject(method = "clampRotation", at = @At("HEAD"))
	private void arctic$rider(Entity rider, CallbackInfoReturnable<Float> cir) {
	//#else
	@Inject(method = "clampRotation", at = @At("HEAD"))
	private void arctic$rider(Entity rider, CallbackInfo ci) {
	//#endif
		arctic$rider = rider;
	}

	@WrapOperation(method = "clampRotation", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;clamp(FFF)F"))
	private float arctic$noClamp(float value, float min, float max, Operation<Float> original) {
		Entity rider = arctic$rider;
		arctic$rider = null;
		Features features = ArcticClient.features();
		if (rider != null && rider == Minecraft.getInstance().player
				&& ArcticClient.config() != null && ArcticClient.config().boatRotation
				&& (features == null || !features.boatLook())) {
			return value;
		}
		return original.call(value, min, max);
	}
}
