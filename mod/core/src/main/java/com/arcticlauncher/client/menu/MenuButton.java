package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.style.NativeMenuButton;

/** A button of the title or pause screen as the game laid it out, for the Menu Editor to show. */
public final class MenuButton {
	public final String id;
	public final String label;
	public final int x;
	public final int y;
	public final int w;
	public final int h;
	/** Drawn as a picture (the language and accessibility buttons): it has no words to change. */
	final boolean icon;
	final NativeMenuButton.Glyph glyph;
	/** Its picture only draws at the game's size. */
	final boolean fixedSize;

	private MenuButton(String id, String label, int x, int y, int w, int h, boolean icon, boolean fixedSize) {
		this.id = id;
		this.label = label == null ? "" : label;
		this.x = x;
		this.y = y;
		this.w = w;
		this.h = h;
		this.icon = icon;
		this.fixedSize = fixedSize;
		this.glyph = "options.language".equals(id) ? NativeMenuButton.Glyph.GLOBE
				: "options.accessibility".equals(id) ? NativeMenuButton.Glyph.PERSON : null;
	}

	public static MenuButton text(String id, String label, int x, int y, int w, int h) {
		return new MenuButton(id, label, x, y, w, h, false, false);
	}

	public static MenuButton picture(String id, String label, int x, int y, int w, int h, boolean fixedSize) {
		return new MenuButton(id, label, x, y, w, h, true, fixedSize);
	}

	/** The menu's main action, drawn filled in the Arctic style. */
	boolean primary() {
		return "menu.singleplayer".equals(id) || "menu.returnToGame".equals(id);
	}
}
