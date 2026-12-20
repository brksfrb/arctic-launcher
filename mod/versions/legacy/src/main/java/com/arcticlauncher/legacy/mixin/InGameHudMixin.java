package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyHooks;
import net.minecraft.client.gui.hud.InGameHud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Arctic's HUD widgets (and its crosshair, instead of the game's when on). */
@Mixin(InGameHud.class)
abstract class InGameHudMixin {
	//#if MC >= 1.8
	/** Hide titles: the big title and subtitle never show (1.7.10 has no titles). */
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
	//#else
	@Inject(method = "render", at = @At("TAIL"))
	private void arctic$hud(float tickDelta, boolean screenOpen, int mouseX, int mouseY, CallbackInfo ci) {
		LegacyHooks.renderHud();
	}
	//#endif

	//#if MC >= 1.9
	/** 1.9+ draws the crosshair (and the attack indicator under it) here. */
	@Inject(method = "method_12164", at = @At("HEAD"), cancellable = true)
	private void arctic$crosshair(CallbackInfo ci) {
		if (LegacyHooks.ownCrosshair()) {
			ci.cancel();
		}
	}
	//#elif MC >= 1.8
	@Inject(method = "showCrosshair", at = @At("RETURN"), cancellable = true)
	private void arctic$crosshair(CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue() && LegacyHooks.ownCrosshair()) {
			cir.setReturnValue(false);
		}
	}
	//#else
	/** 1.7.10 draws the crosshair inline: the third icon drawn in render, right after the inverting blend. */
	@com.llamalad7.mixinextras.injector.v2.WrapWithCondition(method = "render", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/hud/InGameHud;drawTexture(IIIIII)V", ordinal = 2))
	private boolean arctic$crosshair(InGameHud hud, int x, int y, int u, int v, int width, int height) {
		return !LegacyHooks.ownCrosshair();
	}
	//#endif
}
