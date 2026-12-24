package com.arcticlauncher.legacy;

import com.arcticlauncher.client.config.MenuTweak;
import com.arcticlauncher.client.menu.MenuButton;
import com.arcticlauncher.client.menu.MenuCustomizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.LanguageButton;
import net.minecraft.client.resource.language.I18n;

/**
 * Puts the player's changes (see {@link MenuCustomizer}) on the real buttons of the title and pause screens. These
 * versions lay Arctic's buttons out every frame: the changes come off before that and go back on after it.
 */
public final class LegacyMenuTweaks {
	/** A button as laid out by the game, and as changed. */
	private static final class State {
		int x, y, w, h;
		String label;
		int newX, newY, newW, newH;
		boolean hidden;
		/** Set as its label (null: not renamed). */
		String newLabel;
		/** Comes off before the next layout. */
		boolean on;
	}

	private static final Map<ButtonWidget, State> CHANGED = new WeakHashMap<ButtonWidget, State>();
	/** Worked out once per button; Arctic's own say theirs ({@link #own}). */
	private static final Map<ButtonWidget, String> IDS = new WeakHashMap<ButtonWidget, String>();
	/** The Edit Menu button itself: never changed. */
	private static final String EDIT = "";

	private LegacyMenuTweaks() {}

	/** One of Arctic's own buttons, by its name in the Menu Editor. */
	public static ButtonWidget own(ButtonWidget button, String id) {
		IDS.put(button, id);
		return button;
	}

	/** This one opens the Menu Editor. */
	public static ButtonWidget editButton(ButtonWidget button) {
		return own(button, EDIT);
	}

	private static State state(Object button) {
		return CHANGED.isEmpty() ? null : CHANGED.get(button);
	}

	/** The game's own label of a button, whatever it's called now. */
	public static String gameLabel(ButtonWidget button) {
		State s = state(button);
		return s != null && s.newLabel != null && s.newLabel.equals(button.message) ? s.label : button.message;
	}

	/** Its height was changed (the game's button texture only fits its usual height). */
	public static boolean resized(Object button) {
		State s = state(button);
		return s != null && s.newH != s.h;
	}

	/** Before the layout: back to how the game had them, except for what someone else changed since. */
	public static void before(List<?> buttons) {
		if (CHANGED.isEmpty()) return;
		for (Object o : buttons) {
			ButtonWidget b = (ButtonWidget) o;
			State s = CHANGED.get(b);
			if (s == null || !s.on) continue;
			s.on = false;
			LegacyButtonBounds size = (LegacyButtonBounds) b;
			if (b.x == s.newX && b.y == s.newY && size.arctic$width() == s.newW && size.arctic$height() == s.newH) {
				bounds(b, s.x, s.y, s.w, s.h);
			}
			if (s.hidden) b.visible = true;
			// "Click again to leave" stays; the name it goes back to is still the player's.
			if (s.newLabel != null && s.newLabel.equals(b.message)) {
				b.message = s.label;
				s.newLabel = null;
			}
		}
	}

	/** After the layout: the player's changes, then the Edit Menu button where there's room. */
	public static void after(Screen screen, String menu, List<?> buttons) {
		if (MenuCustomizer.enabled()) {
			name(buttons);
			ButtonWidget edit = null;
			for (Object o : buttons) {
				ButtonWidget b = (ButtonWidget) o;
				String id = IDS.get(b);
				if (EDIT.equals(id)) edit = b;
				else apply(screen, b, MenuCustomizer.tweak(menu, id));
			}
			if (edit != null) corner(screen, edit, buttons);
		} else if (!CHANGED.isEmpty()) {
			CHANGED.keySet().removeAll(buttons);
		}
		if (MenuCustomizer.asked()) edit(screen, buttons);
	}

