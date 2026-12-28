package com.arcticlauncher.client.hud;

import java.io.File;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.CrosshairConfig;
import com.arcticlauncher.client.gfx.Gfx;

/**
 * Draws a custom crosshair: cross, dot, circle, cross with a dot, or your
 * own picture; optionally coloured by what you aim at.
 */
public final class Crosshair {
	private static final int OUTLINE = 0xA0000000;

	private Crosshair() {}

	/** Biggest a picture crosshair is drawn (GUI pixels). */
	private static final int MAX_IMAGE = 32;
	/** Check the picture file this often. */
	private static final long IMAGE_CHECK_MS = 2000;

	private static long imageCheckedAt;
	private static long imageModified;
	private static String imageKey;
	private static int imageW;
	private static int imageH;

	/** Draw centered at (cx, cy). */
	public static void render(Gfx g, CrosshairConfig c, int cx, int cy) {
		int color = color(c);
		if ("image".equals(c.style) && drawImage(g, cx, cy)) {
			return;
		}
		if ("custom".equals(c.style)) {
			drawCustom(g, c, cx, cy, color);
			return;
		}
		// A picture that isn't there (yet): the cross instead.
		String style = "image".equals(c.style) ? "cross" : c.style;
		if (c.outline) {
			draw(g, c, style, cx, cy, 1, OUTLINE);
		}
		draw(g, c, style, cx, cy, 0, color);
	}

	/** Corner brackets this far from the middle (GUI pixels), and this long. */
	private static final int RANGE_DISTANCE = 8;
	private static final int RANGE_ARM = 4;

	/**
	 * Brackets around the middle while a creature is within hit reach (the game only aims at one
	 * that close), red for players, orange for hostile mobs, green for the rest. They share the
	 * exact center of the crosshair on screen: Arctic's own (an even-sized one sits on a pixel
	 * edge, an odd-sized one on a pixel) or, when that's off, the game's.
	 */
	public static void range(Gfx g) {
		CrosshairConfig c = ArcticClient.config().crosshair;
		int color;
		switch (ArcticClient.platform().aimKind()) {
			case 1:
				color = c.playerColor;
				break;
			case 2:
				color = c.hostileColor;
				break;
			case 3:
				color = c.passiveColor;
				break;
			default:
				return;
		}
		range(g, c, "image".equals(c.style) ? imageSize() : null, g.width(), g.height(), g.vanillaCrosshairAtHalf(), color);
	}

	/**
	 * The brackets for a screen of {@code w} by {@code h} GUI pixels. With Arctic's crosshair on
	 * they sit on its middle ({@code w / 2}, {@code h / 2}), taking the parity {@code image} (its
	 * picture size, if any) gives; with it off, on the middle pixel of the game's 15-pixel sprite
	 * (see {@link #vanillaCenter}).
	 */
	static void range(Gfx g, CrosshairConfig c, int[] image, int w, int h, boolean vanillaAtHalf, int color) {
		if (c.enabled) {
			int even = evenAxes(c, image);
			range(g, w / 2, h / 2, (even & 1) != 0, (even & 2) != 0, color);
		} else {
			range(g, vanillaCenter(w, vanillaAtHalf), vanillaCenter(h, vanillaAtHalf), false, false, color);
		}
	}

	/**
	 * The middle pixel of the game's own crosshair along a screen of {@code size} pixels. The
	 * sprite's middle is pixel 7 of 15. Up to 1.12.2 it is drawn at {@code size / 2 - 7}, so the
	 * middle is {@code size / 2}; since 1.13 at {@code (size - 15) / 2}, so the middle is
	 * {@code (size - 1) / 2}, one pixel before {@code size / 2} when the screen is even.
	 */
	static int vanillaCenter(int size, boolean atHalf) {
		return atHalf ? size / 2 : (size - 1) / 2;
	}

	/**
	 * Which axes the crosshair {@link #render} draws is an even number of pixels wide on, so its
	 * middle is a pixel edge rather than a pixel: bit 0 across, bit 1 down.
	 */
	public static int evenAxes(CrosshairConfig c) {
		return evenAxes(c, "image".equals(c.style) ? imageSize() : null);
	}

