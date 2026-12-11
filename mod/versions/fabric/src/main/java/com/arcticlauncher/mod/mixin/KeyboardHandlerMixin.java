package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.mod.CapsLockInput;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.Input;
import com.arcticlauncher.mod.PageScreen;
import com.arcticlauncher.mod.compat.KeyCodes;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
//#if MC >= 1.21
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
//#else
import net.minecraft.client.gui.screens.controls.KeyBindsScreen;
//#endif
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
//#if MC >= 1.21.9
import net.minecraft.client.input.KeyEvent;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Arctic's keys: while playing, and Right Shift (the Arctic menu) over
 * Minecraft's own screens too, unless you're typing or in an inventory.
 * Arctic's pages get their keys through {@link com.arcticlauncher.mod.PageScreen}.
 */
@Mixin(KeyboardHandler.class)
abstract class KeyboardHandlerMixin {
	//#if MC >= 1.21.9
	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void arctic$key(long window, int action, KeyEvent event, CallbackInfo ci) {
		Context context = capsLockContext(event.key(), action);
		if (context == Context.REBIND && action == KeyCodes.PRESS) {
			Compat.screen().keyPressed(event);
		}
		if (context != Context.SHORTCUTS || container(event.key(), action) || handled(event.key(), action)) {
			CapsLockInput.refresh();
			ci.cancel();
		}
	}

	/** Typing into Inventory Search. */
	@Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
	private void arctic$char(long window, net.minecraft.client.input.CharacterEvent event, CallbackInfo ci) {
		if (CapsLockInput.containerShortcuts(Compat.screen()) && ArcticClient.containerChar(event.codepoint())) {
			ci.cancel();
		}
	}
	//#else
	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void arctic$key(long window, int key, int scancode, int action, int modifiers, CallbackInfo ci) {
		Context context = capsLockContext(key, action);
		if (context == Context.REBIND && action == KeyCodes.PRESS) {
			Compat.screen().keyPressed(key, scancode, modifiers);
		}
		if (context != Context.SHORTCUTS || container(key, action) || handled(key, action)) {
			CapsLockInput.refresh();
			ci.cancel();
		}
	}

	/** Typing into Inventory Search. */
	@Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
	private void arctic$char(long window, int codePoint, int modifiers, CallbackInfo ci) {
		if (CapsLockInput.containerShortcuts(Compat.screen()) && ArcticClient.containerChar(codePoint)) {
			ci.cancel();
		}
	}
	//#endif

	@Inject(method = {"keyPress", "charTyped"}, at = @At("RETURN"))
	private void arctic$inputContext(CallbackInfo ci) {
		CapsLockInput.refresh();
	}

	/** Caps Lock has no character event. Keep the OS toggle while typing and route capture before global shortcuts. */
	private static Context capsLockContext(int key, int action) {
		if (key != KeyCodes.CAPS_LOCK || action == KeyCodes.RELEASE) {
			return Context.SHORTCUTS;
		}
		return Minecraft.getInstance().isWindowActive() ? CapsLockInput.context(Compat.screen()) : Context.TEXT;
	}

	/** Inventory Search's keys in a chest or inventory screen. */
	private static boolean container(int key, int action) {
		if (!CapsLockInput.containerShortcuts(Compat.screen())) {
			return false;
		}
		boolean used = ArcticClient.containerKey(Input.key(key), action);
		if (!used && action == KeyCodes.PRESS) {
			// Client Sort's key.
			ArcticClient.containerSort();
		}
		return used;
	}

	private static boolean handled(int key, int action) {
		if (action != KeyCodes.PRESS) {
			return false;
		}
		Screen screen = Compat.screen();
		if (screen == null) {
			return ArcticClient.keyPressed(Input.key(key));
		}
		if (screen instanceof PageScreen || screen instanceof AbstractContainerScreen
				|| screen instanceof KeyBindsScreen || CapsLockInput.context(screen) == Context.TEXT) {
			return false;
		}
		return ArcticClient.screenKeyPressed(Input.key(key));
	}
}
