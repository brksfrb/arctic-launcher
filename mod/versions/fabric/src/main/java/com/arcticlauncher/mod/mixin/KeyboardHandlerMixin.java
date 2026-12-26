package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
//#if MC >= 26.2
import com.arcticlauncher.client.CapsLock;
//#endif
import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.WindowsCapsLock;
import com.arcticlauncher.mod.CapsLockInput;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.Input;
import com.arcticlauncher.mod.MenuKeyScreens;
import com.arcticlauncher.mod.compat.KeyCodes;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//#if MC >= 26.2
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
//#else
import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.injection.Slice;
//#endif
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.KeyboardHandler;
//#if MC >= 1.21.9
import net.minecraft.client.input.KeyEvent;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Arctic's keys: while playing, and Right Shift (the Arctic menu) over
 * Minecraft's own navigation screens ({@link MenuKeyScreens}) too, unless you're typing.
 * Arctic's pages get their keys through {@link com.arcticlauncher.mod.PageScreen}.
 */
@Mixin(KeyboardHandler.class)
abstract class KeyboardHandlerMixin {
	//#if MC >= 1.21.9
	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void arctic$key(long window, int action, KeyEvent event, CallbackInfo ci) {
		//#if MC >= 26.3
		boolean ctrl = (event.modifiers() & org.lwjgl.sdl.SDLKeycode.SDL_KMOD_CTRL) != 0;
		//#else
		boolean ctrl = (event.modifiers() & org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL) != 0;
		//#endif
		if (handleKey(event.key(), action, ctrl)) {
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
		if (handleKey(key, action, (modifiers & org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL) != 0)) {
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

	// Keep vanilla's screen dispatch, including cancellable loader events.
	//#if MC >= 26.2
	@WrapOperation(method = "keyPress", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/Minecraft;handleGlobalKeyPress(Lcom/mojang/blaze3d/platform/InputConstants$Key;Z)Z"))
	private boolean arctic$globalShortcut(Minecraft game, InputConstants.Key key, boolean ctrl, Operation<Boolean> original) {
		return !(CapsLock.KEY.equals(key.getName()) && capturing()) && original.call(game, key, ctrl);
	}
	//#else
	//#if MC >= 1.21.9
	private static final String MATCHES = "Lnet/minecraft/client/KeyMapping;matches(Lnet/minecraft/client/input/KeyEvent;)Z";
	//#else
	private static final String MATCHES = "Lnet/minecraft/client/KeyMapping;matches(II)Z";
	//#endif
	@WrapOperation(method = "keyPress", at = {
			@At(value = "INVOKE", target = MATCHES, ordinal = 0, slice = "fullscreen"),
			@At(value = "INVOKE", target = MATCHES, ordinal = 0, slice = "screenshot")},
			slice = {
					@Slice(id = "fullscreen", from = @At(value = "FIELD", target = "Lnet/minecraft/client/Options;keyFullscreen:Lnet/minecraft/client/KeyMapping;")),
					@Slice(id = "screenshot", from = @At(value = "FIELD", target = "Lnet/minecraft/client/Options;keyScreenshot:Lnet/minecraft/client/KeyMapping;"))})
	//#if MC >= 1.21.9
	private boolean arctic$globalShortcut(KeyMapping binding, KeyEvent event, Operation<Boolean> original) {
		return !(event.key() == KeyCodes.CAPS_LOCK && capturing()) && original.call(binding, event);
	}
	//#else
	private boolean arctic$globalShortcut(KeyMapping binding, int key, int scancode, Operation<Boolean> original) {
		return !(key == KeyCodes.CAPS_LOCK && capturing()) && original.call(binding, key, scancode);
	}
	//#endif
	//#endif

	@Inject(method = {"keyPress", "charTyped"}, at = @At("RETURN"))
	private void arctic$inputContext(CallbackInfo ci) {
		CapsLockInput.refresh();
	}

	private static boolean capturing() {
		return CapsLockInput.context(Compat.screen()) == Context.REBIND;
	}

	private static boolean handleKey(int key, int action, boolean ctrl) {
		if (key == KeyCodes.CAPS_LOCK && action != KeyCodes.RELEASE) {
			Context context = CapsLockInput.inputContext(Compat.screen());
			if (action == KeyCodes.PRESS) {
				WindowsCapsLock.pressProcessed(context);
			}
			if (!CapsLockInput.focused()) {
				return true;
			}
			if (context != Context.SHORTCUTS) {
				// Text entry uses the OS toggle. A capture press takes the normal screen path.
				return context == Context.TEXT || action != KeyCodes.PRESS;
			}
		}
		boolean used = container(key, action, ctrl) || handled(key, action);
		boolean searchKey = key == KeyCodes.F && action == KeyCodes.PRESS;
		if (used || searchKey) {
			CapsLockInput.refresh();
		}
		if (searchKey) {
			WindowsCapsLock.searchKeyProcessed();
		}
		return used;
	}

	/** Inventory Search's keys in a chest or inventory screen. */
	private static boolean container(int key, int action, boolean ctrl) {
		if (!CapsLockInput.containerShortcuts(Compat.screen())) {
			return false;
		}
		boolean used = ArcticClient.containerKey(Input.key(key), action, ctrl);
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
		int coreKey = Input.key(key);
		if (screen == null) {
			return ArcticClient.keyPressed(coreKey);
		}
		if (coreKey == com.arcticlauncher.client.Keys.SEARCH) {
			if (screen instanceof com.arcticlauncher.mod.PageScreen
					&& ((com.arcticlauncher.mod.PageScreen) screen).page() instanceof com.arcticlauncher.client.menu.CommandPalette) {
				Compat.setScreen(null);
				return true;
			}
			if (CapsLockInput.context(screen) == Context.SHORTCUTS) {
				return ArcticClient.screenKeyPressed(coreKey);
			}
		}
		// Only Minecraft's own navigation screens for bare menu keys; any other screen may be taking text.
		return MenuKeyScreens.navigation(screen.getClass())
				&& MenuKeyScreens.takesKeys(screen.getClass(), CapsLockInput.context(screen) == Context.TEXT)
				&& ArcticClient.screenKeyPressed(coreKey);
	}
}
