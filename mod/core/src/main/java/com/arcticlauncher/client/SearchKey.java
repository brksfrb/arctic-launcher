package com.arcticlauncher.client;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import com.arcticlauncher.client.config.ClientConfig;

/**
 * The shortcut that opens the search (command palette): Ctrl+K unless the
 * player rebinds it. Stored in the config as modifiers and a Minecraft key
 * name joined by "+", like {@code ctrl+shift+key.keyboard.k}; a plain key is
 * just {@code key.keyboard.k}. Anything unreadable falls back to Ctrl+K.
 */
public final class SearchKey {
	public static final String DEFAULT = "ctrl+key.keyboard.k";

	private static final String KEYBOARD = "key.keyboard.";
	private static final Set<String> MODIFIER_KEYS = new HashSet<String>(Arrays.asList(
			"left.control", "right.control", "left.shift", "right.shift", "left.alt", "right.alt", "left.win", "right.win"));
	/** Keys the pages use for editing, so a combo can't take them. */
	private static final Set<String> RESERVED = new HashSet<String>(Arrays.asList(
			"escape", "enter", "keypad.enter", "tab", "backspace", "a", "c", "v", "x"));

	private SearchKey() {}

	/** A parsed combo: which modifiers and which key (a Minecraft key name, or null if unreadable). */
	public static final class Combo {
		public final boolean ctrl;
		public final boolean shift;
		public final boolean alt;
		public final String key;

		Combo(boolean ctrl, boolean shift, boolean alt, String key) {
			this.ctrl = ctrl;
			this.shift = shift;
			this.alt = alt;
			this.key = key;
		}
	}

	public static Combo parse(String combo) {
		boolean ctrl = false;
		boolean shift = false;
		boolean alt = false;
		String key = null;
		if (combo != null) {
			for (String part : combo.split("\\+")) {
				if (part.equals("ctrl")) {
					ctrl = true;
				} else if (part.equals("shift")) {
					shift = true;
				} else if (part.equals("alt")) {
					alt = true;
				} else if (part.startsWith(KEYBOARD)) {
					key = part;
				}
			}
		}
		return new Combo(ctrl, shift, alt, key);
	}

	public static String format(boolean ctrl, boolean shift, boolean alt, String key) {
		return (ctrl ? "ctrl+" : "") + (shift ? "shift+" : "") + (alt ? "alt+" : "") + key;
	}

	/** Is this key (a Minecraft key name) only a modifier (Ctrl, Shift, Alt, Windows)? */
	public static boolean isModifier(String name) {
		return name != null && name.startsWith(KEYBOARD) && MODIFIER_KEYS.contains(name.substring(KEYBOARD.length()));
	}

	/** Can this combo be the search shortcut? */
	public static boolean allowed(String combo) {
		Combo c = parse(combo);
		if (c.key == null || c.key.endsWith(".unknown") || isModifier(c.key)) {
			return false;
		}
		if (!c.ctrl && !c.shift && !c.alt) {
			return MenuKey.allowed(c.key);
		}
		return !RESERVED.contains(c.key.substring(KEYBOARD.length()));
	}

	/** The usable combo for a stored value: the default for anything unusable. */
	public static String normalize(String combo) {
		return allowed(combo) ? combo : DEFAULT;
	}

	/** Does this key press, with these modifiers held, trigger this combo? */
	public static boolean matches(String combo, String keyName, boolean ctrl, boolean shift, boolean alt) {
		Combo c = parse(normalize(combo));
		return c.key.equals(keyName) && c.ctrl == ctrl && c.shift == shift && c.alt == alt;
	}

	/** The configured combo. */
	public static String current() {
		ClientConfig c = ArcticClient.config();
		return c == null ? DEFAULT : normalize(c.searchKey);
	}

	public static void set(String combo) {
		ClientConfig c = ArcticClient.config();
		if (c != null) {
			c.searchKey = normalize(combo);
		}
	}

	/** Is this key (a Minecraft key name) down now with exactly the configured modifiers, and is the search on? */
	public static boolean pressed(String keyName) {
		Platform p = ArcticClient.platform();
		ClientConfig c = ArcticClient.config();
		if (p == null || c == null || !c.commandPalette || !p.hasFeatures()) {
			return false;
		}
		return matches(c.searchKey, keyName,
				p.isKeyDown("key.keyboard.left.control") || p.isKeyDown("key.keyboard.right.control"),
				p.isKeyDown("key.keyboard.left.shift") || p.isKeyDown("key.keyboard.right.shift"),
				p.isKeyDown("key.keyboard.left.alt") || p.isKeyDown("key.keyboard.right.alt"));
	}

	/** The modifiers held right now plus this key, as a combo to store. */
	public static String fromHeld(String keyName) {
		Platform p = ArcticClient.platform();
		return format(p.isKeyDown("key.keyboard.left.control") || p.isKeyDown("key.keyboard.right.control"),
				p.isKeyDown("key.keyboard.left.shift") || p.isKeyDown("key.keyboard.right.shift"),
				p.isKeyDown("key.keyboard.left.alt") || p.isKeyDown("key.keyboard.right.alt"), keyName);
	}

	/** The combo as menus show it ("Ctrl+K", "Shift+F2", "M"). */
	public static String label(String combo) {
		Combo c = parse(normalize(combo));
		Platform p = ArcticClient.platform();
		String key = p == null ? c.key.substring(KEYBOARD.length()).toUpperCase(java.util.Locale.ROOT) : p.keyLabel(c.key);
		return (c.ctrl ? "Ctrl+" : "") + (c.shift ? "Shift+" : "") + (c.alt ? "Alt+" : "") + key; // i18n-ignore: key names
	}

	/** The name of another Arctic shortcut on this combo (a plain key only), or null. */
	public static String conflict(String combo) {
		Combo c = parse(normalize(combo));
		if (c.ctrl || c.shift || c.alt) {
			return null;
		}
		if (MenuKey.matches(c.key)) {
			return "Arctic menu key";
		}
		ClientConfig cfg = ArcticClient.config();
		if (cfg != null) {
			if (c.key.equals(cfg.fullbrightKey)) {
				return "Fullbright (Arctic)";
			}
			if (c.key.equals(cfg.streamerKey)) {
				return "Streamer Mode (Arctic)";
			}
			if (cfg.toggleKeys.containsValue(c.key)) {
				return "a toggle key (Arctic)"; // i18n-ignore: matches the other conflict names
			}
		}
		return ArcticClient.platform() == null ? null : ArcticClient.platform().keyUsedBy(c.key);
	}
}
