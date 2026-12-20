package com.arcticlauncher.client.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.arcticlauncher.client.config.CrosshairConfig;
import com.arcticlauncher.client.gfx.Gfx;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** The crosshair and the attack range brackets must share one exact center. */
class CrosshairCenterTest {
	private static final int OUTLINE = 0xA0000000;
	private static final int COLOR = 0xFF123456;

	/** Fills of one colour, as {x0, y0, x1, y1}. */
	private static List<int[]> fills(Consumer<Gfx> draw, int color) {
		final List<int[]> out = new ArrayList<int[]>();
		Gfx g = (Gfx) java.lang.reflect.Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class},
				(proxy, method, args) -> {
					if (method.getName().equals("fill") && (Integer) args[4] == color) {
						out.add(new int[] {(Integer) args[0], (Integer) args[1], (Integer) args[2], (Integer) args[3]});
					}
					return null;
				});
		draw.accept(g);
		return out;
	}

	/** Twice the center of everything drawn: {x, y} (an integer even for pixel edges, odd for pixels). */
	private static int[] doubledCenter(List<int[]> rects) {
		int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
		for (int[] r : rects) {
			x0 = Math.min(x0, r[0]);
			y0 = Math.min(y0, r[1]);
			x1 = Math.max(x1, r[2]);
			y1 = Math.max(y1, r[3]);
		}
		return new int[] {x0 + x1, y0 + y1};
	}

	private static CrosshairConfig config(String style, int thickness, int size, int gap, boolean outline) {
		CrosshairConfig c = new CrosshairConfig();
		c.enabled = true;
		c.style = style;
		c.thickness = thickness;
		c.size = size;
		c.gap = gap;
		c.outline = outline;
		c.color = COLOR;
		return c;
	}

	/** The brackets' pass of one colour (the middle, or the outline), through the public decision. */
	private static int[] bracketsCenter(CrosshairConfig c, int[] image, int w, int h, boolean atHalf, int paint) {
		return doubledCenter(fills(g -> Crosshair.range(g, c, image, w, h, atHalf, COLOR), paint));
	}

	@Test
	void bracketsShareTheCenterOfEveryCrosshair() {
		for (String style : new String[] {"cross", "dot", "circle", "cross-dot", "image"}) {
			for (int thickness = 1; thickness <= 5; thickness++) {
				for (int size : new int[] {3, 4, 5, 8}) {
					for (int gap : new int[] {0, 1, 2, 3}) {
						for (boolean outline : new boolean[] {false, true}) {
							CrosshairConfig c = config(style, thickness, size, gap, outline);
							for (int w : new int[] {426, 427, 640, 854}) {
								for (int h : new int[] {240, 241, 480, 539}) {
									// "image" without a picture is the cross; render() and range() agree on it.
									int[] shape = doubledCenter(fills(g -> Crosshair.render(g, c, w / 2, h / 2), COLOR));
									for (boolean atHalf : new boolean[] {false, true}) {
										int[] brackets = bracketsCenter(c, null, w, h, atHalf, COLOR);
										String what = style + " t" + thickness + " size" + size + " gap" + gap + " on " + w + "x" + h;
										assertEquals(shape[0], brackets[0], what);
										assertEquals(shape[1], brackets[1], what);
										// Same offset from the middle on both axes: no left/right or up/down bias.
										assertEquals(shape[0] - 2 * (w / 2), shape[1] - 2 * (h / 2), what);
									}
								}
							}
						}
					}
				}
			}
		}
	}

	@Test
	void outlinePassIsSymmetricAroundTheSameCenter() {
		for (String style : new String[] {"cross", "dot", "circle", "cross-dot"}) {
			for (int thickness = 1; thickness <= 4; thickness++) {
				CrosshairConfig c = config(style, thickness, 5, 2, true);
				for (int w : new int[] {426, 427}) {
					for (int h : new int[] {240, 241}) {
						String what = style + " t" + thickness + " on " + w + "x" + h;
						int[] shape = doubledCenter(fills(g -> Crosshair.render(g, c, w / 2, h / 2), COLOR));
						int[] shapeOutline = doubledCenter(fills(g -> Crosshair.render(g, c, w / 2, h / 2), OUTLINE));
						// The outline only grows each shape by a pixel all round, so it keeps the center.
						assertEquals(shape[0], shapeOutline[0], what);
						assertEquals(shape[1], shapeOutline[1], what);
						int[] brackets = bracketsCenter(c, null, w, h, false, COLOR);
						int[] bracketsOutline = bracketsCenter(c, null, w, h, false, OUTLINE);
						assertEquals(brackets[0], bracketsOutline[0], what);
						assertEquals(brackets[1], bracketsOutline[1], what);
						assertEquals(shapeOutline[0], bracketsOutline[0], what);
						assertEquals(shapeOutline[1], bracketsOutline[1], what);
					}
				}
			}
		}
	}

	@Test
	void pictureCrosshairParityPerAxis() {
		CrosshairConfig c = config("image", 1, 5, 2, false);
		assertEquals(3, Crosshair.evenAxes(c, new int[] {32, 32}));
		assertEquals(0, Crosshair.evenAxes(c, new int[] {15, 9}));
		assertEquals(1, Crosshair.evenAxes(c, new int[] {16, 15}));
		assertEquals(2, Crosshair.evenAxes(c, new int[] {15, 16}));
		for (int iw = 1; iw <= 32; iw++) {
			for (int ih = 1; ih <= 32; ih++) {
				int[] size = {iw, ih};
				for (int w : new int[] {426, 427}) {
					for (int h : new int[] {240, 241}) {
						// drawImage puts the picture at (w/2 - iw/2, h/2 - ih/2), iw by ih.
						int x0 = w / 2 - iw / 2;
						int y0 = h / 2 - ih / 2;
						int[] picture = {2 * x0 + iw, 2 * y0 + ih};
						int[] brackets = bracketsCenter(c, size, w, h, false, COLOR);
						assertEquals(picture[0], brackets[0], iw + "x" + ih + " on " + w + "x" + h);
						assertEquals(picture[1], brackets[1], iw + "x" + ih + " on " + w + "x" + h);
					}
				}
			}
		}
	}

	@Test
	void pictureNotThereFallsBackToTheCross() {
		for (int thickness = 1; thickness <= 4; thickness++) {
			CrosshairConfig image = config("image", thickness, 5, 2, false);
			CrosshairConfig cross = config("cross", thickness, 5, 2, false);
			assertEquals(Crosshair.evenAxes(cross, (int[]) null), Crosshair.evenAxes(image, (int[]) null));
			assertEquals(thickness % 2 == 0 ? 3 : 0, Crosshair.evenAxes(image, (int[]) null));
		}
	}

	@Test
	void disabledCrosshairBracketsSitOnTheGamesOwn() {
		CrosshairConfig c = config("circle", 2, 5, 2, true);
		c.enabled = false; // Arctic's even-sized circle must not leak into the vanilla case.
		for (int w = 200; w <= 520; w++) {
			// The game's sprite: 15 wide with its middle pixel 7 in. 1.13+: at (w - 15) / 2.
			int modernPixel = (w - 15) / 2 + 7;
			// Up to 1.12.2: a 16 wide box at w / 2 - 7, the same middle pixel in it.
			int legacyPixel = w / 2 - 7 + 7;
			assertEquals(modernPixel, Crosshair.vanillaCenter(w, false), "1.13+ width " + w);
			assertEquals(legacyPixel, Crosshair.vanillaCenter(w, true), "1.12 width " + w);
			int[] modern = bracketsCenter(c, null, w, w, false, COLOR);
			int[] legacy = bracketsCenter(c, null, w, w, true, COLOR);
			// Brackets centered on a pixel: twice its index plus one, on both axes.
			assertEquals(2 * modernPixel + 1, modern[0], "1.13+ width " + w);
			assertEquals(2 * modernPixel + 1, modern[1], "1.13+ height " + w);
			assertEquals(2 * legacyPixel + 1, legacy[0], "1.12 width " + w);
			assertEquals(2 * legacyPixel + 1, legacy[1], "1.12 height " + w);
		}
	}

	@Test
	void oddAndEvenShapesAreSymmetricAroundTheirCenter() {
		CrosshairConfig c = config("circle", 1, 5, 2, false);
		int[] d = doubledCenter(fills(g -> Crosshair.render(g, c, 100, 100), COLOR));
		assertEquals(200, d[0]);
		assertEquals(200, d[1]);
		c.style = "dot";
		c.thickness = 3;
		d = doubledCenter(fills(g -> Crosshair.render(g, c, 100, 100), COLOR));
		assertEquals(201, d[0]);
		assertEquals(201, d[1]);
	}
}
