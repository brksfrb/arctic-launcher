package com.arcticlauncher.client.style;

import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;

/**
 * How widgets look in a style. Arctic's own widgets and the restyled vanilla
 * ones both draw through here, so every screen matches.
 */
public final class Skin {
	private static final int RADIUS = 3;
	private static final int GLASS_SHEEN = 0x24FFFFFF;
	private static final int GLASS_PRIMARY_SHEEN = 0x42FFFFFF;
	private static final int GLASS_SHADE = 0x28000000;

	private Skin() {}

	public static void button(Gfx g, Style s, int x, int y, int w, int h, boolean active, float hover) {
		int radius = s.menuChrome ? 3 : RADIUS;
		if (!active) {
			outlined(g, x, y, x + w, y + h, radius, s.buttonOff, Draw.alpha(s.border, 0.45f));
			return;
		}
		int fill = Draw.mix(s.button, s.buttonHover, hover);
		int stroke = s.menuChrome
				? Draw.mix(Draw.alpha(0xFFFFFFFF, 0.18f), Draw.alpha(s.accent, 0.85f), 0.35f + 0.65f * hover)
				: Draw.mix(s.border, s.accent, 0.30f + 0.55f * hover);
		glass(g, x, y, x + w, y + h, radius, fill, stroke, Draw.alpha(GLASS_SHEEN, 0.7f + 0.3f * hover));
		if (!s.menuChrome && s.restyles) {
			g.fill(x + 4, y + h - 1, x + w - 4, y + h, Draw.alpha(s.accent, 0.25f + 0.5f * hover));
		}
	}

	/** A filled accent button (the main action). */
	public static void primary(Gfx g, Style s, int x, int y, int w, int h, boolean active, float hover) {
		int radius = s.menuChrome ? 3 : RADIUS;
		if (!active) {
			outlined(g, x, y, x + w, y + h, radius, s.buttonOff, s.border);
			return;
		}
		int base = s.menuChrome ? s.accent : Draw.alpha(s.accent, 0.88f);
		int fill = Draw.mix(base, Draw.mix(s.accent, 0xFFFFFFFF, 0.28f), hover * 0.4f);
		int stroke = Draw.mix(Draw.alpha(0xFFFFFFFF, 0.35f), s.accent, 0.4f);
		glass(g, x, y, x + w, y + h, radius, fill, stroke, GLASS_PRIMARY_SHEEN);
	}

	/** A translucent glass card surface used for mod tiles, cosmetics, and list rows. */
	public static void card(Gfx g, Style s, int x, int y, int w, int h, float hover, boolean selected) {
		int base = s.menuChrome ? 0x76111D30 : Draw.alpha(s.button, 0.85f);
		int hoverFill = s.menuChrome ? 0xA41C3454 : Draw.alpha(s.buttonHover, 0.92f);
		int fill = selected ? Draw.mix(hoverFill, Draw.alpha(s.accent, 0.28f), 0.32f)
				: Draw.mix(base, hoverFill, hover);
		int stroke = selected ? s.accent
				: Draw.mix(Draw.alpha(s.border, 0.72f), s.accent, hover * 0.55f);
		glass(g, x, y, x + w, y + h, 3, fill, stroke, Draw.alpha(GLASS_SHEEN, selected ? 1f : 0.65f + 0.35f * hover));
	}

	public static void sliderTrack(Gfx g, Style s, int x, int y, int w, int h, boolean hovered) {
		Draw.round(g, x, y, x + w, y + h, RADIUS, s.field);
		Draw.outline(g, x, y, x + w, y + h, RADIUS, hovered ? Draw.alpha(s.accent, 0.7f) : s.border);
	}

	public static void sliderHandle(Gfx g, Style s, int x, int y, int w, int h, boolean hovered) {
		int fill = hovered ? s.accent : Draw.alpha(s.accent, 0.85f);
		glass(g, x + 1, y + 1, x + w - 1, y + h - 1, RADIUS, fill, Draw.alpha(0xFFFFFFFF, hovered ? 0.45f : 0.25f), GLASS_PRIMARY_SHEEN);
	}

