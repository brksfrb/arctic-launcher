package com.arcticlauncher.client.gfx;

/** Shapes and text helpers built from {@link Gfx} fills. */
public final class Draw {
	/** Per-row insets for pixel-rounded corners of radius 0..4. */
	private static final int[][] CORNERS = {{}, {1}, {2, 1}, {3, 1, 1}, {4, 2, 1, 1}};

	public static final int LINE = 9;
	/** Fancy style: radii grow by this, and shapes are drawn smooth. */
	private static final float FANCY_RADIUS = 2f;
	/** A radius this large means a pill (fully round ends). */
	public static final int PILL = 99;

	/** Fancy style on: smooth, rounder shapes. Set each frame from the config. */
	public static boolean fancy;

	/** Process-local test override for menu text and edges. */
	public static final boolean TEST_MENU_FANCY = Boolean.getBoolean("arctic.d4.fancy");

	private Draw() {}

	private static float fancyRadius(int radius, int w, int h) {
		float max = Math.min(w, h) / 2f;
		return radius >= PILL ? max : Math.min(max, radius * FANCY_RADIUS);
	}

	private static int[] corner(int radius, int w, int h) {
		int r = Math.max(0, Math.min(radius, Math.min(4, Math.min(w, h) / 2)));
		return CORNERS[r];
	}

	/** Filled rectangle with pixel-rounded corners; rows never overlap. */
	public static void round(Gfx g, int x0, int y0, int x1, int y1, int radius, int color) {
		if (fancy) {
			Smooth.round(g, x0, y0, x1, y1, fancyRadius(radius, x1 - x0, y1 - y0), color);
			return;
		}
		int[] in = corner(radius, x1 - x0, y1 - y0);
		int r = in.length;
		Rects out = scratch();
		for (int i = 0; i < r; i++) {
			out.add(x0 + in[i], y0 + i, x1 - in[i], y0 + i + 1, color);
			out.add(x0 + in[i], y1 - i - 1, x1 - in[i], y1 - i, color);
		}
		out.add(x0, y0 + r, x1, y1 - r, color);
		drawSingleColor(g, out, color);
	}

	/** Reused between shapes (GUI drawing is on one thread; batches copy what they keep). */
	private static final Rects SCRATCH = new Rects(16);

	private static Rects scratch() {
		SCRATCH.clear();
		return SCRATCH;
	}

	/**
	 * Every row of a pixel shape as one piece: on 26.x each separate fill is compared with all the
	 * earlier ones, so a screen of outlined tiles was quadratic.
	 */
	private static void drawSingleColor(Gfx g, Rects out, int color) {
		if (out.n == 0 || g.fillBatch(out.data, out.n)) {
			return;
		}
		g.beginFills(color);
		try {
			for (int i = 0; i < out.n; i++) {
				int k = i * 5;
				g.fill(out.data[k], out.data[k + 1], out.data[k + 2], out.data[k + 3], color);
			}
		} finally {
			g.endFills();
		}
	}

	/** One-pixel outline following {@link #round}'s shape. */
	public static void outline(Gfx g, int x0, int y0, int x1, int y1, int radius, int color) {
		if (fancy) {
			Smooth.outline(g, x0, y0, x1, y1, fancyRadius(radius, x1 - x0, y1 - y0), color);
			return;
		}
		int[] in = corner(radius, x1 - x0, y1 - y0);
		int r = in.length;
		int top = r == 0 ? 0 : in[0];
		Rects out = scratch();
		out.add(x0 + top, y0, x1 - top, y0 + 1, color);
		out.add(x0 + top, y1 - 1, x1 - top, y1, color);
		for (int i = 1; i <= r; i++) {
			int inset = i < r ? in[i] : 0;
			int span = Math.max(1, in[i - 1] - inset);
			edgeRow(out, x0, x1, inset, span, y0 + i, color);
			edgeRow(out, x0, x1, inset, span, y1 - i - 1, color);
		}
		int from = y0 + r + 1;
		int to = y1 - r - 1;
		if (r == 0) {
			from = y0 + 1;
			to = y1 - 1;
		}
		if (to > from) {
			out.add(x0, from, x0 + 1, to, color);
			out.add(x1 - 1, from, x1, to, color);
		}
		drawSingleColor(g, out, color);
	}

	private static void edgeRow(Rects out, int x0, int x1, int inset, int span, int y, int color) {
		out.add(x0 + inset, y, x0 + inset + span, y + 1, color);
		out.add(x1 - inset - span, y, x1 - inset, y + 1, color);
	}

	private static float exactRadius(int radius, int w, int h) {
		float max = Math.min(w, h) / 2f;
		return radius >= PILL ? max : Math.min(max, radius);
	}

