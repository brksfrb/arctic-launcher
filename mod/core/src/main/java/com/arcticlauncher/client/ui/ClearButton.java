package com.arcticlauncher.client.ui;

import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * The × at the right end of a search box: it clears the text, and only shows while there is some.
 * Shared by every {@link TextField} made {@link TextField#clearable()}. The whole strip from the
 * top to the bottom of the box is the target (touch-sized), not just the glyph.
 */
final class ClearButton {
	/** Width the button takes from the box's right end; the text stops before it. */
	static final int WIDTH = 14;
	private static final int RADIUS = 2;

	private ClearButton() {}

	/** Left edge of the button inside a box at {@code boxX} that is {@code boxW} wide. */
	static int left(int boxX, int boxW) {
		return boxX + boxW - WIDTH;
	}

	/** A point inside the button (and the box's height). */
	static boolean hit(double mx, double my, int boxX, int boxY, int boxW, int boxH) {
		return mx >= left(boxX, boxW) && mx < boxX + boxW && my >= boxY && my < boxY + boxH;
	}

	/** Draw the glyph in light blue; a highlight square behind it while the pointer is on it. */
	static void draw(Gfx g, Style s, int boxX, int boxY, int boxW, int boxH, int mx, int my) {
		boolean over = hit(mx, my, boxX, boxY, boxW, boxH);
		int x0 = left(boxX, boxW) + 1;
		int x1 = boxX + boxW - 2;
		int y0 = boxY + 2;
		int y1 = boxY + boxH - 2;
		if (over) {
			Draw.round(g, x0, y0, x1, y1, RADIUS, Draw.alpha(s.accent, 0.25f));
		}
		int cx = (x0 + x1) / 2;
		int cy = boxY + (boxH - 8) / 2;
		Draw.centered(g, "×", cx, cy, over ? s.text : s.accent, false);
	}
}
