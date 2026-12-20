package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.legacy.LegacyHooks;
import net.minecraft.client.gui.widget.SliderWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The other sliders (the world customisation pages) get the Arctic style's handle too (as {@link OptionSliderWidgetMixin}). */
@Mixin(net.minecraft.client.gui.widget.SliderWidget.class)
abstract class SliderWidgetMixin {
	private static final int HANDLE_W = 8;

	@Redirect(method = "mouseDragged", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/widget/SliderWidget;drawTexture(IIIIII)V", ordinal = 0))
	private void arctic$handle(SliderWidget self, int x0, int y0, int u, int v, int w, int h) {
		if (!ArcticClient.restyles()) {
			self.drawTexture(x0, y0, u, v, w, h);
			return;
		}
		Skin.sliderHandle(LegacyHooks.gfx(), ArcticClient.style(), x0, y0, HANDLE_W, h, self.isHovered());
	}

	@Redirect(method = "mouseDragged", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/widget/SliderWidget;drawTexture(IIIIII)V", ordinal = 1))
	private void arctic$handleRight(SliderWidget self, int x0, int y0, int u, int v, int w, int h) {
		if (!ArcticClient.restyles()) {
			self.drawTexture(x0, y0, u, v, w, h);
		}
	}
}
//#endif
