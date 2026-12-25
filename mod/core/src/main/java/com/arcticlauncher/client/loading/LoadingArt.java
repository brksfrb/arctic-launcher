package com.arcticlauncher.client.loading;

import com.arcticlauncher.client.gfx.BrandMark;

/**
 * The loading screen's still pictures for one window size: three mountain ridges and an atlas with
 * everything small (glow, snow, moon, logo, lettering, progress bar). Made on the painter thread.
 */
final class LoadingArt {
	static final int GLOW = 0, DOT = 1, FLAKE = 2, FLAKE_FINE = 3, STAR = 4, RING = 5, SHINE = 6, MOON = 7, BRAND = 8, WORD = 9,
			WORD_GLOW = 10, CLIENT = 11, BAR = 12, BAR_FILL = 13, BAR_GLOW = 14, DIGIT = 15, PERCENT = 25, CELLS = 26;
	static final int RIDGES = 3;
	/** Empty border around each atlas cell, so linear filtering never reaches a neighbour. */
	private static final int GAP = 2;

	/** Sizes on a 1080-high screen. */
	static final float BRAND_SIZE = 176f, WORD_CAP = 60f, WORD_TRACK = .40f, CLIENT_CAP = 17f, CLIENT_TRACK = 1.15f;
	static final float BAR_W = 460f, BAR_H = 16f, BAR_INSET = 3f, DIGIT_CAP = 17f, DIGIT_TRACK = .26f;
	static final float MOON_SIZE = 96f;
	/** How far past the window's sides the ridges reach, for the parallax. */
	static final float OVERSCAN = 30f;
	static final float[] RIDGE_H = {460f, 420f, 230f};
	private static final float[] RIDGE_DETAIL = {.6f, 1f, 1f};
	private static final int MAX_RIDGE_W = 2560;

	final int width, height;
	/** Pixels per design unit (1 on a 1080-high window). */
	final float scale;
	final int[] cellX = new int[CELLS], cellY = new int[CELLS], cellW = new int[CELLS], cellH = new int[CELLS];
	int atlasW, atlasH;
	int[] atlas;
	final int[][] ridge = new int[RIDGES][];
	final int[] ridgeW = new int[RIDGES], ridgeH = new int[RIDGES];
	private final int[][] cells = new int[CELLS][];
	private final LoadingPalette palette;

	LoadingArt(int width, int height, LoadingPalette palette) {
		this.width = width;
		this.height = height;
		this.palette = palette;
		scale = scale(width, height);
		glow();
		dot();
		flake(FLAKE, 72, .040f, true);
		flake(FLAKE_FINE, 56, .046f, false);
		star();
		ring();
		shine();
		moon();
		brand();
		lettering();
		bar();
		pack();
		for (int i = 0; i < RIDGES; i++) {
			ridge(i);
		}
	}

	static float scale(int width, int height) {
		return Math.max(.3f, Math.min(width / 1500f, height / 1080f));
	}

	// --- atlas cells

	private int[] cell(int id, int w, int h) {
		cellW[id] = w;
		cellH[id] = h;
		return cells[id] = new int[w * h];
	}

	private static int even(float size) {
		return Math.max(2, 2 * (int) Math.ceil(size / 2f));
	}

	private static int white(float alpha) {
		return Math.round(255f * clamp(alpha)) << 24 | 0xFFFFFF;
	}

	private static int color(int rgb, float alpha) {
		return Math.round(255f * clamp(alpha)) << 24 | rgb & 0xFFFFFF;
	}

	private static float clamp(float v) {
		return v < 0f ? 0f : v > 1f ? 1f : v;
	}

