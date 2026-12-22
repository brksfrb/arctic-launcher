package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * Liquid Source: water and lava source blocks around you highlighted (a fill, an outline or both, each liquid in its own
 * color and opacity), arrows on flowing liquid showing which way it runs, and a green check next to the crosshair when an
 * empty bucket in your hand would pick up the source you aim at.
 *
 * <p>The world is scanned a little every game tick (a time budget, on the game thread) into a snapshot of cells. The
 * drawable quads are rebuilt only when a finished scan or a setting differs from the last one, and the platforms draw
 * that one cached mesh each frame (nothing allocated per frame).
 */
public final class LiquidSource {
	public static final String[] MODES = {"mods.liquid_mode_fill", "mods.liquid_mode_outline", "mods.liquid_mode_both"};
	public static final int FILL = 0;
	public static final int OUTLINE = 1;
	public static final int BOTH = 2;
	public static final int MIN_RANGE = 4;
	public static final int MAX_RANGE = 32;
	public static final int DEFAULT_RANGE = 16;
	/** Arrow size in percent of a block-sized arrow. */
	public static final int MIN_SCALE = 10;
	public static final int MAX_SCALE = 200;
	public static final int DEFAULT_SCALE = 100;
	/** No key bound (the game's own name for it). */
	public static final String NO_KEY = "key.keyboard.unknown";

	// ---- fluid codes (what a Probe reports for a block) ----
	public static final int NONE = 0;
	public static final int WATER = 1;
	public static final int LAVA = 2;
	private static final int TYPE_MASK = 3;
	private static final int AMOUNT_SHIFT = 2;
	private static final int SOURCE_BIT = 1 << 6;
	/** Amount of a full block of liquid (a source, or falling liquid). */
	public static final int FULL = 8;

	// ---- cell kinds ----
	static final int WATER_SOURCE = 1;
	static final int LAVA_SOURCE = 2;
	static final int WATER_FLOW = 3;
	static final int LAVA_FLOW = 4;

	/** Most cells kept (a huge ocean at the largest range). */
	static final int MAX_CELLS = 40000;
	/** Most vertices drawn (40000 quads). */
	static final int MAX_VERTICES = 160000;
	/** How far above and below you is scanned. */
	static final int MAX_VERTICAL = 12;
	/** Game ticks between the end of a scan and the start of the next (liquids move, so it keeps looking). */
	static final int RESCAN_TICKS = 10;
	/** Blocks you may walk from the scan's center before it's rescanned around you at once. */
	static final int MOVE_RESCAN = 2;
	static final long BUDGET_NANOS = 1_500_000L;

	/** What the scan asks the world (implemented per Minecraft version, game thread only). */
	public interface Probe {
		/** The liquid at this block as a {@link #code} ({@link #NONE} for anything else, waterlogged blocks included). */
		int fluid(int x, int y, int z);

		/** Whether the block stops movement (and so the flow of a liquid next to it). Only asked when {@link #flow} can't say. */
		boolean solid(int x, int y, int z);

		/**
		 * The game's own flow direction of the liquid here into {@code out} (x, y, z, unit length or zero): true when
		 * this version can tell, false to have it worked out from the neighbours ({@link LiquidSource#flowOf}).
		 */
		boolean flow(int x, int y, int z, float[] out);

		int minY();

		/** One past the top block. */
		int maxY();
	}

	/** A fluid code: the liquid ({@link #WATER} or {@link #LAVA}), its amount (1 to 8) and whether it's a source. */
	public static int code(int type, int amount, boolean source) {
		if (type != WATER && type != LAVA) {
			return NONE;
		}
		int a = Math.max(0, Math.min(FULL, amount));
		return type | (a << AMOUNT_SHIFT) | (source ? SOURCE_BIT : 0);
	}

	/**
	 * The code of a 1.7.10 - 1.12.2 liquid block from its metadata: 0 is a source, 1 to 7 how far it has flowed, 8 and up
	 * falling (a full block that isn't a source).
	 */
	public static int legacyCode(int type, int meta) {
		if (meta <= 0) {
			return code(type, FULL, true);
		}
		return code(type, meta >= 8 ? FULL : FULL - meta, false);
	}

	public static int type(int code) {
		return code & TYPE_MASK;
	}

