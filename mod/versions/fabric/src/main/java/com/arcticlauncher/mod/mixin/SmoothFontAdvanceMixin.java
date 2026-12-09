package com.arcticlauncher.mod.mixin;

//#if MC < 1.20.5
import com.arcticlauncher.mod.SmoothFont;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * STB (before 1.20.5) measures Inter's letters unrounded, so with the smooth font on a line's letters start at
 * fractions of a screen pixel and the GPU snaps each to the grid: uneven gaps. Round each advance to a whole
 * screen pixel at the GUI scale Inter was rasterized at (FreeType versions do this in FontWeight).
 */
@Mixin(targets = "com.mojang.blaze3d.font.TrueTypeGlyphProvider$Glyph")
abstract class SmoothFontAdvanceMixin {
	@ModifyReturnValue(method = "getAdvance()F", at = @At("RETURN"))
	private float arctic$wholePixels(float advance) {
		return SmoothFont.wholePixels(advance);
	}
}
//#endif
