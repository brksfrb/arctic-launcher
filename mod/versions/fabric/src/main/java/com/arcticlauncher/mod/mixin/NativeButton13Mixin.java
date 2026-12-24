//#if MC < 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.NativeMenuButton;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.mod.ArcticButton;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.GfxImpl;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Button.class)
abstract class NativeButton13Mixin {
	@Unique private NativeMenuButton arctic$chrome;
	@Unique private String arctic$label;
	@Unique private String arctic$key;

	@Inject(method = "method_891", at = @At("HEAD"), cancellable = true)
	private void arctic$native(int mx, int my, float delta, CallbackInfo ci) {
		Object screen = Compat.screen();
		Button button = (Button) (Object) this;
		if (!button.visible) return;
		if (ArcticClient.style() != Style.ARCTIC || screen == null
				|| screen.getClass() != TitleScreen.class && screen.getClass() != PauseScreen.class) {
			arctic$resized(button, mx, my, ci);
			return;
		}
		String text = Compat.rawLabel(button);
		if (!text.equals(arctic$label)) {
			arctic$label = text;
			arctic$key = Compat.labelKey(button, NativeMenuButton.LABELS);
		}
		if (!ArcticButton.owns(button) && !NativeMenuButton.LABELS.contains(arctic$key)) {
			arctic$resized(button, mx, my, ci);
			return;
		}
		if (arctic$chrome == null) arctic$chrome = new NativeMenuButton();
		int w = Compat.widgetWidth(button), h = Compat.widgetHeight(button);
		boolean hovered = mx >= button.x && my >= button.y && mx < button.x + w && my < button.y + h;
		arctic$chrome.draw(GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack()), button.x, button.y, w, h, text,
				"menu.returnToGame".equals(arctic$key) || "menu.singleplayer".equals(arctic$key), button.active, hovered);
		ci.cancel();
	}

	/** The game's button texture is 20 high: at another height (Menu Editor) it would show the ones below it too. */
	@Unique
	private static void arctic$resized(Button button, int mx, int my, CallbackInfo ci) {
		if (!com.arcticlauncher.mod.MenuTweaks.resized(button)) return;
		int w = Compat.widgetWidth(button), h = Compat.widgetHeight(button);
		boolean hovered = mx >= button.x && my >= button.y && mx < button.x + w && my < button.y + h;
		Style style = ArcticClient.buttonStyle();
		GfxImpl gfx = GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack());
		com.arcticlauncher.client.style.Skin.button(gfx, style, button.x, button.y, w, h, button.active, hovered ? 1f : 0f);
		com.arcticlauncher.client.gfx.Draw.centered(gfx, com.arcticlauncher.client.gfx.Draw.fit(gfx, Compat.rawLabel(button), w - 6),
				button.x + w / 2, button.y + (h - 8) / 2, button.active ? style.text : style.muted, true);
		ci.cancel();
	}
}
//#endif
