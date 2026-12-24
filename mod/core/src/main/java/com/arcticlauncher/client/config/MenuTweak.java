package com.arcticlauncher.client.config;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What the player changed about one button of the title or pause screen (see {@code MenuCustomizer}).
 * Only what was changed is kept: everything else stays the game's.
 */
public final class MenuTweak {
	public static final int START = 0;
	/** Across: the middle of the screen. Down: a quarter of the way, the line the game hangs its own column of buttons from. */
	public static final int MIDDLE = 1;
	public static final int END = 2;

	public static final int MIN_W = 20;
	public static final int MIN_H = 12;
	public static final int MAX_W = 400;
	public static final int MAX_H = 60;
	public static final int MAX_LABEL = 40;

	/** The button's own words, or null for the game's. */
	public String label;
	public boolean hidden;
	/** Moved by the player: the anchors and offsets below count. */
	public boolean placed;
	public int ax;
	public int ay;
	/** Offset from the anchor in GUI pixels: of the near edge from a screen edge, of the center from the middle. */
	public int dx;
	public int dy;
	/** Size in GUI pixels, 0 = the game's. */
	public int w;
	public int h;

	public MenuTweak copy() {
		MenuTweak c = new MenuTweak();
		c.label = label;
		c.hidden = hidden;
		c.placed = placed;
		c.ax = ax;
		c.ay = ay;
		c.dx = dx;
		c.dy = dy;
		c.w = w;
		c.h = h;
		return c;
	}

	/** Nothing is changed: the button is the game's. */
	public boolean isEmpty() {
		return label == null && !hidden && !placed && w == 0 && h == 0;
	}

	private void clean() {
		if (label != null) {
			label = label.length() > MAX_LABEL ? label.substring(0, MAX_LABEL) : label;
			if (label.trim().isEmpty()) {
				label = null;
			}
		}
		ax = Math.max(START, Math.min(END, ax));
		ay = Math.max(START, Math.min(END, ay));
		w = w <= 0 ? 0 : Math.max(MIN_W, Math.min(MAX_W, w));
		h = h <= 0 ? 0 : Math.max(MIN_H, Math.min(MAX_H, h));
	}

	/** Menus by name, each with its buttons by id: a deep copy. */
	public static Map<String, Map<String, MenuTweak>> copy(Map<String, Map<String, MenuTweak>> menus) {
		Map<String, Map<String, MenuTweak>> out = new LinkedHashMap<String, Map<String, MenuTweak>>();
		for (Map.Entry<String, Map<String, MenuTweak>> menu : menus.entrySet()) {
			Map<String, MenuTweak> buttons = new LinkedHashMap<String, MenuTweak>();
			for (Map.Entry<String, MenuTweak> button : menu.getValue().entrySet()) {
				buttons.put(button.getKey(), button.getValue().copy());
			}
			out.put(menu.getKey(), buttons);
		}
		return out;
	}

	/** A layout as read from a file, made safe: nothing missing, sizes in range, untouched buttons dropped. */
	public static Map<String, Map<String, MenuTweak>> cleaned(Map<String, Map<String, MenuTweak>> menus) {
		if (menus == null) {
			return new LinkedHashMap<String, Map<String, MenuTweak>>();
		}
		for (Iterator<Map<String, MenuTweak>> i = menus.values().iterator(); i.hasNext();) {
			Map<String, MenuTweak> buttons = i.next();
			if (buttons != null) {
				for (Iterator<MenuTweak> j = buttons.values().iterator(); j.hasNext();) {
					MenuTweak tweak = j.next();
					if (tweak != null) {
						tweak.clean();
					}
					if (tweak == null || tweak.isEmpty()) {
						j.remove();
					}
				}
			}
			if (buttons == null || buttons.isEmpty()) {
				i.remove();
			}
		}
		return menus;
	}

	@Override
	public boolean equals(Object other) {
		if (!(other instanceof MenuTweak)) {
			return false;
		}
		MenuTweak o = (MenuTweak) other;
		return Objects.equals(label, o.label) && hidden == o.hidden && placed == o.placed && ax == o.ax && ay == o.ay
				&& dx == o.dx && dy == o.dy && w == o.w && h == o.h;
	}

	@Override
	public int hashCode() {
		return Objects.hash(label, hidden, placed, ax, ay, dx, dy, w, h);
	}
}