	private void glow() {
		int n = 160;
		int[] px = cell(GLOW, n, n);
		for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
			float d = radius(x, y, n);
			float v = (float) Math.exp(-d * d * 4.6f) * (1f - Noise.smooth(.7f, 1f, d));
			px[y * n + x] = white(v + (Noise.hash(y * n + x) - .5f) / 255f);
		}
	}

	private void dot() {
		int n = 32;
		int[] px = cell(DOT, n, n);
		for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
			float d = radius(x, y, n);
			px[y * n + x] = white(.8f * (1f - Noise.smooth(.18f, .62f, d)) + .2f * (1f - Noise.smooth(.2f, 1f, d)));
		}
	}

	/** A six-armed snow crystal. */
	private void flake(int id, int n, float half, boolean rich) {
		int[] px = cell(id, n, n);
		float aa = 1.6f / n;
		for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
			float u = (x + .5f) / n * 2f - 1f, v = (y + .5f) / n * 2f - 1f;
			float r = (float) Math.sqrt(u * u + v * v);
			// Fold onto one half arm along x: twelve-fold symmetry.
			double sixth = Math.PI / 3;
			double a = Math.abs(Math.IEEEremainder(Math.atan2(v, u), sixth));
			float fx = r * (float) Math.cos(a), fy = r * (float) Math.sin(a);
			float d = Strokes.segment(fx, fy, 0, 0, .88f, 0);
			d = Math.min(d, Strokes.segment(fx, fy, .46f, 0, .64f, .27f));
			if (rich) {
				d = Math.min(d, Strokes.segment(fx, fy, .68f, 0, .81f, .17f));
				d = Math.min(d, Strokes.segment(fx, fy, .27f, 0, .27f, .155f));
			}
			float line = clamp((half - d) / aa + .5f);
			float halo = .16f * (float) Math.exp(-d * 11f) * (1f - Noise.smooth(.7f, 1f, r));
			px[y * n + x] = white(Math.max(line, halo));
		}
	}

	/** A glint: four fine rays around a bright core. */
	private void star() {
		int n = 96;
		int[] px = cell(STAR, n, n);
		for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
			float u = Math.abs((x + .5f) / n * 2f - 1f), v = Math.abs((y + .5f) / n * 2f - 1f);
			float r = (float) Math.sqrt(u * u + v * v);
			float rays = ray(u, v) + ray(v, u);
			float core = (float) Math.exp(-r * r * 95f) + .30f * (float) Math.exp(-r * r * 14f);
			px[y * n + x] = white((rays + core) * (1f - Noise.smooth(.8f, 1f, r)));
		}
	}

	private static float ray(float along, float across) {
		float left = Math.max(0f, 1f - along);
		float w = .012f + .055f * left * left;
		return left * left * (float) Math.exp(-(across * across) / (w * w));
	}

	private void ring() {
		int n = 384;
		int[] px = cell(RING, n, n);
		for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
			float d = radius(x, y, n);
			float edge = d - .90f;
			float v = edge > 0 ? (float) Math.exp(-edge * edge * 9000f) : .72f * (float) Math.exp(-edge * edge * 16000f) + .28f * (float) Math.exp(edge * 11f);
			px[y * n + x] = white(v * (1f - Noise.smooth(.95f, 1f, d)));
		}
	}

	/** The slanted light that sweeps along the progress bar. */
	private void shine() {
		int w = 128, h = even((BAR_H - 2 * BAR_INSET) * scale);
		int[] px = cell(SHINE, w, h);
		for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
			float d = ((x + .5f) / w * 2f - 1f) + ((y + .5f) / h - .5f) * .22f;
			px[y * w + x] = white((float) Math.exp(-d * d * 9f) * (1f - Noise.smooth(.7f, .88f, Math.abs(d))));
		}
	}

	private void moon() {
		int n = even(MOON_SIZE * scale);
		int[] px = cell(MOON, n, n);
		float aa = 2.4f / n;
		for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
			float u = (x + .5f) / n * 2f - 1f, v = (y + .5f) / n * 2f - 1f;
			float r = (float) Math.sqrt(u * u + v * v);
			float disc = clamp((.94f - r) / aa + .5f);
			float shadow = (float) Math.sqrt((u + .40f) * (u + .40f) + (v + .20f) * (v + .20f));
			float lit = Noise.smooth(.80f, .99f, shadow);
			float craters = .80f + .20f * Noise.at(u * 4f + 9f, v * 4f + 5f, 77) + .10f * (Noise.at(u * 9f, v * 9f, 78) - .5f);
			int c = LoadingPainter.shade(0xF7FBFF, craters);
			// The dark side is just visible: light from the Earth.
			px[y * n + x] = color(LoadingPainter.blend(0x9FB9D8, c, lit), disc * (.07f + .93f * lit));
		}
	}

	private void brand() {
		// Bigger than shown: it turns and breathes, and linear filtering then stays sharp.
		int n = Math.min(512, even(BRAND_SIZE * scale * 1.2f));
		int[] mark = BrandMark.raster(n);
		int[] px = cell(BRAND, n + 4, n + 4);
		for (int y = 0; y < n; y++) {
			System.arraycopy(mark, y * n, px, (y + 2) * (n + 4) + 2, n);
		}
	}

	private void lettering() {
		float cap = WORD_CAP * scale, stroke = cap * .125f;
		float pad = cap * .55f;
		int w = even(Strokes.width("ARCTIC", WORD_TRACK) * cap + 2 * pad), h = even(cap + 2 * pad); // i18n-ignore: the logo
		float[] mask = Strokes.mask("ARCTIC", WORD_TRACK, cap, stroke, pad, pad, w, h); // i18n-ignore: the logo
		int[] word = cell(WORD, w, h), glow = cell(WORD_GLOW, w, h);
		for (int y = 0; y < h; y++) {
			int c = LoadingPainter.blend(palette.text, palette.ice, Noise.smooth(pad + cap * .25f, pad + cap, y));
			for (int x = 0; x < w; x++) {
				word[y * w + x] = color(c, mask[y * w + x]);
			}
		}
		float[] soft = blur(blur(mask, w, h, cap * .16f), w, h, cap * .16f);
		for (int i = 0; i < soft.length; i++) {
			glow[i] = white(Math.min(1f, soft[i] * 1.5f));
		}
		cap = CLIENT_CAP * scale;
		pad = cap * .4f;
		w = even(Strokes.width("CLIENT", CLIENT_TRACK) * cap + 2 * pad); // i18n-ignore: the logo
		h = even(cap + 2 * pad);
		mask = Strokes.mask("CLIENT", CLIENT_TRACK, cap, Math.max(1.3f, cap * .13f), pad, pad, w, h); // i18n-ignore: the logo
		int[] client = cell(CLIENT, w, h);
		for (int i = 0; i < mask.length; i++) {
			client[i] = white(mask[i]);
		}
		cap = DIGIT_CAP * scale;
		pad = cap * .25f;
		for (int i = 0; i <= 10; i++) {
			String text = i == 10 ? "%" : String.valueOf(i);
			w = even(Strokes.width(text, 0) * cap + 2 * pad);
			h = even(cap + 2 * pad);
			mask = Strokes.mask(text, 0, cap, Math.max(1.3f, cap * .13f), (w - Strokes.width(text, 0) * cap) / 2f, pad, w, h);
			int[] digit = cell(DIGIT + i, w, h);
			for (int k = 0; k < mask.length; k++) {
				digit[k] = white(mask[k]);
			}
		}
	}

	private void bar() {
		int w = even(BAR_W * scale), h = even(BAR_H * scale);
		int[] glass = cell(BAR, w, h);
		for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
			float d = pill(x + .5f, y + .5f, w, h);
			float inside = clamp(.5f - d);
			float v = (y + .5f) / h;
			float rim = clamp(1.25f * scale + .5f + d) * inside;
			float frost = .13f + .10f * (1f - v) + .05f * Noise.at(x * .09f / scale, y * .30f / scale, 91);
			// Dark glass keeps the bar readable over snow; the rim catches the light from above.
			int body = LoadingPainter.blend(0x07101F, 0xCFE8FF, frost);
			int lit = LoadingPainter.blend(0x6F93B8, 0xF2FAFF, 1f - v);
			glass[y * w + x] = color(LoadingPainter.blend(body, lit, rim * (.35f + .45f * (1f - v))), inside * (.66f + .28f * rim));
		}
		float inset = BAR_INSET * scale;
		int fw = even(w - 2 * inset), fh = even(h - 2 * inset);
		int[] fill = cell(BAR_FILL, fw, fh);
		for (int y = 0; y < fh; y++) for (int x = 0; x < fw; x++) {
			float u = (x + .5f) / fw, v = (y + .5f) / fh;
			int c = LoadingPainter.blend(LoadingPainter.blend(palette.auroraHigh, palette.accent, Noise.smooth(0f, .55f, u)), palette.ice, Noise.smooth(.5f, 1f, u));
			c = LoadingPainter.blend(c, 0xFFFFFF, .38f * (1f - Noise.smooth(.05f, .55f, v)));
			c = LoadingPainter.shade(c, 1f - .16f * Noise.smooth(.55f, 1f, v));
			fill[y * fw + x] = color(c, clamp(.5f - pill(x + .5f, y + .5f, fw, fh)));
		}
		float spread = 26f * scale;
		int gw = even(w / 2f + spread), gh = even(h / 2f + spread);
		int[] glow = cell(BAR_GLOW, gw, gh);
		for (int y = 0; y < gh; y++) for (int x = 0; x < gw; x++) {
			// Half resolution: it is only a blur.
			float d = pill((x + .5f) * 2f - spread, (y + .5f) * 2f - spread, w, h) / spread;
			glow[y * gw + x] = white(d <= 0 ? 1f : (float) Math.exp(-d * d * 5f) * (1f - Noise.smooth(.7f, 1f, d)));
		}
	}

	/** Distance to a pill filling w×h, negative inside. */
	private static float pill(float x, float y, float w, float h) {
		float r = h / 2f;
		float dx = Math.max(0f, Math.abs(x - w / 2f) - (w / 2f - r)), dy = y - r;
		return (float) Math.sqrt(dx * dx + dy * dy) - r;
	}

	private static float radius(int x, int y, int n) {
		float u = (x + .5f) / n * 2f - 1f, v = (y + .5f) / n * 2f - 1f;
		return (float) Math.sqrt(u * u + v * v);
	}

	private static float[] blur(float[] in, int w, int h, float radius) {
		int r = Math.max(1, Math.round(radius));
		float[] mid = new float[in.length], out = new float[in.length];
		for (int y = 0; y < h; y++) {
			float sum = 0;
			for (int x = -r; x < w; x++) {
				sum += x + r < w ? in[y * w + x + r] : 0f;
				sum -= x - r - 1 >= 0 ? in[y * w + x - r - 1] : 0f;
				if (x >= 0) {
					mid[y * w + x] = sum / (2 * r + 1);
				}
			}
		}
		for (int x = 0; x < w; x++) {
			float sum = 0;
			for (int y = -r; y < h; y++) {
				sum += y + r < h ? mid[(y + r) * w + x] : 0f;
				sum -= y - r - 1 >= 0 ? mid[(y - r - 1) * w + x] : 0f;
				if (y >= 0) {
					out[y * w + x] = sum / (2 * r + 1);
				}
			}
		}
		return out;
	}

	/** Shelves, tallest cells first. */
	private void pack() {
		Integer[] order = new Integer[CELLS];
		int widest = 0;
		for (int i = 0; i < CELLS; i++) {
			order[i] = i;
			widest = Math.max(widest, cellW[i]);
		}
		java.util.Arrays.sort(order, (a, b) -> cellH[b] - cellH[a]);
		atlasW = Math.max(768, widest + 2 * GAP);
		int x = GAP, y = GAP, shelf = 0;
		for (int id : order) {
			if (x + cellW[id] + GAP > atlasW) {
				x = GAP;
				y += shelf + GAP;
				shelf = 0;
			}
			cellX[id] = x;
			cellY[id] = y;
			x += cellW[id] + GAP;
			shelf = Math.max(shelf, cellH[id]);
		}
		atlasH = y + shelf + GAP;
		atlas = new int[atlasW * atlasH];
		// Transparent white, not black: no dark fringe where filtering meets the border.
		java.util.Arrays.fill(atlas, 0x00FFFFFF);
		for (int id = 0; id < CELLS; id++) {
			for (int row = 0; row < cellH[id]; row++) {
				System.arraycopy(cells[id], row * cellW[id], atlas, (cellY[id] + row) * atlasW + cellX[id], cellW[id]);
			}
			cells[id] = null;
		}
	}

	// --- mountains

	private void ridge(int layer) {
		float detail = RIDGE_DETAIL[layer];
		float full = width + 2f * OVERSCAN * scale;
		detail = Math.min(detail, MAX_RIDGE_W / full);
		int w = Math.max(2, Math.round(full * detail)), h = Math.max(2, Math.round(RIDGE_H[layer] * scale * detail));
		float unit = scale * detail;
		int[] px = new int[w * h];
		// The ridge line in pixels from the top, four samples per column for smooth steep edges.
		int sub = 4;
		float[] line = new float[(w + 1) * sub];
		for (int i = 0; i < line.length; i++) {
			float x = (i + .5f) / sub / unit;
			line[i] = h - unit * (layer == 2 ? treeLine(x, w / unit) : peaks(layer, x, w / unit));
		}
		for (int x = 0; x < w; x++) {
			float ux = (x + .5f) / unit;
			float mean = 0;
			for (int k = 0; k < sub; k++) {
				mean += line[x * sub + k] / sub;
			}
			float slope = line[Math.min(line.length - 1, x * sub + 6)] - line[Math.max(0, x * sub - 3)];
			// The moon is on the right: sides falling to the right are lit.
			float facing = clamp(.5f + slope / (3.2f * unit) * .5f);
			for (int y = Math.max(0, (int) mean - (int) (12 * unit) - 2); y < h; y++) {
				float cover = 0;
				for (int k = 0; k < sub; k++) {
					cover += clamp(y + 1 - line[x * sub + k]) / sub;
				}
				if (cover <= 0f) {
					continue;
				}
				float depth = Math.max(0f, (y + .5f - mean) / unit);
				px[y * w + x] = color(layer == 2 ? forest(ux, depth, facing) : rock(layer, ux, depth, (h - y) / (float) h, facing), cover);
			}
		}
		// Color under the see-through edge, so filtering does not darken it.
		for (int x = 0; x < w; x++) {
			int below = 0;
			for (int y = h - 1; y >= 0; y--) {
				if (px[y * w + x] >>> 24 != 0) {
					below = px[y * w + x] & 0xFFFFFF;
				} else {
					px[y * w + x] = below;
				}
			}
		}
		ridge[layer] = px;
		ridgeW[layer] = w;
		ridgeH[layer] = h;
	}

	/** Straight-sided 1D noise: rock, not hills. */
	private static float crag(float x, int seed) {
		int i = (int) Math.floor(x);
		float a = Noise.hash(i + seed * 7919), b = Noise.hash(i + 1 + seed * 7919);
		return a + (b - a) * (x - i);
	}

	private static float peaks(int layer, float x, float span) {
		float length = layer == 0 ? 150f : 235f;
		int seed = layer == 0 ? 61 : 83;
		float h = 0, amp = 1f, sum = 0;
		for (int o = 0; o < 6; o++) {
			h += amp * crag(x / length + o * 3.7f, seed + o);
			sum += amp;
			amp *= .46f;
			length *= .47f;
		}
		h /= sum;
		// Lower in the middle, where the progress bar is.
		float side = Math.min(1f, Math.abs(x / span - .5f) * 2f);
		float frame = layer == 0 ? .74f + .26f * side : .42f + .58f * Noise.smooth(.1f, .95f, side);
		float high = layer == 0 ? 90f + 560f * h * h * frame + 40f * h : 50f + 560f * h * h * frame + 30f * h;
		// The tallest peaks bend off below the top of the picture.
		float limit = RIDGE_H[layer] - 8f, knee = limit * .72f;
		return high < knee ? high : knee + (limit - knee) * (1f - (float) Math.exp(-(high - knee) / (limit - knee)));
	}

	private int rock(int layer, float x, float depth, float elevation, float facing) {
		// Gullies run down the slope both ways; where they cross, the face catches or loses the light.
		float a = crag((x - depth * .62f) / 27f, 101 + layer) * .6f + crag((x - depth * .5f) / 9f, 107) * .4f;
		float b = crag((x + depth * .62f) / 31f, 103 + layer) * .6f + crag((x + depth * .5f) / 11f, 109) * .4f;
		float light = clamp(.5f + (a - b) * 1.5f + (facing - .5f) * .5f * (float) Math.exp(-depth / 40f));
		int base = layer == 0 ? palette.ridgeFar : palette.ridgeMid;
		int rock = LoadingPainter.shade(base, .72f + .5f * light);
		// Snow lies thick near the peaks and thins out down the gullies into bare rock.
		float reach = 16f + (layer == 0 ? 190f : 230f) * Noise.smooth(.12f, .85f, elevation);
		float bare = .62f * (light > .5f ? b : a) + .38f * crag(x / 4.5f, 113) * Noise.smooth(4f, 40f, depth);
		float snow = Noise.smooth(-.10f, .14f, 1f - depth / reach - bare * 1.15f + .22f * (float) Math.exp(-depth / 7f));
		int cap = LoadingPainter.blend(LoadingPainter.blend(base, palette.snow, .34f), palette.snow, .08f + .84f * light);
		float strength = layer == 0 ? .55f : .82f;
		int c = LoadingPainter.blend(rock, cap, snow * strength);
		// The crisp moonlit rim along the ridge.
		float rim = (float) Math.exp(-depth * depth / 3.2f) * (.30f + .70f * facing);
		c = LoadingPainter.blend(c, 0xF4FBFF, rim * (layer == 0 ? .5f : .85f));
		// Mist gathers in the valleys.
		float mist = Noise.smooth(.62f, .0f, elevation);
		return LoadingPainter.blend(c, layer == 0 ? palette.horizon : palette.ridgeMid, mist * (layer == 0 ? .75f : .6f));
	}

	private static float treeLine(float x, float span) {
		float side = Math.min(1f, Math.abs(x / span - .5f) * 2f);
		float ground = 34f + 62f * Noise.smooth(.15f, 1f, side) * (.55f + .75f * Noise.at(x / 260f, 131)) + 12f * Noise.at(x / 70f, 133);
		float top = ground;
		float spacing = 17f;
		int cell = (int) Math.floor(x / spacing);
		for (int i = cell - 2; i <= cell + 2; i++) {
			float at = (i + .15f + .7f * Noise.hash(i * 31 + 5)) * spacing;
			float grove = Noise.at(at / 150f, 137);
			if (Noise.hash(i * 17 + 3) > .25f + .95f * grove * (.35f + .65f * side)) {
				continue;
			}
			float tall = (26f + 46f * Noise.hash(i * 13 + 7)) * (.55f + .45f * side);
			float half = tall * .23f;
			float d = Math.abs(x - at) / half;
			if (d < 1f) {
				// Boughs: each step out drops, then runs level.
				float steps = d * 5f;
				float bough = ((int) steps + Noise.smooth(.0f, .55f, steps - (int) steps)) / 5f;
				top = Math.max(top, ground - 4f + tall * (1f - bough));
			}
		}
		return top;
	}

	private int forest(float x, float depth, float facing) {
		float rim = (float) Math.exp(-depth * depth / 5f) * (.22f + .78f * facing);
		float powder = .10f * Noise.at(x / 9f, depth / 5f, 151) * (float) Math.exp(-depth / 30f);
		int c = LoadingPainter.shade(palette.ridgeNear, 1.15f - .35f * clamp(depth / 120f));
		return LoadingPainter.blend(c, palette.snow, clamp(rim * .62f + powder));
	}
}
