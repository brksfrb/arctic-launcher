package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.ChatTranslate;
import com.arcticlauncher.mod.ChatTranslateInput;
import com.arcticlauncher.mod.GfxImpl;
//#if MC >= 1.20
import net.minecraft.client.gui.GuiGraphicsExtractor;
//#endif
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The translate button at the end of the chat message under the mouse (clicks: MouseHandlerMixin). */
@Mixin(ChatScreen.class)
abstract class ChatTranslateScreenMixin {
	@Inject(method = "extractRenderState", at = @At("TAIL"))
	//#if MC >= 1.20
	//#if MC >= 26.4
	private void arctic$translate(GuiGraphicsExtractor g, CallbackInfo ci) {
		int mouseX = g.mouseX(), mouseY = g.mouseY();
	//#else
	private void arctic$translate(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta, CallbackInfo ci) {
	//#endif
		ChatTranslateInput.render(new GfxImpl(g), mouseX, mouseY, ((Screen) (Object) this).width);
	}
	//#elif MC >= 1.16
	private void arctic$translate(com.mojang.blaze3d.vertex.PoseStack pose, int mouseX, int mouseY, float delta, CallbackInfo ci) {
		ChatTranslateInput.render(GfxImpl.of(pose), mouseX, mouseY, ((Screen) (Object) this).width);
	}
	//#else
	private void arctic$translate(int mouseX, int mouseY, float delta, CallbackInfo ci) {
		ChatTranslateInput.render(GfxImpl.of(new com.mojang.blaze3d.vertex.PoseStack()), mouseX, mouseY, ((Screen) (Object) this).width);
	}
	//#endif

	@Inject(method = "removed", at = @At("HEAD"))
	private void arctic$closed(CallbackInfo ci) {
		ChatTranslate.closed();
	}
}
