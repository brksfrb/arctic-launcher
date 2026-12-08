package com.arcticlauncher.client.gfx;

/**
 * Anti-aliased rounded shapes at the screen's real resolution (for the
 * Fancy style): drawn in physical pixels under a 1/GUI-scale transform,
 * each corner row from the circle, with the edge pixel blended by coverage.
 */
final class Smooth {
	/** Coverage below this is left out (invisible anyway). */
	private static final float MIN_COVERAGE = 0.03f;

	private Smooth() {}

	/** Inset of a rounded corner of radius {@code r} on row {@code i} (from the edge). */
	private static float inset(float r, int i) {
		float dy = r - i - 0.5f;
		return r - (float) Math.sqrt(Math.max(0f, r * r - dy * dy));
	}

	static void round(Gfx g, int x0, int y0, int x1, int y1, float radius, int color) {
		float s = g.pixelScale();
		g.push();
		g.scale(1f / s);
		int ax = Math.round(x0 * s);
		int ay = Math.round(y0 * s);
		int bx = Math.round(x1 * s);
		int by = Math.round(y1 * s);
		float r = Math.min(radius * s, Math.min(bx - ax, by - ay) / 2f);
		// Row by row is ~50 rectangles a panel; the GUI renderer checks each
		// new one against the rest, which shows up with a busy HUD.
		if (g.roundedFill(ax, ay, bx, by, (int) Math.floor(r), color)) {
			g.pop();
			return;
		}
		int rows = (int) Math.ceil(r);
		for (int i = 0; i < rows; i++) {
			span(g, ax, bx, ay + i, inset(r, i), color);
			span(g, ax, bx, by - 1 - i, inset(r, i), color);
		}
		if (by - rows > ay + rows) {
			g.fill(ax, ay + rows, bx, by - rows, color);
		}
		g.pop();
	}

	/** One row from {@code ax + inset} to {@code bx - inset}, with blended ends. */
	private static void span(Gfx g, int ax, int bx, int y, float inset, int color) {
		int full = (int) Math.ceil(inset);
		if (bx - full > ax + full) {
			g.fill(ax + full, y, bx - full, y + 1, color);
		}
		float coverage = full - inset;
		if (coverage > MIN_COVERAGE && full >= 1) {
			int edge = Draw.alpha(color, coverage);
			g.fill(ax + full - 1, y, ax + full, y + 1, edge);
			g.fill(bx - full, y, bx - full + 1, y + 1, edge);
		}
	}

	/** A rounded outline {@code thickness} GUI pixels wide. */
	static void outline(Gfx g, int x0, int y0, int x1, int y1, float radius, int color) {
		float s = g.pixelScale();
		g.push();
		g.scale(1f / s);
		int ax = Math.round(x0 * s);
		int ay = Math.round(y0 * s);
		int bx = Math.round(x1 * s);
		int by = Math.round(y1 * s);
		int t = Math.max(1, Math.round(s));
		float r = Math.min(radius * s, Math.min(bx - ax, by - ay) / 2f);
		int rows = Math.max((int) Math.ceil(r), t);
		float inner = Math.max(0f, r - t);
		// Row by row is dozens of rectangles per outline, and the game's GUI
		// renderer (26.x) compares each with all the earlier ones: a screen of
		// tiles was quadratic. Rows with the same extent are merged into one
		// rectangle (the straight edges end up as four), and what's left goes
		// out as a single batch.
		Rects out = new Rects(8 * rows + 8);
		for (int i = 0; i < rows; i++) {
			ringRow(out, ax, bx, ay + i, i, r, inner, t, color);
			ringRow(out, ax, bx, by - 1 - i, i, r, inner, t, color);
		}
		if (by - rows > ay + rows) {
			out.add(ax, ay + rows, ax + t, by - rows, color);
			out.add(bx - t, ay + rows, bx, by - rows, color);
		}
		if (!g.fillBatch(out.data, out.n)) {
			for (int i = 0; i < out.n; i++) {
				int k = i * 5;
				g.fill(out.data[k], out.data[k + 1], out.data[k + 2], out.data[k + 3], out.data[k + 4]);
			}
		}
		g.pop();
	}

	/** Non-overlapping rectangles (x0, y0, x1, y1, color), merging neighbours that line up. */
	private static final class Rects {
		int[] data;
		int n;

		Rects(int capacity) {
			data = new int[capacity * 5];
		}

		void add(int x0, int y0, int x1, int y1, int color) {
			if (x1 <= x0 || y1 <= y0) {
				return;
			}
			for (int i = 0; i < n; i++) {
				int k = i * 5;
				if (data[k + 4] != color) {
					continue;
				}
				if (data[k] == x0 && data[k + 2] == x1) {
					if (data[k + 3] == y0) {
						data[k + 3] = y1;
						return;
					}
					if (data[k + 1] == y1) {
						data[k + 1] = y0;
						return;
					}
				} else if (data[k + 1] == y0 && data[k + 3] == y1) {
					if (data[k + 2] == x0) {
						data[k + 2] = x1;
						return;
					}
					if (data[k] == x1) {
						data[k] = x0;
						return;
					}
				}
			}
			if ((n + 1) * 5 > data.length) {
				data = java.util.Arrays.copyOf(data, data.length * 2);
			}
			int k = n++ * 5;
			data[k] = x0;
			data[k + 1] = y0;
			data[k + 2] = x1;
			data[k + 3] = y1;
			data[k + 4] = color;
		}
	}

	/** Row {@code i} of a ring: between the outer and the inner rounded edge. */
	private static void ringRow(Rects g, int ax, int bx, int y, int i, float r, float inner, int t, int color) {
		float out = i < Math.ceil(r) ? inset(r, i) : 0f;
		int outFull = (int) Math.ceil(out);
		int in;
		if (i < t) {
			// The top/bottom band: solid across.
			in = (bx - ax) / 2;
		} else {
			int j = i - t;
			in = t + (j < Math.ceil(inner) ? (int) Math.floor(inset(inner, j)) : 0);
		}
		int left0 = ax + outFull;
		int left1 = Math.min(ax + in, (ax + bx) / 2);
		if (left1 > left0) {
			g.add(left0, y, left1, y + 1, color);
			g.add(bx - (left1 - ax), y, bx - outFull, y + 1, color);
		}
		float coverage = outFull - out;
		if (coverage > MIN_COVERAGE && outFull >= 1) {
			int edge = Draw.alpha(color, coverage);
			g.add(left0 - 1, y, left0, y + 1, edge);
			g.add(bx - outFull, y, bx - outFull + 1, y + 1, edge);
		}
	}

	static void disc(Gfx g, int cx, int cy, float radius, int color) {
		round(g, Math.round(cx - radius), Math.round(cy - radius), Math.round(cx + radius), Math.round(cy + radius), radius, color);
	}
}
