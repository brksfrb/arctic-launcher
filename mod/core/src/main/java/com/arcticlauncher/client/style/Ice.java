package com.arcticlauncher.client.style;

import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Frost;
import com.arcticlauncher.client.gfx.Gfx;

/**
 * The Arctic menu's frosted glass: dark navy panels with an ice-crystal rim
 * ({@link Frost}), thin ice-blue hairlines, cyan pills. Used for
 * {@link Style#D4}, the Arctic style's menu chrome. With Frosted GUI off in
 * Client settings ({@link #frost()}) the same layout is plain dark slate with
 * crisp 1 px borders and no ice.
 */
public final class Ice {
	/** The window: navy glass, the game still showing faintly through. */
	public static final int PANEL = 0xF00D1520;
	/** The sidebar column, a shade deeper. */
	public static final int SIDEBAR = 0xF20B131D;
	public static final int CARD = 0xF0131D2A;
	public static final int CARD_HOVER = 0xF4192739;
	public static final int CHIP = 0xF015212F;
	/** Thin ice-blue lines: the window's border, and dividers. */
	public static final int HAIRLINE = 0xC0A8D8F8;
	public static final int DIVIDER = 0x3C8CCFF5;
	public static final int EDGE = 0x4C9BD3F7;
	public static final int CYAN = 0xFF38B2F6;
	public static final int ENABLED = 0xFF35A9EE;
	public static final int ENABLED_HOVER = 0xFF40B8FA;
	public static final int DISABLED = 0xFF1B2532;
	public static final int OPEN = 0xFF222E3D;
	public static final int ACTIVE = 0xFF132A3E;
	public static final int TEXT = 0xFFF2F8FF;
	public static final int MUTED = 0xFF7F95AD;
	/** Frost off: plain dark slate glass and quiet 1 px borders. */
	static final int PLAIN_PANEL = 0xF6131A23;
	static final int PLAIN_SIDEBAR = 0xF810161E;
	static final int PLAIN_CARD = 0xF6192029;
	static final int PLAIN_CARD_HOVER = 0xF8202833;
	static final int PLAIN_BORDER = 0xFF2A323D;
	static final int PLAIN_BORDER_HOVER = 0xFF3D4A59;
	static final int PLAIN_DIVIDER = 0xFF232B35;
	static final int PLAIN_ENABLED = 0xFF4CC4F6;
	static final int PLAIN_ENABLED_HOVER = 0xFF63CDF8;
	/** The window's rim and a card's, in GUI pixels from each corner. */
	private static final int PANEL_FROST = 34;
	private static final int CARD_FROST = 13;

	private Ice() {}

	/** Whether the ice is on (Client settings, Frosted GUI; on unless switched off). */
	public static boolean frost() {
		com.arcticlauncher.client.config.ClientConfig config = com.arcticlauncher.client.ArcticClient.config();
		return config == null || config.frostedGui;
	}

	/** The window (or any big frosted panel). */
	public static void panel(Gfx g, int x0, int y0, int x1, int y1) {
		if (!frost()) {
			box(g, x0, y0, x1, y1, 6, PLAIN_PANEL, PLAIN_BORDER);
			return;
		}
		Draw.smooth(g, x0, y0, x1, y1, 6, PANEL);
		Frost.rim(g, x0, y0, x1, y1, Math.min(PANEL_FROST, Math.min(x1 - x0, y1 - y0) / 3), 6, 0xFFFFFFFF);
		Draw.smoothOutline(g, x0, y0, x1, y1, 6, HAIRLINE);
	}

	/**
	 * The Mods window: the glass, a deeper sidebar left of {@code divider} (when
	 * there is one) and the rim over both.
	 */
	public static void window(Gfx g, int x0, int y0, int x1, int y1, int divider, boolean sidebar) {
		boolean ice = frost();
		Draw.smooth(g, x0, y0, x1, y1, 6, ice ? PANEL : PLAIN_PANEL);
		if (sidebar) {
			int deep = ice ? SIDEBAR : PLAIN_SIDEBAR;
			Draw.smooth(g, x0, y0, divider, y1, 6, deep);
			// Square on the right, where the content pane starts.
			g.fill(divider - 6, y0, divider, y1, deep);
		}
		if (ice) Frost.rim(g, x0, y0, x1, y1, Math.min(PANEL_FROST, Math.min(x1 - x0, y1 - y0) / 3), 6, 0xFFFFFFFF);
		Draw.smoothOutline(g, x0, y0, x1, y1, 6, ice ? HAIRLINE : PLAIN_BORDER);
	}

