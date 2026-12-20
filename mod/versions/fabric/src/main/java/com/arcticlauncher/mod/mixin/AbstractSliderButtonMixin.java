//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.mod.GfxImpl;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//#if MC >= 26.3
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#elif MC >= 1.21.6
import com.mojang.blaze3d.pipeline.RenderPipeline;
//#elif MC >= 1.21.2
import java.util.function.Function;
import net.minecraft.client.renderer.RenderType;
//#endif
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Vanilla sliders: Arctic track and handle. */
@Mixin(AbstractSliderButton.class)
abstract class AbstractSliderButtonMixin {
	//#if MC >= 1.21.2
		@WrapOperation(method = "extractWidgetRenderState", at = @At(value = "INVOKE", target = Compat.BLIT_SPRITE_TINTED, ordinal = 0))
	//#if MC >= 1.21.6
	private void arctic$track(GuiGraphicsExtractor g, RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, int color, Operation<Void> original) {
	//#else
	private void arctic$track(GuiGraphicsExtractor g, Function<Identifier, RenderType> pipeline, Identifier sprite, int x, int y, int w, int h, int color, Operation<Void> original) {
	//#endif
		if (!ArcticClient.restyles()) {
			original.call(g, pipeline, sprite, x, y, w, h, color);
			return;
		}
		Skin.sliderTrack(new GfxImpl(g), ArcticClient.style(), x, y, w, h, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}

	@WrapOperation(method = "extractWidgetRenderState", at = @At(value = "INVOKE", target = Compat.BLIT_SPRITE_TINTED, ordinal = 1))
	//#if MC >= 1.21.6
	private void arctic$handle(GuiGraphicsExtractor g, RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, int color, Operation<Void> original) {
	//#else
	private void arctic$handle(GuiGraphicsExtractor g, Function<Identifier, RenderType> pipeline, Identifier sprite, int x, int y, int w, int h, int color, Operation<Void> original) {
	//#endif
		if (!ArcticClient.restyles()) {
			original.call(g, pipeline, sprite, x, y, w, h, color);
			return;
		}
		Skin.sliderHandle(new GfxImpl(g), ArcticClient.style(), x, y, w, h, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}
	//#elif MC >= 1.20.2
	// 1.20.2 - 1.21.1: the track/handle sprites have no atlas lookup or tint at all.
	@WrapOperation(method = "extractWidgetRenderState", at = @At(value = "INVOKE", target = Compat.BLIT_SPRITE, ordinal = 0))
	private void arctic$track(GuiGraphicsExtractor g, Identifier sprite, int x, int y, int w, int h, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(g, sprite, x, y, w, h);
			return;
		}
		Skin.sliderTrack(new GfxImpl(g), ArcticClient.style(), x, y, w, h, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}

	@WrapOperation(method = "extractWidgetRenderState", at = @At(value = "INVOKE", target = Compat.BLIT_SPRITE, ordinal = 1))
	private void arctic$handle(GuiGraphicsExtractor g, Identifier sprite, int x, int y, int w, int h, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(g, sprite, x, y, w, h);
			return;
		}
		Skin.sliderHandle(new GfxImpl(g), ArcticClient.style(), x, y, w, h, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}
	//#elif MC >= 1.20
	// Before 1.20.2 there's no sprite atlas: renderWidget draws two nine-sliced blits.
	@WrapOperation(
			method = "extractWidgetRenderState",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitNineSliced(Lnet/minecraft/resources/Identifier;IIIIIIIIII)V",
					ordinal = 0))
	private void arctic$track(GuiGraphicsExtractor g, Identifier sprite, int x, int y, int width, int height,
			int leftBorder, int topBorder, int textureWidth, int textureHeight, int u, int v, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(g, sprite, x, y, width, height, leftBorder, topBorder, textureWidth, textureHeight, u, v);
			return;
		}
		Skin.sliderTrack(new GfxImpl(g), ArcticClient.style(), x, y, width, height, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}

	@WrapOperation(
			method = "extractWidgetRenderState",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitNineSliced(Lnet/minecraft/resources/Identifier;IIIIIIIIII)V",
					ordinal = 1))
	private void arctic$handle(GuiGraphicsExtractor g, Identifier sprite, int x, int y, int width, int height,
			int leftBorder, int topBorder, int textureWidth, int textureHeight, int u, int v, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(g, sprite, x, y, width, height, leftBorder, topBorder, textureWidth, textureHeight, u, v);
			return;
		}
		Skin.sliderHandle(new GfxImpl(g), ArcticClient.style(), x, y, width, height, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}
	//#elif MC >= 1.19.4
	// 1.19.4: two static nine-sliced blits (pose, x, y, width, height, then six texture numbers).
	@WrapOperation(
			method = "extractWidgetRenderState",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/components/AbstractSliderButton;blitNineSliced(Lcom/mojang/blaze3d/vertex/PoseStack;IIIIIIIIII)V",
					ordinal = 0))
	private void arctic$track(com.mojang.blaze3d.vertex.PoseStack pose, int x, int y, int width, int height,
			int a, int b, int c, int d, int e, int f, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(pose, x, y, width, height, a, b, c, d, e, f);
			return;
		}
		Skin.sliderTrack(GfxImpl.of(pose), ArcticClient.style(), x, y, width, height, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}

	@WrapOperation(
			method = "extractWidgetRenderState",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/components/AbstractSliderButton;blitNineSliced(Lcom/mojang/blaze3d/vertex/PoseStack;IIIIIIIIII)V",
					ordinal = 1))
	private void arctic$handle(com.mojang.blaze3d.vertex.PoseStack pose, int x, int y, int width, int height,
			int a, int b, int c, int d, int e, int f, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(pose, x, y, width, height, a, b, c, d, e, f);
			return;
		}
		Skin.sliderHandle(GfxImpl.of(pose), ArcticClient.style(), x, y, width, height, ((AbstractWidget) (Object) this).isHoveredOrFocused());
	}
	//#else
	// 1.15 - 1.19.3: renderBg draws the handle as two blits (left half, right half) of widgets.png; the
	// track is AbstractWidget.renderButton's (see AbstractButtonMixin). The first draws the whole handle.
	//#if MC >= 1.16
	@WrapOperation(
			method = "renderBg",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/components/AbstractSliderButton;blit(Lcom/mojang/blaze3d/vertex/PoseStack;IIIIII)V",
					ordinal = 0))
	private void arctic$handle(AbstractSliderButton self, com.mojang.blaze3d.vertex.PoseStack pose, int x, int y, int u, int v, int w, int h, Operation<Void> original) {
		if (ArcticClient.restyles()) {
			Skin.sliderHandle(GfxImpl.of(pose), ArcticClient.style(), x, y, w * 2, h, Compat.widgetHovered(self));
		} else {
			original.call(self, pose, x, y, u, v, w, h);
		}
	}

	@WrapOperation(
			method = "renderBg",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/components/AbstractSliderButton;blit(Lcom/mojang/blaze3d/vertex/PoseStack;IIIIII)V",
					ordinal = 1))
	private void arctic$handleRight(AbstractSliderButton self, com.mojang.blaze3d.vertex.PoseStack pose, int x, int y, int u, int v, int w, int h, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(self, pose, x, y, u, v, w, h);
		}
	}
	//#else
	// 1.15 has no PoseStack to pass around: the GUI draws with the global matrix.
	@WrapOperation(
			method = "renderBg",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/components/AbstractSliderButton;blit(IIIIII)V",
					ordinal = 0))
	private void arctic$handle(AbstractSliderButton self, int x, int y, int u, int v, int w, int h, Operation<Void> original) {
		if (ArcticClient.restyles()) {
			Skin.sliderHandle(GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack()), ArcticClient.style(), x, y, w * 2, h, Compat.widgetHovered(self));
		} else {
			original.call(self, x, y, u, v, w, h);
		}
	}

	@WrapOperation(
			method = "renderBg",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/components/AbstractSliderButton;blit(IIIIII)V",
					ordinal = 1))
	private void arctic$handleRight(AbstractSliderButton self, int x, int y, int u, int v, int w, int h, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(self, x, y, u, v, w, h);
		}
	}
	//#endif
	//#endif
}
//#endif