	public static int amount(int code) {
		return (code >> AMOUNT_SHIFT) & 15;
	}

	public static boolean isSource(int code) {
		return type(code) != NONE && (code & SOURCE_BIT) != 0;
	}

	/** The cell kind of a block: a water or lava source, flowing water or lava, or 0 for no liquid. */
	static int kind(int code) {
		int t = type(code);
		if (t == NONE) {
			return 0;
		}
		if (isSource(code)) {
			return t == WATER ? WATER_SOURCE : LAVA_SOURCE;
		}
		return t == WATER ? WATER_FLOW : LAVA_FLOW;
	}

	// ---- settings ----

	public static int clampRange(int range) {
		return Math.max(MIN_RANGE, Math.min(MAX_RANGE, range));
	}

	public static int clampScale(int percent) {
		return Math.max(MIN_SCALE, Math.min(MAX_SCALE, percent));
	}

	public static int clampMode(int mode) {
		return mode < FILL || mode > BOTH ? BOTH : mode;
	}

	public static int clampOpacity(int percent) {
		return Math.max(0, Math.min(100, percent));
	}

	/** A color (its RGB) at an opacity in percent, as ARGB. */
	public static int argb(int rgb, int opacityPercent) {
		int a = Math.round(clampOpacity(opacityPercent) * 255f / 100f);
		return (a << 24) | (rgb & 0xFFFFFF);
	}

	/**
	 * The outline's color: the fill color as it is when only the outline is drawn; with the fill under it, half way
	 * to opaque so the edges stand out from the fill.
	 */
	static int outlineColor(int fill, int mode) {
		if (mode == OUTLINE) {
			return fill;
		}
		int a = fill >>> 24;
		return ((a + (255 - a) / 2) << 24) | (fill & 0xFFFFFF);
	}

	// ---- the bucket check ----

	/** Whether this item (its registry name) is an empty bucket. */
	public static boolean isEmptyBucket(String item) {
		return "bucket".equals(item); // i18n-ignore: item id
	}

	/**
	 * Whether right-clicking now would fill an empty bucket: one is held (either hand) and what the bucket's own ray hits
	 * ({@code aimed}, a fluid code) is a water or lava source.
	 */
	public static boolean canPickUp(String mainHand, String offHand, int aimed) {
		return (isEmptyBucket(mainHand) || isEmptyBucket(offHand)) && isSource(aimed);
	}

	/** The unit look vector for a yaw and pitch in degrees (Minecraft's: yaw 0 looks south, +z; pitch 90 straight down). */
	public static void look(float yaw, float pitch, double[] out) {
		double y = Math.toRadians(-yaw) - Math.PI;
		double p = Math.toRadians(-pitch);
		double cp = -Math.cos(p);
		out[0] = Math.sin(y) * cp;
		out[1] = Math.sin(p);
		out[2] = Math.cos(y) * cp;
	}

	// ---- the hot key ----

	private boolean wasKeyDown;

	/**
	 * The toggle key's state this tick: true on the tick it goes down (not while held, not with a screen open, never
	 * when no key is bound).
	 */
	boolean keyPressed(String key, boolean down) {
		boolean pressed = down && !wasKeyDown && key != null && !NO_KEY.equals(key);
		wasKeyDown = down;
		return pressed;
	}

	/** Switches the overlay on or off and returns the language key of the note to show above the hotbar. */
	static String toggle(ClientConfig c) {
		c.liquidSource = !c.liquidSource;
		return c.liquidSource ? "mods.liquid_source_on" : "mods.liquid_source_off";
	}

	// ---- scan state ----

	/** A finished scan. {@code xyz} is three ints per cell relative to the origin, {@code flow} three floats per cell. */
	static final class Cells {
		final int origX, origY, origZ;
		final int n;
		final int[] xyz;
		final byte[] kind;
		/** Sources: which of the six faces show (bit per direction, see {@link #DIRS}). Flows: unused. */
		final byte[] faces;
		/** The liquid's surface height above the block's bottom, in ninths (9: a full block, liquid above). */
		final byte[] height;
		final float[] flow;
		final int hash;

