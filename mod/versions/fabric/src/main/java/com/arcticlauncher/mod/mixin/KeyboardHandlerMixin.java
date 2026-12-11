package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.hud.FullscreenMap;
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
import net.minecraft.client.gui.screens.DirectJoinServerScreen;
//#if MC >= 1.21.9
import net.minecraft.client.gui.screens.ManageServerScreen;
//#else
import net.minecraft.client.gui.screens.EditServerScreen;
//#endif
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractCommandBlockEditScreen;
import net.minecraft.client.gui.screens.inventory.StructureBlockEditScreen;
//#if MC >= 1.14
import net.minecraft.client.gui.screens.inventory.JigsawBlockEditScreen;
//#endif
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.EditWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.recipebook.RecipeBookComponent;
//#if MC < 1.21.2
import net.minecraft.client.gui.screens.recipebook.RecipeUpdateListener;
//#endif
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
 * Arctic's pages get their keys through {@link com.arcticlauncher.mod.PageScreen}, which asks the page
 * (so Ctrl+K works there too, unless a text box has the keyboard).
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
		if (containerShortcuts(Compat.screen()) && ArcticClient.containerChar(event.codepoint())) {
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
		if (containerShortcuts(Compat.screen()) && ArcticClient.containerChar(codePoint)) {
			ci.cancel();
		}
	}
	//#endif

	/** Inventory Search's keys in a chest or inventory screen. */
	private static boolean container(int key, int action) {
		if (!containerShortcuts(Compat.screen())) {
			return false;
		}
		boolean used = ArcticClient.containerKey(Input.key(key), action);
		if (!used && action == com.arcticlauncher.mod.compat.KeyCodes.PRESS) {
			// Client Sort's key.
			ArcticClient.containerSort();
		}
		return used;
	}

	/** Some container text boxes track their own focus outside the screen's focus chain. */
	private static boolean containerShortcuts(Screen screen) {
		if (!(screen instanceof AbstractContainerScreen) || textBox(screen.getFocused())) {
			return false;
		}
		if (screen instanceof CreativeSearchAccess && editing(((CreativeSearchAccess) screen).arctic$searchBox())) {
			return false;
		}
		if (screen instanceof AnvilNameAccess && editing(((AnvilNameAccess) screen).arctic$nameBox())) {
			return false;
		}
		//#if MC >= 1.21.2
		RecipeBookComponent<?> book = screen instanceof RecipeBookScreenAccess
				? ((RecipeBookScreenAccess) screen).arctic$recipeBook() : null;
		//#else
		RecipeBookComponent book = screen instanceof RecipeUpdateListener
				? ((RecipeUpdateListener) screen).getRecipeBookComponent() : null;
		//#endif
		return !(book instanceof RecipeBookSearchAccess) || !book.isVisible()
				|| !editing(((RecipeBookSearchAccess) book).arctic$searchBox());
	}

	private static boolean editing(EditBox box) {
		//#if MC >= 1.14
		return box != null && box.isVisible() && box.isFocused();
		//#else
		// In 1.13, keyPressed and charTyped both check method m() (isEditable in our mappings).
		// The mouse focus setter writes the same field p. Field n controls the border.
		return box != null && box.isVisible() && box.isEditable();
		//#endif
	}

	private static boolean handled(int key, int action) {
		Screen screen = Compat.screen();
		if (action == com.arcticlauncher.mod.compat.KeyCodes.REPEAT) {
			return screen instanceof PageScreen
					&& ((PageScreen) screen).page() instanceof FullscreenMap;
		}
		if (action != com.arcticlauncher.mod.compat.KeyCodes.PRESS) {
			return false;
		}
		if (screen == null) {
			return ArcticClient.keyPressed(Input.key(key), key);
		}
		if (screen instanceof PageScreen || typing(screen)) {
			return false;
		}
		if (screen instanceof TitleScreen) {
			return ArcticClient.titleKeyPressed(Input.key(key));
		}
		return ArcticClient.screenKeyPressed(Input.key(key));
	}

	/**
	 * Screens that own text input or key capture, including editors that manage text focus
	 * independently of Screen.getFocused(). Other screens use the nested focus chain.
	 */
	private static boolean typing(Screen screen) {
		if (screen instanceof ChatScreen || screen instanceof BookEditScreen || screen instanceof KeyBindsScreen
				|| screen instanceof AbstractContainerScreen
				|| screen instanceof DirectJoinServerScreen || screen instanceof CreateWorldScreen || screen instanceof EditWorldScreen
				|| screen instanceof SelectWorldScreen
				|| screen instanceof AbstractCommandBlockEditScreen || screen instanceof StructureBlockEditScreen
				//#if MC >= 1.14
				|| screen instanceof JigsawBlockEditScreen
				//#endif
				//#if MC >= 1.21.9
				|| screen instanceof ManageServerScreen
				//#else
				|| screen instanceof EditServerScreen
				//#endif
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
