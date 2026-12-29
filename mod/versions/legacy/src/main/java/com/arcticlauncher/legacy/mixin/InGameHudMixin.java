package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.TitleFit;
import com.arcticlauncher.legacy.LegacyCompat;
import com.arcticlauncher.legacy.LegacyHooks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.hud.InGameHud;
//#if MC >= 1.9
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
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

	@Shadow
	private String title;
	@Shadow
	private String subtitle;

	@Shadow
	public abstract TextRenderer getFontRenderer();

	/** Title Fixer: the title is drawn at 4x in render (the only 4.0 there); a long one shrinks to fit. */
	@ModifyConstant(method = "render", constant = @Constant(floatValue = 4.0F))
	private float arctic$titleScale(float vanilla) {
		return arctic$fit(vanilla, title);
	}

	/** Title Fixer: the subtitle is drawn at 2x in render (the only 2.0 there). */
	@ModifyConstant(method = "render", constant = @Constant(floatValue = 2.0F))
	private float arctic$subtitleScale(float vanilla) {
		return arctic$fit(vanilla, subtitle);
	}

	private float arctic$fit(float vanilla, String text) {
		if (text == null || !TitleFit.enabled()) {
			return vanilla;
		}
		int screen = (int) LegacyCompat.window(MinecraftClient.getInstance()).getScaledWidth();
		return TitleFit.fit(vanilla, getFontRenderer().getStringWidth(text), screen);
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
	//#elif MC >= 1.8
	// GuiIngameForge also calls this inherited predicate after its overlay pre-event.
	@Inject(method = "showCrosshair", at = @At("RETURN"), cancellable = true)
	private void arctic$crosshair(CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue() && (LegacyHooks.ownCrosshair() || LegacyHooks.replaceDynamicCrosshair())) {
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
