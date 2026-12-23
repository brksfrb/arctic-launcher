package com.arcticlauncher.client.gfx;

import com.arcticlauncher.client.ArcticClient;

/**
 * The frosted ice rim of the Arctic menu's panel and cards: ice crystals
 * growing in from the edges, thickest in the four corners.
 *
 * <p>The crystals are a nine-slice texture drawn by the core once per size
 * (in screen pixels, so it stays sharp at every GUI scale) and shown through
 * {@code Platform.pixels}: corners as they are, edges repeated. A card-sized
 * shape gets its whole rim baked from it into one texture once, so a screen
 * of cards costs four textured quads (its border strips) per card; the big
 * window is drawn in nine slices. Drawing a rim allocates nothing.
 *
 * <p>Texture layout for a corner size {@code c}: {@code 4c × 4c}, the corners
 * in its four {@code c × c} corners, each edge's band the {@code 2c} between
 * them. The edge crystals repeat every {@code 2c}, so the bands join the
 * corners and each other without a seam.
 */
public final class Frost {
	/** Corner sizes, in screen pixels, go up in these steps (fewer textures across sizes). */
	static final int STEP = 4;
	static final int MIN = 8;
	static final int MAX = 128;
	/** Textures made so far: corner size and rounding (screen pixels), and key ("" could not be made). */
	private static final int CACHE = 24;
	private static final int[] SIZES = new int[CACHE];
	private static final int[] RADII = new int[CACHE];
	private static final String[] KEYS = new String[CACHE];
	private static int cached;
	/** Shapes up to this many screen pixels get their whole rim in one texture. */
	static final int WHOLE_MAX = 480 * 480;
	private static final int WHOLE_CACHE = 16;
	private static final int[] WHOLE_W = new int[WHOLE_CACHE];
	private static final int[] WHOLE_H = new int[WHOLE_CACHE];
	private static final int[] WHOLE_C = new int[WHOLE_CACHE];
	private static final int[] WHOLE_R = new int[WHOLE_CACHE];
	private static final String[] WHOLE_KEYS = new String[WHOLE_CACHE];
	private static int wholeCount, wholeNext;
	/** Nine-slice pictures kept to bake whole rims from (making one takes milliseconds). */
	private static final int RASTERS = 6;
	private static final int[] RASTER_C = new int[RASTERS];
	private static final int[] RASTER_R = new int[RASTERS];
	private static final int[][] RASTER = new int[RASTERS][];
	private static int rasterNext;
	private static final int ICE = 0xFF9ACFF0;
	private static final int RIME = 0xFFF4FBFF;

	private Frost() {}

	/** Corner size in screen pixels for a GUI corner size, snapped to a texture size. */
	static int cornerPixels(int guiCorner, float scale, int w, int h) {
		int c = Math.round(guiCorner * scale);
		c = Math.min(c, Math.min(w, h) / 2);
		c = c / STEP * STEP;
		return c < MIN ? 0 : Math.min(MAX, c);
	}