		Cells(int ox, int oy, int oz, int n, int[] xyz, byte[] kind, byte[] faces, byte[] height, float[] flow, int hash) {
			this.origX = ox;
			this.origY = oy;
			this.origZ = oz;
			this.n = n;
			this.xyz = xyz;
			this.kind = kind;
			this.faces = faces;
			this.height = height;
			this.flow = flow;
			this.hash = hash;
		}
	}

	/** The six directions: -x, +x, -y, +y, -z, +z (one face bit each). */
	static final int[][] DIRS = {{-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}};

	/** The drawable form: positions relative to the origin, a packed ARGB color per vertex, four vertices per quad. */
	public static final class Mesh {
		public float[] pos = new float[0];
		public int[] color = new int[0];
		public int vertices;
		public int originX;
		public int originY;
		public int originZ;
		/** Counts up each time the mesh is refilled, so a renderer that caches it (a display list) knows to redo it. */
		public int version;
	}

	private final Mesh[] meshes = {new Mesh(), new Mesh()};
	private volatile Mesh mesh = meshes[0];
	private Cells cells;
	private int meshVersion;
	private int meshHash;
	private int meshSettings;

	private boolean scanning;
	private int scanCx, scanCy, scanCz, scanRange, scanVert, scanWhat;
	private int cursor;
	private int total;
	private int cellCount;
	private int[] wxyz = new int[3 * 1024];
	private byte[] wkind = new byte[1024];
	private byte[] wfaces = new byte[1024];
	private byte[] wheight = new byte[1024];
	private float[] wflow = new float[3 * 1024];
	private final float[] flowOut = new float[3];
	private int ticksSinceScan = RESCAN_TICKS;
	private boolean pickUp;

	/** Each game tick while in a world. */
	public void tick(Platform p, ClientConfig c, boolean screenOpen) {
		if (keyPressed(c.liquidKey, !screenOpen && c.liquidKey != null && p.isKeyDown(c.liquidKey))) {
			String note = toggle(c);
			if (com.arcticlauncher.client.ArcticClient.config() == c) {
				com.arcticlauncher.client.ArcticClient.saveConfig();
			}
			p.actionBar(com.arcticlauncher.client.Lang.t(note));
		}
		if (!c.liquidSource || !p.liquidSourceWorks()) {
			pickUp = false;
			if (cells != null || scanning) {
				clear();
			}
			return;
		}
		pickUp = false;
		if (c.liquidBucket) {
			String main = p.heldItemName(false);
			String off = p.heldItemName(true);
			// The ray is only cast while an empty bucket is in hand.
			pickUp = (isEmptyBucket(main) || isEmptyBucket(off)) && canPickUp(main, off, p.liquidAimed());
		}
		int what = what(c);
		Probe probe = p.liquidProbe();
		double[] pos = p.position();
		if (probe == null || pos == null || what == 0) {
			if (cells != null || scanning) {
				clear();
			}
			return;
		}
		int px = (int) Math.floor(pos[0]);
		int py = (int) Math.floor(pos[1]);
		int pz = (int) Math.floor(pos[2]);
		int range = clampRange(c.liquidRange);
		ticksSinceScan++;
		if (!scanning) {
			boolean moved = cells == null || Math.abs(px - cells.origX) > MOVE_RESCAN || Math.abs(pz - cells.origZ) > MOVE_RESCAN
					|| Math.abs(py - cells.origY) > MOVE_RESCAN;
			if (moved || scanRange != range || scanWhat != what || ticksSinceScan >= RESCAN_TICKS) {
				begin(px, py, pz, range, what);
			} else {
				rebuildMesh(c);
				return;
			}
		}
		step(probe, System.nanoTime() + BUDGET_NANOS);
		if (!scanning) {
			ticksSinceScan = 0;
		}
		rebuildMesh(c);
	}

	/** What the scan keeps: bit 0 water sources, 1 lava sources, 2 flowing water, 3 flowing lava. */
	static int what(ClientConfig c) {
		int w = 0;
		if (c.liquidWater) {
			w |= 1 | (c.liquidArrows ? 4 : 0);
		}
		if (c.liquidLava) {
			w |= 2 | (c.liquidArrows ? 8 : 0);
		}
		return w;
	}

	private static boolean wanted(int kind, int what) {
		return kind != 0 && (what & (1 << (kind - 1))) != 0;
	}

