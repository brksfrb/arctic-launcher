package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.PaletteKey;
import com.arcticlauncher.legacy.LegacyKeys;
import com.arcticlauncher.legacy.LegacyScreenKinds;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import org.lwjgl.input.Keyboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Minecraft's own screens inherit their keyboard dispatch from Screen: the title screen takes the
 * Arctic menu key and Ctrl+K; every other screen takes Ctrl+K unless you are typing (Arctic's own
 * pages get theirs through LegacyPageScreen).
 */
@Mixin(Screen.class)
abstract class TitleKeyMixin {
	@Inject(method = "handleKeyboard", at = @At("HEAD"), cancellable = true)
	private void arctic$screenKey(CallbackInfo ci) {
		if (!Keyboard.getEventKeyState() || Keyboard.isRepeatEvent()) {
			return;
		}
		Screen screen = (Screen) (Object) this;
		boolean used;
		int key = LegacyKeys.core(Keyboard.getEventKey());
		if (screen instanceof TitleScreen) {
			used = ArcticClient.titleKeyPressed(key);
		} else {
			PaletteKey.Over over = LegacyScreenKinds.over(screen);
			used = over != null && ArcticClient.paletteKey(key, over);
		}
		if (used) {
			LegacyKeys.used(Keyboard.getEventKey(), Keyboard.getEventNanoseconds());
			ci.cancel();
		}
	}
}