	/**
	 * The rim inside (x0, y0)-(x1, y1), a shape rounded by {@code radius} GUI
	 * pixels: crystals reach about {@code corner} GUI pixels in from each
	 * corner. {@code tint} multiplies the ice (its alpha sets how strong it is).
	 */
	public static void rim(Gfx g, int x0, int y0, int x1, int y1, int corner, int radius, int tint) {
		float ps = g.pixelScale();
		int px0 = Math.round(x0 * ps), py0 = Math.round(y0 * ps);
		int px1 = Math.round(x1 * ps), py1 = Math.round(y1 * ps);
		int c = cornerPixels(corner, ps, px1 - px0, py1 - py0);
		if (c == 0) return;
		int r = Math.min(c, Math.round(radius * ps));
		int w = px1 - px0, h = py1 - py0;
		if ((long) w * h <= WHOLE_MAX) {
			String key = whole(w, h, c, r);
			if (key == null) return;
			g.push();
			g.scale(1f / ps);
			// Only the frosted border: the clear middle would still cost blending.
			g.textureTinted(key, px0, py0, w, c, 0, 0, w, c, w, h, tint);
			g.textureTinted(key, px0, py1 - c, w, c, 0, h - c, w, c, w, h, tint);
			if (h > 2 * c) {
				g.textureTinted(key, px0, py0 + c, c, h - 2 * c, 0, c, c, h - 2 * c, w, h, tint);
				g.textureTinted(key, px1 - c, py0 + c, c, h - 2 * c, w - c, c, c, h - 2 * c, w, h, tint);
			}
			g.pop();
			return;
		}
		String key = key(c, r);
		if (key == null) return;
		int n = 4 * c, far = 3 * c, band = 2 * c;
		g.push();
		g.scale(1f / ps);
		g.textureTinted(key, px0, py0, c, c, 0, 0, c, c, n, n, tint);
		g.textureTinted(key, px1 - c, py0, c, c, far, 0, c, c, n, n, tint);
		g.textureTinted(key, px0, py1 - c, c, c, 0, far, c, c, n, n, tint);
		g.textureTinted(key, px1 - c, py1 - c, c, c, far, far, c, c, n, n, tint);
		int across = px1 - px0 - 2 * c;
		if (across > 0) {
			// Whole repeats, stretched a little to fit, so the last one meets the corner where it should.
			int tiles = Math.max(1, Math.round(across / (float) band));
			for (int i = 0; i < tiles; i++) {
				int a = px0 + c + across * i / tiles, b = px0 + c + across * (i + 1) / tiles;
				g.textureTinted(key, a, py0, b - a, c, c, 0, band, c, n, n, tint);
				g.textureTinted(key, a, py1 - c, b - a, c, c, far, band, c, n, n, tint);
			}
		}
		int down = py1 - py0 - 2 * c;
		if (down > 0) {
			int tiles = Math.max(1, Math.round(down / (float) band));
			for (int i = 0; i < tiles; i++) {
				int a = py0 + c + down * i / tiles, b = py0 + c + down * (i + 1) / tiles;
				g.textureTinted(key, px0, a, c, b - a, 0, c, c, band, n, n, tint);
				g.textureTinted(key, px1 - c, a, c, b - a, far, c, c, band, n, n, tint);
			}
		}
		g.pop();
	}

	private static String key(int c, int radius) {
		for (int i = 0; i < cached; i++) {
			if (SIZES[i] == c && RADII[i] == radius) return KEYS[i].isEmpty() ? null : KEYS[i];
		}
		// Past the cap (many window sizes in one session) the oldest name is drawn over again.
		int slot = cached < CACHE ? cached++ : (int) (System.nanoTime() & 0x7FFFFFFF) % CACHE;
		int n = 4 * c;
		String key = ArcticClient.platform().pixels("frost-" + slot, nine(c, radius), n, n);
		SIZES[slot] = c;
		RADII[slot] = radius;
		KEYS[slot] = key == null ? "" : key;
		return key;
	}

	/** The whole rim of a w×h shape as one texture (made on first use). */
	private static String whole(int w, int h, int c, int radius) {
		for (int i = 0; i < wholeCount; i++) {
			if (WHOLE_W[i] == w && WHOLE_H[i] == h && WHOLE_C[i] == c && WHOLE_R[i] == radius) {
				return WHOLE_KEYS[i].isEmpty() ? null : WHOLE_KEYS[i];
			}
		}
		int slot;
		if (wholeCount < WHOLE_CACHE) {
			slot = wholeCount++;
		} else {
			slot = wholeNext;
			wholeNext = (wholeNext + 1) % WHOLE_CACHE;
		}
		String key = ArcticClient.platform().pixels("frost-whole-" + slot, bake(nine(c, radius), c, w, h), w, h);
		WHOLE_W[slot] = w;
		WHOLE_H[slot] = h;
		WHOLE_C[slot] = c;
		WHOLE_R[slot] = radius;
		WHOLE_KEYS[slot] = key == null ? "" : key;
		return key;
	}

	/** {@link #raster}, kept for the next few asks. */
	private static int[] nine(int c, int radius) {
		for (int i = 0; i < RASTERS; i++) {
			if (RASTER[i] != null && RASTER_C[i] == c && RASTER_R[i] == radius) return RASTER[i];
		}
		int slot = rasterNext;
		rasterNext = (rasterNext + 1) % RASTERS;
		RASTER_C[slot] = c;
		RASTER_R[slot] = radius;
		return RASTER[slot] = raster(c, radius);
	}

	/**
	 * A w×h rim from a nine-slice picture of corner size {@code c}: the same
	 * pixels {@link #rim} would draw in nine slices (corners as they are, the
	 * edge bands repeated in whole stretched repeats).
	 */
	static int[] bake(int[] nine, int c, int w, int h) {
		int n = 4 * c;
		int[] out = new int[w * h];
		int across = w - 2 * c, down = h - 2 * c;
		int tilesX = Math.max(1, Math.round(across / (float) (2 * c)));
		int tilesY = Math.max(1, Math.round(down / (float) (2 * c)));
		for (int y = 0; y < h; y++) {
			int v = slice(y, h, c, down, tilesY);
			boolean band = y < c || y >= h - c;
			for (int x = 0; x < w; x++) {
				if (!band && x >= c && x < w - c) continue;
				out[y * w + x] = nine[v * n + slice(x, w, c, across, tilesX)];
			}
		}
		return out;
	}