	private void begin(int px, int py, int pz, int range, int what) {
		scanning = true;
		scanCx = px;
		scanCy = py;
		scanCz = pz;
		scanRange = range;
		scanVert = Math.min(range, MAX_VERTICAL);
		scanWhat = what;
		cursor = 0;
		total = (2 * range + 1) * (2 * range + 1);
		cellCount = 0;
	}

	private void step(Probe probe, long deadline) {
		int side = 2 * scanRange + 1;
		int lo = Math.max(probe.minY(), scanCy - scanVert);
		int hi = Math.min(probe.maxY() - 1, scanCy + scanVert);
		while (cursor < total) {
			int x = scanCx - scanRange + cursor % side;
			int z = scanCz - scanRange + cursor / side;
			cursor++;
			int dx = x - scanCx;
			int dz = z - scanCz;
			// A round area, not a square one.
			if (dx * dx + dz * dz <= scanRange * scanRange) {
				column(probe, x, z, lo, hi);
			}
			if ((cursor & 7) == 0 && System.nanoTime() > deadline) {
				return;
			}
		}
		finish();
	}

	private void column(Probe probe, int x, int z, int lo, int hi) {
		int below = lo > probe.minY() ? probe.fluid(x, lo - 1, z) : NONE;
		int here = probe.fluid(x, lo, z);
		for (int y = lo; y <= hi && cellCount < MAX_CELLS; y++) {
			int above = y + 1 < probe.maxY() ? probe.fluid(x, y + 1, z) : NONE;
			int kind = kind(here);
			if (wanted(kind, scanWhat)) {
				add(probe, x, y, z, here, below, above, kind);
			}
			below = here;
			here = above;
		}
	}

	private void add(Probe probe, int x, int y, int z, int code, int below, int above, int kind) {
		if (cellCount * 3 + 3 > wxyz.length) {
			wxyz = java.util.Arrays.copyOf(wxyz, wxyz.length * 2);
			wflow = java.util.Arrays.copyOf(wflow, wflow.length * 2);
			wkind = java.util.Arrays.copyOf(wkind, wkind.length * 2);
			wfaces = java.util.Arrays.copyOf(wfaces, wfaces.length * 2);
			wheight = java.util.Arrays.copyOf(wheight, wheight.length * 2);
		}
		int i = cellCount;
		wxyz[i * 3] = x - scanCx;
		wxyz[i * 3 + 1] = y - scanCy;
		wxyz[i * 3 + 2] = z - scanCz;
		wkind[i] = (byte) kind;
		boolean covered = type(above) == type(code);
		wheight[i] = (byte) surface(code, covered);
		if (isSource(code)) {
			int faces = 0;
			for (int d = 0; d < 6; d++) {
				int n = d == 2 ? below : d == 3 ? above : probe.fluid(x + DIRS[d][0], y, z + DIRS[d][2]);
				if (!sameSource(code, n)) {
					faces |= 1 << d;
				}
			}
			wfaces[i] = (byte) faces;
			wflow[i * 3] = 0;
			wflow[i * 3 + 1] = 0;
			wflow[i * 3 + 2] = 0;
		} else {
			wfaces[i] = 0;
			float[] f = flowOut;
			if (!probe.flow(x, y, z, f)) {
				flowOf(probe, x, y, z, code, f);
			}
			wflow[i * 3] = f[0];
			wflow[i * 3 + 1] = f[1];
			wflow[i * 3 + 2] = f[2];
		}
		cellCount++;
	}

	/** Whether a neighbour hides this source's face: a source of the same liquid. */
	static boolean sameSource(int code, int neighbour) {
		return isSource(neighbour) && type(neighbour) == type(code);
	}

	/** The surface height in ninths: a full block when the same liquid is above, otherwise the amount (8 for a source). */
	static int surface(int code, boolean covered) {
		return covered ? 9 : Math.max(1, amount(code));
	}

