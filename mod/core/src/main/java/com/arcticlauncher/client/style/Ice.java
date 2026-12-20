package com.arcticlauncher.client.style;

import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Frost;
import com.arcticlauncher.client.gfx.Gfx;

/**
 * The Arctic menu's frosted glass: dark navy panels with an ice-crystal rim
 * ({@link Frost}), thin ice-blue hairlines, cyan pills. Used for
 * {@link Style#D4}, the Arctic style's menu chrome.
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
	/** The window's rim and a card's, in GUI pixels from each corner. */
	private static final int PANEL_FROST = 34;
	private static final int CARD_FROST = 13;

	private Ice() {}

	/** The window (or any big frosted panel). */
	public static void panel(Gfx g, int x0, int y0, int x1, int y1) {
		Draw.smooth(g, x0, y0, x1, y1, 6, PANEL);
		Frost.rim(g, x0, y0, x1, y1, Math.min(PANEL_FROST, Math.min(x1 - x0, y1 - y0) / 3), 6, 0xF2FFFFFF);
		Draw.smoothOutline(g, x0, y0, x1, y1, 6, HAIRLINE);
	}

	/** A small frosted panel (a bar, a popup): a lighter rim. */
	public static void small(Gfx g, int x0, int y0, int x1, int y1, int fill) {
		Draw.smooth(g, x0, y0, x1, y1, 4, fill);
		Frost.rim(g, x0, y0, x1, y1, Math.min(CARD_FROST, Math.min(x1 - x0, y1 - y0) / 2), 4, 0xB0FFFFFF);
		Draw.smoothOutline(g, x0, y0, x1, y1, 4, EDGE);
	}

	/** A mod card: dark glass with ice creeping in from every edge, stronger on hover. */
	public static void card(Gfx g, int x0, int y0, int x1, int y1, float hover) {
		Draw.smooth(g, x0, y0, x1, y1, 4, Draw.mix(CARD, CARD_HOVER, hover));
		Frost.rim(g, x0, y0, x1, y1, CARD_FROST, 4, Draw.alpha(0xFFFFFFFF, 0.78f + 0.22f * hover));
		Draw.smoothOutline(g, x0, y0, x1, y1, 4, Draw.mix(0x6AA8D8F8, 0xD0BDE6FF, hover));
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
