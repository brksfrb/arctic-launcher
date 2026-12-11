package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.WindowsCapsLock;
import com.arcticlauncher.legacy.LegacyCapsLock;
import com.arcticlauncher.legacy.LegacyKeys;
import net.minecraft.client.gui.screen.Screen;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Screen.class)
abstract class CapsLockScreenMixin {
	@Redirect(method = "handleInput", at = @At(value = "INVOKE", target = "Lorg/lwjgl/input/Keyboard;next()Z"))
	private boolean arctic$nextKeyEvent() {
		return LegacyCapsLock.nextKeyEvent();
	}

	@Inject(method = "handleKeyboard", at = @At("HEAD"), cancellable = true)
	private void arctic$capsLock(CallbackInfo ci) {
		if (Keyboard.getEventKey() != Keyboard.KEY_CAPITAL || !Keyboard.getEventKeyState()) {
			return;
		}
		Context context = LegacyCapsLock.context((Screen) (Object) this);
		if (!Display.isActive() || context == Context.TEXT) {
			ci.cancel();
		} else if (context == Context.REBIND) {
			// Vanilla calls its global key handler again after the editor consumes the press.
			LegacyKeys.used(Keyboard.KEY_CAPITAL, Keyboard.getEventNanoseconds());
		}
	}

	@Inject(method = "handleKeyboard", at = @At("RETURN"))
	private void arctic$keyContext(CallbackInfo ci) {
		LegacyCapsLock.refresh();
		if (Keyboard.getEventKey() == Keyboard.KEY_F && Keyboard.getEventKeyState() && !Keyboard.isRepeatEvent()) {
			WindowsCapsLock.searchKeyProcessed();
		}
	}

	@Inject(method = "handleMouse", at = @At("RETURN"))
	private void arctic$inputContext(CallbackInfo ci) {
		LegacyCapsLock.refresh();
	}
}