	private static void apply(Screen screen, ButtonWidget b, MenuTweak t) {
		State s = state(b);
		if (t == null || !b.visible) {
			if (s != null) CHANGED.remove(b);
			return;
		}
		if (s == null) {
			s = new State();
			CHANGED.put(b, s);
		}
		LegacyButtonBounds size = (LegacyButtonBounds) b;
		s.on = true;
		s.x = b.x;
		s.y = b.y;
		s.w = size.arctic$width();
		s.h = size.arctic$height();
		int[] r = MenuCustomizer.rect(t, s.x, s.y, s.w, s.h, screen.width, screen.height);
		bounds(b, r[0], r[1], r[2], r[3]);
		s.newX = r[0];
		s.newY = r[1];
		s.newW = r[2];
		s.newH = r[3];
		s.hidden = t.hidden;
		if (t.hidden) b.visible = false;
		if (t.label != null && !(b instanceof LanguageButton) && !LegacyHooks.isArmedLeave(b)) {
			s.label = b.message;
			s.newLabel = t.label;
			b.message = t.label;
		}
	}

	/** Open the Menu Editor on this screen's buttons as the game laid them out. */
	public static void edit(Screen screen, List<?> buttons) {
		name(buttons);
		List<MenuButton> all = new ArrayList<MenuButton>();
		for (Object o : buttons) {
			ButtonWidget b = (ButtonWidget) o;
			String id = IDS.get(b);
			State s = state(b);
			if (EDIT.equals(id) || s == null && !b.visible) continue;
			LegacyButtonBounds size = (LegacyButtonBounds) b;
			int x = s == null ? b.x : s.x, y = s == null ? b.y : s.y;
			int w = s == null ? size.arctic$width() : s.w, h = s == null ? size.arctic$height() : s.h;
			// The language button's globe is part of the game's texture: it only draws at its own size.
			all.add(b instanceof LanguageButton ? MenuButton.picture(id, "", x, y, w, h, true)
					: MenuButton.text(id, gameLabel(b), x, y, w, h));
		}
		MenuCustomizer.open(screen instanceof TitleScreen ? MenuCustomizer.TITLE : MenuCustomizer.PAUSE, all, screen.width, screen.height);
	}

	private static void name(List<?> buttons) {
		boolean known = true;
		for (int i = 0; i < buttons.size(); i++) known &= IDS.containsKey(buttons.get(i));
		if (known) return;
		MenuCustomizer.Ids ids = new MenuCustomizer.Ids();
		for (Object o : buttons) {
			ButtonWidget b = (ButtonWidget) o;
			String own = IDS.get(b);
			if (own == null || !own.isEmpty() && !own.startsWith("arctic.")) IDS.put(b, ids.next(key(b)));
		}
	}

	private static String key(ButtonWidget b) {
		if (b instanceof LanguageButton) return "options.language";
		String label = gameLabel(b);
		for (String key : MenuCustomizer.KEYS) {
			if (I18n.translate(key).equals(label)) return key;
		}
		return null;
	}

	private static void bounds(ButtonWidget b, int x, int y, int w, int h) {
		b.x = x;
		b.y = y;
		((LegacyButtonBounds) b).arctic$width(w);
		((LegacyButtonBounds) b).arctic$height(h);
	}

	/** In the top right corner, beside whatever is there: it always shows, to undo the rest. */
	private static void corner(Screen screen, ButtonWidget edit, List<?> buttons) {
		((LegacyButtonBounds) edit).arctic$width(76);
		edit.visible = true;
		for (int y = 6; y + 20 <= screen.height - 4; y += 24) {
			for (int x = screen.width - 82; x >= 4; x -= 80) {
				if (free(edit, x, y, buttons)) {
					edit.x = x;
					edit.y = y;
					return;
				}
			}
		}
		edit.x = screen.width - 82;
		edit.y = 6;
	}

	private static boolean free(ButtonWidget edit, int x, int y, List<?> buttons) {
		for (int i = 0; i < buttons.size(); i++) {
			ButtonWidget b = (ButtonWidget) buttons.get(i);
			if (b == edit || !b.visible) continue;
			LegacyButtonBounds size = (LegacyButtonBounds) b;
			if (x < b.x + size.arctic$width() + 3 && x + 79 > b.x && y < b.y + size.arctic$height() + 3 && y + 23 > b.y) return false;
		}
		return true;
	}
}
