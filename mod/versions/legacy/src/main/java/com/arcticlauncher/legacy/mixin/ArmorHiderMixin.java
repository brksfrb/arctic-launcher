package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.feature.ArmorHider;
import com.arcticlauncher.client.feature.ArmorHider.Piece;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.entity.feature.ArmorFeatureRenderer;
//#if MC >= 1.9
import net.minecraft.entity.EquipmentSlot;
//#endif
import net.minecraft.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ArmorFeatureRenderer.class)
abstract class ArmorHiderMixin {
	//#if MC >= 1.9
	@Inject(method = "method_10278", at = @At("HEAD"), cancellable = true)
	private void arctic$hide(LivingEntity entity, float a, float b, float c, float d, float e, float f,
			float scale, EquipmentSlot slot, CallbackInfo ci) {
		if (entity != MinecraftClient.getInstance().player) return;
		Piece piece;
		switch (slot) {
			case HEAD: piece = Piece.HELMET; break;
			case CHEST: piece = Piece.CHESTPLATE; break;
			case LEGS: piece = Piece.LEGGINGS; break;
			case FEET: piece = Piece.BOOTS; break;
			default: return;
		}
		if (ArmorHider.hides(piece)) ci.cancel();
	}
	//#else
	@Inject(method = "renderFeature", at = @At("HEAD"), cancellable = true)
	private void arctic$hide(LivingEntity entity, float a, float b, float c, float d, float e, float f,
			float scale, int slot, CallbackInfo ci) {
		if (entity != MinecraftClient.getInstance().player) return;
		Piece piece;
		switch (slot) {
			case 4: piece = Piece.HELMET; break;
			case 3: piece = Piece.CHESTPLATE; break;
			case 2: piece = Piece.LEGGINGS; break;
			case 1: piece = Piece.BOOTS; break;
			default: return;
		}
		if (ArmorHider.hides(piece)) ci.cancel();
	}
	//#endif
}
//#else
import com.arcticlauncher.client.feature.ArmorHider;
import com.arcticlauncher.client.feature.ArmorHider.Piece;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.render.entity.PlayerEntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 1.7.10 has no armor layer: the player renderer is asked for each armor pass (0 helmet … 3 boots) and draws
 * nothing for -1, which also leaves that piece out of the hurt flash.
 */
@Mixin(PlayerEntityRenderer.class)
abstract class ArmorHiderMixin {
	@Inject(method = "method_5800(Lnet/minecraft/client/network/AbstractClientPlayerEntity;IF)I", at = @At("HEAD"), cancellable = true)
	private void arctic$hide(AbstractClientPlayerEntity entity, int slot, float tickDelta, CallbackInfoReturnable<Integer> cir) {
		if (entity != MinecraftClient.getInstance().player) return;
		Piece piece;
		switch (slot) {
			case 0: piece = Piece.HELMET; break;
			case 1: piece = Piece.CHESTPLATE; break;
			case 2: piece = Piece.LEGGINGS; break;
			case 3: piece = Piece.BOOTS; break;
			default: return;
		}
		if (ArmorHider.hides(piece)) cir.setReturnValue(-1);
	}
}
//#endif
