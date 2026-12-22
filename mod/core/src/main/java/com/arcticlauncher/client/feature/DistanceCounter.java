package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.util.Locale;

/**
 * Distance Counter: a point you place with a key (the block you look at, or the block you stand in), a box drawn on it in
 * the world, and a HUD readout of how many blocks away you are.
 *
 * <p>Distances are block to block: the point's block coordinates minus the block your feet are in (your position rounded
 * down, like the game's own block position). Standing in the point's block reads 0 everywhere; the axis deltas say which
 * way the point is from you ({@code X: +8} is eight blocks toward +X). The total is the straight line between the two
 * blocks, {@code sqrt(dx² + dy² + dz²)}, and the horizontal one leaves out the height, {@code sqrt(dx² + dz²)}; both are
 * rounded to whole blocks (or to one decimal).
 *
 * <p>The point belongs to the world it was set in: leaving the world, changing dimension or server, or switching the mod
 * off clears it.
 */
public final class DistanceCounter {
	/** No key bound (the game's own name for it). */
	public static final String NO_KEY = "key.keyboard.unknown";
	public static final String[] STYLES = {"mods.distance_style_fill", "mods.distance_style_outline", "mods.distance_style_both"};
	public static final int FILL = 0;
	public static final int OUTLINE = 1;
	public static final int BOTH = 2;
	public static final int MAX_DECIMALS = 1;

	/** Which of the keys went down on a tick (the first wins when several do). */
	static final int NONE = 0;
	static final int SET_TARGET = 1;
	static final int SET_FEET = 2;
	static final int CLEAR = 3;

	// ---- the point ----
	private boolean active;
	private int pointX;
	private int pointY;
	private int pointZ;
	/** The world it was set in: the game's level and connection (by identity), and the dimension's name. */
	private Object level;
	private Object connection;
	private String dimension;

	// ---- keys (edge detection) ----
	private boolean wasTarget;
	private boolean wasFeet;
	private boolean wasClear;

	// ---- the marker ----
	private volatile Mesh mesh;
	private int meshVersion;
	/** What the mesh was built from (it may be null: a fully transparent box). */
	private boolean meshBuilt;
	private int meshStyle;
	private int meshFill;
	private int meshX;
	private int meshY;
	private int meshZ;

	// ---- settings ----

	public static int clampStyle(int style) {
		return style < FILL || style > BOTH ? BOTH : style;
	}

	public static int clampOpacity(int percent) {
		return Math.max(0, Math.min(100, percent));
	}

	public static int clampDecimals(int decimals) {
		return Math.max(0, Math.min(MAX_DECIMALS, decimals));
	}

	/** A color (its RGB) at an opacity in percent, as ARGB. */
	public static int argb(int rgb, int opacityPercent) {
		int a = Math.round(clampOpacity(opacityPercent) * 255f / 100f);
		return (a << 24) | (rgb & 0xFFFFFF);
	}

	/** The outline's color: the fill's when drawn alone; over the fill, half way to opaque so the edges stand out. */
	static int outlineColor(int fill, int style) {
		if (style == OUTLINE) {
			return fill;
		}
		int a = fill >>> 24;
		return ((a + (255 - a) / 2) << 24) | (fill & 0xFFFFFF);
	}

	// ---- the math ----

	/** The block a position is in (rounded down on each axis, like the game's block position). */
	public static int[] blockAt(double x, double y, double z) {
		return new int[] {(int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)};
	}

	/** Where a Set Point key puts the point: the targeted block, or the block at your feet when nothing is targeted. */
	static int[] pick(int[] targeted, double[] position) {
		if (targeted != null && targeted.length >= 3) {
			return new int[] {targeted[0], targeted[1], targeted[2]};
		}
		return position == null ? null : blockAt(position[0], position[1], position[2]);
	}

	/** The point minus your block, per axis: which way (and how far) the point is from you. */
	public static int[] delta(int[] point, int[] player) {
		return new int[] {point[0] - player[0], point[1] - player[1], point[2] - player[2]};
	}

