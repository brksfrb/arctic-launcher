package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.Streamer;
import com.arcticlauncher.client.feature.Badge;
import net.minecraft.client.font.TextRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Streamer mode: your name and the server address are hidden in every piece of text. And the Arctic
 * badge: text that starts with its blank mark (player list, name tags) gets the snowflake picture in
 * that place.
 */
@Mixin(TextRenderer.class)
abstract class TextRendererMixin {
	// The one draw every other text call ends in: 1.7.10 places text at whole pixels.
	//#if MC >= 1.8
	private static final String DRAW = "draw(Ljava/lang/String;FFIZ)I";
	//#else
	private static final String DRAW = "draw(Ljava/lang/String;IIIZ)I";
	//#endif

	@ModifyVariable(method = DRAW, at = @At("HEAD"), argsOnly = true)
	private String arctic$maskDraw(String text) {
		return Streamer.mask(text);
	}

	@ModifyVariable(method = "getStringWidth", at = @At("HEAD"), argsOnly = true)
	private String arctic$maskWidth(String text) {
		return Streamer.mask(text);
	}

	@Inject(method = "getStringWidth", at = @At("HEAD"), cancellable = true)
	private void arctic$badgeWidth(String text, CallbackInfoReturnable<Integer> cir) {
		boolean badge = Badge.marked(text);
		boolean tagged = com.arcticlauncher.legacy.LegacyHooks.hasNametagMark(text);
		if (!badge && !tagged) return;
		String clean = Badge.unmark(text);
		clean = com.arcticlauncher.legacy.LegacyHooks.stripNametagMarks(clean);
		int width = ((TextRenderer) (Object) this).getStringWidth(clean);
		cir.setReturnValue(badge ? Badge.advance(Badge.markedTab(text)) + width : width);
	}

	//#if MC >= 1.8
	@Inject(method = DRAW, at = @At("HEAD"), cancellable = true)
	private void arctic$badge(String text, float x, float y, int color, boolean shadow, CallbackInfoReturnable<Integer> cir) {
	//#else
	@Inject(method = DRAW, at = @At("HEAD"), cancellable = true)
	private void arctic$badge(String text, int x, int y, int color, boolean shadow, CallbackInfoReturnable<Integer> cir) {
	//#endif
		boolean badge = Badge.marked(text);
		boolean tagged = com.arcticlauncher.legacy.LegacyHooks.hasNametagMark(text);
		if (!badge && !tagged) return;
		TextRenderer renderer = (TextRenderer) (Object) this;
		float startX = x;
		String rest = text;
		if (badge) {
			boolean tab = Badge.markedTab(text);
			com.arcticlauncher.legacy.LegacyHooks.drawBadge(x, y, color, shadow, Badge.markedStyle(text),
					Badge.roleIndex(Badge.markedRole(text)), Badge.markedShineFrame(text), tab, renderer.isUnicode());
			startX += Badge.advance(tab);
			rest = Badge.unmark(text);
		}
		if (tagged) {
			cir.setReturnValue(com.arcticlauncher.legacy.LegacyHooks.drawMarkedText(renderer, rest, startX, y, color, shadow));
			return;
		}
		//#if MC >= 1.8
		cir.setReturnValue(renderer.draw(rest, startX, y, color, shadow));
		//#else
		cir.setReturnValue(renderer.draw(rest, Math.round(startX), y, color, shadow));
		//#endif
	}
}
