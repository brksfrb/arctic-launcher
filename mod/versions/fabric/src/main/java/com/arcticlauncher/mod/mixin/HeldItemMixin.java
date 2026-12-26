//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.HeldItemTweak;
//#if MC >= 1.15
import com.mojang.blaze3d.vertex.PoseStack;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
//#else
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#endif
//#if MC >= 26.3
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
//#else
import net.minecraft.client.renderer.ItemInHandRenderer;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Held Item: the view-space transform the game builds the hands in gets the player's offset and size.
 * From 1.15, the caller scopes the PoseStack around hand rendering. In 1.14, save the global
 * matrix around each hand.
 */
//#if MC >= 26.3
@Mixin(FirstPersonHandsAndItemsRenderer.class)
//#else
@Mixin(ItemInHandRenderer.class)
//#endif
abstract class HeldItemMixin {
	//#if MC >= 1.15
	@ModifyVariable(method = "submitHandsWithItems", at = @At("HEAD"), argsOnly = true, require = 0)
	private PoseStack arctic$place(PoseStack pose) {
		float[] v = HeldItemTweak.values(ArcticClient.config());
		if (v != null) {
			pose.translate(v[0], v[1], v[2]);
			pose.scale(v[3], v[3], v[3]);
		}
		return pose;
	}

	//#if MC >= 26.3
	@org.spongepowered.asm.mixin.injection.Inject(
			method = "submitArmWithItem",
			at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER),
			require = 0)
	private void arctic$lowShield(
			net.minecraft.client.renderer.state.level.PlayerRenderState player,
			net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState state,
			float partial, float pitch, net.minecraft.world.InteractionHand hand, float swing,
			net.minecraft.world.item.ItemStack stack, float equip, PoseStack pose,
			net.minecraft.client.renderer.SubmitNodeCollector collector, int light,
			org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
		arctic$applyLowShield(stack, pose);
	}
	//#elif MC >= 26.2
	@org.spongepowered.asm.mixin.injection.Inject(
			method = "submitArmWithItem",
			at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER),
			require = 0)
	private void arctic$lowShield(
			net.minecraft.client.player.AbstractClientPlayer player, float partial, float pitch,
			net.minecraft.world.InteractionHand hand, float swing, net.minecraft.world.item.ItemStack stack,
			float equip, PoseStack pose, net.minecraft.client.renderer.SubmitNodeCollector collector, int light,
			org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
		arctic$applyLowShield(stack, pose);
	}
	//#elif MC >= 1.21.9
	@org.spongepowered.asm.mixin.injection.Inject(
			method = "renderArmWithItem",
			at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER),
			require = 0)
	private void arctic$lowShield(
			net.minecraft.client.player.AbstractClientPlayer player, float partial, float pitch,
			net.minecraft.world.InteractionHand hand, float swing, net.minecraft.world.item.ItemStack stack,
			float equip, PoseStack pose, net.minecraft.client.renderer.SubmitNodeCollector collector, int light,
			org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
		arctic$applyLowShield(stack, pose);
	}
	//#else
	@org.spongepowered.asm.mixin.injection.Inject(
			method = "renderArmWithItem",
			at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER),
			require = 0)
	private void arctic$lowShield(
			net.minecraft.client.player.AbstractClientPlayer player, float partial, float pitch,
			net.minecraft.world.InteractionHand hand, float swing, net.minecraft.world.item.ItemStack stack,
			float equip, PoseStack pose, net.minecraft.client.renderer.MultiBufferSource buffer, int light,
			org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
		arctic$applyLowShield(stack, pose);
	}
	//#endif

	@org.spongepowered.asm.mixin.Unique
	private static void arctic$applyLowShield(net.minecraft.world.item.ItemStack stack, PoseStack pose) {
		com.arcticlauncher.client.config.ClientConfig c = ArcticClient.config();
		if (c != null && c.lowShield && stack != null && stack.getItem() == net.minecraft.world.item.Items.SHIELD) {
			float drop = Math.max(5, Math.min(60, c.lowShieldHeight)) / 100f;
			pose.translate(0.0, -drop, 0.0);
		}
	}
	//#else
	@Inject(method = "renderArmWithItem", at = @At("HEAD"), require = 0)
	private void arctic$start(AbstractClientPlayer player, float partial, float pitch, InteractionHand hand, float swing,
			ItemStack stack, float equip, CallbackInfo ci) {
		float[] v = HeldItemTweak.values(ArcticClient.config());
		GlStateManager.pushMatrix();
		if (v != null) {
			GlStateManager.translatef(v[0], v[1], v[2]);
			GlStateManager.scalef(v[3], v[3], v[3]);
		}
	}

	@Inject(method = "renderArmWithItem", at = @At("RETURN"), require = 0)
	private void arctic$end(AbstractClientPlayer player, float partial, float pitch, InteractionHand hand, float swing,
			ItemStack stack, float equip, CallbackInfo ci) {
		GlStateManager.popMatrix();
	}
	//#endif
}
//#endif