	/** As {@link #evenAxes(CrosshairConfig)}, with the picture's drawn size (null: none yet). */
	static int evenAxes(CrosshairConfig c, int[] image) {
		if ("image".equals(c.style)) {
			if (image != null) {
				return (image[0] % 2 == 0 ? 1 : 0) | (image[1] % 2 == 0 ? 2 : 0);
			}
			// No picture yet: render() draws the cross.
			return shapeAxes(c, "cross");
		}
		return shapeAxes(c, c.style);
	}

	static int shapeAxes(CrosshairConfig c, String style) {
		if ("custom".equals(style)) {
			return 0;
		}
		// The circle spans [-r, r) on both axes; the others a square of `thickness` pixels.
		boolean even = "circle".equals(style) || Math.max(1, c.thickness) % 2 == 0;
		return even ? 3 : 0;
	}

	/** The brackets around the middle of (cx, cy): a pixel centre per axis, or its edge when even. */
	static void range(Gfx g, int cx, int cy, boolean evenX, boolean evenY, int color) {
		int d = RANGE_DISTANCE;
		int ex = evenX ? 1 : 0;
		int ey = evenY ? 1 : 0;
		for (int pass = 0; pass < 2; pass++) {
			int grow = 1 - pass;
			int paint = pass == 0 ? OUTLINE : color;
			for (int sx = -1; sx <= 1; sx += 2) {
				for (int sy = -1; sy <= 1; sy += 2) {
					int x = cx + (sx < 0 ? -d : d - ex);
					int y = cy + (sy < 0 ? -d : d - ey);
					// Horizontal arm, then vertical arm, both pointing inward from the corner.
					rect(g, Math.min(x, x - sx * RANGE_ARM) - grow, y - grow,
							Math.max(x, x - sx * RANGE_ARM) + 1 + grow, y + 1 + grow, paint);
					rect(g, x - grow, Math.min(y, y - sy * RANGE_ARM) - grow, x + 1 + grow, Math.max(y, y - sy * RANGE_ARM) + 1 + grow, paint);
				}
			}
		}
	}

	/** The colour for what you're aiming at (or the usual one). */
	private static int color(CrosshairConfig c) {
		if (!c.targetColors || ArcticClient.platform() == null) {
			return c.color;
		}
		switch (ArcticClient.platform().aimKind()) {
			case 1:
				return c.playerColor;
			case 2:
				return c.hostileColor;
			case 3:
				return c.passiveColor;
			default:
				return c.color;
		}
	}

	/** The player's own picture, reloaded when the file changes; false if none. */
	private static boolean drawImage(Gfx g, int cx, int cy) {
		int[] size = imageSize();
		if (size == null) {
			return false;
		}
		g.texture(imageKey, cx - size[0] / 2, cy - size[1] / 2, size[0], size[1], 0, 0, imageW, imageH, imageW, imageH);
		return true;
	}

	/** The drawn size of the picture (GUI pixels), or null when there's none to draw yet. */
	private static int[] imageSize() {
		long now = System.currentTimeMillis();
		if (now - imageCheckedAt > IMAGE_CHECK_MS) {
			imageCheckedAt = now;
			File file = imageFile();
			long modified = file == null ? 0 : file.lastModified();
			if (modified != imageModified) {
				imageModified = modified;
				imageKey = null;
				load(file, modified);
			}
		}
		String key = imageKey;
		if (key == null || !ArcticClient.looks().isReady(key.substring(5))) {
			return null;
		}
		float scale = Math.min(1f, MAX_IMAGE / (float) Math.max(imageW, imageH));
		return new int[] {Math.max(1, Math.round(imageW * scale)), Math.max(1, Math.round(imageH * scale))};
	}

	public static File imageFile() {
		if (ArcticClient.platform() == null) {
			return null;
		}
		return new File(ArcticClient.platform().configDir(), CrosshairConfig.IMAGE_FILE);
	}