	/**
	 * Which way liquid flows, worked out like the game does (its {@code FlowingFluid.getFlow}): toward the sides where the
	 * liquid is lower, or where it can fall into an opening below; and down when it's falling beside a wall. Into
	 * {@code out}: a unit vector, or zero when it doesn't move sideways and isn't falling.
	 */
	static void flowOf(Probe probe, int x, int y, int z, int code, float[] out) {
		int type = type(code);
		float own = amount(code) / 9f;
		float vx = 0;
		float vz = 0;
		for (int d = 0; d < 6; d++) {
			if (d == 2 || d == 3) {
				continue;
			}
			int nx = x + DIRS[d][0];
			int nz = z + DIRS[d][2];
			int n = probe.fluid(nx, y, nz);
			if (type(n) != NONE && type(n) != type) {
				continue;
			}
			float h = amount(n) / 9f;
			float diff = 0;
			if (h == 0) {
				if (!probe.solid(nx, y, nz)) {
					int b = probe.fluid(nx, y - 1, nz);
					if (type(b) == NONE || type(b) == type) {
						float hb = amount(b) / 9f;
						if (hb > 0) {
							diff = own - (hb - 0.8888889f);
						}
					}
				}
			} else {
				diff = own - h;
			}
			vx += DIRS[d][0] * diff;
			vz += DIRS[d][2] * diff;
		}
		float vy = 0;
		if (!isSource(code) && amount(code) == FULL && falling(probe, x, y, z, type)) {
			float len = (float) Math.sqrt(vx * vx + vz * vz);
			if (len > 1e-6f) {
				vx /= len;
				vz /= len;
			}
			vy = -6f;
		}
		normalize(vx, vy, vz, out);
	}

	/** Falling liquid (a full block that isn't a source) runs down past a wall at its side, or one above it. */
	private static boolean falling(Probe probe, int x, int y, int z, int type) {
		int up = probe.fluid(x, y + 1, z);
		if (type(up) != type) {
			return false;
		}
		for (int d = 0; d < 6; d++) {
			if (d == 2 || d == 3) {
				continue;
			}
			int nx = x + DIRS[d][0];
			int nz = z + DIRS[d][2];
			if (probe.solid(nx, y, nz) || probe.solid(nx, y + 1, nz)) {
				return true;
			}
		}
		return false;
	}

	static void normalize(float x, float y, float z, float[] out) {
		float len = (float) Math.sqrt(x * x + y * y + z * z);
		if (len < 1e-6f) {
			out[0] = 0;
			out[1] = 0;
			out[2] = 0;
			return;
		}
		out[0] = x / len;
		out[1] = y / len;
		out[2] = z / len;
	}

	private void finish() {
		scanning = false;
		int h = 17;
		for (int i = 0; i < cellCount; i++) {
			h = h * 31 + wxyz[i * 3];
			h = h * 31 + wxyz[i * 3 + 1];
			h = h * 31 + wxyz[i * 3 + 2];
			h = h * 31 + (wkind[i] << 16 | (wfaces[i] & 0xFF) << 8 | wheight[i]);
			h = h * 31 + Float.floatToIntBits(wflow[i * 3]) * 7 + Float.floatToIntBits(wflow[i * 3 + 1]) * 3
					+ Float.floatToIntBits(wflow[i * 3 + 2]);
		}
		if (cells != null && cells.hash == h && cells.n == cellCount && cells.origX == scanCx && cells.origY == scanCy
				&& cells.origZ == scanCz) {
			return;
		}
		cells = new Cells(scanCx, scanCy, scanCz, cellCount, java.util.Arrays.copyOf(wxyz, cellCount * 3),
				java.util.Arrays.copyOf(wkind, cellCount), java.util.Arrays.copyOf(wfaces, cellCount),
				java.util.Arrays.copyOf(wheight, cellCount), java.util.Arrays.copyOf(wflow, cellCount * 3), h);
	}

	/** A hash of every setting the mesh is built from. */
	static int settingsHash(ClientConfig c) {
		int h = clampMode(c.liquidMode);
		h = h * 31 + (c.liquidWater ? 1 : 0);
		h = h * 31 + (c.liquidLava ? 1 : 0);
		h = h * 31 + (c.liquidArrows ? 1 : 0);
		h = h * 31 + argb(c.liquidWaterColor, c.liquidWaterOpacity);
		h = h * 31 + argb(c.liquidLavaColor, c.liquidLavaOpacity);
		h = h * 31 + argb(c.liquidArrowColor, c.liquidArrowOpacity);
		h = h * 31 + clampScale(c.liquidArrowScale);
		return h;
	}