	/** Where pixel {@code at} of a {@code size}-long side comes from in the nine-slice picture. */
	private static int slice(int at, int size, int c, int span, int tiles) {
		if (at < c) return at;
		if (at >= size - c) return 3 * c + at - (size - c);
		long along = (long) (at - c) * tiles * 2 * c / span;
		return c + (int) (along % (2 * c));
	}

	/**
	 * The rim texture for corner size {@code c} on a shape rounded by
	 * {@code radius} (screen pixels): {@code 4c × 4c} ARGB, row by row.
	 */
	static int[] raster(int c, int radius) {
		int n = 4 * c, band = 2 * c;
		float[][] edges = new float[4][];
		for (int i = 0; i < 4; i++) edges[i] = edge(c, 0x5EED1 + i * 7919);
		float[][] corners = new float[4][];
		for (int i = 0; i < 4; i++) corners[i] = corner(c, 0xC0FFEE + i * 104729);
		float round = Math.max(1f, radius);
		int[] out = new int[n * n];
		for (int y = 0; y < n; y++) {
			for (int x = 0; x < n; x++) {
				boolean left = x < c, right = x >= 3 * c, top = y < c, bottom = y >= 3 * c;
				if (!left && !right && !top && !bottom) continue;
				float clear = 1f;
				int ax = Math.floorMod(x - c, band), ay = Math.floorMod(y - c, band);
				if (top) clear *= 1f - edges[0][y * band + ax];
				if (bottom) clear *= 1f - edges[1][(n - 1 - y) * band + ax];
				if (left) clear *= 1f - edges[2][x * band + ay];
				if (right) clear *= 1f - edges[3][(n - 1 - x) * band + ay];
				if ((left || right) && (top || bottom)) {
					int cx = left ? x : n - 1 - x, cy = top ? y : n - 1 - y;
					int which = (top ? 0 : 2) + (left ? 0 : 1);
					clear *= 1f - corners[which][cy * c + cx];
					// Rounded like the panel: nothing outside the corner's curve.
					float dx = round - cx - 0.5f, dy = round - cy - 0.5f;
					if (dx > 0 && dy > 0) {
						float outside = (float) Math.sqrt(dx * dx + dy * dy) - round;
						if (outside > 0f) clear = 1f - (1f - clear) * Math.max(0f, 1f - outside);
					}
				}
				float a = Math.min(1f, 1f - clear);
				if (a < 0.004f) continue;
				int color = Draw.mix(ICE, RIME, Math.min(1f, a * 1.6f));
				out[y * n + x] = Math.round(a * 255f) << 24 | color & 0xFFFFFF;
			}
		}
		return out;
	}

	/**
	 * One edge's crystals: {@code 2c} along (repeating) by {@code c} deep, coverage 0..1. A thin jagged
	 * crust of rime right on the rim, branching needles growing in from it, grains of rime glinting
	 * near the edge and (on big rims) fine cracks in the ice. No soft haze: the inside stays clear.
	 */
	private static float[] edge(int c, long seed) {
		int band = 2 * c;
		float[] a = new float[band * c];
		Rng r = new Rng(seed);
		Noise jag = new Noise(r, Math.max(6, band / 5));
		Noise slow = new Noise(r, Math.max(3, band / 18));
		Facets cracks = c >= 40 ? new Facets(r, Math.max(4, band / 22), band) : null;
		for (int s = 0; s < band; s++) {
			float u = s / (float) band;
			// The crust: one to about four pixels thick, never the same twice along the edge.
			float j = jag.at(u, 0.5f), k = slow.at(u, 0.5f);
			float thick = 0.7f + 2.6f * j * j * (0.35f + 0.65f * k);
			for (int d = 0; d < c; d++) {
				float v = 0f;
				if (d < thick) v = 0.82f - 0.3f * d / thick;
				else if (d < thick + 1f) v = (0.55f) * (thick + 1f - d);
				// Just a breath of frost behind the crust, gone a few pixels in.
				v = Math.max(v, 0.16f * (float) Math.exp(-d / Math.max(1.5f, c * 0.09f)));
				if (cracks != null) {
					float gone = 1f - d / (float) c;
					v = Math.max(v, 0.62f * cracks.at(s, d) * (float) Math.exp(-d / (c * 0.55f)) * gone);
				}
				a[d * band + s] = v;
			}
		}
		Canvas canvas = new Canvas(a, band, c, true, 0.95f);
		// Needles growing inward, branching off at 60 degrees like ice does.
		// Mostly short spikes and a few long feathery tendrils, unevenly spaced.
		boolean big = c >= 40;
		int needles = Math.max(8, Math.round(band / (big ? 5f : 3.6f)));
		for (int i = 0; i < needles; i++) {
			float s = r.next() * band;
			float angle = (float) Math.toRadians(90 + (r.next() * 2 - 1) * 38);
			float pick = r.next();
			float length = c * (0.05f + (big ? 0.36f : 0.42f) * pick * pick * pick * pick + 0.07f * r.next());
			float strength = big ? 0.35f + 0.3f * r.next() : 0.45f + 0.35f * r.next();
			canvas.crystal(r, s, 0.5f + r.next(), angle, length, strength, length > c * 0.28f ? 0 : 1);
		}
		sparkle(r, canvas, band, c * (big ? 0.55f : 0.32f), Math.round(band * (big ? 1.6f : 1.4f)));
		return a;
	}