	public static void field(Gfx g, Style s, int x, int y, int w, int h, boolean focused) {
		Draw.round(g, x, y, x + w, y + h, RADIUS, s.field);
		if (w > 8 && h > 6) {
			g.fill(x + 2, y + 1, x + w - 2, y + 2, 0x1A000000);
		}
		Draw.outline(g, x, y, x + w, y + h, RADIUS, focused ? s.accent : s.border);
	}

	public static void checkbox(Gfx g, Style s, int x, int y, int size, boolean selected, boolean hovered) {
		if (selected) {
			Draw.round(g, x, y, x + size, y + size, RADIUS, s.accent);
			check(g, x, y, size, s.onAccent);
		} else {
			Draw.round(g, x, y, x + size, y + size, RADIUS, s.field);
		}
		Draw.outline(g, x, y, x + size, y + size, RADIUS, hovered ? s.accent : s.border);
	}

	/** A pixel check mark inside a square. */
	private static void check(Gfx g, int x, int y, int size, int color) {
		int u = Math.max(1, size / 9);
		int ox = x + (size - 9 * u) / 2;
		int oy = y + (size - 9 * u) / 2;
		for (int[] c : CHECK) {
			g.fill(ox + c[0] * u, oy + c[1] * u, ox + (c[0] + 1) * u, oy + (c[1] + 2) * u, color);
		}
	}

	/** Check mark cells on a 9x9 grid (each two cells tall). */
	private static final int[][] CHECK = {{1, 4}, {2, 5}, {3, 6}, {4, 5}, {5, 4}, {6, 3}, {7, 2}};

	/** An on/off switch; {@code t} animates from off (0) to on (1). */
	public static void toggle(Gfx g, Style s, int x, int y, int w, int h, float t, boolean hovered) {
		int track = Draw.mix(s.menuChrome ? 0x901C2B40 : s.field, Draw.alpha(s.accent, 0.84f), t);
		int radius = Draw.fancy ? Draw.PILL : s.menuChrome ? 4 : 3;
		Draw.round(g, x, y, x + w, y + h, radius, track);
		Draw.outline(g, x, y, x + w, y + h, radius, hovered ? s.accent : s.border);
		int knob = h - 4;
		int kx = x + 2 + Math.round((w - 4 - knob) * t);
		Draw.round(g, kx, y + 2, kx + knob, y + 2 + knob, Draw.fancy ? Draw.PILL : 2, Draw.mix(s.muted, s.onAccent, t));
	}

	/** A translucent frosted glass panel with subtle depth and top specular highlight. */
	public static void panel(Gfx g, Style s, int x0, int y0, int x1, int y1) {
		int r = s.menuChrome ? 4 : 3;
		if (s.restyles && x1 - x0 >= 32 && y1 - y0 >= 32) {
			Draw.outline(g, x0 - 1, y0 - 1, x1 + 1, y1 + 2, r + 1, GLASS_SHADE);
		}
		glass(g, x0, y0, x1, y1, r, s.panel, s.border, 0x26FFFFFF);
	}

	public static void inset(Gfx g, Style s, int x0, int y0, int x1, int y1) {
		int fill = s.menuChrome ? 0x7A091220 : s.field;
		Draw.round(g, x0, y0, x1, y1, 3, fill);
		if (x1 - x0 > 12 && y1 - y0 > 8) {
			g.fill(x0 + 3, y0 + 1, x1 - 3, y0 + 2, 0x1EFFFFFF);
		}
		Draw.outline(g, x0, y0, x1, y1, 3, Draw.alpha(s.border, 0.72f));
	}

	public static void outlined(Gfx g, int x0, int y0, int x1, int y1, int radius, int fill, int stroke) {
		Draw.round(g, x0, y0, x1, y1, radius, fill);
		Draw.outline(g, x0, y0, x1, y1, radius, stroke);
	}

	private static void glass(Gfx g, int x0, int y0, int x1, int y1, int radius, int fill, int stroke, int topSheen) {
		Draw.round(g, x0, y0, x1, y1, radius, fill);
		int span = Math.max(0, (x1 - x0) - (radius * 2 + 2));
		if (span > 4 && y1 - y0 >= 8) {
			int inset = radius + 1;
			g.fill(x0 + inset, y0 + 1, x1 - inset, y0 + 2, topSheen);
		}
		Draw.outline(g, x0, y0, x1, y1, radius, stroke);
	}
}