	private static void load(File file, long modified) {
		if (file == null || modified == 0) {
			return;
		}
		try {
			byte[] png = java.nio.file.Files.readAllBytes(file.toPath());
			if (png.length < 24 || png.length > 512 * 1024) {
				return;
			}
			imageW = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16) | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
			imageH = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16) | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
			if (imageW <= 0 || imageH <= 0 || imageW > 256 || imageH > 256) {
				return;
			}
			String hash = "crosshair-" + Long.toHexString(modified);
			ArcticClient.looks().registerOwn(hash, png);
			imageKey = "look:" + hash;
		} catch (Exception e) {
			ArcticClient.platform().log(false, "crosshair picture: " + e);
		}
	}

	/** One pass; {@code grow} widens every shape (for the outline). */
	private static void draw(Gfx g, CrosshairConfig c, int cx, int cy, int grow, int color) {
		draw(g, c, c.style, cx, cy, grow, color);
	}

	private static void draw(Gfx g, CrosshairConfig c, String style, int cx, int cy, int grow, int color) {
		int t = Math.max(1, c.thickness);
		int lo = -(t / 2);
		int hi = lo + t;
		if ("cross".equals(style) || "cross-dot".equals(style)) {
			// Arms start `gap` past the center square [lo, hi) on each side, so
			// all four are the same distance from the middle.
			int in = c.gap;
			int out = c.gap + c.size;
			// Right, left, down, up arms.
			rect(g, cx + hi + in - grow, cy + lo - grow, cx + hi + out + grow, cy + hi + grow, color);
			rect(g, cx + lo - out - grow, cy + lo - grow, cx + lo - in + grow, cy + hi + grow, color);
			rect(g, cx + lo - grow, cy + hi + in - grow, cx + hi + grow, cy + hi + out + grow, color);
			rect(g, cx + lo - grow, cy + lo - out - grow, cx + hi + grow, cy + lo - in + grow, color);
		}
		if ("dot".equals(style) || "cross-dot".equals(style)) {
			rect(g, cx + lo - grow, cy + lo - grow, cx + hi + grow, cy + hi + grow, color);
		}
		if ("circle".equals(style)) {
			ring(g, cx, cy, c.gap + c.size + grow, Math.max(0, c.gap + c.size - t - grow), color);
		}
	}

	private static void rect(Gfx g, int x0, int y0, int x1, int y1, int color) {
		if (x1 > x0 && y1 > y0) {
			g.fill(x0, y0, x1, y1, color);
		}
	}

	/** A pixel ring between two radii. */
	private static void ring(Gfx g, int cx, int cy, int outer, int inner, int color) {
		for (int dy = -outer; dy < outer; dy++) {
			double yc = dy + 0.5;
			int o = (int) Math.round(Math.sqrt(Math.max(0, outer * outer - yc * yc)));
			int i = inner * inner > yc * yc ? (int) Math.round(Math.sqrt(inner * inner - yc * yc)) : 0;
			if (i == 0) {
				rect(g, cx - o, cy + dy, cx + o, cy + dy + 1, color);
			} else {
				rect(g, cx - o, cy + dy, cx - i, cy + dy + 1, color);
				rect(g, cx + i, cy + dy, cx + o, cy + dy + 1, color);
			}
		}
	}

	/** Draws the 15x15 freehand pixel grid centered at (cx, cy). */
	private static void drawCustom(Gfx g, CrosshairConfig c, int cx, int cy, int color) {
		String grid = c.gridData();
		int half = CrosshairConfig.GRID / 2;
		if (c.outline) {
			for (int gy = 0; gy < CrosshairConfig.GRID; gy++) {
				for (int gx = 0; gx < CrosshairConfig.GRID; gx++) {
					if (grid.charAt(gy * CrosshairConfig.GRID + gx) == '1') {
						int px = cx + gx - half;
						int py = cy + gy - half;
						g.fill(px - 1, py - 1, px + 2, py + 2, OUTLINE);
					}
				}
			}
		}
		for (int gy = 0; gy < CrosshairConfig.GRID; gy++) {
			for (int gx = 0; gx < CrosshairConfig.GRID; gx++) {
				if (grid.charAt(gy * CrosshairConfig.GRID + gx) == '1') {
					int px = cx + gx - half;
					int py = cy + gy - half;
					g.fill(px, py, px + 1, py + 1, color);
				}
			}
		}
	}
}