	/** One corner's crystals ({@code c × c}, the corner at 0, 0), fading out before the edges of the square. */
	private static float[] corner(int c, long seed) {
		float[] a = new float[c * c];
		Rng r = new Rng(seed);
		boolean big = c >= 40;
		float tight = c * (big ? 0.11f : 0.22f);
		for (int y = 0; y < c; y++) {
			for (int x = 0; x < c; x++) {
				// A small packed patch of rime right in the corner, not a glow.
				a[y * c + x] = (big ? 0.55f : 0.7f) * (float) Math.exp(-(x * x + y * y) / (tight * tight));
			}
		}
		Canvas canvas = new Canvas(a, c, c, false, 0.97f);
		int ferns = 9 + Math.round(r.next() * 4);
		for (int i = 0; i < ferns; i++) {
			float angle = (float) Math.toRadians(6 + 78 * (i + r.next()) / ferns);
			float start = r.next() * c * 0.1f;
			// The window's corners are big: shorter, fainter ferns there, so they stay out of its text.
			float length = c * (big ? 0.28f + 0.37f * r.next() : 0.4f + 0.5f * r.next());
			float strength = big ? 0.6f + 0.2f * r.next() : 0.85f + 0.15f * r.next();
			canvas.crystal(r, start * (float) Math.cos(angle), start * (float) Math.sin(angle), angle, length, strength, 0);
		}
		sparkle(r, canvas, c, c * (big ? 0.7f : 0.5f), Math.round(c * (big ? 0.9f : 1.3f)));
		// Fade out before the square ends, where the edge bands take over.
		for (int y = 0; y < c; y++) {
			for (int x = 0; x < c; x++) {
				a[y * c + x] *= fade(x, c) * fade(y, c);
			}
		}
		return a;
	}

	private static float fade(int at, int c) {
		float t = (at - c * 0.55f) / (c * 0.43f);
		if (t <= 0f) return 1f;
		if (t >= 1f) return 0f;
		return 1f - t * t * (3f - 2f * t);
	}

	/** Grains of rime: single bright pixels, thickest near the edge, the odd one a tiny cross. */
	private static void sparkle(Rng r, Canvas canvas, int along, float depth, int count) {
		for (int i = 0; i < count; i++) {
			float s = r.next() * along, d = r.next() * r.next() * depth;
			float v = 0.45f + 0.5f * r.next();
			canvas.dot(s, d, v);
			if (r.next() < 0.18f) {
				canvas.dot(s + 1, d, v * 0.55f);
				canvas.dot(s - 1, d, v * 0.55f);
				canvas.dot(s, d + 1, v * 0.55f);
				canvas.dot(s, d - 1, v * 0.55f);
			}
		}
	}

	/** Coverage we paint into: lines, kept at the brighter of old and new. */
	private static final class Canvas {
		final float[] a;
		final int w, h;
		final boolean wrap;
		final float max;

		Canvas(float[] a, int w, int h, boolean wrap, float max) {
			this.a = a;
			this.w = w;
			this.h = h;
			this.wrap = wrap;
			this.max = max;
		}

