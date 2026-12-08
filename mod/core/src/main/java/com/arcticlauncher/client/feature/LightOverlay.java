package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * Light Overlay: a marker on the ground of every block around you where a hostile mob could spawn. Red = they can
 * spawn now, orange = only at night, green = safe (optional).
 *
 * <p>The world is read per 16x16x16 section, a little every tick (a time budget, on the game thread, so no world is
 * read from another thread), nearest sections first. Each section keeps its spawnable blocks with their raw block and
 * sky light, so a new range, style, colors or the time of day only rebuild the mesh from the cache; only a changed
 * block (its sections, after the client's light catches up) or a slow background refresh reads the world again.
 * Turning the overlay off keeps the cache and the last mesh, so turning it back on shows them on the next frame.
 */
public final class LightOverlay {
	public static final int RED = 0;
	public static final int YELLOW = 1;
	public static final int GREEN = 2;

	/** Style names, by config value (the values stay put: 0 - 2 were the first styles). */
	public static final String[] STYLES = {"mods.light_style.squares", "mods.light_style.crosses", "mods.light_style.numbers",
			"mods.light_style.carpet", "mods.light_style.dots"};
	public static final int SQUARES = 0;
	public static final int CROSSES = 1;
	public static final int NUMBERS = 2;
	public static final int CARPET = 3;
	public static final int DOTS = 4;
	/** The order the styles are offered in on the Light page. */
	public static final int[] STYLE_ORDER = {CARPET, SQUARES, DOTS, CROSSES, NUMBERS};

	/** Horizontal ranges offered, in blocks. */
	public static final int[] RANGES = {8, 16, 24, 32, 48, 64};
	public static final int DEFAULT_RANGE = 16;
	/** Up and down ranges offered, in blocks. */
	public static final int[] VERTICALS = {4, 8, 12, 16, 24, 32};
	public static final int DEFAULT_VERTICAL = 12;
	public static final int MIN_ALPHA = 10;
	public static final int MAX_ALPHA = 90;
	public static final int DEFAULT_ALPHA = 40;
	/** Most cells put in one mesh (nearest first). */
	static final int MAX_CELLS = 65536;
	/** Most vertices drawn (65536 quads): the numbers of a huge cave stop here, nearest kept. */
	static final int MAX_VERTICES = 262144;
	/** Ticks after which a cached section is read again anyway (a chunk that arrived, light the server sent). */
	static final int REFRESH_TICKS = 60;
	/** Sooner for a section that had nothing to mark (often read before its chunk or its light arrived). */
	static final int REFRESH_EMPTY_TICKS = 20;
	/** Block distance the player may walk from the mesh's center before it's rebuilt around them (from the cache). */
	static final int MOVE_REBUILD = 2;
	/** Time per tick for sections never read or touched by a block change. */
	static final long BUDGET_NANOS = 1_500_000L;
	/** Time per tick for the background refresh of sections already shown. */
	static final long REFRESH_NANOS = 300_000L;
	/** Ticks between mesh rebuilds for newly read sections alone (moving or a setting rebuilds at once). */
	static final int READ_REBUILD_TICKS = 2;
	/** Highest sky light at which hostile mobs spawn (after the night/rain darkening). */
	static final int SKY_LIMIT = 7;
	/** Game ticks after a block changes near you before it's read again (the client's light catches up first). */
	static final int CHANGE_DELAY = 2;
	/** Blocks around a change whose light it can alter (a torch lights 14 blocks). */
	static final int CHANGE_REACH = 15;
	/** Sections kept beyond the range before they're dropped from the cache. */
	static final int KEEP_SECTIONS = 2;

	/** Which way the numbers read: the way you look, in 90 degree steps. */
	public static final int SOUTH = 0;
	public static final int WEST = 1;
	public static final int NORTH = 2;
	public static final int EAST = 3;

	/** What the scan asks the world (implemented per Minecraft version, game thread only). */
	public interface Probe {
		/** Whether a hostile ground mob can spawn standing at this block (the game's own placement rules), light aside. */
		boolean canSpawn(int x, int y, int z);

		int blockLight(int x, int y, int z);

		int skyLight(int x, int y, int z);

		/** How much the sky's light is dimmed right now (0 by day, about 11 at night, in between in rain). */
		int skyDarken();

		/** The highest block light a hostile mob still spawns in: 0 from 1.18 on, 7 before. */
		int blockLimit();

		int minY();

		int maxY();

		/** The world read (compared by identity: a new world or dimension drops the cache). */
		default Object world() {
			return null;
		}

		/**
		 * Where the view is: the camera entity's x, y, z (a spectated player or a replay camera, not always you), or
		 * null for the local player's position. The scan and the mesh are centered here, as the draw is.
		 */
		default double[] viewer() {
			return null;
		}
	}

	/** Cells for {@link #build}: positions relative to the origin, three ints per cell. */
	public static final class Cells {
		final int origX, origY, origZ;
		final int n;
		final int[] xyz;
		final byte[] kind;
		final byte[] light;

		Cells(int ox, int oy, int oz, int n, int[] xyz, byte[] kind, byte[] light) {
			this.origX = ox;
			this.origY = oy;
			this.origZ = oz;
			this.n = n;
			this.xyz = xyz;
			this.kind = kind;
			this.light = light;
		}

		public int count() {
			return n;
		}

		public int kindAt(int i) {
			return kind[i];
		}
	}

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

	/** One 16x16x16 block section's spawnable blocks, as read. */
	static final class Section {
		final int sx, sy, sz;
		/** Local index per cell: {@code y << 8 | z << 4 | x}. */
		short[] at = new short[0];
		byte[] block = new byte[0];
		byte[] sky = new byte[0];
		int n;
		int hash;
		/** Tick it was last read. */
		long readAt = Long.MIN_VALUE;
		/** Tick it must be read again by (a block changed), or {@code Long.MAX_VALUE}. */
		long dueAt = Long.MAX_VALUE;
		/** Tick of the last block change that touched it. */
		long changedAt = Long.MIN_VALUE;

		Section(int sx, int sy, int sz) {
			this.sx = sx;
			this.sy = sy;
			this.sz = sz;
		}
	}

	static long key(int sx, int sy, int sz) {
		return ((long) (sx & 0x3FFFFF) << 42) | ((long) (sz & 0x3FFFFF) << 20) | (sy & 0xFFFFF);
	}

	private final java.util.HashMap<Long, Section> sections = new java.util.HashMap<Long, Section>();
	private Object world;
	private long now;
	/** Sections in range, nearest first, around {@link #wantSx} etc. */
	private long[] wanted = new long[0];
	private int wantSx = Integer.MIN_VALUE, wantSy, wantSz, wantRange = -1, wantVert = -1, wantMinY, wantMaxY;

	// ---- the section being read ----
	private Section reading;
	/** The section being read is only a background refresh. */
	private boolean refreshing;
	/** A block changed in the section being read: read it again once done. */
	private boolean readingChanged;
	private long readStart;
	private int cursor;
	private int rn;
	private short[] rat = new short[4096];
	private byte[] rblock = new byte[4096];
	private byte[] rsky = new byte[4096];

	// ---- the mesh ----
	private final Mesh[] meshes = {new Mesh(), new Mesh()};
	private volatile Mesh mesh = meshes[0];
	private int meshVersion;
	private boolean meshDirty = true;
	private long meshBuiltAt = Long.MIN_VALUE / 2;
	private int meshStyle = -1, meshAlpha = -1, meshRange = -1, meshVert = -1, meshDark = -1, meshLimit = -1;
	private boolean meshSafe, meshOnly;
	private int meshFacing = NORTH;
	private int[] gxyz = new int[3 * 4096];
	private byte[] gkind = new byte[4096];
	private byte[] glight = new byte[4096];

	private boolean wasKeyDown;
	/** When the overlay was last turned on (nanoTime), until it's first drawn; and how long that took. */
	private volatile long toggledAt;
	private volatile long toggleNanos = -1;

	/** For the status line: sections read, the time it took, cells in the mesh. */
	private long statReads;
	private long statNanos;
	private int statCells;

	/**
	 * Each frame (game thread): the toggle key, read every frame so it flips on the frame it's pressed. Nothing is
	 * recomputed here: the cached mesh is drawn (or not) from this frame on.
	 */
	public void frame(Platform p, ClientConfig c, boolean screenOpen) {
		boolean keyDown = !screenOpen && c.lightKey != null && !"key.keyboard.unknown".equals(c.lightKey) && p.isKeyDown(c.lightKey);
		if (keyDown && !wasKeyDown) {
			toggle(c);
		}
		wasKeyDown = keyDown;
	}

	/** Flip the overlay on or off (the key; also timed, see {@link #lastToggleNanos()}). */
	public void toggle(ClientConfig c) {
		c.lightOverlay = !c.lightOverlay;
		toggledAt = c.lightOverlay ? System.nanoTime() : 0;
	}

	/**
	 * The mesh for this frame's drawing, or null to draw nothing (off, or nothing marked). Also notes the first frame
	 * drawn after the overlay was turned on.
	 */
	public Mesh drawMesh(ClientConfig c) {
		if (c == null || !c.lightOverlay) {
			return null;
		}
		Mesh m = mesh;
		long t = toggledAt;
		if (t != 0 && m.vertices > 0) {
			toggledAt = 0;
			toggleNanos = System.nanoTime() - t;
		}
		return m.vertices == 0 ? null : m;
	}

	/** Nanoseconds from the last turn-on to the first frame that drew the overlay (-1: none yet). */
	public long lastToggleNanos() {
		return toggleNanos;
	}

	/** Each game tick while in a world. */
	public void tick(Platform p, ClientConfig c, boolean screenOpen) {
		if (!c.lightOverlay || !p.lightOverlayWorks()) {
			// Off: the cache and the mesh are kept (block changes still mark sections), for an instant turn-on.
			return;
		}
		Probe probe = p.lightProbe();
		if (probe == null) {
			return;
		}
		double[] view = probe.viewer();
		double[] pos = view != null ? view : p.position();
		if (pos == null) {
			return;
		}
		Object w = probe.world();
		if (w != world) {
			reset();
			world = w;
		}
		now++;
		int px = (int) Math.floor(pos[0]);
		int py = (int) Math.floor(pos[1]);
		int pz = (int) Math.floor(pos[2]);
		int range = snap(c.lightRange, RANGES);
		int vert = snap(c.lightVertical, VERTICALS);
		want(px >> 4, py >> 4, pz >> 4, range, vert, probe.minY(), probe.maxY());
		long start = System.nanoTime();
		long deadline = start + BUDGET_NANOS;
		while (System.nanoTime() < deadline) {
			if (reading == null && !next()) {
				break;
			}
			// Only a little time for refreshing what's already shown, so a settled overlay costs next to nothing.
			read(probe, refreshing ? Math.min(deadline, start + REFRESH_NANOS) : deadline);
			if (refreshing && reading != null) {
				break;
			}
		}
		statNanos += System.nanoTime() - start;
		double[] cam = p.camera();
		int facing = facing(cam != null && cam.length > 3 ? cam[3] : pos.length > 3 ? pos[3] : 180);
		rebuildMesh(c, px, py, pz, range, vert, facing, probe.skyDarken(), probe.blockLimit());
	}

	/** The nearest offered value to {@code v}. */
	public static int snap(int v, int[] options) {
		int best = options[0];
		for (int o : options) {
			if (Math.abs(o - v) < Math.abs(best - v)) {
				best = o;
			}
		}
		return best;
	}

	/** The 90 degree step you look along: {@link #SOUTH}, {@link #WEST}, {@link #NORTH} or {@link #EAST} (the game's yaw). */
	public static int facing(double yaw) {
		return Math.floorMod((int) Math.round(yaw / 90.0), 4);
	}

	/** The sections in range around the player's section, nearest first; far ones dropped from the cache. */
	private void want(int sx, int sy, int sz, int range, int vert, int minY, int maxY) {
		if (sx == wantSx && sy == wantSy && sz == wantSz && range == wantRange && vert == wantVert && minY == wantMinY && maxY == wantMaxY) {
			return;
		}
		wantSx = sx;
		wantSy = sy;
		wantSz = sz;
		wantRange = range;
		wantVert = vert;
		wantMinY = minY;
		wantMaxY = maxY;
		int rs = (range + 15) / 16 + 1;
		int vs = (vert + 15) / 16 + 1;
		int lo = Math.max(sy - vs, minY >> 4);
		int hi = Math.min(sy + vs, (maxY - 1) >> 4);
		java.util.ArrayList<long[]> list = new java.util.ArrayList<long[]>();
		double reach = range + 24;
		for (int x = sx - rs; x <= sx + rs; x++) {
			for (int z = sz - rs; z <= sz + rs; z++) {
				// Section centers within the circle plus a section's half diagonal.
				double dx = (x - sx) * 16;
				double dz = (z - sz) * 16;
				if (dx * dx + dz * dz > reach * reach) {
					continue;
				}
				for (int y = lo; y <= hi; y++) {
					long d = (long) ((x - sx) * (x - sx) + (z - sz) * (z - sz)) * 4 + (long) (y - sy) * (y - sy);
					list.add(new long[] {d, key(x, y, z)});
				}
			}
		}
		java.util.Collections.sort(list, (a, b) -> Long.compare(a[0], b[0]));
		wanted = new long[list.size()];
		for (int i = 0; i < wanted.length; i++) {
			wanted[i] = list.get(i)[1];
		}
		// Drop what's well out of range (it's read again if you come back).
		int keepH = rs + KEEP_SECTIONS;
		int keepV = vs + KEEP_SECTIONS;
		java.util.Iterator<Section> it = sections.values().iterator();
		while (it.hasNext()) {
			Section s = it.next();
			if (Math.abs(s.sx - sx) > keepH || Math.abs(s.sz - sz) > keepH || Math.abs(s.sy - sy) > keepV) {
				it.remove();
				meshDirty = true;
			}
		}
		meshDirty = true;
	}

	/** Pick the next section to read: one never read, then one a block change touched, then the stalest. */
	private boolean next() {
		Section stale = null;
		Section due = null;
		for (long k : wanted) {
			Section s = sections.get(k);
			if (s == null) {
				int sx = (int) (k >> 42);
				int sz = (int) (k << 22 >> 42);
				int sy = (int) (k << 44 >> 44);
				start(new Section(sx, sy, sz), false);
				return true;
			}
			if (due == null && s.dueAt <= now) {
				due = s;
			}
			if (now - s.readAt >= (s.n == 0 ? REFRESH_EMPTY_TICKS : REFRESH_TICKS) && (stale == null || s.readAt < stale.readAt)) {
				stale = s;
			}
		}
		Section pick = due != null ? due : stale;
		if (pick == null) {
			return false;
		}
		start(new Section(pick.sx, pick.sy, pick.sz), due == null);
		return true;
	}

	private void start(Section s, boolean refresh) {
		reading = s;
		refreshing = refresh;
		readingChanged = false;
		readStart = now;
		cursor = 0;
		rn = 0;
	}

	/** Read the current section until done or the deadline. */
	private void read(Probe probe, long deadline) {
		Section s = reading;
		int bx = s.sx << 4;
		int by = s.sy << 4;
		int bz = s.sz << 4;
		int minY = probe.minY();
		int maxY = probe.maxY();
		while (cursor < 4096) {
			int i = cursor++;
			int y = by + (i >> 8);
			if (y >= minY && y < maxY) {
				int x = bx + (i & 15);
				int z = bz + ((i >> 4) & 15);
				if (probe.canSpawn(x, y, z)) {
					rat[rn] = (short) i;
					rblock[rn] = (byte) probe.blockLight(x, y, z);
					rsky[rn] = (byte) probe.skyLight(x, y, z);
					rn++;
				}
			}
			if ((cursor & 63) == 0 && System.nanoTime() > deadline) {
				return;
			}
		}
		finish(s);
	}

	private void finish(Section s) {
		reading = null;
		statReads++;
		int h = 17;
		for (int i = 0; i < rn; i++) {
			h = (h * 31 + rat[i]) * 31 + rblock[i] * 16 + rsky[i];
		}
		long k = key(s.sx, s.sy, s.sz);
		Section old = sections.get(k);
		if (old != null && old.hash == h && old.n == rn) {
			old.readAt = now;
			if (readingChanged) {
				old.changedAt = now;
				old.dueAt = now + CHANGE_DELAY;
				return;
			}
			old.dueAt = old.changedAt >= readStart ? Math.max(old.dueAt, now + 1) : Long.MAX_VALUE;
			return;
		}
		s.n = rn;
		s.at = java.util.Arrays.copyOf(rat, rn);
		s.block = java.util.Arrays.copyOf(rblock, rn);
		s.sky = java.util.Arrays.copyOf(rsky, rn);
		s.hash = h;
		s.readAt = now;
		if (readingChanged) {
			s.changedAt = now;
			s.dueAt = now + CHANGE_DELAY;
		} else if (old != null && old.changedAt >= readStart) {
			// Changed again while it was being read: read once more.
			s.changedAt = old.changedAt;
			s.dueAt = Math.max(old.dueAt, now + 1);
		}
		sections.put(k, s);
		meshDirty = true;
	}

	/**
	 * A block changed (game thread): the cached sections its light can reach are read again in a moment, so a torch
	 * you place turns the markers around it green within a fraction of a second. Kept up while the overlay is off.
	 */
	public void blockChanged(int x, int y, int z) {
		Section r = reading;
		if (r != null && Math.abs((r.sx << 4) + 8 - x) <= CHANGE_REACH + 8 && Math.abs((r.sy << 4) + 8 - y) <= CHANGE_REACH + 8
				&& Math.abs((r.sz << 4) + 8 - z) <= CHANGE_REACH + 8) {
			readingChanged = true;
		}
		if (sections.isEmpty()) {
			return;
		}
		for (int sx = (x - CHANGE_REACH) >> 4; sx <= (x + CHANGE_REACH) >> 4; sx++) {
			for (int sz = (z - CHANGE_REACH) >> 4; sz <= (z + CHANGE_REACH) >> 4; sz++) {
				for (int sy = (y - CHANGE_REACH) >> 4; sy <= (y + CHANGE_REACH) >> 4; sy++) {
					Section s = sections.get(key(sx, sy, sz));
					if (s != null) {
						s.changedAt = now;
						s.dueAt = Math.min(s.dueAt, now + CHANGE_DELAY);
					}
				}
			}
		}
	}

	/** Whether a re-read for a changed block is waiting (tests). */
	boolean changePending() {
		for (Section s : sections.values()) {
			if (s.dueAt != Long.MAX_VALUE) {
				return true;
			}
		}
		return false;
	}

	int cachedSections() {
		return sections.size();
	}

	long reads() {
		return statReads;
	}

	/**
	 * The color of a spawnable block. Red: mobs can spawn right now (block light low enough and the sky, dimmed by the
	 * time of day or weather, dark enough). Yellow (orange on screen): block light allows it and the sky is bright only
	 * because of the day: they spawn here at night. Green: block light too high, never.
	 */
	public static int classify(int blockLight, int skyLight, int skyDarken, int blockLimit) {
		if (blockLight > blockLimit) {
			return GREEN;
		}
		return skyLight - skyDarken <= SKY_LIMIT ? RED : YELLOW;
	}

	/** Whether a cell of this kind is shown with these settings. */
	static boolean shown(int kind, boolean showSafe, boolean onlySpawnable) {
		if (onlySpawnable) {
			return kind == RED;
		}
		return kind != GREEN || showSafe;
	}

	private void rebuildMesh(ClientConfig c, int px, int py, int pz, int range, int vert, int facing, int dark, int limit) {
		Mesh cur = mesh;
		int style = Math.max(0, Math.min(STYLES.length - 1, c.lightStyle));
		int alpha = Math.max(MIN_ALPHA, Math.min(MAX_ALPHA, c.lightCarpetAlpha));
		boolean moved = Math.abs(px - cur.originX) > MOVE_REBUILD || Math.abs(py - cur.originY) > MOVE_REBUILD
				|| Math.abs(pz - cur.originZ) > MOVE_REBUILD;
		// Only numbers turn with you; the other styles look the same from every side.
		boolean sameFacing = style != NUMBERS || meshFacing == facing;
		boolean same = !moved && sameFacing && meshStyle == style && meshAlpha == alpha && meshSafe == c.lightShowSafe
				&& meshOnly == c.lightOnlySpawnable && meshRange == range && meshVert == vert && meshDark == dark && meshLimit == limit;
		if (same && (!meshDirty || now - meshBuiltAt < READ_REBUILD_TICKS)) {
			return;
		}
		Cells cs = gather(px, py, pz, range, vert, dark, limit, c.lightShowSafe, c.lightOnlySpawnable);
		Mesh next = cur == meshes[0] ? meshes[1] : meshes[0];
		build(cs, style, facing, alpha, next);
		next.version = ++meshVersion;
		meshDirty = false;
		meshBuiltAt = now;
		meshFacing = facing;
		meshStyle = style;
		meshAlpha = alpha;
		meshSafe = c.lightShowSafe;
		meshOnly = c.lightOnlySpawnable;
		meshRange = range;
		meshVert = vert;
		meshDark = dark;
		meshLimit = limit;
		statCells = cs.n;
		mesh = next;
	}

	/** The shown cells in range of (px, py, pz) from the cache, nearest sections first. */
	private Cells gather(int px, int py, int pz, int range, int vert, int dark, int limit, boolean safe, boolean only) {
		int n = 0;
		int r2 = range * range;
		for (long k : wanted) {
			Section s = sections.get(k);
			if (s == null) {
				continue;
			}
			int bx = s.sx << 4;
			int by = s.sy << 4;
			int bz = s.sz << 4;
			for (int i = 0; i < s.n && n < MAX_CELLS; i++) {
				int at = s.at[i];
				int dx = bx + (at & 15) - px;
				int dy = by + (at >> 8) - py;
				int dz = bz + ((at >> 4) & 15) - pz;
				if (dx * dx + dz * dz > r2 || dy > vert || dy < -vert) {
					continue;
				}
				int kind = classify(s.block[i], s.sky[i], dark, limit);
				if (!shown(kind, safe, only)) {
					continue;
				}
				if (n * 3 + 3 > gxyz.length) {
					gxyz = java.util.Arrays.copyOf(gxyz, gxyz.length * 2);
					gkind = java.util.Arrays.copyOf(gkind, gkind.length * 2);
					glight = java.util.Arrays.copyOf(glight, glight.length * 2);
				}
				gxyz[n * 3] = dx;
				gxyz[n * 3 + 1] = dy;
				gxyz[n * 3 + 2] = dz;
				gkind[n] = (byte) kind;
				glight[n] = s.block[i];
				n++;
			}
		}
		return new Cells(px, py, pz, n, gxyz, gkind, glight);
	}

	/** Everything dropped (a new world). */
	private void reset() {
		sections.clear();
		reading = null;
		wantSx = Integer.MIN_VALUE;
		wanted = new long[0];
		meshDirty = true;
		Mesh m = mesh;
		Mesh empty = m == meshes[0] ? meshes[1] : meshes[0];
		empty.vertices = 0;
		empty.version = ++meshVersion;
		mesh = empty;
	}

	/** The last built mesh (drawn while the overlay is on; see {@link #drawMesh}). */
	public Mesh mesh() {
		return mesh;
	}

	/** For the self-tests: cached sections, sections read and the time spent, blocks in the mesh. */
	public String status() {
		return statCells + " spots, sky darkness " + meshDark + ", " + sections.size() + " sections cached, " + statReads + " reads in " + (statNanos / 1000) / 1000f + " ms"; // i18n-ignore: self-test log line, never shown
	}

	// ---- geometry ----

	static final int COLOR_RED = 0xB8FF2020;
	/** Orange like Lighty's "spawns at night" (named yellow in the code since the first version). */
	static final int COLOR_YELLOW = 0xB8FF9A1F;
	static final int COLOR_GREEN = 0xB820E040;
	/** How far above the block's top face the markers float, so they don't flicker against it. */
	static final float LIFT = 0.005f;
	/** The carpet style's height: a carpet block is 1/16 tall. */
	static final float CARPET_HEIGHT = 1f / 16f;

	static int color(int kind) {
		return kind == RED ? COLOR_RED : kind == YELLOW ? COLOR_YELLOW : COLOR_GREEN;
	}

	/** {@link #build(Cells, int, int, int, Mesh)} with numbers read looking north. */
	static void build(Cells cs, int style, Mesh out) {
		build(cs, style, NORTH, DEFAULT_ALPHA, out);
	}

	static void build(Cells cs, int style, int facing, Mesh out) {
		build(cs, style, facing, DEFAULT_ALPHA, out);
	}

	/**
	 * Fill {@code out} with the quads for the cells in the given style, numbers reading the way you look along
	 * {@code facing}, the carpet at {@code alpha} percent (arrays only grow, so it rarely allocates).
	 */
	static void build(Cells cs, int style, int facing, int alpha, Mesh out) {
		out.vertices = 0;
		out.originX = cs.origX;
		out.originY = cs.origY;
		out.originZ = cs.origZ;
		int carpetAlpha = Math.round(Math.max(0, Math.min(100, alpha)) * 2.55f) << 24;
		long[] taken = null;
		if (style == CARPET) {
			taken = new long[cs.n];
			for (int i = 0; i < cs.n; i++) {
				taken[i] = cell(cs.xyz[i * 3], cs.xyz[i * 3 + 1], cs.xyz[i * 3 + 2]);
			}
			java.util.Arrays.sort(taken);
		}
		for (int i = 0; i < cs.n && out.vertices < MAX_VERTICES; i++) {
			float x = cs.xyz[i * 3];
			float y = cs.xyz[i * 3 + 1] + LIFT;
			float z = cs.xyz[i * 3 + 2];
			int col = color(cs.kind[i]);
			if (style == CROSSES) {
				line(out, x + 0.15f, z + 0.15f, x + 0.85f, z + 0.85f, y, col);
				line(out, x + 0.85f, z + 0.15f, x + 0.15f, z + 0.85f, y, col);
			} else if (style == NUMBERS) {
				number(out, cs.light[i], x, y, z, col | 0xFF000000, facing);
			} else if (style == CARPET) {
				carpet(out, taken, cs.xyz[i * 3], cs.xyz[i * 3 + 1], cs.xyz[i * 3 + 2], (col & 0xFFFFFF) | carpetAlpha);
			} else if (style == DOTS) {
				quad(out, x + 0.375f, z + 0.375f, x + 0.625f, z + 0.625f, y, col | 0xFF000000);
			} else {
				quad(out, x + 0.1f, z + 0.1f, x + 0.9f, z + 0.9f, y, col);
			}
		}
	}

	private static long cell(int x, int y, int z) {
		return ((long) (x & 0x1FFFFF) << 42) | ((long) (z & 0x1FFFFF) << 21) | (y & 0x1FFFFF);
	}

	/**
	 * A 1/16 block tall slab on the block's top face: the top and the four sides, the sides a bit darker. A side
	 * that touches the next carpet is left out (it would be inside the carpet), and there's no underside.
	 */
	private static void carpet(Mesh m, long[] taken, int bx, int by, int bz, int color) {
		float x0 = bx, x1 = bx + 1, z0 = bz, z1 = bz + 1;
		float y0 = by, y1 = by + CARPET_HEIGHT;
		quad(m, x0, z0, x1, z1, y1, color);
		int side = (color & 0xFF000000) | ((((color >> 16) & 0xFF) * 7 / 10) << 16) | ((((color >> 8) & 0xFF) * 7 / 10) << 8)
				| ((color & 0xFF) * 7 / 10);
		if (java.util.Arrays.binarySearch(taken, cell(bx - 1, by, bz)) < 0) {
			wall(m, x0, z0, x0, z1, y0, y1, side);
		}
		if (java.util.Arrays.binarySearch(taken, cell(bx + 1, by, bz)) < 0) {
			wall(m, x1, z0, x1, z1, y0, y1, side);
		}
		if (java.util.Arrays.binarySearch(taken, cell(bx, by, bz - 1)) < 0) {
			wall(m, x0, z0, x1, z0, y0, y1, side);
		}
		if (java.util.Arrays.binarySearch(taken, cell(bx, by, bz + 1)) < 0) {
			wall(m, x0, z1, x1, z1, y0, y1, side);
		}
	}

	/** A vertical rectangle from (x0, z0) to (x1, z1) between {@code ya} and {@code yb}. */
	private static void wall(Mesh m, float x0, float z0, float x1, float z1, float ya, float yb, int color) {
		ensure(m, 4);
		put(m, x0, ya, z0, color);
		put(m, x0, yb, z0, color);
		put(m, x1, yb, z1, color);
		put(m, x1, ya, z1, color);
	}

	private static void ensure(Mesh m, int more) {
		int need = (m.vertices + more) * 3;
		if (need > m.pos.length) {
			int size = Math.max(need, m.pos.length * 2 + 3 * 4096);
			size -= size % 12;
			m.pos = java.util.Arrays.copyOf(m.pos, size);
			m.color = java.util.Arrays.copyOf(m.color, size / 3);
		}
	}

	/** A flat rectangle on the plane {@code y}. */
	static void quad(Mesh m, float x0, float z0, float x1, float z1, float y, int color) {
		ensure(m, 4);
		put(m, x0, y, z0, color);
		put(m, x0, y, z1, color);
		put(m, x1, y, z1, color);
		put(m, x1, y, z0, color);
	}

	private static void put(Mesh m, float x, float y, float z, int color) {
		int v = m.vertices++;
		m.pos[v * 3] = x;
		m.pos[v * 3 + 1] = y;
		m.pos[v * 3 + 2] = z;
		m.color[v] = color;
	}

	/** A thin line as one quad. */
	private static void line(Mesh m, float x0, float z0, float x1, float z1, float y, int color) {
		float dx = x1 - x0;
		float dz = z1 - z0;
		float len = (float) Math.sqrt(dx * dx + dz * dz);
		float nx = -dz / len * 0.05f;
		float nz = dx / len * 0.05f;
		ensure(m, 4);
		put(m, x0 + nx, y, z0 + nz, color);
		put(m, x0 - nx, y, z0 - nz, color);
		put(m, x1 - nx, y, z1 - nz, color);
		put(m, x1 + nx, y, z1 + nz, color);
	}

	/** 3x5 digits, one bit per pixel (row 0 at the top, bit 2 the left column). */
	private static final int[][] DIGITS = {
			{7, 5, 5, 5, 7}, {2, 6, 2, 2, 7}, {7, 1, 7, 4, 7}, {7, 1, 7, 1, 7}, {5, 5, 7, 1, 1},
			{7, 4, 7, 1, 7}, {7, 4, 7, 5, 7}, {7, 1, 1, 1, 1}, {7, 5, 7, 5, 7}, {7, 5, 7, 1, 7}};

	/**
	 * The number laid flat on the block, upright for someone looking along {@code facing} (so it reads left to right
	 * from where you stand). One or two digits, centered on the block.
	 */
	static void number(Mesh m, int value, float x, float y, float z, int color, int facing) {
		int v = Math.max(0, Math.min(99, value));
		int digits = v >= 10 ? 2 : 1;
		float px = digits == 2 ? 0.1f : 0.14f;
		float width = digits * 3 * px + (digits - 1) * px;
		// Laid out in the block's own reading frame (u to the right, w down toward you, both 0..1), then turned.
		float left = 0.5f - width / 2;
		float top = 0.5f - 5 * px / 2;
		// Where you look (fx, fz); right of it is (-fz, fx); down the page is toward you (-fx, -fz).
		int fx = facing == WEST ? -1 : facing == EAST ? 1 : 0;
		int fz = facing == SOUTH ? 1 : facing == NORTH ? -1 : 0;
		float cx = x + 0.5f;
		float cz = z + 0.5f;
		for (int d = 0; d < digits; d++) {
			int digit = digits == 2 ? (d == 0 ? v / 10 : v % 10) : v;
			float dxo = left + d * 4 * px;
			for (int row = 0; row < 5; row++) {
				int bits = DIGITS[digit][row];
				for (int col = 0; col < 3; col++) {
					if ((bits & (4 >> col)) != 0) {
						float u0 = dxo + col * px - 0.5f;
						float u1 = u0 + px;
						float w0 = top + row * px - 0.5f;
						float w1 = w0 + px;
						ensure(m, 4);
						put(m, cx - u0 * fz - w0 * fx, y, cz + u0 * fx - w0 * fz, color);
						put(m, cx - u0 * fz - w1 * fx, y, cz + u0 * fx - w1 * fz, color);
						put(m, cx - u1 * fz - w1 * fx, y, cz + u1 * fx - w1 * fz, color);
						put(m, cx - u1 * fz - w0 * fx, y, cz + u1 * fx - w0 * fz, color);
					}
				}
			}
		}
	}
}