	/** {@link #round}, always anti-aliased at the screen's resolution (any radius, {@link #PILL} for round ends). */
	public static void smooth(Gfx g, int x0, int y0, int x1, int y1, int radius, int color) {
		Smooth.round(g, x0, y0, x1, y1, exactRadius(radius, x1 - x0, y1 - y0), color);
	}

	/** {@link #outline}, always anti-aliased; same radii as {@link #smooth}. */
	public static void smoothOutline(Gfx g, int x0, int y0, int x1, int y1, int radius, int color) {
		Smooth.outline(g, x0, y0, x1, y1, exactRadius(radius, x1 - x0, y1 - y0), color);
	}

	/** {@link #disc}, always anti-aliased. */
	public static void smoothDisc(Gfx g, int cx, int cy, float radius, int color) {
		Smooth.disc(g, cx, cy, radius, color);
	}

	/** A filled disc (pixel circle). */
	public static void disc(Gfx g, int cx, int cy, int radius, int color) {
		if (fancy) {
			Smooth.disc(g, cx, cy, radius, color);
			return;
		}
		g.beginFills(color);
		try {
			for (int dy = -radius; dy < radius; dy++) {
				double yc = dy + 0.5;
				int half = (int) Math.round(Math.sqrt(Math.max(0, radius * radius - yc * yc)));
				if (half > 0) {
					g.fill(cx - half, cy + dy, cx + half, cy + dy + 1, color);
				}
			}
		} finally {
			g.endFills();
		}
	}

	public static void centered(Gfx g, String text, int cx, int y, int color, boolean shadow) {
		g.text(text, cx - g.textWidth(text) / 2, y, color, shadow);
	}

	/** Text drawn {@code scale} times larger, top-left at (x, y). */
	public static void big(Gfx g, String text, int x, int y, float scale, int color) {
		g.push();
		g.translate(x, y);
		g.scale(scale);
		g.text(text, 0, 0, color, true);
		g.pop();
	}

	/** Last fitted widths for strings that do not fit on each render. Render thread only. */
	private static final java.util.Map<String, Fit> FITTED = new java.util.HashMap<>();

	private static final class Fit {
		final int width, limit, dots;
		final String result;

		Fit(int width, int limit, int dots, String result) {
			this.width = width;
			this.limit = limit;
			this.dots = dots;
			this.result = result;
		}
	}

	/** Shorten text with "…" to fit {@code maxWidth}. */
	public static String fit(Gfx g, String text, int maxWidth) {
		int width = g.textWidth(text);
		if (width <= maxWidth) return text;
		String dots = "...";
		int dotWidth = g.textWidth(dots);
		if (dotWidth > maxWidth) return "";
		Fit cached = FITTED.get(text);
		if (cached != null && cached.width == width && cached.limit == maxWidth && cached.dots == dotWidth) {
			return cached.result;
		}
		int end = text.length();
		while (end > 0 && g.textWidth(text.substring(0, end) + dots) > maxWidth) end--;
		String result = text.substring(0, end) + dots;
		if (FITTED.size() >= 256) FITTED.clear();
		FITTED.put(text, new Fit(width, maxWidth, dotWidth, result));
		return result;
	}

	/**
	 * {@link #fit(Gfx, String, int)} for a line drawn at (x, y): when it's
	 * shortened, hovering it shows the whole text.
	 */
	public static String fit(Gfx g, String text, int maxWidth, int x, int y) {
		String shown = fit(g, text, maxWidth);
		if (!shown.equals(text)) {
			com.arcticlauncher.client.ui.Hints.offer(text, x, y - 1, maxWidth, 10);
		}
		return shown;
	}

	/** {@link #fit(Gfx, String, int, int, int)} for a line centered on {@code cx}. */
	public static String fitCentered(Gfx g, String text, int maxWidth, int cx, int y) {
		return fit(g, text, maxWidth, cx - maxWidth / 2, y);
	}

	/** Color with its alpha multiplied by {@code a} (0..1). */
	public static int alpha(int color, float a) {
		int alpha = Math.round(((color >>> 24) & 0xFF) * Math.max(0f, Math.min(1f, a)));
		return (alpha << 24) | (color & 0xFFFFFF);
	}

	/** Linear blend between two ARGB colors. */
	public static int mix(int from, int to, float t) {
		float k = Math.max(0f, Math.min(1f, t));
		int out = 0;
		for (int shift = 0; shift < 32; shift += 8) {
			int a = (from >>> shift) & 0xFF;
			int b = (to >>> shift) & 0xFF;
			out |= ((int) (a + (b - a) * k) & 0xFF) << shift;
		}
		return out;
	}
}
