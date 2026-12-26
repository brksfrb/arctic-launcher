package com.arcticlauncher.mod;

import com.arcticlauncher.client.config.MenuTweak;
import com.arcticlauncher.client.menu.MenuButton;
import com.arcticlauncher.client.menu.MenuCustomizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;

/**
 * Puts the player's changes (see {@link MenuCustomizer}) on the real buttons of the title and pause screens, after
 * the game, other mods and Arctic laid them out. What a button was before is kept, so a new layout starts from that.
 */
public final class MenuTweaks {
	/** A button as laid out by the game, and as changed. */
	private static final class State {
		int x, y, w, h;
		boolean visible;
		Object label;
		String key;
		int newX, newY, newW, newH;
		boolean hidden;
		/** Set as its label (null: not renamed). */
		Object newLabel;
	}

	private static final Map<AbstractWidget, State> CHANGED = new WeakHashMap<>();
	/** Worked out once per button: a label can change while it shows ("Click again to disconnect"). */
	private static final Map<AbstractWidget, String> IDS = new WeakHashMap<>();

	private MenuTweaks() {}

	/** Which menu this is, or null when it can't be changed. */
	static String menu(Screen screen) {
		return screen instanceof TitleScreen ? MenuCustomizer.TITLE : screen instanceof PauseScreen ? MenuCustomizer.PAUSE : null;
	}

	/** A renamed button's translation key; null when it isn't renamed (or shows something else now). */
	static String renamedKey(AbstractWidget w) {
		State s = CHANGED.isEmpty() ? null : CHANGED.get(w);
		return s != null && s.newLabel != null && s.newLabel == Compat.label(w) ? s.key : null;
	}

	/** Its height was changed (the game's own texture only fits its usual height on older versions). */
	public static boolean resized(Object w) {
		State s = CHANGED.isEmpty() ? null : CHANGED.get(w);
		return s != null && s.newH != s.h;
	}

	/** Back to how the game had them, except for what someone else changed since. */
	static void restore(List<?> widgets) {
		if (CHANGED.isEmpty()) return;
		for (Object child : widgets) {
			State s = CHANGED.get(child);
			if (s == null) continue;
			AbstractWidget w = (AbstractWidget) child;
			// While it asks "Click again" it still has a name to go back to.
			if (s.newLabel == null || !DisconnectConfirm.isArmed(w)) CHANGED.remove(w);
			if (Compat.widgetX(w) == s.newX && Compat.widgetY(w) == s.newY && Compat.widgetWidth(w) == s.newW && Compat.widgetHeight(w) == s.newH) {
				Compat.widgetBounds(w, s.x, s.y, s.w, s.h);
			}
			if (s.hidden && !Compat.visible(w)) Compat.visible(w, s.visible);
			if (s.newLabel != null && s.newLabel == Compat.label(w)) Compat.setLabel(w, s.label);
		}
	}

	static void apply(Screen screen, String menu, List<?> widgets) {
		if (!MenuCustomizer.enabled()) return;
		name(widgets);
		for (Object child : widgets) {
			if (!editable(child)) continue;
			AbstractWidget w = (AbstractWidget) child;
			MenuTweak t = MenuCustomizer.tweak(menu, IDS.get(w));
			if (t == null || !Compat.visible(w)) continue;
			State s = new State();
			s.x = Compat.widgetX(w);
			s.y = Compat.widgetY(w);
			s.w = Compat.widgetWidth(w);
			s.h = Compat.widgetHeight(w);
			s.visible = true;
			State asking = CHANGED.remove(w);
			s.label = asking == null ? Compat.label(w) : asking.label;
			s.key = asking == null ? Compat.labelKey(w, MenuCustomizer.KEYS) : asking.key;
			boolean icon = icon(w);
			int[] r = MenuCustomizer.rect(t, s.x, s.y, s.w, s.h, screen.width, screen.height);
			if (r[0] != s.x || r[1] != s.y || r[2] != s.w || r[3] != s.h) Compat.widgetBounds(w, r[0], r[1], r[2], r[3]);
			s.newX = Compat.widgetX(w);
			s.newY = Compat.widgetY(w);
			s.newW = Compat.widgetWidth(w);
			s.newH = Compat.widgetHeight(w);
			if (t.hidden) {
				s.hidden = true;
				Compat.visible(w, false);
			}
			if (asking != null) {
				s.newLabel = asking.newLabel;
			} else if (t.label != null && !icon) {
				Compat.setRawLabel(w, t.label);
				s.newLabel = Compat.label(w);
			}
			CHANGED.put(w, s);
		}
	}

