package com.arcticlauncher.legacy.mixin;

//#if MC >= 1.9
import com.arcticlauncher.client.ArcticClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.util.math.MathHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Boat rotation (1.9 to 1.12.2): vanilla keeps a rider's yaw within 105 degrees either side of
 * the boat (copyEntityData, from onPassengerLookAround and updatePassengerPosition). For the
 * local player, with the setting on, that clamp is lifted. The boat steers from the keys, so it is unchanged.
 */
@Mixin(BoatEntity.class)
abstract class BoatRotationLegacyMixin {
	/** The passenger copyEntityData is working on (the clamp call below can't see its arguments). */
	@Unique
	private Entity arctic$rider;

	@Inject(method = "copyEntityData", at = @At("HEAD"))
	private void arctic$rider(Entity rider, CallbackInfo ci) {
		arctic$rider = rider;
	}

	@Redirect(method = "copyEntityData", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/math/MathHelper;clamp(FFF)F"))
	private float arctic$noClamp(float value, float min, float max) {
		Entity rider = arctic$rider;
		arctic$rider = null;
		if (rider != null && rider == MinecraftClient.getInstance().player
				&& ArcticClient.config() != null && ArcticClient.config().boatRotation) {
			return value;
		}
		return MathHelper.clamp(value, min, max);
	}
}
//#endif
