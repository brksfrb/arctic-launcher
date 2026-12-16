package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyHooks;
import net.minecraft.client.gui.hud.InGameHud;
//#if MC >= 1.9
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Arctic's HUD widgets (and its crosshair, instead of the game's when on). */
@Mixin(InGameHud.class)
abstract class InGameHudMixin {
	/** Hide titles: the big title and subtitle never show. */
	@Inject(method = "setTitles", at = @At("HEAD"), cancellable = true)
	private void arctic$noTitle(CallbackInfo ci) {
		com.arcticlauncher.client.config.ClientConfig c = com.arcticlauncher.client.ArcticClient.config();
		if (c != null && c.hideTitles) {
			ci.cancel();
		}
	}

	@Inject(method = "render", at = @At("TAIL"))
	private void arctic$hud(float tickDelta, CallbackInfo ci) {
		LegacyHooks.renderHud();
	}

	//#if MC >= 1.9
	/** 1.9+ draws the crosshair (and the attack indicator under it) here. */
	@Inject(method = "method_12164", at = @At("HEAD"), cancellable = true)
	private void arctic$crosshair(CallbackInfo ci) {
		if (LegacyHooks.ownCrosshair()) {
			ci.cancel();
		}
	}

	@WrapWithCondition(method = "method_12164", at = @At(value = "INVOKE", ordinal = 0,
			target = "Lnet/minecraft/client/gui/hud/InGameHud;drawTexture(IIIIII)V"))
	private boolean arctic$sprite(InGameHud hud, int x, int y, int u, int v, int width, int height) {
		return !LegacyHooks.replaceDynamicCrosshair();
	}

	// Two 16s for the sprite dimensions, then the cooldown's vertical offset.
	@ModifyConstant(method = "method_12164", constant = @Constant(intValue = 16, ordinal = 2))
	private int arctic$cooldown(int offset) {
		return offset + LegacyHooks.cooldownShift();
	}
	//#else
	// GuiIngameForge also calls this inherited predicate after its overlay pre-event.
	@Inject(method = "showCrosshair", at = @At("RETURN"), cancellable = true)
	private void arctic$crosshair(CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue() && (LegacyHooks.ownCrosshair() || LegacyHooks.replaceDynamicCrosshair())) {
			cir.setReturnValue(false);
		}
	}
	//#endif
}