	private void rebuildMesh(ClientConfig c) {
		Cells cs = cells;
		if (cs == null) {
			return;
		}
		Mesh cur = mesh;
		int settings = settingsHash(c);
		if (meshHash == cs.hash && meshSettings == settings && cur.originX == cs.origX && cur.originY == cs.origY
				&& cur.originZ == cs.origZ && cur.version != 0) {
			return;
		}
		Mesh next = cur == meshes[0] ? meshes[1] : meshes[0];
		build(cs, c, next);
		next.version = ++meshVersion;
		meshHash = cs.hash;
		meshSettings = settings;
		mesh = next;
	}

	private void clear() {
		cells = null;
		scanning = false;
		meshHash = 0;
		ticksSinceScan = RESCAN_TICKS;
		Mesh m = mesh;
		Mesh empty = m == meshes[0] ? meshes[1] : meshes[0];
		empty.vertices = 0;
		empty.version = ++meshVersion;
		mesh = empty;
	}

	/** What to draw (an empty mesh when off). */
	public Mesh mesh() {
		return mesh;
	}

	/** Whether a scan is under way (for tests). */
	boolean scanning() {
		return scanning;
	}

	/** Whether the bucket check passed on the last tick (the HUD draws the check mark). */
	public boolean pickUpReady() {
		return pickUp;
	}

	// ---- geometry ----

	/** How far outside the block the highlight sits, so it isn't hidden in the liquid's own faces. */
	static final float INFLATE = 0.004f;
	/** Width of the outline's strips. */
	static final float LINE = 0.035f;
	/** How far above the surface flat arrows float. */
	static final float ARROW_LIFT = 0.02f;

	/** Fill {@code out} with the quads for the cells (arrays only grow, so it rarely allocates). */
	static void build(Cells cs, ClientConfig c, Mesh out) {
		out.vertices = 0;
		out.originX = cs.origX;
		out.originY = cs.origY;
		out.originZ = cs.origZ;
		int mode = clampMode(c.liquidMode);
		int water = argb(c.liquidWaterColor, c.liquidWaterOpacity);
		int lava = argb(c.liquidLavaColor, c.liquidLavaOpacity);
		int arrow = argb(c.liquidArrowColor, c.liquidArrowOpacity);
		float scale = clampScale(c.liquidArrowScale) / 100f;
		for (int i = 0; i < cs.n && out.vertices < MAX_VERTICES; i++) {
			float x = cs.xyz[i * 3];
			float y = cs.xyz[i * 3 + 1];
			float z = cs.xyz[i * 3 + 2];
			int kind = cs.kind[i];
			float h = cs.height[i] / 9f;
			if (kind == WATER_SOURCE || kind == LAVA_SOURCE) {
				if ((kind == WATER_SOURCE ? !c.liquidWater : !c.liquidLava)) {
					continue;
				}
				int fill = kind == WATER_SOURCE ? water : lava;
				source(out, x, y, z, h, cs.faces[i], mode, fill);
			} else if (c.liquidArrows && (kind == WATER_FLOW ? c.liquidWater : c.liquidLava)) {
				float fx = cs.flow[i * 3];
				float fy = cs.flow[i * 3 + 1];
				float fz = cs.flow[i * 3 + 2];
				if (fx == 0 && fy == 0 && fz == 0) {
					continue;
				}
				boolean flat = Math.abs(fy) < 0.5f;
				float cy = flat ? y + h + ARROW_LIFT : y + 0.5f;
				arrow(out, x + 0.5f, cy, z + 0.5f, fx, fy, fz, scale, arrow);
			}
		}
	}

