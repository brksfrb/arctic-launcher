package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.hud.Crosshair.Aim;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.GfxImpl;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
//#if MC >= 26.3
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#elif MC >= 1.21.6
import com.mojang.blaze3d.pipeline.RenderPipeline;
//#endif
//#if MC >= 1.21
import net.minecraft.client.DeltaTracker;
//#endif
import net.minecraft.client.gui.GuiGraphicsExtractor;
//#if MC >= 26.2
import net.minecraft.client.gui.Hud;
//#else
import net.minecraft.client.gui.Gui;
//#endif
//#if MC >= 1.20
import net.minecraft.resources.Identifier;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The custom crosshair, drawn instead of Minecraft's in first person. */
//#if MC >= 26.2
@Mixin(Hud.class)
//#else
@Mixin(Gui.class)
//#endif
abstract class HudCrosshairMixin {
	//#if MC >= 26.1
	private static final String CROSSHAIR = "extractCrosshair";
	//#elif MC >= 1.14
	private static final String CROSSHAIR = "renderCrosshair";
	//#else
	private static final String CROSSHAIR = "method_18366";
	//#endif

	@Unique private Aim arctic$aim;

	//#if MC >= 1.14
	// Keep the existing non-dynamic path, including its early cancellation.
	@Inject(method = CROSSHAIR, at = @At("HEAD"), cancellable = true)
	//#if MC >= 1.21
	//#if MC >= 26.4
	private void arctic$crosshair(GuiGraphicsExtractor g, CallbackInfo ci) {
	//#else
	private void arctic$crosshair(GuiGraphicsExtractor g, DeltaTracker delta, CallbackInfo ci) {
	//#endif
	//#elif MC >= 1.20.6
	private void arctic$crosshair(GuiGraphicsExtractor g, float delta, CallbackInfo ci) {
	//#elif MC >= 1.20
	private void arctic$crosshair(GuiGraphicsExtractor g, CallbackInfo ci) {
	//#elif MC >= 1.16
	// Before 1.20: a PoseStack instead of GuiGraphics.
	private void arctic$crosshair(com.mojang.blaze3d.vertex.PoseStack pose, CallbackInfo ci) {
		GfxImpl g = GfxImpl.of(pose);
	//#else
	// Before 1.16: nothing passed in (the global matrix).
	private void arctic$crosshair(CallbackInfo ci) {
		GfxImpl g = GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack());
	//#endif
		if (ArcticClient.config().crosshair.dynamic) return;
		if (Compat.camera() != 0 || Compat.debugScreenShowing()) {
			return;
		}
		//#if MC >= 1.20
		if (ArcticClient.renderCrosshair(new GfxImpl(g))) {
		//#else
		if (ArcticClient.renderCrosshair(g)) {
		//#endif
			ci.cancel();
		}
	}
	//#endif

	// Wrap only the first sprite. Vanilla still decides whether to get here at all
	// (perspective, spectator and debug axes), and draws its cooldown afterwards.
	@WrapWithCondition(method = CROSSHAIR, at = @At(value = "INVOKE", ordinal = 0,
			//#if MC >= 1.20.2
			target = Compat.BLIT_SPRITE))
	//#if MC >= 1.21.6
	private boolean arctic$sprite(GuiGraphicsExtractor g, RenderPipeline pipeline, Identifier id, int x, int y, int w, int h) {
	//#elif MC >= 1.21.2
	private boolean arctic$sprite(GuiGraphicsExtractor g, java.util.function.Function<?, ?> pipeline, Identifier id, int x, int y, int w, int h) {
	//#else
	private boolean arctic$sprite(GuiGraphicsExtractor g, Identifier id, int x, int y, int w, int h) {
	//#endif
	//#elif MC >= 1.20
			target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blit(Lnet/minecraft/resources/Identifier;IIIIII)V"))
	private boolean arctic$sprite(GuiGraphicsExtractor g, Identifier id, int x, int y, int u, int v, int w, int h) {
	//#elif MC >= 1.16
			target = "Lnet/minecraft/client/gui/Gui;blit(Lcom/mojang/blaze3d/vertex/PoseStack;IIIIII)V"))
	//#if MC >= 1.19.4
	private boolean arctic$sprite(com.mojang.blaze3d.vertex.PoseStack pose, int x, int y, int u, int v, int w, int h) {
	//#else
	private boolean arctic$sprite(Gui gui, com.mojang.blaze3d.vertex.PoseStack pose, int x, int y, int u, int v, int w, int h) {
	//#endif
	//#elif MC >= 1.14
			target = "Lnet/minecraft/client/gui/Gui;blit(IIIIII)V"))
	private boolean arctic$sprite(Gui gui, int x, int y, int u, int v, int w, int h) {
	//#else
			target = "Lnet/minecraft/client/gui/Gui;drawTexture(FFIIII)V"))
	private boolean arctic$sprite(Gui gui, float x, float y, int u, int v, int w, int h) {
	//#endif
		arctic$aim = ArcticClient.dynamicCrosshair();
		return arctic$aim == null || !arctic$aim.replacesVanilla(ArcticClient.config().crosshair);
	}

	// The first 16 is the vertical offset (center - 7 + 16), before the sprite dimensions.
	@ModifyConstant(method = CROSSHAIR, constant = @Constant(intValue = 16, ordinal = 0))
	private int arctic$cooldown(int offset) {
		return arctic$aim == null ? offset : offset + arctic$aim.cooldownShift(ArcticClient.config().crosshair);
	}

	// Wait until vanilla has finished with the inverted blend and icons texture.
	@Inject(method = CROSSHAIR, at = @At("TAIL"))
	//#if MC >= 26.4
	private void arctic$dynamic(GuiGraphicsExtractor g, CallbackInfo ci) {
	//#elif MC >= 1.21
	private void arctic$dynamic(GuiGraphicsExtractor g, DeltaTracker delta, CallbackInfo ci) {
	//#elif MC >= 1.20.6
	private void arctic$dynamic(GuiGraphicsExtractor g, float delta, CallbackInfo ci) {
	//#elif MC >= 1.20
	private void arctic$dynamic(GuiGraphicsExtractor g, CallbackInfo ci) {
	//#elif MC >= 1.16
	private void arctic$dynamic(com.mojang.blaze3d.vertex.PoseStack pose, CallbackInfo ci) {
	//#else
	private void arctic$dynamic(CallbackInfo ci) {
	//#endif
		Aim aim = arctic$aim;
		arctic$aim = null;
		if (aim == null || aim == Aim.HIDDEN) return;
		//#if MC >= 1.20.6 && MC < 1.21.2
		// These versions explicitly turn blending off at the end of the pass.
		// A transparent picture still needs ordinary alpha blending.
		com.mojang.blaze3d.systems.RenderSystem.enableBlend();
		try {
			aim.render(new GfxImpl(g));
		} finally {
			com.mojang.blaze3d.systems.RenderSystem.disableBlend();
		}
		//#elif MC >= 1.21.2
		aim.render(new GfxImpl(g));
		//#else
		//#if MC < 1.16
		com.mojang.blaze3d.vertex.PoseStack pose = new com.mojang.blaze3d.vertex.PoseStack();
		//#endif
		try {
			//#if MC >= 1.20
			aim.render(new GfxImpl(g));
			//#else
			aim.render(GfxImpl.of(pose));
			//#endif
		} finally {
			// Both immediate fills and GuiGraphics' translucent batch flush disable blending.
			// Through 1.20.4 the rest of the HUD expects it on.
			//#if MC >= 1.15
			com.mojang.blaze3d.systems.RenderSystem.enableBlend();
			com.mojang.blaze3d.systems.RenderSystem.defaultBlendFunc();
			//#if MC < 1.17
			com.mojang.blaze3d.systems.RenderSystem.color4f(1, 1, 1, 1);
			//#endif
			//#else
			com.mojang.blaze3d.platform.GlStateManager.enableBlend();
			com.mojang.blaze3d.platform.GlStateManager.color4f(1, 1, 1, 1);
			//#endif
		}
		//#endif
	}
}
