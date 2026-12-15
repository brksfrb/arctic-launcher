package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.NativeMenuButton;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.legacy.LegacyHooks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.LanguageButton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The title screen's language button: hollow like the other Arctic buttons, with a light globe. */
@Mixin(LanguageButton.class)
abstract class LanguageButtonMixin extends ButtonWidget {
	// The position, size and state are ButtonWidget's: read as inherited fields. (Shadowing them fails when the
	// mixin is applied, because they aren't declared in LanguageButton itself, and the game crashed at the title screen.)
	private LanguageButtonMixin() {
		super(0, 0, 0, "");
	}

	//#if MC >= 1.12
	private static final String RENDER = "method_891";
	//#else
	private static final String RENDER = "render";
	//#endif

	@Unique private NativeMenuButton arctic$chrome;

	@Inject(method = RENDER, at = @At("HEAD"), cancellable = true)
	//#if MC >= 1.12
	private void arctic$icon(MinecraftClient mc, int mx, int my, float delta, CallbackInfo ci) {
	//#else
	private void arctic$icon(MinecraftClient mc, int mx, int my, CallbackInfo ci) {
	//#endif
		if (ArcticClient.style() != Style.ARCTIC || mc.currentScreen == null
				|| mc.currentScreen.getClass() != TitleScreen.class || !visible) return;
		if (arctic$chrome == null) arctic$chrome = new NativeMenuButton();
		boolean over = mx >= x && my >= y && mx < x + width && my < y + height;
		arctic$chrome.drawIcon(LegacyHooks.menuGfx(), x, y, width, height, NativeMenuButton.Glyph.GLOBE, active, over);
		ci.cancel();
	}
}