	/** One source block's box (up to its surface), its shown faces filled and/or framed. */
	static void source(Mesh m, float x, float y, float z, float h, int faces, int mode, int fill) {
		float e = INFLATE;
		float x0 = x - e, y0 = y - e, z0 = z - e;
		float x1 = x + 1 + e, y1 = y + h + e, z1 = z + 1 + e;
		int line = outlineColor(fill, mode);
		for (int d = 0; d < 6; d++) {
			if ((faces & (1 << d)) == 0) {
				continue;
			}
			int axis = d / 2;
			float at = (d & 1) == 0 ? (axis == 0 ? x0 : axis == 1 ? y0 : z0) : (axis == 0 ? x1 : axis == 1 ? y1 : z1);
			// The face's two other axes: x -> (y, z), y -> (x, z), z -> (x, y).
			float u0 = axis == 0 ? y0 : x0;
			float u1 = axis == 0 ? y1 : x1;
			float v0 = axis == 2 ? y0 : z0;
			float v1 = axis == 2 ? y1 : z1;
			if (mode != OUTLINE && (fill >>> 24) != 0) {
				rect(m, axis, at, u0, u1, v0, v1, fill);
			}
			if (mode != FILL && (line >>> 24) != 0) {
				frame(m, axis, at, u0, u1, v0, v1, line);
			}
		}
	}

	/** The border of a face as four strips lying in it (long sides whole, short sides between them, so none overlap). */
	static void frame(Mesh m, int axis, float at, float u0, float u1, float v0, float v1, int color) {
		float t = Math.min(LINE, Math.min((u1 - u0) / 2, (v1 - v0) / 2));
		rect(m, axis, at, u0, u1, v0, v0 + t, color);
		rect(m, axis, at, u0, u1, v1 - t, v1, color);
		rect(m, axis, at, u0, u0 + t, v0 + t, v1 - t, color);
		rect(m, axis, at, u1 - t, u1, v0 + t, v1 - t, color);
	}

	/** An axis-aligned rectangle on the plane where coordinate {@code axis} is {@code at}. */
	static void rect(Mesh m, int axis, float at, float u0, float u1, float v0, float v1, int color) {
		ensure(m, 4);
		if (axis == 0) {
			put(m, at, u0, v0, color);
			put(m, at, u1, v0, color);
			put(m, at, u1, v1, color);
			put(m, at, u0, v1, color);
		} else if (axis == 1) {
			put(m, u0, at, v0, color);
			put(m, u0, at, v1, color);
			put(m, u1, at, v1, color);
			put(m, u1, at, v0, color);
		} else {
			put(m, u0, v0, at, color);
			put(m, u1, v0, at, color);
			put(m, u1, v1, at, color);
			put(m, u0, v1, at, color);
		}
	}

	/** Arrow proportions at 100%, in blocks along the arrow: the tail, where the head starts, the tip. */
	static final float TAIL = -0.32f;
	static final float NECK = 0.04f;
	static final float TIP = 0.34f;
	static final float SHAFT_HALF = 0.06f;
	static final float HEAD_HALF = 0.2f;

	/**
	 * A 3D arrow centered at (cx, cy, cz) pointing along the unit vector (dx, dy, dz): the same flat arrow in two planes
	 * at right angles through its axis (so it reads from any side), each a shaft quad and a head triangle.
	 */
	static void arrow(Mesh m, float cx, float cy, float cz, float dx, float dy, float dz, float scale, int color) {
		float[] a = AXES;
		axes(dx, dy, dz, a);
		arrowPlane(m, cx, cy, cz, dx, dy, dz, a[0], a[1], a[2], scale, color);
		arrowPlane(m, cx, cy, cz, dx, dy, dz, a[3], a[4], a[5], scale, color);
	}

	/** Scratch for {@link #arrow} (meshes are built on the game thread only). */
	private static final float[] AXES = new float[6];

	/**
	 * Two unit vectors at right angles to (dx, dy, dz) and to each other, into {@code out} (first three: the side one,
	 * level when the arrow isn't vertical; last three: the other).
	 */
	static void axes(float dx, float dy, float dz, float[] out) {
		// side = d x up; for a vertical arrow (no such side) east instead.
		float sx = -dz;
		float sz = dx;
		float len = (float) Math.sqrt(sx * sx + sz * sz);
		if (len < 1e-4f) {
			sx = 1;
			sz = 0;
			len = 1;
		}
		sx /= len;
		sz /= len;
		out[0] = sx;
		out[1] = 0;
		out[2] = sz;
		// other = d x side
		float ox = dy * sz;
		float oy = dz * sx - dx * sz;
		float oz = -dy * sx;
		float ol = (float) Math.sqrt(ox * ox + oy * oy + oz * oz);
		out[3] = ox / ol;
		out[4] = oy / ol;
		out[5] = oz / ol;
	}

