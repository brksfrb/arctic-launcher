package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.looks.ElytraPose;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.mod.cosmetic.CosmeticsLayer;
import com.mojang.blaze3d.vertex.PoseStack;
//#if MC >= 1.21.9
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
//#elif MC >= 1.15
import net.minecraft.client.renderer.MultiBufferSource;
//#endif
//#if MC >= 1.21.2
import com.arcticlauncher.mod.cosmetic.AvatarIdentity;
import net.minecraft.client.renderer.entity.layers.WingsLayer;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
//#if MC < 1.21.9
import net.minecraft.client.renderer.entity.state.PlayerRenderState;
//#endif
//#else
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.layers.ElytraLayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.PlayerModelPart;
import com.arcticlauncher.mod.cosmetic.PlayerWings;
//#endif
//#if MC >= 1.21.2
import net.minecraft.world.item.Items;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

//#if MC >= 1.21.2
@Mixin(WingsLayer.class)
//#else
@Mixin(ElytraLayer.class)
//#endif
abstract class ElytraLayerMixin {
	//#if MC >= 1.21.9
	@Inject(method = "submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;ILnet/minecraft/client/renderer/entity/state/HumanoidRenderState;FF)V",
			at = @At("HEAD"), cancellable = true)
	private void arctic$wings(PoseStack pose, SubmitNodeCollector output, int light,
			HumanoidRenderState state, float yaw, float pitch, CallbackInfo ci) {
		if (!(state instanceof AvatarRenderState)) {
			return;
		}
		AvatarRenderState player = (AvatarRenderState) state;
	//#elif MC >= 1.21.2
	@Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/client/renderer/entity/state/HumanoidRenderState;FF)V",
			at = @At("HEAD"), cancellable = true)
	private void arctic$wings(PoseStack pose, MultiBufferSource output, int light,
			HumanoidRenderState state, float yaw, float pitch, CallbackInfo ci) {
		if (!(state instanceof PlayerRenderState)) {
			return;
		}
		PlayerRenderState player = (PlayerRenderState) state;
	//#endif
	//#if MC >= 1.21.2
		Looks looks = ArcticClient.looks();
		if (looks == null || state.isInvisible) {
			return;
		}
		//#if MC >= 1.21.4
		boolean equipped = state.chestEquipment.is(Items.ELYTRA);
		//#else
		boolean equipped = state.chestItem.is(Items.ELYTRA);
		//#endif
		Looks.Elytra wings = looks.elytra(((AvatarIdentity) player).arctic$uuid(), player.showCape, equipped);
		if (wings != null) {
			//#if MC >= 1.21.4
			boolean glint = state.chestEquipment.hasFoil();
			//#else
			boolean glint = state.chestItem.hasFoil();
			//#endif
			CosmeticsLayer.drawElytra(pose, output, light, wings,
					ElytraPose.of(state.elytraRotX, state.elytraRotY, state.elytraRotZ, state.isCrouching), glint);
			ci.cancel();
		}
	}
	//#else
	//#if MC >= 1.15
	@Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/LivingEntity;FFFFFF)V",
			at = @At("HEAD"), cancellable = true)
	private void arctic$wings(PoseStack pose, MultiBufferSource output, int light, LivingEntity entity,
			float limb, float stride, float tickDelta, float age, float yaw, float pitch, CallbackInfo ci) {
	//#else
	@Inject(method = "render(Lnet/minecraft/world/entity/LivingEntity;FFFFFFF)V", at = @At("HEAD"), cancellable = true)
	private void arctic$wings(LivingEntity entity, float limb, float stride, float tickDelta,
			float age, float yaw, float pitch, float scale, CallbackInfo ci) {
	//#endif
		Looks looks = ArcticClient.looks();
		if (looks == null || !(entity instanceof AbstractClientPlayer) || entity.isInvisible()) {
			return;
		}
		AbstractClientPlayer player = (AbstractClientPlayer) entity;
		boolean equipped = PlayerWings.hasElytra(player);
		Looks.Elytra wings = looks.elytra(player.getUUID(), player.isModelPartShown(PlayerModelPart.CAPE), equipped);
		if (wings != null) {
			double[] motion = PlayerWings.motion(player);
			ElytraPose wingPose = ElytraPose.ease(player.getUUID(), player.isFallFlying(), PlayerWings.crouching(player),
					motion[0], motion[1], motion[2]);
			//#if MC >= 1.15
			CosmeticsLayer.drawElytra(pose, output, light, wings, wingPose, PlayerWings.hasGlint(player));
			//#else
			CosmeticsLayer.drawElytra(wings, wingPose, PlayerWings.hasGlint(player));
			//#endif
			ci.cancel();
		}
	}
	//#endif
}
