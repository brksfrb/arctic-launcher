//#if MC >= 1.14 && MC < 1.20.2
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.NativeMenuButton;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.GfxImpl;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ImageButton;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The title screen's language and accessibility buttons: hollow like the other Arctic buttons, with a light icon. */
@Mixin(ImageButton.class)
abstract class ImageButtonMixin {
	@Unique private static final java.util.List<String> KEYS = java.util.Arrays.asList(
			"narrator.button.language", "narrator.button.accessibility");
	@Unique private NativeMenuButton arctic$chrome;
	@Unique private Object arctic$label;
	@Unique private String arctic$key;

	//#if MC >= 1.19.4
	@Inject(method = "extractWidgetRenderState", at = @At("HEAD"), cancellable = true)
	//#else
	@Inject(method = "renderButton", at = @At("HEAD"), cancellable = true)
	//#endif
	//#if MC >= 1.20
	private void arctic$icon(GuiGraphicsExtractor graphics, int mx, int my, float delta, CallbackInfo ci) {
	//#elif MC >= 1.16
	private void arctic$icon(com.mojang.blaze3d.vertex.PoseStack pose, int mx, int my, float delta, CallbackInfo ci) {
	//#else
	private void arctic$icon(int mx, int my, float delta, CallbackInfo ci) {
	//#endif
		Object screen = Compat.screen();
		if (ArcticClient.style() != Style.ARCTIC || screen == null || screen.getClass() != TitleScreen.class) return;
		AbstractWidget button = (AbstractWidget) (Object) this;
		if (!button.visible) return;
		Object label = Compat.label(button);
		if (arctic$key == null || label != arctic$label) {
			arctic$label = label;
			arctic$key = Compat.labelKey(button, KEYS);
		}
		if (!KEYS.contains(arctic$key)) return;
		if (arctic$chrome == null) arctic$chrome = new NativeMenuButton();
		//#if MC >= 1.20
		GfxImpl gfx = new GfxImpl(graphics);
		//#elif MC >= 1.16
		GfxImpl gfx = GfxImpl.of(pose);
		//#else
		GfxImpl gfx = GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack());
		//#endif
		arctic$chrome.drawIcon(gfx, Compat.widgetX(button), Compat.widgetY(button), Compat.widgetWidth(button),
				Compat.widgetHeight(button), "narrator.button.language".equals(arctic$key)
						? NativeMenuButton.Glyph.GLOBE : NativeMenuButton.Glyph.PERSON,
				Compat.widgetActive(button), Compat.widgetHovered(button));
		ci.cancel();
	}
}
//#endif
