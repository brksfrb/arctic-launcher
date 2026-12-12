package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.CapsLock;
import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.WindowsCapsLock;
import com.arcticlauncher.client.feature.InventorySearch;
//#if MC >= 1.12
import com.arcticlauncher.legacy.mixin.RecipeBookSearchAccess;
//#endif
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
//#if MC >= 1.12
import net.minecraft.class_3288;
//#endif
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ChatScreen;
//#if MC >= 1.12
import net.minecraft.client.gui.screen.RecipeBookScreen;
//#endif
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.BookEditScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.SignEditScreen;
import net.minecraft.client.gui.screen.options.ControlsOptionsScreen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.option.KeyBinding;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.Display;

public final class LegacyCapsLock {
	// LWJGL 2 can replace the HWND on fullscreen transitions. Cache the accessor, not its result.
	private static Object display;
	private static Method hwnd;
	private static Field keyboard;
	private static Method handleKey;
	private static boolean noWindowAccessor;

	// Old screens own their text widgets directly and expose no focus chain.
	private static final ClassValue<List<Field>> TEXT_FIELDS = new ClassValue<List<Field>>() {
		@Override
		protected List<Field> computeValue(Class<?> screen) {
			List<Field> fields = new ArrayList<>();
			for (Class<?> type = screen; Screen.class.isAssignableFrom(type); type = type.getSuperclass()) {
				for (Field field : type.getDeclaredFields()) {
					if (TextFieldWidget.class.isAssignableFrom(field.getType())) {
						field.setAccessible(true);
						fields.add(field);
					}
				}
			}
			return fields;
		}
	};

	private LegacyCapsLock() {}

	public static void refresh() {
		if (!WindowsCapsLock.supported() || ArcticClient.config() == null) {
			return;
		}
		MinecraftClient game = MinecraftClient.getInstance();
		if (!Display.isCreated() || !Keyboard.isCreated() || game.options == null) {
			WindowsCapsLock.update(0, Context.SHORTCUTS, false, false, null, null, null);
			return;
		}
		Screen screen = game.currentScreen;
		Context context = capsLockContext(screen);
		boolean bound = CapsLock.configured(ArcticClient.config());
		if (!bound) {
			for (KeyBinding binding : game.options.allKeys) {
				if (binding.getCode() == Keyboard.KEY_CAPITAL) {
					bound = true;
					break;
				}
			}
		}
		boolean prepare = screen instanceof ControlsOptionsScreen
				|| screen instanceof LegacyPageScreen && ((LegacyPageScreen) screen).page().hasKeyButtons();
		long window = context.needsHook(bound) || prepare ? windowHandle() : 0;
		boolean searchCanOpen = screen instanceof HandledScreen && context == Context.SHORTCUTS
				&& ArcticClient.config().containerSearch;
		WindowsCapsLock.update(window, context, bound, searchCanOpen, null,
				LegacyCapsLock::releaseBinding, LegacyCapsLock::sendCapsLock);
	}

	private static void releaseBinding() {
		KeyBinding.setKeyPressed(Keyboard.KEY_CAPITAL, false);
		for (KeyBinding binding : MinecraftClient.getInstance().options.allKeys) {
			if (binding.getCode() == Keyboard.KEY_CAPITAL) {
				while (binding.wasPressed()) {
					// Drop presses that the game has registered but has yet to act on.
				}
			}
		}
	}

	/** LWJGL 2 can retain both halves of a key event across a loss and regain of focus. */
	public static boolean nextKeyEvent() {
		while (Keyboard.next()) {
			if (Keyboard.getEventKey() != Keyboard.KEY_CAPITAL) {
				return true;
			}
			if (WindowsCapsLock.legacyEventCurrent(Keyboard.getEventNanoseconds())) {
				if (WindowsCapsLock.supported() && Keyboard.getEventKeyState() && !Keyboard.isRepeatEvent()) {
					WindowsCapsLock.pressProcessed(capsLockContext(MinecraftClient.getInstance().currentScreen));
				}
				return true;
			}
		}
		return false;
	}

	private static long windowHandle() {
		if (noWindowAccessor) {
			return 0;
		}
		try {
			if (hwnd == null) {
				Method getDisplay = Display.class.getDeclaredMethod("getImplementation");
				getDisplay.setAccessible(true);
				display = getDisplay.invoke(null);
				hwnd = display.getClass().getDeclaredMethod("getHwnd");
				hwnd.setAccessible(true);
				keyboard = display.getClass().getDeclaredField("keyboard");
				keyboard.setAccessible(true);
				handleKey = keyboard.getType().getDeclaredMethod("handleKey", int.class, int.class, boolean.class,
						byte.class, long.class, boolean.class);
				handleKey.setAccessible(true);
			}
			return (Long) hwnd.invoke(display);
		} catch (ReflectiveOperationException | SecurityException failure) {
			noWindowAccessor = true;
			return 0;
		}
	}

	private static void sendCapsLock(boolean down, long eventMillis) {
		try {
			Object input = keyboard.get(display);
			if (input != null) {
				handleKey.invoke(input, 0x14, 0, false, (byte) (down ? 1 : 0), eventMillis, false);
			}
		} catch (ReflectiveOperationException | SecurityException failure) {
			WindowsCapsLock.shutdown();
		}
	}

	public static Context context(Screen screen) {
		if (screen instanceof ControlsOptionsScreen && ((ControlsOptionsScreen) screen).selectedKeyBinding != null) {
			return Context.REBIND;
		}
		if (screen instanceof LegacyPageScreen) {
			return ((LegacyPageScreen) screen).page().capsLockContext();
		}
		try {
			return typing(screen) ? Context.TEXT : Context.SHORTCUTS;
		} catch (SecurityException | LinkageError unavailable) {
			// A modded screen can declare fields whose optional classes aren't present.
			return Context.TEXT;
		}
	}

	public static boolean blocksShortcut() {
		return !Display.isActive() || !WindowsCapsLock.windowFocused()
				|| capsLockContext(MinecraftClient.getInstance().currentScreen) != Context.SHORTCUTS;
	}

	/** Inventory Search still takes its keys and characters through HandledScreen. */
	private static Context capsLockContext(Screen screen) {
		return screen instanceof HandledScreen && InventorySearch.active(ArcticClient.config())
				? Context.TEXT : context(screen);
	}

	public static boolean blocksKeyEvent() {
		return blocksShortcut() || LegacyKeys.usedByArctic(Keyboard.KEY_CAPITAL, Keyboard.getEventNanoseconds());
	}

	private static boolean typing(Screen screen) {
		if (screen == null) {
			return false;
		}
		if (screen instanceof ChatScreen || screen instanceof SignEditScreen || screen instanceof BookEditScreen) {
			return true;
		}
		//#if MC >= 1.12
		// Both the crafting table and player inventory expose their recipe book through this interface.
		if (screen instanceof class_3288) {
			RecipeBookScreen book = ((class_3288) screen).method_14638();
			if (book instanceof RecipeBookSearchAccess && book.method_14590()
					&& focused(((RecipeBookSearchAccess) book).arctic$searchBox())) {
				return true;
			}
		}
		//#endif
		for (Field field : TEXT_FIELDS.get(screen.getClass())) {
			try {
				if (focused((TextFieldWidget) field.get(screen))) {
					return true;
				}
			} catch (IllegalAccessException ignored) {
				return true;
			}
		}
		return false;
	}

	private static boolean focused(TextFieldWidget box) {
		return box != null && box.isVisible() && box.isFocused();
	}
}
