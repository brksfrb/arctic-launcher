//#if MC < 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.NativeMenuButton;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.GfxImpl;
import net.minecraft.client.gui.widget.LanguageButton;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 1.13's title language button: hollow like the other Arctic buttons, with a light globe. */
@Mixin(LanguageButton.class)
abstract class LanguageButton13Mixin {
	@Unique private NativeMenuButton arctic$chrome;

	@Inject(method = "method_891", at = @At("HEAD"), cancellable = true)
	private void arctic$icon(int mx, int my, float delta, CallbackInfo ci) {
		Object screen = Compat.screen();
		if (ArcticClient.style() != Style.ARCTIC || screen == null || screen.getClass() != TitleScreen.class) return;
		LanguageButton button = (LanguageButton) (Object) this;
		if (!button.visible) return;
		if (arctic$chrome == null) arctic$chrome = new NativeMenuButton();
		int w = Compat.widgetWidth(button), h = Compat.widgetHeight(button);
		boolean hovered = mx >= button.x && my >= button.y && mx < button.x + w && my < button.y + h;
		arctic$chrome.drawIcon(GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack()), button.x, button.y, w, h,
				NativeMenuButton.Glyph.GLOBE, button.active, hovered);
		ci.cancel();
	}
}
//#endif
