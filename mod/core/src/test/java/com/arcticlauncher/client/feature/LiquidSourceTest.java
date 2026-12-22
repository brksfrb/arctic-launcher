package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LiquidSourceTest {
	private static final float EPS = 1e-4f;

	// ---- source or flowing ----

	@Test
	void modernFluidStatesKeepTheirSourceFlag() {
		int water = LiquidSource.code(LiquidSource.WATER, 8, true);
		assertTrue(LiquidSource.isSource(water));
		assertEquals(LiquidSource.WATER, LiquidSource.type(water));
		assertEquals(8, LiquidSource.amount(water));
		assertEquals(LiquidSource.WATER_SOURCE, LiquidSource.kind(water));

		int lava = LiquidSource.code(LiquidSource.LAVA, 8, true);
		assertEquals(LiquidSource.LAVA_SOURCE, LiquidSource.kind(lava));

		// Flowing, and falling (a full amount that isn't a source): never a source.
		int flowing = LiquidSource.code(LiquidSource.WATER, 5, false);
		assertFalse(LiquidSource.isSource(flowing));
		assertEquals(LiquidSource.WATER_FLOW, LiquidSource.kind(flowing));
		int falling = LiquidSource.code(LiquidSource.LAVA, 8, false);
		assertFalse(LiquidSource.isSource(falling));
		assertEquals(LiquidSource.LAVA_FLOW, LiquidSource.kind(falling));

		// Anything but water and lava is no liquid at all.
		assertEquals(LiquidSource.NONE, LiquidSource.code(LiquidSource.NONE, 8, true));
		assertEquals(LiquidSource.NONE, LiquidSource.code(7, 8, true));
		assertFalse(LiquidSource.isSource(LiquidSource.NONE));
		assertEquals(0, LiquidSource.kind(LiquidSource.NONE));
	}

	@Test
	void legacyMetadataZeroIsTheOnlySource() {
		int source = LiquidSource.legacyCode(LiquidSource.WATER, 0);
		assertTrue(LiquidSource.isSource(source));
		assertEquals(LiquidSource.FULL, LiquidSource.amount(source));
		for (int meta = 1; meta <= 7; meta++) {
			int code = LiquidSource.legacyCode(LiquidSource.LAVA, meta);
			assertFalse(LiquidSource.isSource(code), "meta " + meta);
			assertEquals(8 - meta, LiquidSource.amount(code), "meta " + meta);
			assertEquals(LiquidSource.LAVA_FLOW, LiquidSource.kind(code));
		}
		// 8 and up: falling liquid, a full block but not a source.
		for (int meta = 8; meta <= 15; meta++) {
			int code = LiquidSource.legacyCode(LiquidSource.WATER, meta);
			assertFalse(LiquidSource.isSource(code), "meta " + meta);
			assertEquals(LiquidSource.FULL, LiquidSource.amount(code));
		}
		assertEquals(LiquidSource.NONE, LiquidSource.legacyCode(LiquidSource.NONE, 0));
	}

	// ---- settings ----

	@Test
	void modesScalesRangesAndOpacitiesAreClamped() {
		assertEquals(LiquidSource.FILL, LiquidSource.clampMode(0));
		assertEquals(LiquidSource.OUTLINE, LiquidSource.clampMode(1));
		assertEquals(LiquidSource.BOTH, LiquidSource.clampMode(2));
		assertEquals(LiquidSource.BOTH, LiquidSource.clampMode(-1));
		assertEquals(LiquidSource.BOTH, LiquidSource.clampMode(9));

		assertEquals(10, LiquidSource.clampScale(0));
		assertEquals(10, LiquidSource.clampScale(-50));
		assertEquals(10, LiquidSource.clampScale(10));
		assertEquals(100, LiquidSource.clampScale(100));
		assertEquals(200, LiquidSource.clampScale(200));
		assertEquals(200, LiquidSource.clampScale(5000));

		assertEquals(4, LiquidSource.clampRange(1));
		assertEquals(32, LiquidSource.clampRange(99));
		assertEquals(0, LiquidSource.clampOpacity(-3));
		assertEquals(100, LiquidSource.clampOpacity(250));
	}

	@Test
	void configSanitizingClampsLiquidSettings() {
		ClientConfig c = new ClientConfig();
		assertFalse(c.liquidSource);
		assertEquals(LiquidSource.NO_KEY, c.liquidKey);
		assertEquals(LiquidSource.DEFAULT_SCALE, c.liquidArrowScale);
		assertEquals(LiquidSource.DEFAULT_RANGE, c.liquidRange);
		assertEquals(LiquidSource.BOTH, c.liquidMode);
	}

	@Test
	void colorsTakeTheOpacity() {
		assertEquals(0x00123456, LiquidSource.argb(0xFF123456, 0));
		assertEquals(0xFF123456, LiquidSource.argb(0x00123456, 100));
		assertEquals(0x80123456, LiquidSource.argb(0x123456, 50));
		// The outline alone keeps the color; over the fill it goes half way to opaque.
		assertEquals(0x40FFFFFF, LiquidSource.outlineColor(0x40FFFFFF, LiquidSource.OUTLINE));
		assertEquals(0x9FFFFFFF, LiquidSource.outlineColor(0x40FFFFFF, LiquidSource.BOTH));
		assertEquals(0xFF000000, LiquidSource.outlineColor(0xFF000000, LiquidSource.BOTH));
	}

	// ---- bucket ----

	@Test
	void bucketPicksUpOnlySourcesWithAnEmptyBucketInEitherHand() {
		int water = LiquidSource.code(LiquidSource.WATER, 8, true);
		int lava = LiquidSource.code(LiquidSource.LAVA, 8, true);
		int flowing = LiquidSource.code(LiquidSource.WATER, 3, false);
		assertTrue(LiquidSource.canPickUp("bucket", null, water));
		assertTrue(LiquidSource.canPickUp("bucket", null, lava));
		assertTrue(LiquidSource.canPickUp("stone", "bucket", water));
		assertTrue(LiquidSource.canPickUp(null, "bucket", lava));
		// A full bucket, no bucket, no liquid, flowing liquid: no.
		assertFalse(LiquidSource.canPickUp("water_bucket", null, water));
		assertFalse(LiquidSource.canPickUp("lava_bucket", "milk_bucket", lava));
		assertFalse(LiquidSource.canPickUp(null, null, water));
		assertFalse(LiquidSource.canPickUp("bucket", null, LiquidSource.NONE));
		assertFalse(LiquidSource.canPickUp("bucket", "bucket", flowing));
		assertFalse(LiquidSource.canPickUp("bucket", null, LiquidSource.legacyCode(LiquidSource.WATER, 9)));
		assertTrue(LiquidSource.canPickUp("bucket", null, LiquidSource.legacyCode(LiquidSource.LAVA, 0)));
	}

	@Test
	void lookVectorFollowsMinecraftAngles() {
		double[] v = new double[3];
		LiquidSource.look(0, 0, v);
		assertArrayEquals(new double[] {0, 0, 1}, v, 1e-9); // yaw 0: south (+z)
		LiquidSource.look(90, 0, v);
		assertArrayEquals(new double[] {-1, 0, 0}, v, 1e-9); // yaw 90: west (-x)
		LiquidSource.look(180, 0, v);
		assertArrayEquals(new double[] {0, 0, -1}, v, 1e-9);
		LiquidSource.look(0, 90, v);
		assertArrayEquals(new double[] {0, -1, 0}, v, 1e-9); // pitch 90: down
		LiquidSource.look(0, -90, v);
		assertArrayEquals(new double[] {0, 1, 0}, v, 1e-9);
		LiquidSource.look(37, -21, v);
		assertEquals(1.0, Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]), 1e-9);
	}

	@Test
	void checkMarkIsDrawnFromRectanglesNotAGlyph() {
		int[][] rects = LiquidSource.checkRects();
		assertTrue(rects.length >= LiquidSource.CHECK.length);
		int pixels = 0;
		for (String row : LiquidSource.CHECK) {
			assertEquals(LiquidSource.CHECK[0].length(), row.length());
			for (char ch : row.toCharArray()) {
				pixels += ch == '#' ? 1 : 0;
			}
		}
		int covered = 0;
		for (int[] r : rects) {
			assertEquals(1, r[3] - r[1]);
			for (int x = r[0]; x < r[2]; x++) {
				assertEquals('#', LiquidSource.CHECK[r[1]].charAt(x));
				covered++;
			}
		}
		assertEquals(pixels, covered);
		// The first row is the top of the long stroke at the right, the last the bottom point at the left.
		assertEquals(LiquidSource.CHECK[0].length(), rects[0][2]);
		int[] last = rects[rects.length - 1];
		assertEquals(LiquidSource.CHECK.length, last[3]);
		assertTrue(last[0] < LiquidSource.CHECK[0].length() / 2);
	}

	// ---- hot key ----

	@Test
	void hotKeyTogglesOncePerPressAndNeverWhenUnbound() {
		LiquidSource s = new LiquidSource();
		assertFalse(s.keyPressed("key.keyboard.l", false));
		assertTrue(s.keyPressed("key.keyboard.l", true));
		assertFalse(s.keyPressed("key.keyboard.l", true)); // held
		assertFalse(s.keyPressed("key.keyboard.l", false));
		assertTrue(s.keyPressed("key.keyboard.l", true));
		LiquidSource unbound = new LiquidSource();
		assertFalse(unbound.keyPressed(LiquidSource.NO_KEY, true));
		assertFalse(unbound.keyPressed(null, true));

		ClientConfig c = new ClientConfig();
		assertEquals("mods.liquid_source_on", LiquidSource.toggle(c));
		assertTrue(c.liquidSource);
		assertEquals("mods.liquid_source_off", LiquidSource.toggle(c));
		assertFalse(c.liquidSource);
	}

	@Test
	void tickTogglesWithTheKeyAndShowsTheNote() {
		World w = new World();
		Fake f = new Fake(w);
		ClientConfig c = new ClientConfig();
		c.liquidKey = "key.keyboard.l";
		LiquidSource s = new LiquidSource();
		f.down.add("key.keyboard.l");
		s.tick(f.platform(), c, false);
		assertTrue(c.liquidSource);
		assertEquals(1, f.notes.size());
		assertEquals(com.arcticlauncher.client.Lang.t("mods.liquid_source_on"), f.notes.get(0));
		s.tick(f.platform(), c, false); // still held
		assertTrue(c.liquidSource);
		f.down.clear();
		s.tick(f.platform(), c, false);
		f.down.add("key.keyboard.l");
		s.tick(f.platform(), c, false);
		assertFalse(c.liquidSource);
		assertEquals(com.arcticlauncher.client.Lang.t("mods.liquid_source_off"), f.notes.get(1));
		// Not with a screen open.
		f.down.clear();
		s.tick(f.platform(), c, true);
		f.down.add("key.keyboard.l");
		s.tick(f.platform(), c, true);
		assertFalse(c.liquidSource);
		assertEquals(2, f.notes.size());
	}

	@Test
	void tickShowsTheCheckOnlyWithABucketOnASource() {
		World w = new World();
		Fake f = new Fake(w);
		ClientConfig c = new ClientConfig();
		c.liquidSource = true;
		LiquidSource s = new LiquidSource();
		f.aimed = LiquidSource.code(LiquidSource.WATER, 8, true);
		f.main = "bucket";
		s.tick(f.platform(), c, false);
		assertTrue(s.pickUpReady());
		f.main = "water_bucket";
		s.tick(f.platform(), c, false);
		assertFalse(s.pickUpReady());
		f.off = "bucket";
		f.aimed = LiquidSource.code(LiquidSource.LAVA, 4, false);
		s.tick(f.platform(), c, false);
		assertFalse(s.pickUpReady());
		f.aimed = LiquidSource.code(LiquidSource.LAVA, 8, true);
		s.tick(f.platform(), c, false);
		assertTrue(s.pickUpReady());
		c.liquidBucket = false;
		s.tick(f.platform(), c, false);
		assertFalse(s.pickUpReady());
		c.liquidBucket = true;
		c.liquidSource = false;
		s.tick(f.platform(), c, false);
		assertFalse(s.pickUpReady());
		// No ray is cast without an empty bucket.
		c.liquidSource = true;
		f.main = null;
		f.off = null;
		f.rays = 0;
		s.tick(f.platform(), c, false);
		assertEquals(0, f.rays);
	}

	// ---- flow ----

	@Test
	void flowRunsTowardLowerLiquidLikeTheGame() {
		World w = new World();
		// A source at x=0, flowing 7 at x=1, flowing 6 at x=2: at x=1 the liquid runs east (+x).
		w.set(0, 64, 0, LiquidSource.code(LiquidSource.WATER, 8, true));
		w.set(1, 64, 0, LiquidSource.code(LiquidSource.WATER, 7, false));
		w.set(2, 64, 0, LiquidSource.code(LiquidSource.WATER, 6, false));
		float[] out = new float[3];
		LiquidSource.flowOf(w, 1, 64, 0, w.fluid(1, 64, 0), out);
		assertEquals(1f, out[0], EPS);
		assertEquals(0f, out[1], EPS);
		assertEquals(0f, out[2], EPS);

		// Toward an opening it can fall into: air beside it with liquid below pulls harder than a lower neighbour.
		World hole = new World();
		hole.set(0, 64, 0, LiquidSource.code(LiquidSource.LAVA, 5, false));
		hole.set(0, 64, 1, LiquidSource.code(LiquidSource.LAVA, 4, false));
		hole.set(-1, 63, 0, LiquidSource.code(LiquidSource.LAVA, 8, false));
		hole.solid.add(key(1, 64, 0));
		hole.solid.add(key(0, 64, -1));
		LiquidSource.flowOf(hole, 0, 64, 0, hole.fluid(0, 64, 0), out);
		assertTrue(out[0] < -0.9f, "west, toward the drop: " + out[0]);
		assertTrue(out[2] > 0f, "a little south, toward the lower neighbour");
		assertEquals(1f, (float) Math.sqrt(out[0] * out[0] + out[2] * out[2]), EPS);

		// Other liquids don't pull it.
		World mixed = new World();
		mixed.set(0, 64, 0, LiquidSource.code(LiquidSource.WATER, 6, false));
		mixed.set(1, 64, 0, LiquidSource.code(LiquidSource.LAVA, 1, false));
		for (int[] d : new int[][] {{-1, 0}, {0, -1}, {0, 1}}) {
			mixed.solid.add(key(d[0], 64, d[1]));
		}
		LiquidSource.flowOf(mixed, 0, 64, 0, mixed.fluid(0, 64, 0), out);
		assertArrayEquals(new float[] {0, 0, 0}, out, EPS);
	}

	@Test
	void fallingLiquidBesideAWallPointsDown() {
		World w = new World();
		int falling = LiquidSource.code(LiquidSource.WATER, 8, false);
		w.set(0, 64, 0, falling);
		w.set(0, 65, 0, LiquidSource.code(LiquidSource.WATER, 8, true));
		w.solid.add(key(1, 64, 0));
		w.solid.add(key(-1, 64, 0));
		w.solid.add(key(0, 64, 1));
		w.solid.add(key(0, 64, -1));
		float[] out = new float[3];
		LiquidSource.flowOf(w, 0, 64, 0, falling, out);
		assertArrayEquals(new float[] {0, -1, 0}, out, EPS);
	}

	// ---- arrow geometry ----

	@Test
	void arrowAxesAreAtRightAngles() {
		float[][] dirs = {{1, 0, 0}, {0, 0, -1}, {0.6f, 0, 0.8f}, {0, -1, 0}, {0, 1, 0}, {0.1f, -0.99f, 0}};
		float[] a = new float[6];
		for (float[] d : dirs) {
			float[] u = new float[3];
			LiquidSource.normalize(d[0], d[1], d[2], u);
			LiquidSource.axes(u[0], u[1], u[2], a);
			assertEquals(0f, dot(u, a, 0), EPS);
			assertEquals(0f, dot(u, a, 3), EPS);
			assertEquals(0f, a[0] * a[3] + a[1] * a[4] + a[2] * a[5], EPS);
			assertEquals(1f, (float) Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]), EPS);
			assertEquals(1f, (float) Math.sqrt(a[3] * a[3] + a[4] * a[4] + a[5] * a[5]), EPS);
			// A sideways arrow's first plane is level (lies on the liquid's surface).
			if (Math.abs(u[1]) < 0.5f) {
				assertEquals(0f, a[1], EPS);
			}
		}
	}

	@Test
	void arrowPointsAlongTheFlowAndScales() {
		LiquidSource.Mesh m = new LiquidSource.Mesh();
		LiquidSource.arrow(m, 0.5f, 1f, 0.5f, 1, 0, 0, 1f, 0xFFFFFFFF);
		assertEquals(16, m.vertices); // two planes, a shaft quad and a head quad each
		float maxX = -9;
		float minX = 9;
		for (int v = 0; v < m.vertices; v++) {
			maxX = Math.max(maxX, m.pos[v * 3]);
			minX = Math.min(minX, m.pos[v * 3]);
		}
		assertEquals(0.5f + LiquidSource.TIP, maxX, EPS);
		assertEquals(0.5f + LiquidSource.TAIL, minX, EPS);
		// The tip vertex is the head quad's third and fourth.
		assertEquals(0.5f + LiquidSource.TIP, m.pos[6 * 3], EPS);
		assertEquals(1f, m.pos[6 * 3 + 1], EPS);
		assertEquals(0.5f, m.pos[6 * 3 + 2], EPS);

		LiquidSource.Mesh small = new LiquidSource.Mesh();
		LiquidSource.arrow(small, 0, 0, 0, 0, 0, -1, 0.1f, 0xFFFFFFFF);
		LiquidSource.Mesh big = new LiquidSource.Mesh();
		LiquidSource.arrow(big, 0, 0, 0, 0, 0, -1, 2f, 0xFFFFFFFF);
		assertEquals(-LiquidSource.TIP * 0.1f, small.pos[6 * 3 + 2], EPS);
		assertEquals(-LiquidSource.TIP * 2f, big.pos[6 * 3 + 2], EPS);
	}

	// ---- scan and mesh ----

	@Test
	void scanFindsSourcesAndArrowsAndHidesSharedFaces() {
		World w = new World();
		// Two water sources side by side, a lava source, and flowing water next to them.
		w.set(0, 64, 0, LiquidSource.code(LiquidSource.WATER, 8, true));
		w.set(1, 64, 0, LiquidSource.code(LiquidSource.WATER, 8, true));
		w.set(5, 64, 5, LiquidSource.code(LiquidSource.LAVA, 8, true));
		w.set(2, 64, 0, LiquidSource.code(LiquidSource.WATER, 7, false));
		w.set(3, 64, 0, LiquidSource.code(LiquidSource.WATER, 6, false));
		Fake f = new Fake(w);
		ClientConfig c = new ClientConfig();
		c.liquidSource = true;
		c.liquidMode = LiquidSource.FILL;
		LiquidSource s = new LiquidSource();
		settle(s, f, c);
		LiquidSource.Mesh m = s.mesh();
		// Fill only: each water source shows 5 faces (not the one they share), lava 6; arrows on 2 flowing blocks (16 each).
		assertEquals((5 + 5 + 6) * 4 + 2 * 16, m.vertices);
		int waterVertices = 0;
		int lavaVertices = 0;
		int water = LiquidSource.argb(c.liquidWaterColor, c.liquidWaterOpacity);
		int lava = LiquidSource.argb(c.liquidLavaColor, c.liquidLavaOpacity);
		for (int v = 0; v < m.vertices; v++) {
			waterVertices += m.color[v] == water ? 1 : 0;
			lavaVertices += m.color[v] == lava ? 1 : 0;
		}
		assertEquals(40, waterVertices);
		assertEquals(24, lavaVertices);

		// Outline: four strips per shown face.
		c.liquidMode = LiquidSource.OUTLINE;
		s.tick(f.platform(), c, false);
		assertEquals((5 + 5 + 6) * 16 + 2 * 16, s.mesh().vertices);
		// Both.
		c.liquidMode = LiquidSource.BOTH;
		s.tick(f.platform(), c, false);
		assertEquals((5 + 5 + 6) * 20 + 2 * 16, s.mesh().vertices);

		// Lava off, arrows off: just the water sources (the scan restarts with less to keep).
		c.liquidLava = false;
		c.liquidArrows = false;
		s.tick(f.platform(), c, false);
		assertEquals((5 + 5) * 20, s.mesh().vertices);
		settle(s, f, c);
		assertEquals((5 + 5) * 20, s.mesh().vertices);

		// Everything off: an empty mesh.
		c.liquidSource = false;
		s.tick(f.platform(), c, false);
		assertEquals(0, s.mesh().vertices);
	}

	@Test
	void sourceHeightStopsAtTheSurfaceUnlessLiquidIsAbove() {
		World w = new World();
		w.set(0, 64, 0, LiquidSource.code(LiquidSource.WATER, 8, true));
		Fake f = new Fake(w);
		ClientConfig c = new ClientConfig();
		c.liquidSource = true;
		c.liquidMode = LiquidSource.FILL;
		LiquidSource s = new LiquidSource();
		settle(s, f, c);
		assertEquals(64 + 8f / 9f + LiquidSource.INFLATE, maxY(s.mesh()), EPS);
		w.set(0, 65, 0, LiquidSource.code(LiquidSource.WATER, 8, true));
		for (int i = 0; i < LiquidSource.RESCAN_TICKS + 1; i++) {
			s.tick(f.platform(), c, false);
		}
		settle(s, f, c);
		// The block below is now full height and its top face is hidden; the one above stops at its surface.
		assertEquals(65 + 8f / 9f + LiquidSource.INFLATE, maxY(s.mesh()), EPS);
		assertEquals(10 * 4, s.mesh().vertices);
	}

	@Test
	void meshIsNotRebuiltWhenNothingChanged() {
		World w = new World();
		w.set(0, 64, 0, LiquidSource.code(LiquidSource.LAVA, 8, true));
		Fake f = new Fake(w);
		ClientConfig c = new ClientConfig();
		c.liquidSource = true;
		LiquidSource s = new LiquidSource();
		settle(s, f, c);
		LiquidSource.Mesh first = s.mesh();
		int version = first.version;
		for (int i = 0; i < LiquidSource.RESCAN_TICKS * 3; i++) {
			s.tick(f.platform(), c, false);
		}
		assertEquals(version, s.mesh().version);
		c.liquidLavaOpacity = 90;
		s.tick(f.platform(), c, false);
		assertTrue(s.mesh().version > version);
	}

	// ---- helpers ----

	/** Tick until the scan under way (or started now) has finished. */
	private static void settle(LiquidSource s, Fake f, ClientConfig c) {
		s.tick(f.platform(), c, false);
		for (int i = 0; i < 10000 && s.scanning(); i++) {
			s.tick(f.platform(), c, false);
		}
		assertFalse(s.scanning());
	}

	@Test
	void englishNotesSayOnAndOff() throws Exception {
		try (java.io.InputStream in = LiquidSource.class.getResourceAsStream("/assets/arctic/lang/en/mods.json")) {
			java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
			byte[] buf = new byte[8192];
			for (int n; (n = in.read(buf)) > 0;) {
				bytes.write(buf, 0, n);
			}
			String json = new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
			assertTrue(json.contains("\"mods.liquid_source_on\": \"Liquid Source: ON\""));
			assertTrue(json.contains("\"mods.liquid_source_off\": \"Liquid Source: OFF\""));
			assertFalse(json.contains("\u2014"));
		}
	}

	private static float maxY(LiquidSource.Mesh m) {
		float max = -1e9f;
		for (int v = 0; v < m.vertices; v++) {
			max = Math.max(max, m.pos[v * 3 + 1] + m.originY);
		}
		return max;
	}

	private static float dot(float[] u, float[] a, int at) {
		return u[0] * a[at] + u[1] * a[at + 1] + u[2] * a[at + 2];
	}

	private static long key(int x, int y, int z) {
		return ((long) x & 0xFFFFF) << 40 | ((long) y & 0xFFFFF) << 20 | ((long) z & 0xFFFFF);
	}

	/** A world of a few liquid blocks and solid blocks (everything else air). */
	private static final class World implements LiquidSource.Probe {
		final Map<Long, Integer> fluids = new HashMap<>();
		final Set<Long> solid = new HashSet<>();

		void set(int x, int y, int z, int code) {
			fluids.put(key(x, y, z), code);
		}

		@Override
		public int fluid(int x, int y, int z) {
			Integer c = fluids.get(key(x, y, z));
			return c == null ? LiquidSource.NONE : c;
		}

		@Override
		public boolean solid(int x, int y, int z) {
			return solid.contains(key(x, y, z));
		}

		@Override
		public boolean flow(int x, int y, int z, float[] out) {
			return false;
		}

		@Override
		public int minY() {
			return 0;
		}

		@Override
		public int maxY() {
			return 256;
		}
	}

	/** Just enough of a platform: a player at (0, 64, 0) in {@code world}, held items, keys and the bucket ray. */
	private static final class Fake {
		final World world;
		final Set<String> down = new HashSet<>();
		final List<String> notes = new ArrayList<>();
		String main;
		String off;
		int aimed;
		int rays;

		Fake(World world) {
			this.world = world;
		}

		Platform platform() {
			return (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (proxy, method, args) -> {
				switch (method.getName()) {
					case "isKeyDown":
						return down.contains(args[0]);
					case "liquidSourceWorks":
						return true;
					case "liquidProbe":
						return world;
					case "position":
						return new double[] {0.5, 64, 0.5, 0, 0};
					case "heldItemName":
						return (Boolean) args[0] ? off : main;
					case "liquidAimed":
						rays++;
						return aimed;
					case "actionBar":
						notes.add((String) args[0]);
						return null;
					default:
						Class<?> r = method.getReturnType();
						if (r == boolean.class) {
							return false;
						}
						if (r == int.class || r == long.class || r == float.class || r == double.class || r == short.class || r == byte.class) {
							return r == int.class ? (Object) 0 : r == long.class ? (Object) 0L : r == float.class ? (Object) 0f
									: r == double.class ? (Object) 0d : r == short.class ? (Object) (short) 0 : (Object) (byte) 0;
						}
						return null;
				}
			});
		}
	}
}
