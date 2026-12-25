package com.arcticlauncher.client.loading;

/**
 * The night sky with its aurora, painted into a small picture that the renderer stretches over the screen
 * with linear filtering: soft light on every game version, without a shader. Runs on the painter thread;
 * nothing is allocated per frame.
 */
final class AuroraSky {
	static final int W = 288, H = 162;
	private static final int PROFILE = 128;
	/** Part of the profile below the ribbon's lower edge, where the light stops quickly. */
	private static final float UNDER = .10f;
	/** Per ribbon: lower edge (share of the height), sway, height, strength, drift speed, violet share. */
	private static final float[][] RIBBONS = {
			{.33f, .060f, .34f, .80f, .70f, 1.0f},
			{.52f, .085f, .56f, 1.40f, 1.00f, .85f},
			{.43f, .070f, .44f, 1.05f, -.80f, 1.0f},
			{.60f, .045f, .34f, .60f, 1.30f, .65f},
	};

	private final float[] base = new float[W * H * 3];
	private final float[] light = new float[W * H * 3];
	/** Light by height within each ribbon: r, g, b. */
	private final float[] profile = new float[RIBBONS.length * PROFILE * 3];
	private final float[] dither = new float[W * H];

	AuroraSky(LoadingPalette p) {
		for (int y = 0; y < H; y++) {
			float v = (y + .5f) / H;
			for (int x = 0; x < W; x++) {
				float u = (x + .5f) / W;
				int at = (y * W + x) * 3;
				// A faint band of far stars and dust across the sky.
				float band = (float) Math.exp(-sq((v - .55f + u * .5f) / .16f));
				float dust = .4f * Noise.at(u * 7f, v * 6f, 3) + .35f * Noise.at(u * 17f, v * 13f, 4) + .25f * Noise.at(u * 41f, v * 29f, 5);
				float haze = band * Math.max(0f, dust - .3f) * .16f;
				float edge = 1f - .42f * Noise.smooth(.35f, .95f, (float) Math.sqrt(sq((u - .5f) * 1.25f) + sq((v - .48f) * .95f)));
				for (int c = 0; c < 3; c++) {
					float top = channel(p.skyTop, c), mid = channel(p.skyMid, c), low = channel(p.horizon, c);
					float sky = v < .42f ? mix(top, mid, Noise.smooth(0f, .42f, v)) : mix(mid, low, Noise.smooth(.38f, .78f, v));
					base[at + c] = (sky + haze * channel(p.muted, c)) * edge;
				}
				// Interleaved gradient noise: hides the steps between the sky's few dark shades.
				float n = 52.9829189f * frac(.06711056f * x + .00583715f * y);
				dither[y * W + x] = frac(n);
			}
		}
		for (int r = 0; r < RIBBONS.length; r++) {
			float violet = RIBBONS[r][5];
			for (int i = 0; i < PROFILE; i++) {
				float d = i / (float) (PROFILE - 1) * (1f + UNDER) - UNDER;
				float glow;
				if (d < 0f) {
					glow = sq(1f + d / UNDER);
				} else {
					glow = .40f * (float) Math.exp(-d * 9f) + .60f * sq(1f - d);
					glow *= 1f - Noise.smooth(.75f, 1f, d);
				}
				float toMid = Noise.smooth(.04f, .30f, d), toHigh = Noise.smooth(.18f, .55f, d) * violet;
				for (int c = 0; c < 3; c++) {
					float color = mix(mix(channel(p.auroraLow, c), channel(p.auroraMid, c), toMid), channel(p.auroraHigh, c), toHigh);
					profile[(r * PROFILE + i) * 3 + c] = color * glow * (1f + .75f * toHigh);
				}
			}
		}
	}

	/** The sky at {@code t} seconds. */
	void paint(double t, int[] out) {
		System.arraycopy(base, 0, light, 0, light.length);
		for (int r = 0; r < RIBBONS.length; r++) {
			ribbon(r, t);
		}
		for (int i = 0, k = 0; i < W * H; i++, k += 3) {
			float n = dither[i];
			out[i] = 0xFF000000 | tone(light[k], n) << 16 | tone(light[k + 1], n) << 8 | tone(light[k + 2], n);
		}
	}

	private void ribbon(int r, double t) {
		float[] s = RIBBONS[r];
		// Kept small so the float noise stays smooth however long the game takes.
		float time = (float) (t % 4096.0) * s[4];
		for (int x = 0; x < W; x++) {
			float u = (x + .5f) / W;
			float warp = u + .035f * sin(u * 9f + time * .21f + r * 2.1f) + .015f * sin(u * 23f - time * .33f + r);
			float edge = s[0] + s[1] * (.62f * sin(warp * 5.6f + time * .16f + r * 1.9f) + .38f * sin(warp * 13f - time * .12f + r * 4.3f));
			float patch = Noise.smooth(.22f, .78f, Noise.at(warp * 2.6f + time * .045f + r * 17f, 11 + r));
			// Curtain folds: fine vertical rays that slide along the ribbon.
			float rays = .38f + .62f * Noise.at(warp * 38f + time * .5f, 23 + r);
			rays *= .72f + .28f * Noise.at(warp * 96f - time * .9f, 31 + r);
			float strength = s[3] * (.16f + .84f * patch) * rays * (.88f + .12f * sin(time * .7f + u * 4f + r)) * .92f;
			float height = s[2] * (.50f + .80f * Noise.at(warp * 6f - time * .08f, 41 + r)) * (.62f + .55f * rays);
			float from = edge + height * UNDER, to = edge - height;
			int y0 = Math.max(0, (int) (to * H)), y1 = Math.min(H - 1, (int) (from * H) + 1);
			float step = (PROFILE - 1) / ((from - to) * H);
			for (int y = y0; y <= y1; y++) {
				float at = (from * H - y - .5f) * step;
				if (at < 0f || at >= PROFILE - 1) {
					continue;
				}
				int i = (int) at;
				float f = at - i;
				int p = (r * PROFILE + i) * 3, k = (y * W + x) * 3;
				light[k] += (profile[p] + (profile[p + 3] - profile[p]) * f) * strength;
				light[k + 1] += (profile[p + 1] + (profile[p + 4] - profile[p + 1]) * f) * strength;
				light[k + 2] += (profile[p + 2] + (profile[p + 5] - profile[p + 2]) * f) * strength;
			}
		}
	}

	/** Bright light rolls off instead of clipping, so overlapping ribbons keep their color. */
	private static int tone(float c, float dither) {
		float v = c < .6f ? c : .6f + .4f * (1f - 1f / (1f + (c - .6f) * 2.5f));
		int out = (int) (v * 255f + dither);
		return out > 255 ? 255 : out;
	}

	private static float channel(int argb, int c) {
		return (argb >>> 16 - 8 * c & 255) / 255f;
	}

	private static float mix(float a, float b, float t) {
		return a + (b - a) * t;
	}

	private static float sq(float v) {
		return v * v;
	}

	private static float frac(float v) {
		return v - (float) Math.floor(v);
	}

	private static float sin(float v) {
		return (float) Math.sin(v);
	}
}
