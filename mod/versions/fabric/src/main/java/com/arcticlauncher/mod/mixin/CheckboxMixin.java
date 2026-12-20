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
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Vanilla checkboxes: Arctic box and check mark. */
@Mixin(Checkbox.class)
abstract class CheckboxMixin {
	//#if MC >= 1.21.2
	@WrapOperation(
			//#if MC >= 1.21.11
			method = "extractContents",
			//#else
			method = "extractWidgetRenderState",
			//#endif
			at = @At(value = "INVOKE", target = Compat.BLIT_SPRITE_TINTED, ordinal = 0))
	//#if MC >= 1.21.6
	private void arctic$box(GuiGraphicsExtractor g, RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, int color, Operation<Void> original) {
	//#else
	private void arctic$box(GuiGraphicsExtractor g, Function<Identifier, RenderType> pipeline, Identifier sprite, int x, int y, int w, int h, int color, Operation<Void> original) {
	//#endif
		if (!ArcticClient.restyles()) {
			original.call(g, pipeline, sprite, x, y, w, h, color);
			return;
		}
		Checkbox box = (Checkbox) (Object) this;
		Skin.checkbox(new GfxImpl(g), ArcticClient.style(), x, y, Math.min(w, h), box.selected(), box.isHoveredOrFocused());
	}
	//#elif MC >= 1.20.2
	// 1.20.2 - 1.21.1: the checkbox sprite has no atlas lookup or tint at all.
	@WrapOperation(method = "extractWidgetRenderState", at = @At(value = "INVOKE", target = Compat.BLIT_SPRITE, ordinal = 0))
	private void arctic$box(GuiGraphicsExtractor g, Identifier sprite, int x, int y, int w, int h, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(g, sprite, x, y, w, h);
			return;
		}
		Checkbox box = (Checkbox) (Object) this;
		Skin.checkbox(new GfxImpl(g), ArcticClient.style(), x, y, Math.min(w, h), box.selected(), box.isHoveredOrFocused());
	}
	//#elif MC >= 1.20
	// Before 1.20.2 the checkbox has its own texture (no sprite atlas): one plain blit.
	@WrapOperation(
			method = "extractWidgetRenderState",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blit(Lnet/minecraft/resources/Identifier;IIFFIIII)V"))
	private void arctic$box(GuiGraphicsExtractor g, Identifier sprite, int x, int y, float u, float v, int w, int h, int texW, int texH, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(g, sprite, x, y, u, v, w, h, texW, texH);
			return;
		}
		Checkbox box = (Checkbox) (Object) this;
		Skin.checkbox(new GfxImpl(g), ArcticClient.style(), x, y, Math.min(w, h), box.selected(), box.isHoveredOrFocused());
	}
	//#else
	// Before 1.20 the checkbox is one static blit of its own texture (renderButton until 1.19.4 renamed it).
	@WrapOperation(
			//#if MC >= 1.19.4
			method = "extractWidgetRenderState",
			//#else
			method = "renderButton",
			//#endif
			at = @At(value = "INVOKE",
					//#if MC >= 1.16
					target = "Lnet/minecraft/client/gui/components/Checkbox;blit(Lcom/mojang/blaze3d/vertex/PoseStack;IIFFIIII)V"))
					//#else
					target = "Lnet/minecraft/client/gui/components/Checkbox;blit(IIFFIIII)V"))
					//#endif
	//#if MC >= 1.16
	private void arctic$box(com.mojang.blaze3d.vertex.PoseStack pose, int x, int y, float u, float v, int w, int h, int texW, int texH, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(pose, x, y, u, v, w, h, texW, texH);
			return;
		}
		Checkbox box = (Checkbox) (Object) this;
		Skin.checkbox(GfxImpl.of(pose), ArcticClient.style(), x, y, Math.min(w, h), box.selected(), Compat.widgetHovered(box));
	}
	//#else
	private void arctic$box(int x, int y, float u, float v, int w, int h, int texW, int texH, Operation<Void> original) {
		if (!ArcticClient.restyles()) {
			original.call(x, y, u, v, w, h, texW, texH);
			return;
		}
		Checkbox box = (Checkbox) (Object) this;
		Skin.checkbox(GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack()), ArcticClient.style(), x, y, Math.min(w, h), box.selected(), Compat.widgetHovered(box));
	}
	//#endif
	//#endif
}
//#endif
