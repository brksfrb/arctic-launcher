package com.arcticlauncher.client.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.arcticlauncher.client.config.CrosshairConfig;
import com.arcticlauncher.client.gfx.Gfx;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The crosshair and the attack range brackets must share one exact center. */
class CrosshairCenterTest {
	private static final int OPAQUE_ONLY = 0xFF000000;

	/** Fills of one colour, as {x0, y0, x1, y1}. */
	private static List<int[]> fills(java.util.function.Consumer<Gfx> draw, int color) {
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

	@Test
	void bracketsShareTheCenterOfEveryCrosshair() {
		int color = 0xFF123456;
		for (String style : new String[] {"cross", "dot", "circle", "cross-dot"}) {
			for (int thickness = 1; thickness <= 5; thickness++) {
				for (int size : new int[] {3, 4, 5, 8}) {
					for (int gap : new int[] {0, 1, 2, 3}) {
						for (boolean outline : new boolean[] {false, true}) {
							CrosshairConfig c = new CrosshairConfig();
							c.style = style;
							c.thickness = thickness;
							c.size = size;
							c.gap = gap;
							c.outline = outline;
							c.color = color;
							for (int cx : new int[] {213, 214, 320, 427}) {
								for (int cy : new int[] {120, 121, 240, 270}) {
									int[] shape = doubledCenter(fills(g -> Crosshair.render(g, c, cx, cy), color));
									int even = Crosshair.evenAxes(c, style);
									int[] brackets = doubledCenter(fills(
											g -> Crosshair.range(g, cx, cy, (even & 1) != 0, (even & 2) != 0, color), color));
									String what = style + " t" + thickness + " size" + size + " gap" + gap + " at " + cx + "," + cy;
									assertEquals(shape[0], brackets[0], what);
									assertEquals(shape[1], brackets[1], what);
									// Same on both axes: no left/right or up/down bias.
									assertEquals(shape[0] - 2 * cx, shape[1] - 2 * cy, what);
								}
							}
						}
					}
				}
			}
		}
	}

	@Test
	void oddAndEvenShapesAreSymmetricAroundTheirCenter() {
		CrosshairConfig c = new CrosshairConfig();
		c.style = "circle";
		c.outline = false;
		c.color = OPAQUE_ONLY | 0x00FFFF;
		int[] d = doubledCenter(fills(g -> Crosshair.render(g, c, 100, 100), c.color));
		assertEquals(200, d[0]);
		assertEquals(200, d[1]);
		c.style = "dot";
		c.thickness = 3;
		d = doubledCenter(fills(g -> Crosshair.render(g, c, 100, 100), c.color));
		assertEquals(201, d[0]);
		assertEquals(201, d[1]);
	}
}
