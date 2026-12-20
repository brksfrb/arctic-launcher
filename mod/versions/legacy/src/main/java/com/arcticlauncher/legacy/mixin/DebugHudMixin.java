package com.arcticlauncher.legacy.mixin;

//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.DebugStyle;
import java.util.List;
import net.minecraft.client.gui.hud.DebugHud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The Debug Screen mod: the F3 screen's two columns of text, with colored labels and values. */
@Mixin(DebugHud.class)
abstract class DebugHudMixin {
	@Inject(method = "getLeftText", at = @At("RETURN"), cancellable = true, require = 0)
	private void arctic$left(CallbackInfoReturnable<List<String>> cir) {
		cir.setReturnValue(DebugStyle.apply(cir.getReturnValue(), ArcticClient.config()));
	}

	@Inject(method = "getRightText", at = @At("RETURN"), cancellable = true, require = 0)
	private void arctic$right(CallbackInfoReturnable<List<String>> cir) {
		cir.setReturnValue(DebugStyle.apply(cir.getReturnValue(), ArcticClient.config()));
	}
}
//#else
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.gui.hud.InGameHud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The Debug Screen mod on 1.7.10: the HUD draws the F3 lines one by one when F3 is on; while the mod is on they are
 * drawn styled (colors, hidden groups, text size) by DebugScreen17 and the game's own block is skipped.
 */
@Mixin(InGameHud.class)
abstract class DebugHudMixin {
	@ModifyExpressionValue(method = "render(FZII)V", at = @At(value = "FIELD", target = "Lnet/minecraft/client/option/GameOptions;debugEnabled:Z"))
	private boolean arctic$debug(boolean shown) {
		return shown && !com.arcticlauncher.legacy.mc17.DebugScreen17.draw();
	}
}
//#endif