		/** A needle from (x, y) at {@code angle}, with side needles at ±60° that branch once more. */
		void crystal(Rng r, float x, float y, float angle, float length, float strength, int level) {
			float dx = (float) Math.cos(angle), dy = (float) Math.sin(angle);
			float next = length * (0.14f + 0.1f * r.next());
			for (float t = 0; t < length; t += 0.35f) {
				float v = strength * (1f - 0.6f * t / length);
				line(x + dx * t, y + dy * t, v);
				if (level < 2 && t >= next) {
					next = t + length * (0.1f + 0.14f * r.next());
					float rest = (length - t) * (level == 0 ? 0.45f : 0.38f) * (0.6f + 0.4f * r.next());
					if (rest < 1.5f) continue;
					float side = (float) Math.toRadians(60) * (r.next() < 0.5f ? -1 : 1);
					crystal(r, x + dx * t, y + dy * t, angle + side, rest, v * 0.8f, level + 1);
					if (r.next() < 0.55f) crystal(r, x + dx * t, y + dy * t, angle - side, rest * 0.8f, v * 0.75f, level + 1);
				}
			}
		}

		/** A crisp one-pixel point at (x, y), a little spill into the nearest neighbour for smooth slopes. */
		private void line(float x, float y, float v) {
			int px = (int) Math.floor(x), py = (int) Math.floor(y);
			put(px, py, v);
			float fx = x - px - 0.5f, fy = y - py - 0.5f;
			if (Math.abs(fx) > Math.abs(fy)) put(px + (fx > 0 ? 1 : -1), py, v * Math.abs(fx) * 0.6f);
			else put(px, py + (fy > 0 ? 1 : -1), v * Math.abs(fy) * 0.6f);
		}

		void dot(float x, float y, float v) {
			put(Math.round(x), Math.round(y), v);
		}

		private void put(int x, int y, float v) {
			if (wrap) x = Math.floorMod(x, w);
			if (x < 0 || x >= w || y < 0 || y >= h) return;
			int i = y * w + x;
			float before = a[i];
			// Overlapping strokes brighten a little, but stay translucent.
			a[i] = Math.min(max, Math.max(before, v) + Math.min(before, v) * 0.25f);
		}
	}

	/**
	 * Cracked-ice facets: bright along the borders between cells (Worley
	 * F2 - F1), cells repeating every {@code period} across x.
	 */
	private static final class Facets {
		final int cols, rows;
		final float size;
		final float[] px, py;

		Facets(Rng r, int cols, int period) {
			this.cols = cols;
			size = period / (float) cols;
			rows = 64;
			px = new float[cols * rows];
			py = new float[cols * rows];
			for (int i = 0; i < px.length; i++) {
				px[i] = r.next();
				py[i] = r.next();
			}
		}

		float at(float x, float y) {
			float gx = x / size, gy = y / size;
			int cx = (int) Math.floor(gx), cy = (int) Math.floor(gy);
			float f1 = 9f, f2 = 9f;
			for (int j = -1; j <= 1; j++) {
				for (int i = -1; i <= 1; i++) {
					int col = cx + i, row = cy + j;
					int k = Math.floorMod(row, rows) * cols + Math.floorMod(col, cols);
					float dx = col + px[k] - gx, dy = row + py[k] - gy;
					float d = (float) Math.sqrt(dx * dx + dy * dy);
					if (d < f1) {
						f2 = f1;
						f1 = d;
					} else if (d < f2) {
						f2 = d;
					}
				}
			}
			// About a pixel wide whatever the cell size: a crack, not a glow.
			float edge = Math.max(0f, 1f - (f2 - f1) * size * 0.9f);
			return edge;
		}
	}

	/** Smooth value noise that repeats across x (u in 0..1), not in y. */
	private static final class Noise {
		final int cells;
		final float[] grid;

		Noise(Rng r, int cells) {
			this.cells = cells;
			grid = new float[cells * 64];
			for (int i = 0; i < grid.length; i++) grid[i] = r.next();
		}

		float at(float u, float v) {
			float x = u * cells;
			int xi = (int) Math.floor(x), yi = (int) Math.floor(v);
			float fx = smooth(x - xi), fy = smooth(v - yi);
			float a = cell(xi, yi), b = cell(xi + 1, yi), c = cell(xi, yi + 1), d = cell(xi + 1, yi + 1);
			return a + (b - a) * fx + (c - a + (d - c - b + a) * fx) * fy;
		}

		private float cell(int x, int y) {
			return grid[Math.floorMod(y, 64) * cells + Math.floorMod(x, cells)];
		}

		private static float smooth(float t) {
			return t * t * (3f - 2f * t);
		}
	}

	/** The same crystals every run and on every computer. */
	private static final class Rng {
		private long state;

		Rng(long seed) {
			state = seed;
		}

		float next() {
			state = state * 6364136223846793005L + 1442695040888963407L;
			return ((state >>> 40) & 0xFFFFFF) / (float) (1 << 24);
		}
	}
}