	/** Open the Menu Editor on this screen's buttons as the game laid them out. */
	static void edit(Screen screen) {
		String menu = menu(screen);
		if (menu == null) return;
		List<?> widgets = Compat.widgets(screen);
		name(widgets);
		List<MenuButton> buttons = new ArrayList<>();
		for (Object child : widgets) {
			if (!editable(child)) continue;
			AbstractWidget w = (AbstractWidget) child;
			State s = CHANGED.get(w);
			if (s == null && !Compat.visible(w)) continue;
			int x = s == null ? Compat.widgetX(w) : s.x, y = s == null ? Compat.widgetY(w) : s.y;
			int width = s == null ? Compat.widgetWidth(w) : s.w, height = s == null ? Compat.widgetHeight(w) : s.h;
			String label = s == null ? Compat.labelText(w) : text(s.label);
			buttons.add(icon(w) ? MenuButton.picture(IDS.get(w), label, x, y, width, height, fixedSize(w))
					: MenuButton.text(IDS.get(w), label, x, y, width, height));
		}
		MenuCustomizer.remember(menu, buttons, screen.width, screen.height);
		MenuCustomizer.open(menu, buttons, screen.width, screen.height);
	}

	private static String text(Object label) {
		//#if MC >= 1.16
		return ((net.minecraft.network.chat.Component) label).getString();
		//#else
		return (String) label;
		//#endif
	}

	private static void name(List<?> widgets) {
		boolean known = true;
		for (Object child : widgets) known &= !editable(child) || IDS.containsKey(child);
		if (known) return;
		MenuCustomizer.Ids ids = new MenuCustomizer.Ids();
		for (Object child : widgets) {
			if (!editable(child)) continue;
			AbstractWidget w = (AbstractWidget) child;
			String own = ArcticButton.id(w);
			IDS.put(w, own != null ? own : ids.next(key(w)));
		}
	}

	private static String key(AbstractWidget w) {
		//#if MC < 1.14
		if (w instanceof net.minecraft.client.gui.widget.LanguageButton) return "options.language";
		//#endif
		return Compat.labelKey(w, MenuCustomizer.KEYS);
	}

	/** The screen's buttons: not its texts, nor the Edit Menu button itself. */
	private static boolean editable(Object child) {
		//#if MC >= 1.14
		if (!(child instanceof net.minecraft.client.gui.components.AbstractButton)) return false;
		//#else
		if (!(child instanceof AbstractWidget)) return false;
		//#endif
		//#if MC >= 1.18
		// Mojang's copyright line.
		if (child instanceof net.minecraft.client.gui.components.PlainTextButton) return false;
		//#endif
		return !ArcticButton.edits(child);
	}

	/** Shows a picture in place of its label. */
	private static boolean icon(AbstractWidget w) {
		//#if MC >= 1.20.2
		// A wide one shows its label beside the picture (26.4's Quit Game). As the game sized it: not the player's size.
		State s = CHANGED.get(w);
		if ((s == null ? Compat.widgetWidth(w) : s.w) >= 40) return false;
		return w instanceof net.minecraft.client.gui.components.SpriteIconButton || w instanceof net.minecraft.client.gui.components.ImageButton;
		//#elif MC >= 1.14
		return w instanceof net.minecraft.client.gui.components.ImageButton;
		//#else
		return w instanceof net.minecraft.client.gui.widget.LanguageButton;
		//#endif
	}

	/** Before 1.20.2 an image button draws as many pixels of its texture as it's big. */
	private static boolean fixedSize(AbstractWidget w) {
		//#if MC >= 1.20.2
		return false;
		//#else
		return icon(w);
		//#endif
	}
}
