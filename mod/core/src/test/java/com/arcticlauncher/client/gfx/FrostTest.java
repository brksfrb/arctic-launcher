package com.arcticlauncher.client.gfx;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FrostTest {
	private static int alpha(int[] p, int n, int x, int y) {
		return p[y * n + x] >>> 24;
	}

	@Test
	void sameCrystalsEveryTime() {
		assertArrayEquals(Frost.raster(24, 8), Frost.raster(24, 8));
		assertEquals(96 * 96, Frost.raster(24, 8).length);
	}

	@Test
	void middleIsClearAndCornersAreRounded() {
		int c = 32, n = 4 * c;
		int[] p = Frost.raster(c, 10);
		for (int y = c; y < 3 * c; y++) {
			for (int x = c; x < 3 * c; x++) {
				assertEquals(0, alpha(p, n, x, y), "middle at " + x + "," + y);
			}
		}
		// Outside the rounded corner nothing is drawn, so the ice never pokes past the panel.
		assertEquals(0, alpha(p, n, 0, 0));
		assertEquals(0, alpha(p, n, n - 1, 0));
		assertEquals(0, alpha(p, n, 0, n - 1));
		assertEquals(0, alpha(p, n, n - 1, n - 1));
	}

	@Test
	void thickestInTheCorners() {
		int c = 40, n = 4 * c, q = c / 2;
		int[] p = Frost.raster(c, 6);
		long corner = 0, edge = 0;
		for (int y = 0; y < q; y++) {
			for (int x = 0; x < q; x++) {
				corner += alpha(p, n, x + 2, y + 2);
				edge += alpha(p, n, 2 * c - q / 2 + x, y + 2);
			}
		}
		assertTrue(corner > edge * 1.3, "corner " + corner + " edge " + edge);
		assertTrue(edge > 0, "the edges are frosted too");
	}

	@Test
	void edgeBandsRepeatWithoutASeam() {
		int c = 32, n = 4 * c;
		int[] p = Frost.raster(c, 6);
		// The band is drawn again and again: its last column meets its first.
		double seam = 0, inside = 0;
		for (int y = 0; y < c; y++) {
			seam += Math.abs(alpha(p, n, 3 * c - 1, y) - alpha(p, n, c, y));
			for (int x = c; x < 3 * c - 1; x++) inside += Math.abs(alpha(p, n, x, y) - alpha(p, n, x + 1, y));
		}
		inside /= 2 * c - 1;
		assertTrue(seam <= inside * 2.5 + c, "seam " + seam + " vs " + inside);
	}

	@Test
	void crispRimAndClearInsideNotAHaze() {
		for (int c : new int[] {24, 68}) {
			int n = 4 * c;
			int[] p = Frost.raster(c, 8);
			// Along the middle of the top band: a bright crust on the rim, next to nothing past halfway in.
			long rim = 0, inner = 0, innerPixels = 0;
			for (int x = c; x < 3 * c; x++) {
				rim += alpha(p, n, x, 0);
				for (int y = c / 2; y < c; y++, innerPixels++) inner += alpha(p, n, x, y);
			}
			assertTrue(rim / (2 * c) > 130, c + ": rim " + rim / (2 * c));
			assertTrue(inner / (double) innerPixels < 22, c + ": inside " + inner / (double) innerPixels);
			// Crystals, not fog: what is there is mostly either strong or nothing.
			int faint = 0, total = 0;
			for (int y = 0; y < c; y++) {
				for (int x = c; x < 3 * c; x++) {
					int a = alpha(p, n, x, y);
					if (a == 0) continue;
					total++;
					if (a < 40) faint++;
				}
			}
			assertTrue(faint < total * 0.75, c + ": faint " + faint + " of " + total);
		}
	}

	@Test
	void cornerSizesSnapToFewTextures() {
		assertEquals(0, Frost.cornerPixels(2, 2f, 400, 400), "too small to frost");
		assertEquals(24, Frost.cornerPixels(13, 2f, 400, 400));
		assertEquals(Frost.MAX, Frost.cornerPixels(200, 3f, 4000, 4000));
		assertEquals(20, Frost.cornerPixels(34, 2f, 400, 40), "never more than half the shape");
		for (int g = 1; g < 60; g++) assertEquals(0, Frost.cornerPixels(g, 2.5f, 900, 900) % Frost.STEP);
	}

	@Test
	void bakedRimMatchesTheNineSlices() {
		int c = 24, n = 4 * c, w = 216, h = 160;
		int[] nine = Frost.raster(c, 8);
		int[] whole = Frost.bake(nine, c, w, h);
		assertEquals(w * h, whole.length);
		for (int y = 0; y < c; y++) {
			for (int x = 0; x < c; x++) {
				assertEquals(nine[y * n + x], whole[y * w + x]);
				assertEquals(nine[(3 * c + y) * n + 3 * c + x], whole[(h - c + y) * w + w - c + x]);
			}
		}
		// The band starts where the corner's texture continues, and the middle stays clear.
		assertEquals(nine[5 * n + c], whole[5 * w + c]);
		assertEquals(0, whole[(h / 2) * w + w / 2]);
		assertEquals(0, whole[0], "rounded off");
	}

	@Test
	void tooSmallDrawsNothing() {
		int[] calls = {0};
		Gfx g = (Gfx) java.lang.reflect.Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class},
				(proxy, method, args) -> {
					if (method.getName().equals("pixelScale")) return 1f;
					calls[0]++;
					return null;
				});
		Frost.rim(g, 0, 0, 10, 10, 13, 4, 0xFFFFFFFF);
		assertEquals(0, calls[0]);
	}
}
