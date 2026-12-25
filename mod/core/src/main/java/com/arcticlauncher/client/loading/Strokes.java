package com.arcticlauncher.client.loading;

/**
 * The loading screen's lettering, drawn as even strokes from their distance field. The game's fonts are not
 * loaded yet at startup and are replaced during a reload, so none of this may come from them.
 * Letters are 1 high, y down; a segment is x0 y0 x1 y1 and an arc cx cy r from to (degrees, clockwise).
 */
final class Strokes {
	private static final float TIGHT = .02f;

	private final float width;
	private final float[][] parts;

	private Strokes(float width, float[]... parts) {
		this.width = width;
		this.parts = parts;
	}

	private static float[] line(float... p) {
		return p;
	}

	private static float[] arc(float cx, float cy, float r, float from, float to) {
		return new float[] {cx, cy, r, (float) Math.toRadians(from), (float) Math.toRadians(to)};
	}

	private static final Strokes[] DIGITS = {
			new Strokes(.60f, arc(.3f, .3f, .3f, 180, 360), arc(.3f, .7f, .3f, 0, 180), line(0, .3f, 0, .7f), line(.6f, .3f, .6f, .7f)),
			new Strokes(.34f, line(.04f, .2f, .3f, 0), line(.3f, 0, .3f, 1)),
			new Strokes(.60f, arc(.3f, .3f, .3f, 190, 402), line(.523f, .5f, 0, 1), line(0, 1, .6f, 1)),
			new Strokes(.56f, arc(.27f, .24f, .24f, 200, 450), arc(.27f, .74f, .26f, 270, 520)),
			new Strokes(.64f, line(.44f, 0, 0, .7f), line(0, .7f, .64f, .7f), line(.46f, .42f, .46f, 1)),
			new Strokes(.60f, line(.54f, 0, .1f, 0), line(.1f, 0, .06f, .46f), arc(.28f, .69f, .31f, 226, 512)),
			new Strokes(.60f, arc(.3f, .7f, .3f, 0, 360), line(.046f, .541f, .383f, 0)),
			new Strokes(.58f, line(0, 0, .58f, 0), line(.58f, 0, .2f, 1)),
			new Strokes(.56f, arc(.28f, .24f, .24f, 0, 360), arc(.28f, .73f, .27f, 0, 360)),
			new Strokes(.60f, arc(.3f, .3f, .3f, 0, 360), line(.554f, .459f, .217f, 1)),
	};
	private static final Strokes PERCENT = new Strokes(.92f, arc(.17f, .2f, .17f, 0, 360), arc(.75f, .8f, .17f, 0, 360), line(.74f, 0, .18f, 1));

	private static Strokes of(char c) {
		switch (c) {
			case 'A': return new Strokes(.84f, line(0, 1, .42f, 0), line(.42f, 0, .84f, 1), line(.17f, .68f, .67f, .68f));
			case 'R': return new Strokes(.64f, line(0, 0, 0, 1), line(0, 0, .36f, 0), arc(.36f, .275f, .275f, 270, 450), line(.36f, .55f, 0, .55f),
					line(.33f, .55f, .64f, 1));
			case 'C': return new Strokes(.86f, arc(.5f, .5f, .5f, 47, 313));
			case 'T': return new Strokes(.72f, line(0, 0, .72f, 0), line(.36f, 0, .36f, 1));
			case 'I': return new Strokes(0f, line(0, 0, 0, 1));
			case 'L': return new Strokes(.52f, line(0, 0, 0, 1), line(0, 1, .52f, 1));
			case 'E': return new Strokes(.56f, line(0, 0, 0, 1), line(0, 0, .56f, 0), line(0, .5f, .48f, .5f), line(0, 1, .56f, 1));
			case 'N': return new Strokes(.68f, line(0, 1, 0, 0), line(0, 0, .68f, 1), line(.68f, 1, .68f, 0));
			case '%': return PERCENT;
			default: return DIGITS[c - '0'];
		}
	}

	/** How wide the text is, for letters 1 high. */
	static float width(String text, float tracking) {
		float w = 0;
		for (int i = 0; i < text.length(); i++) {
			w += of(text.charAt(i)).width + (i == 0 ? 0 : tracking);
		}
		return w;
	}

	/** Coverage (0 to 1) of the text with letters {@code cap} pixels high, their top left at (x, y) in a w×h mask. */
	static float[] mask(String text, float tracking, float cap, float stroke, float x, float y, int w, int h) {
		float[] out = new float[w * h];
		float half = stroke / 2f;
		float pen = x;
		for (int i = 0; i < text.length(); i++) {
			Strokes letter = of(text.charAt(i));
			int x0 = Math.max(0, (int) (pen - stroke - 1)), x1 = Math.min(w, (int) (pen + letter.width * cap + stroke + 2));
			int y0 = Math.max(0, (int) (y - stroke - 1)), y1 = Math.min(h, (int) (y + cap + stroke + 2));
			for (int py = y0; py < y1; py++) {
				for (int px = x0; px < x1; px++) {
					float d = letter.distance((px + .5f - pen) / cap, (py + .5f - y) / cap) * cap;
					float cover = Math.max(0f, Math.min(1f, half - d + .5f));
					out[py * w + px] = Math.max(out[py * w + px], cover);
				}
			}
			pen += (letter.width + tracking) * cap;
		}
		return out;
	}

	private float distance(float x, float y) {
		float best = Float.MAX_VALUE;
		for (float[] p : parts) {
			best = Math.min(best, p.length == 4 ? segment(x, y, p[0], p[1], p[2], p[3]) : arcDistance(x, y, p));
		}
		return best;
	}

	static float segment(float x, float y, float x0, float y0, float x1, float y1) {
		float dx = x1 - x0, dy = y1 - y0;
		float t = Math.max(0f, Math.min(1f, ((x - x0) * dx + (y - y0) * dy) / Math.max(1e-9f, dx * dx + dy * dy)));
		return length(x - x0 - dx * t, y - y0 - dy * t);
	}

	private static float arcDistance(float x, float y, float[] p) {
		float dx = x - p[0], dy = y - p[1];
		float turn = (float) (Math.PI * 2);
		float angle = (float) Math.atan2(dy, dx);
		while (angle < p[3] - TIGHT) {
			angle += turn;
		}
		if (angle <= p[4] + TIGHT) {
			return Math.abs(length(dx, dy) - p[2]);
		}
		float a = length(dx - p[2] * (float) Math.cos(p[3]), dy - p[2] * (float) Math.sin(p[3]));
		float b = length(dx - p[2] * (float) Math.cos(p[4]), dy - p[2] * (float) Math.sin(p[4]));
		return Math.min(a, b);
	}

	private static float length(float x, float y) {
		return (float) Math.sqrt(x * x + y * y);
	}
}