	/** Thin lines inside the window (under the header, beside the sidebar). */
	public static int divider() {
		return frost() ? DIVIDER : PLAIN_DIVIDER;
	}

	/** A control's quiet border. */
	public static int edge() {
		return frost() ? EDGE : PLAIN_BORDER;
	}

	/** The bright "on" fill (ENABLED pills, switches). */
	public static int enabled(float hover) {
		return frost() ? Draw.mix(ENABLED, ENABLED_HOVER, hover) : Draw.mix(PLAIN_ENABLED, PLAIN_ENABLED_HOVER, hover);
	}

	/** A small frosted panel (a bar, a popup): a lighter rim. */
	public static void small(Gfx g, int x0, int y0, int x1, int y1, int fill) {
		if (!frost()) {
			box(g, x0, y0, x1, y1, 4, fill, PLAIN_BORDER);
			return;
		}
		Draw.smooth(g, x0, y0, x1, y1, 4, fill);
		Frost.rim(g, x0, y0, x1, y1, Math.min(CARD_FROST, Math.min(x1 - x0, y1 - y0) / 2), 4, 0xC8FFFFFF);
		Draw.smoothOutline(g, x0, y0, x1, y1, 4, EDGE);
	}

	/** A mod card: dark glass with ice creeping in from every edge, stronger on hover. */
	public static int cardRadius() {
		return frost() ? 4 : 5;
	}

	public static void card(Gfx g, int x0, int y0, int x1, int y1, float hover) {
		if (!frost()) {
			box(g, x0, y0, x1, y1, 5, Draw.mix(PLAIN_CARD, PLAIN_CARD_HOVER, hover), Draw.mix(PLAIN_BORDER, PLAIN_BORDER_HOVER, hover));
			return;
		}
		Draw.smooth(g, x0, y0, x1, y1, 4, Draw.mix(CARD, CARD_HOVER, hover));
		Frost.rim(g, x0, y0, x1, y1, CARD_FROST, 4, Draw.alpha(0xFFFFFFFF, 0.88f + 0.12f * hover));
		Draw.smoothOutline(g, x0, y0, x1, y1, 4, Draw.mix(0x7AA8D8F8, 0xD0BDE6FF, hover));
	}

	/** Bold text cut to fit {@code max} pixels (bold letters are a pixel wider each). */
	public static String bold(Gfx g, String text, int max) {
		String fit = Draw.fit(g, text, max);
		while (!fit.isEmpty() && g.textWidth("§l" + fit) > max) {
			String plain = fit.endsWith("...") ? fit.substring(0, fit.length() - 3) : fit;
			if (plain.isEmpty()) break;
			fit = plain.substring(0, plain.length() - 1) + "...";
		}
		return "§l" + fit;
	}

	/** A rounded pill with a hairline. */
	public static void pill(Gfx g, int x0, int y0, int x1, int y1, int fill, int stroke) {
		Draw.smooth(g, x0, y0, x1, y1, Draw.PILL, fill);
		if (stroke != 0) Draw.smoothOutline(g, x0, y0, x1, y1, Draw.PILL, stroke);
	}

	/** A card's button or a chip: a pill when frosted, a softly rounded box when plain. */
	public static void tag(Gfx g, int x0, int y0, int x1, int y1, int fill, int stroke) {
		if (frost()) pill(g, x0, y0, x1, y1, fill, stroke);
		else box(g, x0, y0, x1, y1, 4, fill, stroke);
	}

	/** A rounded box (radius in GUI pixels) with a hairline. */
	public static void box(Gfx g, int x0, int y0, int x1, int y1, int radius, int fill, int stroke) {
		Draw.smooth(g, x0, y0, x1, y1, radius, fill);
		if (stroke != 0) Draw.smoothOutline(g, x0, y0, x1, y1, radius, stroke);
	}

	/** A small bright dot with a soft halo. */
	public static void glow(Gfx g, int cx, int cy, int color) {
		Draw.smoothDisc(g, cx, cy, 4.5f, Draw.alpha(color, 0.16f));
		Draw.smoothDisc(g, cx, cy, 3f, Draw.alpha(color, 0.3f));
		Draw.smoothDisc(g, cx, cy, 1.75f, Draw.mix(color, 0xFFFFFFFF, 0.35f));
	}
}