	private static void arrowPlane(Mesh m, float cx, float cy, float cz, float dx, float dy, float dz, float sx, float sy, float sz,
			float scale, int color) {
		float tail = TAIL * scale;
		float neck = NECK * scale;
		float tip = TIP * scale;
		float shaft = SHAFT_HALF * scale;
		float head = HEAD_HALF * scale;
		ensure(m, 8);
		// The shaft.
		put(m, cx + dx * tail - sx * shaft, cy + dy * tail - sy * shaft, cz + dz * tail - sz * shaft, color);
		put(m, cx + dx * tail + sx * shaft, cy + dy * tail + sy * shaft, cz + dz * tail + sz * shaft, color);
		put(m, cx + dx * neck + sx * shaft, cy + dy * neck + sy * shaft, cz + dz * neck + sz * shaft, color);
		put(m, cx + dx * neck - sx * shaft, cy + dy * neck - sy * shaft, cz + dz * neck - sz * shaft, color);
		// The head: a triangle (a quad with its tip twice).
		put(m, cx + dx * neck - sx * head, cy + dy * neck - sy * head, cz + dz * neck - sz * head, color);
		put(m, cx + dx * neck + sx * head, cy + dy * neck + sy * head, cz + dz * neck + sz * head, color);
		put(m, cx + dx * tip, cy + dy * tip, cz + dz * tip, color);
		put(m, cx + dx * tip, cy + dy * tip, cz + dz * tip, color);
	}

	private static void ensure(Mesh m, int more) {
		int need = (m.vertices + more) * 3;
		if (need > m.pos.length) {
			int size = Math.max(need, m.pos.length * 2 + 3 * 4096);
			size -= size % 12;
			if (size < need) {
				size += 12;
			}
			m.pos = java.util.Arrays.copyOf(m.pos, size);
			m.color = java.util.Arrays.copyOf(m.color, size / 3);
		}
	}

	private static void put(Mesh m, float x, float y, float z, int color) {
		int v = m.vertices++;
		m.pos[v * 3] = x;
		m.pos[v * 3 + 1] = y;
		m.pos[v * 3 + 2] = z;
		m.color[v] = color;
	}

	// ---- the HUD check mark ----

	/** The check mark as pixel rows, top to bottom (one char per GUI pixel): crisp at any GUI scale, no font needed. */
	static final String[] CHECK = {
			"........##",
			".......###",
			"##....###.",
			"###..###..",
			".#####....",
			"..###.....",
			"...#......"};
	public static final int CHECK_COLOR = 0xFF4ADE5C;
	public static final int CHECK_SHADOW = 0xB0000000;
	/** Where the mark sits: this far right of the screen's center, and its top this far above it. */
	public static final int CHECK_DX = 7;
	public static final int CHECK_DY = 3;

	/** The check mark as rectangles {x0, y0, x1, y1} (one per run of set pixels), relative to its top left corner. */
	static int[][] checkRects() {
		java.util.List<int[]> out = new java.util.ArrayList<>();
		for (int row = 0; row < CHECK.length; row++) {
			String line = CHECK[row];
			int start = -1;
			for (int col = 0; col <= line.length(); col++) {
				boolean on = col < line.length() && line.charAt(col) == '#';
				if (on && start < 0) {
					start = col;
				} else if (!on && start >= 0) {
					out.add(new int[] {start, row, col, row + 1});
					start = -1;
				}
			}
		}
		return out.toArray(new int[0][]);
	}

	private static final int[][] CHECK_RECTS = checkRects();

	/** Draw the check mark next to the crosshair (screen center {@code cx}, {@code cy}), with a dark edge under it. */
	public static void drawCheck(com.arcticlauncher.client.gfx.Gfx g, int cx, int cy) {
		int left = cx + CHECK_DX;
		int top = cy - CHECK_DY;
		for (int[] r : CHECK_RECTS) {
			g.fill(left + r[0] + 1, top + r[1] + 1, left + r[2] + 1, top + r[3] + 1, CHECK_SHADOW);
		}
		for (int[] r : CHECK_RECTS) {
			g.fill(left + r[0], top + r[1], left + r[2], top + r[3], CHECK_COLOR);
		}
	}
}
