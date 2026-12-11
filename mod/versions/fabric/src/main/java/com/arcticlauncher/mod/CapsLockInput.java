package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.CapsLock;
import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.WindowsCapsLock;
import com.arcticlauncher.client.feature.InventorySearch;
import com.arcticlauncher.mod.mixin.AnvilNameAccess;
import com.arcticlauncher.mod.mixin.CreativeSearchAccess;
//#if MC >= 1.21.2
import com.arcticlauncher.mod.mixin.RecipeBookScreenAccess;
//#endif
import com.arcticlauncher.mod.mixin.RecipeBookSearchAccess;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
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

/** Game-thread input context for GLFW and SDL. Only the native hook sees the published snapshot. */
public final class CapsLockInput {
	private CapsLockInput() {}

	public static void refresh() {
		if (!WindowsCapsLock.supported() || ArcticClient.config() == null) {
			return;
		}
		Minecraft game = Minecraft.getInstance();
		if (game.options == null || game.getWindow() == null) {
			WindowsCapsLock.update(0, false, Context.SHORTCUTS, null);
			return;
		}
		Context context = capsLockContext(Compat.screen());
		boolean bound = CapsLock.configured(ArcticClient.config()) || vanillaBound(game.options.keyMappings);
		long window = Compat.windowHandle();
		if (window == 0 || !context.needsHook(bound)) {
			WindowsCapsLock.update(0, false, Context.SHORTCUTS, null);
			return;
		}
		try {
			//#if MC >= 26.3
			int properties = org.lwjgl.sdl.SDLVideo.SDL_GetWindowProperties(window);
			long hwnd = org.lwjgl.sdl.SDLProperties.SDL_GetPointerProperty(properties,
					org.lwjgl.sdl.SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0);
			WindowsCapsLock.update(hwnd, bound, context, CapsLockInput::syncSdlCapsLock);
			//#else
			long hwnd = org.lwjgl.glfw.GLFWNativeWin32.glfwGetWin32Window(window);
			WindowsCapsLock.update(hwnd, bound, context, null);
			//#endif
		} catch (RuntimeException | LinkageError unavailable) {
			WindowsCapsLock.shutdown();
		}
	}

	//#if MC >= 26.3
	private static void syncSdlCapsLock(boolean on) {
		int modifiers = org.lwjgl.sdl.SDLKeyboard.SDL_GetModState();
		int caps = org.lwjgl.sdl.SDLKeycode.SDL_KMOD_CAPS;
		org.lwjgl.sdl.SDLKeyboard.SDL_SetModState((short) ((modifiers & ~caps) | (on ? caps : 0)));
	}
	//#endif

	private static boolean vanillaBound(KeyMapping[] bindings) {
		for (KeyMapping binding : bindings) {
			if (CapsLock.KEY.equals(binding.saveString())) {
				return true;
			}
		}
		return false;
	}

	public static Context context(Screen screen) {
		if (screen instanceof KeyBindsScreen && ((KeyBindsScreen) screen).selectedKey != null) {
			return Context.REBIND;
		}
		if (screen instanceof PageScreen) {
			return ((PageScreen) screen).page().capsLockContext();
		}
		return typing(screen) ? Context.TEXT : Context.SHORTCUTS;
	}

	public static boolean blocksShortcut() {
		return !Minecraft.getInstance().isWindowActive() || capsLockContext(Compat.screen()) != Context.SHORTCUTS;
	}

	/** Inventory Search still takes its keys and characters through the container input path. */
	private static Context capsLockContext(Screen screen) {
		return screen instanceof AbstractContainerScreen && InventorySearch.active(ArcticClient.config())
				? Context.TEXT : context(screen);
	}

	/** Some container text boxes track their own focus outside the screen's focus chain. */
	public static boolean containerShortcuts(Screen screen) {
		return screen instanceof AbstractContainerScreen && !containerTyping(screen);
	}

	private static boolean containerTyping(Screen screen) {
		if (textBox(screen.getFocused())) {
			return true;
		}
		if (screen instanceof CreativeSearchAccess && editing(((CreativeSearchAccess) screen).arctic$searchBox())) {
			return true;
		}
		if (screen instanceof AnvilNameAccess && editing(((AnvilNameAccess) screen).arctic$nameBox())) {
			return true;
		}
		//#if MC >= 1.21.2
		RecipeBookComponent<?> book = screen instanceof RecipeBookScreenAccess
				? ((RecipeBookScreenAccess) screen).arctic$recipeBook() : null;
		//#else
		RecipeBookComponent book = screen instanceof RecipeUpdateListener
				? ((RecipeUpdateListener) screen).getRecipeBookComponent() : null;
		//#endif
		return book instanceof RecipeBookSearchAccess && book.isVisible()
				&& editing(((RecipeBookSearchAccess) book).arctic$searchBox());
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

	/**
	 * Screens that own text input, including editors that manage text focus
	 * independently of Screen.getFocused(). Other screens use the nested focus chain.
	 */
	private static boolean typing(Screen screen) {
		if (screen instanceof AbstractContainerScreen) {
			return containerTyping(screen);
		}
		if (screen instanceof ChatScreen || screen instanceof BookEditScreen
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
		return screen != null && textBox(screen.getFocused());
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
