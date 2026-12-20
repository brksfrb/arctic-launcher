package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
//#if MC >= 1.9
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.looks.ElytraPose;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.legacy.LegacyCosmeticLayer;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.render.entity.PlayerModelPart;
import net.minecraft.client.render.entity.feature.ElytraFeatureRenderer;
//#if MC >= 1.11
import net.minecraft.entity.LivingEntity;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ElytraFeatureRenderer.class)
abstract class ElytraFeatureMixin {
	//#if MC < 1.11
	@Inject(method = "render(Lnet/minecraft/client/network/AbstractClientPlayerEntity;FFFFFFF)V",
			at = @At("HEAD"), cancellable = true)
	private void arctic$wings(AbstractClientPlayerEntity player, float limb, float stride,
			float tickDelta, float age, float yaw, float pitch, float scale, CallbackInfo ci) {
	//#else
	@Inject(method = "render(Lnet/minecraft/entity/LivingEntity;FFFFFFF)V", at = @At("HEAD"), cancellable = true)
	private void arctic$wings(LivingEntity entity, float limb, float stride,
			float tickDelta, float age, float yaw, float pitch, float scale, CallbackInfo ci) {
		if (!(entity instanceof AbstractClientPlayerEntity)) {
			return;
		}
		AbstractClientPlayerEntity player = (AbstractClientPlayerEntity) entity;
	//#endif
		Looks looks = ArcticClient.looks();
		if (looks == null || player.isInvisible()) {
			return;
		}
		Looks.Elytra wings = looks.elytra(player.getUuid(), player.isPartVisible(PlayerModelPart.CAPE),
				LegacyCosmeticLayer.hasElytra(player));
		if (wings != null) {
			ElytraPose wingPose = ElytraPose.ease(player.getUuid(), player.method_13055(), player.isSneaking(),
					player.velocityX, player.velocityY, player.velocityZ);
			LegacyCosmeticLayer.drawElytra(wings, wingPose, LegacyCosmeticLayer.hasGlint(player));
			ci.cancel();
		}
	}
}
//#endif
//#endif
