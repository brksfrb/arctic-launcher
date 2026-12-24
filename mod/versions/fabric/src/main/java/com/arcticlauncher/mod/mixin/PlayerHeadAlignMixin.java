//#if MC >= 1.21.9
package com.arcticlauncher.mod.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Aligns inline {@code PlayerSprite} chat heads (+1 px down) with Arctic's Smooth Font baseline.
 */
@Mixin(targets = "net.minecraft.client.gui.font.PlayerGlyphProvider$Instance")
abstract class PlayerHeadAlignMixin {
	@ModifyReturnValue(method = "y", at = @At("RETURN"))
	private float arctic$alignHeadY(float y) {
		//#if MC >= 26.1
		boolean smooth = com.arcticlauncher.mod.ArcticPacks.smoothFontOn();
		//#else
		boolean smooth = com.arcticlauncher.mod.SmoothFont.on();
		//#endif
		return smooth ? y + 1.0f : y;
	}
}
//#endif
