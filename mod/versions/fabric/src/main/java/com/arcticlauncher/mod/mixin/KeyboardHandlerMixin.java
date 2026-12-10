package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.mod.Input;
import com.arcticlauncher.mod.PageScreen;
import net.minecraft.client.gui.components.EditBox;
//#if MC >= 1.19.3
import net.minecraft.client.gui.components.MultiLineEditBox;
//#endif
//#if MC >= 1.14
import net.minecraft.client.gui.components.events.ContainerEventHandler;
//#endif
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
//#if MC >= 1.19.3
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
//#else
import net.minecraft.client.gui.screens.inventory.SignEditScreen;
//#endif
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
//#if MC >= 1.21
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
//#else
import net.minecraft.client.gui.screens.controls.KeyBindsScreen;
//#endif
import com.mojang.blaze3d.platform.InputConstants;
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
 * Minecraft's own screens too, unless you're typing or in an inventory.
 * Arctic's pages get their keys through {@link com.arcticlauncher.mod.PageScreen}.
 */
@Mixin(KeyboardHandler.class)
abstract class KeyboardHandlerMixin {
	//#if MC >= 1.21.9
	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void arctic$key(long window, int action, KeyEvent event, CallbackInfo ci) {
		if (container(event.key(), action) || handled(event.key(), action)) {
			ci.cancel();
		}
	}

	/** Typing into Inventory Search. */
	@Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
	private void arctic$char(long window, net.minecraft.client.input.CharacterEvent event, CallbackInfo ci) {
		if (Compat.screen() instanceof AbstractContainerScreen && ArcticClient.containerChar(event.codepoint())) {
			ci.cancel();
		}
	}
	//#else
	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void arctic$key(long window, int key, int scancode, int action, int modifiers, CallbackInfo ci) {
		if (container(key, action) || handled(key, action)) {
			ci.cancel();
		}
	}

	/** Typing into Inventory Search. */
	@Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
	private void arctic$char(long window, int codePoint, int modifiers, CallbackInfo ci) {
		if (Compat.screen() instanceof AbstractContainerScreen && ArcticClient.containerChar(codePoint)) {
			ci.cancel();
		}
	}
	//#endif

	/** Inventory Search's keys in a chest or inventory screen. */
	private static boolean container(int key, int action) {
		if (!(Compat.screen() instanceof AbstractContainerScreen)) {
			return false;
		}
		boolean used = ArcticClient.containerKey(Input.key(key), action);
		if (!used && action == com.arcticlauncher.mod.compat.KeyCodes.PRESS) {
			// Client Sort's key.
			ArcticClient.containerSort();
		}
		return used;
	}

	private static boolean handled(int key, int action) {
		if (action != com.arcticlauncher.mod.compat.KeyCodes.PRESS) {
			return false;
		}
		Screen screen = Compat.screen();
		if (screen == null) {
			return ArcticClient.keyPressed(Input.key(key));
		}
		if (screen instanceof PageScreen || typing(screen)) {
			return false;
		}
		return ArcticClient.screenKeyPressed(Input.key(key));
	}

	/**
	 * Screens where Arctic's hotkeys (the menu key, Ctrl+K) are typing, not shortcuts: chat, signs,
	 * books, key pickers, inventories (their search and rename boxes), and any screen whose focus,
	 * however deeply nested, is a text box (server address, world name, command/structure blocks).
	 */
	private static boolean typing(Screen screen) {
		if (screen instanceof ChatScreen || screen instanceof BookEditScreen || screen instanceof KeyBindsScreen
				|| screen instanceof AbstractContainerScreen
				//#if MC >= 1.19.3
				|| screen instanceof AbstractSignEditScreen
				//#else
				|| screen instanceof SignEditScreen
				//#endif
		) {
			return true;
		}
		return textBox(screen.getFocused());
	}

	/** The focused element is a text box, or a container whose own focus is (checked down the chain). */
	private static boolean textBox(GuiEventListener focused) {
		//#if MC >= 1.14
		for (int depth = 0; focused != null && depth < 16; depth++) {
			if (isTextBox(focused)) {
				return true;
			}
			if (!(focused instanceof ContainerEventHandler)) {
				return false;
			}
			focused = ((ContainerEventHandler) focused).getFocused();
		}
		return false;
		//#else
		return isTextBox(focused);
		//#endif
	}

	private static boolean isTextBox(GuiEventListener l) {
		//#if MC >= 1.19.3
		return l instanceof EditBox || l instanceof MultiLineEditBox;
		//#else
		return l instanceof EditBox;
		//#endif
	}
}
