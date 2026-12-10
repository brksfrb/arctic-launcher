package com.arcticlauncher.client;

/**
 * The one place that decides whether a key press opens the command palette (Ctrl+K):
 * which key, and over which kind of screen. The version adapters only say what kind of
 * screen is open; they never repeat the key test.
 */
public final class PaletteKey {
	/** What the key was pressed over. */
	public enum Over {
		/** No screen: playing. */
		GAME(true),
		/** The title screen / main menu. */
		TITLE(true),
		/** One of Arctic's own menu pages (Mods, Settings, Cosmetics...), with no text box focused. */
		PAGE(true),
		/** Any other Minecraft screen with nothing to type into (pause, options, server list...). */
		SCREEN(true),
		/** A text box has the keyboard: a search, the server address, a world name, the palette itself. */
		TEXT_FIELD(false),
		/** Chat, a sign or a book. */
		TEXT_SCREEN(false),
		/** Choosing a key in Controls (Minecraft's or an Arctic key button). */
		KEY_REBIND(false),
		/** A chest or inventory: Inventory Search owns the keys there. */
		CONTAINER(false);

		private final boolean palette;

		Over(boolean palette) {
			this.palette = palette;
		}

		/** The palette may open over this. */
		public boolean allowsPalette() {
			return palette;
		}
	}

	private PaletteKey() {}

	/** Whether this key, with Ctrl in this state, is the palette's shortcut. */
	public static boolean matches(int key, boolean ctrl) {
		return ctrl && key == Keys.K;
	}

	/** Whether this press, over this, should open the palette. */
	public static boolean opens(int key, boolean ctrl, Over over) {
		return over != null && over.allowsPalette() && matches(key, ctrl);
	}
}
