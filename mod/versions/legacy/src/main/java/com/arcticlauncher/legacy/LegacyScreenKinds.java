package com.arcticlauncher.legacy;

import com.arcticlauncher.client.PaletteKey;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.BookEditScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.options.ControlsOptionsScreen;
import net.minecraft.client.gui.widget.TextFieldWidget;

/** What kind of Minecraft screen is open, for Ctrl+K (see {@link PaletteKey}). */
public final class LegacyScreenKinds {
	/** Per screen class: its text box fields (screens keep their boxes in fields, there is no focus tree). */
	private static final Map<Class<?>, Field[]> TEXT_FIELDS = new ConcurrentHashMap<Class<?>, Field[]>();

	private LegacyScreenKinds() {}

	/** What Ctrl+K sees {@code screen} as; null for none (Arctic's own pages take the key themselves). */
	public static PaletteKey.Over over(Screen screen) {
		if (screen == null || screen instanceof LegacyPageScreen) {
			return null;
		}
		if (screen instanceof ChatScreen || screen instanceof BookEditScreen || isSign(screen)) {
			return PaletteKey.Over.TEXT_SCREEN;
		}
		if (screen instanceof ControlsOptionsScreen) {
			return PaletteKey.Over.KEY_REBIND;
		}
		if (screen instanceof HandledScreen) {
			return PaletteKey.Over.CONTAINER;
		}
		if (textBoxFocused(screen)) {
			return PaletteKey.Over.TEXT_FIELD;
		}
		return PaletteKey.Over.SCREEN;
	}

	private static boolean isSign(Screen screen) {
		return screen.getClass().getName().endsWith("SignEditScreen");
	}

	private static boolean textBoxFocused(Screen screen) {
		Field[] fields = TEXT_FIELDS.get(screen.getClass());
		if (fields == null) {
			List<Field> found = new ArrayList<Field>();
			for (Class<?> c = screen.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
				for (Field f : c.getDeclaredFields()) {
					if (!Modifier.isStatic(f.getModifiers()) && TextFieldWidget.class.isAssignableFrom(f.getType())) {
						try {
							f.setAccessible(true);
							found.add(f);
						} catch (RuntimeException e) {
							// Cannot look at this one: treated as not focused.
						}
					}
				}
			}
			fields = found.toArray(new Field[0]);
			TEXT_FIELDS.put(screen.getClass(), fields);
		}
		for (Field f : fields) {
			try {
				Object box = f.get(screen);
				if (box instanceof TextFieldWidget && ((TextFieldWidget) box).isFocused()) {
					return true;
				}
			} catch (IllegalAccessException | RuntimeException e) {
				// Unreadable: not focused.
			}
		}
		return false;
	}
}
