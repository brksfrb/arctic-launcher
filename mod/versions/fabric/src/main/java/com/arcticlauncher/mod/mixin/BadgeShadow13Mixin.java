package com.arcticlauncher.mod.mixin;

//#if MC < 1.16
import com.arcticlauncher.client.feature.Badge;
import com.arcticlauncher.mod.BadgeTexture;
import net.minecraft.client.gui.Font;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Keep the badge's advance in the shadow pass while omitting its quad. The name text still has a shadow. */
@Mixin(Font.class)
abstract class BadgeShadow13Mixin {
	//#if MC >= 1.15
	@ModifyArg(method = "drawInternal(Ljava/lang/String;FFIZLcom/mojang/math/Matrix4f;Lnet/minecraft/client/renderer/MultiBufferSource;ZII)I",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Font;renderText(Ljava/lang/String;FFIZLcom/mojang/math/Matrix4f;Lnet/minecraft/client/renderer/MultiBufferSource;ZII)F", ordinal = 0),
			index = 0)
	//#else
	@ModifyArg(method = "drawInternal(Ljava/lang/String;FFIZ)I",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Font;renderText(Ljava/lang/String;FFIZ)F", ordinal = 0),
			index = 0)
	//#endif
	private String arctic$blankShadow(String text) {
		StringBuilder out = null;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (Badge.isZeroGlyph(c)) {
				if (out == null) out = new StringBuilder(text);
				out.setCharAt(i, BadgeTexture.ARCTIC_BLANK_ZERO);
				continue;
			}
			int shine = Badge.shineSlot(c);
			if (shine >= 0) {
				if (out == null) out = new StringBuilder(text);
				out.setCharAt(i, BadgeTexture.shineTab(shine) ? BadgeTexture.ARCTIC_BLANK : BadgeTexture.ARCTIC_BLANK_TAG);
				continue;
			}
			int slot = Badge.glyphSlot(c);
			if (slot >= 0) {
				if (out == null) {
					out = new StringBuilder(text);
				}
				out.setCharAt(i, BadgeTexture.tab(slot) ? BadgeTexture.ARCTIC_BLANK : BadgeTexture.ARCTIC_BLANK_TAG);
			}
		}
		return out == null ? text : out.toString();
	}
}
//#endif