	/** The straight-line distance in blocks. */
	public static double distance(int dx, int dy, int dz) {
		return Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz);
	}

	/** The distance across the ground (height left out). */
	public static double horizontal(int dx, int dz) {
		return Math.sqrt((double) dx * dx + (double) dz * dz);
	}

	/** A distance rounded to whole blocks (half up) or to {@code decimals} places. */
	public static String format(double blocks, int decimals) {
		int d = clampDecimals(decimals);
		if (d == 0) {
			return String.valueOf(Math.round(blocks));
		}
		return String.format(Locale.ROOT, "%." + d + "f", blocks); // i18n-ignore: number format
	}

	/** An axis delta with its sign: "+8", "0", "-4". */
	public static String signed(int v) {
		return v > 0 ? "+" + v : String.valueOf(v);
	}

	/**
	 * The readout's lines for these deltas: the total ("Distance: 12"), then the horizontal ("XZ: 9") and the axis
	 * deltas ("X: +8  Y: 0  Z: -4") when they are turned on.
	 */
	public static String[] lines(int dx, int dy, int dz, ClientConfig c) {
		int decimals = clampDecimals(c.distanceDecimals);
		int n = 1 + (c.distanceShowHorizontal ? 1 : 0) + (c.distanceShowAxes ? 1 : 0);
		String[] out = new String[n];
		int i = 0;
		out[i++] = Lang.t("hud.distance_total") + format(distance(dx, dy, dz), decimals);
		if (c.distanceShowHorizontal) {
			out[i++] = Lang.t("hud.distance_xz") + format(horizontal(dx, dz), decimals);
		}
		if (c.distanceShowAxes) {
			out[i] = Lang.t("hud.x_2") + signed(dx) + Lang.t("hud.y") + signed(dy) + Lang.t("hud.z") + signed(dz);
		}
		return out;
	}

	/** The editor's sample: a point 8 blocks east, level with you and 4 blocks north ("Distance: 9", "XZ: 9", "X: +8  Y: 0  Z: -4"). */
	public static String[] sample(ClientConfig c) {
		return lines(8, 0, -4, c);
	}

	// ---- the keys ----

	/** A key bound to something. */
	static boolean bound(String key) {
		return key != null && !NO_KEY.equals(key);
	}

	/**
	 * This tick's key action from the three keys' states (down or not): one that just went down, never while a screen
	 * is open (a key held when the screen closes does nothing until it's pressed again). Clear wins over the two Set
	 * keys when pressed together, then the targeted block.
	 */
	int keys(boolean target, boolean feet, boolean clear, boolean screenOpen) {
		boolean t = target && !screenOpen;
		boolean f = feet && !screenOpen;
		boolean c = clear && !screenOpen;
		int action = NONE;
		if (c && !wasClear) {
			action = CLEAR;
		} else if (t && !wasTarget) {
			action = SET_TARGET;
		} else if (f && !wasFeet) {
			action = SET_FEET;
		}
		// Held through a screen counts as held: closing the screen doesn't press it.
		wasTarget = target;
		wasFeet = feet;
		wasClear = clear;
		return action;
	}

	private static boolean down(Platform p, String key) {
		return bound(key) && p.isKeyDown(key);
	}

	// ---- each tick ----

	/** Each game tick (in a world or not: leaving the world clears the point). */
	public void tick(Platform p, ClientConfig c, boolean screenOpen) {
		boolean works = p != null && c != null && c.distanceCounter && p.distanceCounterWorks();
		// The edge state follows the keys even while the mod isn't working, so a key already held when it turns on
		// (or when you join a world) isn't a fresh press.
		boolean live = p != null && c != null;
		int action = keys(live && down(p, c.distanceTargetKey), live && down(p, c.distanceFeetKey), live && down(p, c.distanceClearKey),
				screenOpen);
		if (!works) {
			action = NONE;
		}
		if (!works || !p.inWorld()) {
			clear();
			return;
		}
		// A respawn in the same dimension keeps the point: the level, connection and dimension are all unchanged.
		if (active && movedWorld(p.levelKey(), p.connectionKey(), p.dimension())) {
			clear();
		}
		if (action == CLEAR) {
			clear();
			p.actionBar(Lang.t("mods.distance_point_cleared"));
		} else if (action == SET_TARGET || action == SET_FEET) {
			int[] at = pick(action == SET_TARGET ? p.targetedBlock() : null, p.position());
			if (at != null) {
				set(at[0], at[1], at[2], p.levelKey(), p.connectionKey(), p.dimension());
				p.actionBar(Lang.t("mods.distance_point_set", at[0], at[1], at[2]));
			}
		}
		rebuild(c);
	}

	/** The point now belongs to another world than the one it was set in. */
	boolean movedWorld(Object level, Object connection, String dimension) {
		return level != this.level || connection != this.connection || !java.util.Objects.equals(dimension, this.dimension);
	}

	/** Put the point at a block of this world. */
	void set(int x, int y, int z, Object level, Object connection, String dimension) {
		active = true;
		pointX = x;
		pointY = y;
		pointZ = z;
		this.level = level;
		this.connection = connection;
		this.dimension = dimension;
	}

	/** No point (and nothing of the old world kept). */
	public void clear() {
		active = false;
		level = null;
		connection = null;
		dimension = null;
		mesh = null;
		meshBuilt = false;
	}

	public boolean active() {
		return active;
	}

	/** The point's block, or null when there is none. */
	public int[] point() {
		return active ? new int[] {pointX, pointY, pointZ} : null;
	}

	/** The readout for where you are now, or null with no point (or not in a world). */
	public String[] readout(Platform p, ClientConfig c) {
		if (!active || c == null || !c.distanceCounter || p == null) {
			return null;
		}
		double[] pos = p.position();
		if (pos == null) {
			return null;
		}
		int[] d = delta(new int[] {pointX, pointY, pointZ}, blockAt(pos[0], pos[1], pos[2]));
		return lines(d[0], d[1], d[2], c);
	}

	// ---- the marker box ----

	/** The quads of the marker box: positions relative to the point's block, one ARGB color per vertex. */
	public static final class Mesh {
		public final float[] pos;
		public final int[] color;
		public final int vertices;
		public final int originX;
		public final int originY;
		public final int originZ;
		/** Differs for each mesh built, so a renderer that caches one (a display list) knows to redo it. */
		public final int version;

		Mesh(float[] pos, int[] color, int vertices, int x, int y, int z, int version) {
			this.pos = pos;
			this.color = color;
			this.vertices = vertices;
			this.originX = x;
			this.originY = y;
			this.originZ = z;
			this.version = version;
		}
	}

	/** The box to draw this frame, or null for none. */
	public Mesh mesh() {
		return mesh;
	}

	/** How far the box stands out from the block, so it isn't lost in the block's own faces. */
	static final float GROW = 0.002f;
	/** Width of the outline's strips. */
	static final float LINE = 0.04f;

	private void rebuild(ClientConfig c) {
		if (!active || !c.distanceMarker) {
			mesh = null;
			meshBuilt = false;
			return;
		}
		int style = clampStyle(c.distanceMarkerStyle);
		int fill = argb(c.distanceMarkerColor, c.distanceMarkerOpacity);
		if (meshBuilt && style == meshStyle && fill == meshFill && pointX == meshX && pointY == meshY && pointZ == meshZ) {
			return;
		}
		mesh = build(pointX, pointY, pointZ, style, fill, ++meshVersion);
		meshBuilt = true;
		meshStyle = style;
		meshFill = fill;
		meshX = pointX;
		meshY = pointY;
		meshZ = pointZ;
	}

	/** The box on a block: each face filled, outlined or both (null when fully transparent). */
	static Mesh build(int x, int y, int z, int style, int fill, int version) {
		int line = outlineColor(fill, style);
		boolean drawFill = style != OUTLINE && (fill >>> 24) != 0;
		boolean drawLine = style != FILL && (line >>> 24) != 0;
		int quads = 6 * ((drawFill ? 1 : 0) + (drawLine ? 4 : 0));
		if (quads == 0) {
			return null;
		}
		Quads q = new Quads(quads * 4);
		float lo = -GROW;
		float hi = 1 + GROW;
		for (int face = 0; face < 6; face++) {
			int axis = face / 2;
			float at = (face & 1) == 0 ? lo : hi;
			if (drawFill) {
				q.rect(axis, at, lo, hi, lo, hi, fill);
			}
			if (drawLine) {
				q.frame(axis, at, lo, hi, lo, hi, line);
			}
		}
		return new Mesh(q.pos, q.color, q.n, x, y, z, version);
	}

	/** Quads being written. */
	private static final class Quads {
		final float[] pos;
		final int[] color;
		int n;

		Quads(int vertices) {
			pos = new float[vertices * 3];
			color = new int[vertices];
		}

		/** The border of a face as four strips lying in it (long sides whole, short ones between them, none overlapping). */
		void frame(int axis, float at, float u0, float u1, float v0, float v1, int c) {
			float t = Math.min(LINE, Math.min((u1 - u0) / 2, (v1 - v0) / 2));
			rect(axis, at, u0, u1, v0, v0 + t, c);
			rect(axis, at, u0, u1, v1 - t, v1, c);
			rect(axis, at, u0, u0 + t, v0 + t, v1 - t, c);
			rect(axis, at, u1 - t, u1, v0 + t, v1 - t, c);
		}

		/** A rectangle on the plane where coordinate {@code axis} is {@code at}; u and v are the other two axes in order. */
		void rect(int axis, float at, float u0, float u1, float v0, float v1, int c) {
			if (axis == 0) {
				put(at, u0, v0, c);
				put(at, u1, v0, c);
				put(at, u1, v1, c);
				put(at, u0, v1, c);
			} else if (axis == 1) {
				put(u0, at, v0, c);
				put(u0, at, v1, c);
				put(u1, at, v1, c);
				put(u1, at, v0, c);
			} else {
				put(u0, v0, at, c);
				put(u1, v0, at, c);
				put(u1, v1, at, c);
				put(u0, v1, at, c);
			}
		}

		private void put(float x, float y, float z, int c) {
			pos[n * 3] = x;
			pos[n * 3 + 1] = y;
			pos[n * 3 + 2] = z;
			color[n] = c;
			n++;
		}
	}
}
