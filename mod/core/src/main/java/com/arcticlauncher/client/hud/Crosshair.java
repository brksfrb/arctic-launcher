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
		render(g, c, cx, cy, color(c));
	}

	private static void render(Gfx g, CrosshairConfig c, int cx, int cy, int color) {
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

	public static void range(Gfx g, int cx, int cy) {
		range(g, ArcticClient.config().crosshair, cx, cy, ArcticClient.platform().aimKind(), RANGE_DISTANCE);
	}

	private static void range(Gfx g, CrosshairConfig c, int x, int y, int kind, int distance) {
		if (kind < 1 || kind > 3) return;
		corners(g, x, y, distance, RANGE_ARM + 1, 1, 1, OUTLINE);
		corners(g, x, y, distance, RANGE_ARM + 1, 1, 0, targetColor(c, kind));
	}

	/** The colour for what you're aiming at (or the usual one). */
	private static int color(CrosshairConfig c) {
		if (!c.targetColors || ArcticClient.platform() == null) {
			return c.color;
		}
		return targetColor(c, ArcticClient.platform().aimKind());
	}

	private static int targetColor(CrosshairConfig c, int kind) {
		switch (kind) {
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

	/** Only the block state keeps the original sprite (or custom shape). */
	public static final class Aim {
		public static final Aim HIDDEN = new Aim(-1);
		public static final Aim HARVEST = new Aim(-1);
		public static final Aim WRONG_TOOL = new Aim(-1);
		public static final Aim ENTITY = new Aim(-1);
		/** The ordinary crosshair (custom if enabled, else the game's), with no dynamic extras. */
		public static final Aim NORMAL = new Aim(-1);
		private static final Aim[] RANGED = {new Aim(0), new Aim(1), new Aim(2), new Aim(3), new Aim(4), new Aim(5)};
		private final int spread;

		private Aim(int spread) {
			this.spread = spread;
		}

		/** Keep at least one pixel of spread until the item is fully charged. */
		public static Aim ranged(float charge) {
			if (charge >= 1) return RANGED[0];
			return RANGED[Math.max(1, 5 - Math.round(5 * Math.max(0, charge)))];
		}

		private boolean block() {
			return this == HARVEST || this == WRONG_TOOL || this == NORMAL;
		}

		/** Swap the states the player switched off for the ordinary crosshair. */
		public Aim filter(CrosshairConfig c) {
			if (this == HIDDEN) return c.dynamicHideAir ? this : NORMAL;
			if (this == HARVEST || this == WRONG_TOOL) return c.dynamicToolIndicator ? this : NORMAL;
			if (this == ENTITY) return c.dynamicEntityBrackets ? this : NORMAL;
			if (spread >= 0) return c.dynamicRanged ? this : NORMAL;
			return this;
		}

		public boolean replacesVanilla(CrosshairConfig c) {
			return c.enabled || !block();
		}

		/** Outer extent of the reticle, including the outline. */
		private int radius(CrosshairConfig c) {
			if (block() && !c.enabled) return 8;
			// Reserve enough room for the picture and for the fallback cross if it is missing.
			if (block() && "image".equals(c.style)) return Math.max(MAX_IMAGE / 2, c.size + c.gap + padding(c));
			int size = block() && "dot".equals(c.style) ? 0 : c.size + c.gap;
			if (this == ENTITY) size += 1;
			if (spread >= 0) size += spread + 2;
			return size + padding(c);
		}

		private static int padding(CrosshairConfig c) {
			return c.thickness / 2 + (c.outline ? 1 : 0);
		}

		/** Vanilla starts the cooldown nine pixels below center. Leave a pixel of clearance. */
		public int cooldownShift(CrosshairConfig c) {
			if (this == HIDDEN || (block() && !c.enabled)) return 0;
			int extent = radius(c);
			// The range brackets can occupy the lower corners even with a tiny reticle.
			if (!block()) extent = Math.max(extent, RANGE_DISTANCE + 1);
			return Math.max(0, extent + 2 - 9);
		}

		public void render(Gfx g) {
			if (this == HIDDEN) return;
			draw(g, ArcticClient.config().crosshair, g.width() / 2, g.height() / 2,
					ArcticClient.platform().aimKind(), ArcticClient.config().rangeIndicator);
		}

		void draw(Gfx g, CrosshairConfig config, int x, int y, int kind, boolean showRange) {
			if (this == HIDDEN) return;
			CrosshairConfig c = block() && !config.enabled ? VANILLA : config;
			int paint = c.targetColors ? targetColor(c, kind) : c.color;
			if (block()) {
				if (c.enabled) Crosshair.render(g, c, x, y, paint);
				if (this == NORMAL) {
					if (showRange) range(g, config, x, y, kind, RANGE_DISTANCE);
				} else {
					tool(g, x + radius(c) + 5, y, this == HARVEST, c.outline, paint);
				}
				return;
			}
			// Range corners sit off the axes of a ranged reticle. Avoid stacking two
			// sets of corners when the entity reticle occupies the same pixels.
			int distance = c.size + c.gap + 1 + c.thickness / 2;
			int clearance = c.thickness + (c.outline ? 1 : 0);
			if (showRange && (spread >= 0 || Math.abs(distance - RANGE_DISTANCE) > clearance)) {
				// Move the range brackets out one pixel for thick, outlined arms.
				int rangeDistance = Math.max(RANGE_DISTANCE, padding(c) + RANGE_ARM + 2);
				range(g, config, x, y, kind, rangeDistance);
			}
			for (int grow = c.outline ? 1 : 0; grow >= 0; grow--) {
				int ink = grow == 1 ? OUTLINE : paint;
				if (this == ENTITY) {
					corners(g, x, y, distance, c.size + c.thickness - 1, c.thickness, grow, ink);
				} else {
					arms(g, c, x, y, c.gap + 2 + spread, grow, ink);
					Crosshair.draw(g, c, "dot", x, y, grow, ink);
				}
			}
		}
	}

	private static final CrosshairConfig VANILLA = new CrosshairConfig();

	/** A short check or an X, to the right of the shape and clear of the cooldown. */
	private static void tool(Gfx g, int x, int y, boolean correct, boolean outline, int color) {
		for (int grow = outline ? 1 : 0; grow >= 0; grow--) {
			int ink = grow == 1 ? OUTLINE : color;
			for (int i = -2; i <= 2; i++) {
				int dy = correct ? 1 - Math.abs(i + 1) : i;
				rect(g, x + i - grow, y + dy - grow, x + i + grow + 1, y + dy + grow + 1, ink);
				if (!correct && i != 0) {
					rect(g, x + i - grow, y - i - grow, x + i + grow + 1, y - i + grow + 1, ink);
				}
			}
		}
	}

	private static void corners(Gfx g, int x, int y, int outer, int arm, int t, int grow, int ink) {
		for (int sx = -1; sx <= 1; sx += 2) {
			for (int sy = -1; sy <= 1; sy += 2) {
				int left = x + (sx < 0 ? -outer : outer - arm + 1);
				int top = y + (sy < 0 ? -outer : outer - arm + 1);
				int vx = left + (sx < 0 ? 0 : arm - t);
				int hy = top + (sy < 0 ? 0 : arm - t);
				rect(g, left - grow, hy - grow, left + arm + grow, hy + t + grow, ink);
				rect(g, vx - grow, top - grow, vx + t + grow, top + arm + grow, ink);
			}
		}
	}

	/** Cycle through example hits even while the menu covers the game. */
	public static void preview(Gfx g, CrosshairConfig c, int x, int y) {
		if (!c.dynamic) {
			render(g, c, x, y);
			return;
		}
		long time = System.currentTimeMillis() % 6000;
		Aim aim = (time < 1500 ? Aim.HARVEST : time < 3000 ? Aim.WRONG_TOOL
				: time < 4500 ? Aim.ENTITY : Aim.ranged((time - 4500) / 1000f)).filter(c);
		boolean entity = time >= 3000 && time < 4500;
		if (!c.enabled && aim.block()) {
			// The menu has no vanilla sprite. Approximate it with a white plus.
			g.fill(x - 8, y - 1, x + 9, y + 2, OUTLINE);
			g.fill(x - 1, y - 8, x + 2, y + 9, OUTLINE);
			g.fill(x - 7, y, x + 8, y + 1, VANILLA.color);
			g.fill(x, y - 7, x + 1, y + 8, VANILLA.color);
		}
		aim.draw(g, c, x, y, entity ? 2 : 0, false);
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
	private static void draw(Gfx g, CrosshairConfig c, String style, int cx, int cy, int grow, int color) {
		int t = Math.max(1, c.thickness);
		int lo = -(t / 2);
		int hi = lo + t;
		if ("cross".equals(style) || "cross-dot".equals(style)) {
			arms(g, c, cx, cy, c.gap, grow, color);
		}
		if ("dot".equals(style) || "cross-dot".equals(style)) {
			rect(g, cx + lo - grow, cy + lo - grow, cx + hi + grow, cy + hi + grow, color);
		}
		if ("circle".equals(style)) {
			ring(g, cx, cy, c.gap + c.size + grow, Math.max(0, c.gap + c.size - t - grow), color);
		}
	}

	private static void arms(Gfx g, CrosshairConfig c, int cx, int cy, int in, int grow, int color) {
		int t = Math.max(1, c.thickness);
		int lo = -(t / 2);
		int hi = lo + t;
		// Arms start `gap` past the center square [lo, hi) on each side, so
		// all four are the same distance from the middle.
		int out = in + c.size;
		// Right, left, down, up arms.
		rect(g, cx + hi + in - grow, cy + lo - grow, cx + hi + out + grow, cy + hi + grow, color);
		rect(g, cx + lo - out - grow, cy + lo - grow, cx + lo - in + grow, cy + hi + grow, color);
		rect(g, cx + lo - grow, cy + hi + in - grow, cx + hi + grow, cy + hi + out + grow, color);
		rect(g, cx + lo - grow, cy + lo - out - grow, cx + hi + grow, cy + lo - in + grow, color);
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
