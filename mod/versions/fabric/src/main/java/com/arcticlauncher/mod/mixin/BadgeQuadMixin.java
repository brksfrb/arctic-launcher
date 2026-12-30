package com.arcticlauncher.mod.mixin;

//#if MC < 1.21.9
import com.arcticlauncher.client.feature.Badge;
import com.arcticlauncher.mod.BadgeTexture;
import com.mojang.blaze3d.font.GlyphInfo;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
//#if MC < 1.16
import com.arcticlauncher.mod.SmoothFont;
import net.minecraft.client.gui.font.glyphs.EmptyGlyph;
//#endif
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Old font sets measure the spacer separately from selecting the quad to draw. */
@Mixin(FontSet.class)
abstract class BadgeQuadMixin {
	@Shadow @Final private Identifier name;
	//#if MC >= 1.19
	@Unique private static final GlyphInfo.SpaceGlyphInfo ARCTIC_TAG_ADVANCE = () -> Badge.advance(false);
	@Unique private static final GlyphInfo.SpaceGlyphInfo ARCTIC_TAB_ADVANCE = () -> Badge.advance(true);
	@Unique private static final GlyphInfo.SpaceGlyphInfo ARCTIC_ZERO_ADVANCE = () -> 0f;
	//#else
	@Unique private static final GlyphInfo ARCTIC_TAG_ADVANCE = () -> Badge.advance(false);
	@Unique private static final GlyphInfo ARCTIC_TAB_ADVANCE = () -> Badge.advance(true);
	@Unique private static final GlyphInfo ARCTIC_ZERO_ADVANCE = () -> 0f;
	//#endif
	//#if MC < 1.16
	@Unique private static final BakedGlyph ARCTIC_EMPTY = new EmptyGlyph();
	//#endif

	@Inject(method = "getGlyphInfo", at = @At("HEAD"), cancellable = true)
	private void arctic$advance(
			//#if MC < 1.16
			char codepoint,
			//#else
			int codepoint,
			//#endif
			//#if MC >= 1.19
			boolean filterFishy,
			//#endif
			CallbackInfoReturnable<GlyphInfo> cir) {
		if (BadgeTexture.isZeroAdvance(codepoint, name)) {
			cir.setReturnValue(ARCTIC_ZERO_ADVANCE);
			return;
		}
		int shine = BadgeTexture.shineSlot(codepoint, name);
		if (shine >= 0) {
			cir.setReturnValue(BadgeTexture.shineTab(shine) ? ARCTIC_TAB_ADVANCE : ARCTIC_TAG_ADVANCE);
			return;
		}
		int slot = BadgeTexture.slot(codepoint, name);
		if (slot >= 0) cir.setReturnValue(BadgeTexture.tab(slot) ? ARCTIC_TAB_ADVANCE : ARCTIC_TAG_ADVANCE);
		//#if MC < 1.16
		if (SmoothFont.isDefault(name) && (codepoint == BadgeTexture.ARCTIC_BLANK || codepoint == BadgeTexture.ARCTIC_BLANK_TAG)) {
			cir.setReturnValue(codepoint == BadgeTexture.ARCTIC_BLANK ? ARCTIC_TAB_ADVANCE : ARCTIC_TAG_ADVANCE);
		}
		//#endif
	}

	@Inject(method = "getGlyph", at = @At("HEAD"), cancellable = true)
	private void arctic$quad(
			//#if MC < 1.16
			char codepoint,
			//#else
			int codepoint,
			//#endif
			CallbackInfoReturnable<BakedGlyph> cir) {
		int shine = BadgeTexture.shineSlot(codepoint, name);
		if (shine >= 0) {
			cir.setReturnValue(BadgeTexture.shineQuad(shine));
			return;
		}
		int slot = BadgeTexture.slot(codepoint, name);
		if (slot >= 0) cir.setReturnValue(BadgeTexture.quad(slot));
		//#if MC < 1.16
		if (SmoothFont.isDefault(name) && (codepoint == BadgeTexture.ARCTIC_BLANK || codepoint == BadgeTexture.ARCTIC_BLANK_TAG
				|| codepoint == BadgeTexture.ARCTIC_BLANK_ZERO)) {
			cir.setReturnValue(ARCTIC_EMPTY);
		}
		//#endif
	}
}
//#endif
