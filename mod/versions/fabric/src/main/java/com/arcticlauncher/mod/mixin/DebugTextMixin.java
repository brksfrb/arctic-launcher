//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.DebugStyle;
import java.util.List;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
//#if MC < 1.21.9
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//#elif MC >= 26.4
import com.arcticlauncher.mod.DebugGroupStyle;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.debug.DebugColumn;
import net.minecraft.client.gui.components.debug.DebugGroupContents;
//#else
import org.spongepowered.asm.mixin.injection.ModifyVariable;
//#endif

/** The Debug Screen mod: the F3 screen's two columns of text, with colored labels and values. */
@Mixin(DebugScreenOverlay.class)
abstract class DebugTextMixin {
	//#if MC < 1.21.9
	@Inject(method = "getGameInformation", at = @At("RETURN"), cancellable = true, require = 0)
	private void arctic$left(CallbackInfoReturnable<List<String>> cir) {
		cir.setReturnValue(DebugStyle.apply(cir.getReturnValue(), ArcticClient.config()));
	}

	@Inject(method = "getSystemInformation", at = @At("RETURN"), cancellable = true, require = 0)
	private void arctic$right(CallbackInfoReturnable<List<String>> cir) {
		cir.setReturnValue(DebugStyle.apply(cir.getReturnValue(), ArcticClient.config()));
	}
	//#elif MC >= 26.4
	@WrapOperation(method = "extractRenderState", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/components/debug/DebugColumn;add(Lnet/minecraft/client/gui/components/debug/DebugGroupContents;Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/gui/Font;I)V"))
	private void arctic$group(DebugColumn column, DebugGroupContents group, GuiGraphicsExtractor graphics,
			Font font, int width, Operation<Void> original) {
		var styled = DebugGroupStyle.apply(group, ArcticClient.config());
		if (styled != null) original.call(column, styled, graphics, font, width);
	}
	//#else
	/** 1.21.9 and newer build the lines from entries; the two columns meet in one draw call. */
	@ModifyVariable(method = "extractLines", at = @At("HEAD"), argsOnly = true, require = 0)
	private List<String> arctic$lines(List<String> lines) {
		return DebugStyle.apply(lines, ArcticClient.config());
	}
	//#endif
}
//#endif
