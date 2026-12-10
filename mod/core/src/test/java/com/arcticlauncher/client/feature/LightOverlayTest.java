package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LightOverlayTest {
	@Test
	void classifiesLikeTheGameSpawnRules() {
		// 1.18+: block light must be 0.
		assertEquals(LightOverlay.RED, LightOverlay.classify(0, 0, 0, 0));
		assertEquals(LightOverlay.YELLOW, LightOverlay.classify(0, 15, 0, 0));
		assertEquals(LightOverlay.RED, LightOverlay.classify(0, 15, 11, 0));
		assertEquals(LightOverlay.GREEN, LightOverlay.classify(1, 0, 0, 0));
		// Before 1.18: 7 or less.
		assertEquals(LightOverlay.RED, LightOverlay.classify(7, 0, 0, 7));
		assertEquals(LightOverlay.GREEN, LightOverlay.classify(8, 0, 0, 7));
		assertEquals(LightOverlay.YELLOW, LightOverlay.classify(3, 12, 0, 7));
		// Sky light at the limit still spawns.
		assertEquals(LightOverlay.RED, LightOverlay.classify(0, 7, 0, 0));
		assertEquals(LightOverlay.YELLOW, LightOverlay.classify(0, 8, 0, 0));
	}

	private static LightOverlay.Cells cells(int... xyzKindLight) {
		int n = xyzKindLight.length / 5;
		int[] xyz = new int[n * 3];
		byte[] kind = new byte[n];
		byte[] light = new byte[n];
		for (int i = 0; i < n; i++) {
			xyz[i * 3] = xyzKindLight[i * 5];
			xyz[i * 3 + 1] = xyzKindLight[i * 5 + 1];
			xyz[i * 3 + 2] = xyzKindLight[i * 5 + 2];
			kind[i] = (byte) xyzKindLight[i * 5 + 3];
			light[i] = (byte) xyzKindLight[i * 5 + 4];
		}
		return new LightOverlay.Cells(10, 64, -5, n, xyz, kind, light);
	}

	@Test
	void squaresAreOneQuadFloatingJustAboveTheFace() {
		LightOverlay.Mesh m = new LightOverlay.Mesh();
		LightOverlay.build(cells(1, 0, 2, LightOverlay.RED, 0, -3, -1, 4, LightOverlay.GREEN, 9), LightOverlay.SQUARES, m);
		assertEquals(8, m.vertices);
		assertEquals(10, m.originX);
		for (int v = 0; v < 4; v++) {
			float y = m.pos[v * 3 + 1];
			assertTrue(y > 0f && y < 0.1f, "above the face: " + y);
			assertTrue(m.pos[v * 3] >= 1f && m.pos[v * 3] <= 2f);
		}
		assertEquals(LightOverlay.COLOR_RED, m.color[0]);
		assertEquals(LightOverlay.COLOR_GREEN, m.color[4]);
	}

	@Test
	void crossesAreTwoQuadsAndNumbersOnePerLitPixel() {
		LightOverlay.Mesh m = new LightOverlay.Mesh();
		LightOverlay.build(cells(0, 0, 0, LightOverlay.RED, 3), LightOverlay.CROSSES, m);
		assertEquals(8, m.vertices);
		LightOverlay.build(cells(0, 0, 0, LightOverlay.RED, 7), LightOverlay.NUMBERS, m);
		assertEquals(4 * 7, m.vertices, "a 7 has seven lit pixels");
		LightOverlay.build(cells(0, 0, 0, LightOverlay.RED, 12), LightOverlay.NUMBERS, m);
		assertEquals(4 * (8 + 11), m.vertices, "1 lights eight pixels, 2 lights eleven");
	}

	@Test
	void numbersStayInsideTheirBlock() {
		LightOverlay.Mesh m = new LightOverlay.Mesh();
		for (int v = 0; v <= 15; v++) {
			LightOverlay.build(cells(0, 0, 0, LightOverlay.GREEN, v), LightOverlay.NUMBERS, m);
			for (int i = 0; i < m.vertices; i++) {
				assertTrue(m.pos[i * 3] >= 0f && m.pos[i * 3] <= 1f, "x " + m.pos[i * 3] + " for " + v);
				assertTrue(m.pos[i * 3 + 2] >= 0f && m.pos[i * 3 + 2] <= 1f, "z " + m.pos[i * 3 + 2] + " for " + v);
			}
		}
	}

	/** Where each lit pixel of a number lands, as a set of rounded corner points. */
	private static java.util.Set<String> corners(LightOverlay.Mesh m) {
		java.util.Set<String> out = new java.util.TreeSet<String>();
		for (int i = 0; i < m.vertices; i++) {
			out.add(Math.round(m.pos[i * 3] * 100) + "," + Math.round(m.pos[i * 3 + 2] * 100));
		}
		return out;
	}

	@Test
	void numbersTurnToReadFromWhereYouLook() {
		LightOverlay.Mesh north = new LightOverlay.Mesh();
		LightOverlay.Mesh south = new LightOverlay.Mesh();
		LightOverlay.Mesh east = new LightOverlay.Mesh();
		LightOverlay.Mesh west = new LightOverlay.Mesh();
		LightOverlay.Cells c = cells(0, 0, 0, LightOverlay.RED, 7);
		LightOverlay.build(c, LightOverlay.NUMBERS, LightOverlay.NORTH, north);
		LightOverlay.build(c, LightOverlay.NUMBERS, LightOverlay.SOUTH, south);
		LightOverlay.build(c, LightOverlay.NUMBERS, LightOverlay.EAST, east);
		LightOverlay.build(c, LightOverlay.NUMBERS, LightOverlay.WEST, west);
		// The old (north only) layout is kept looking north.
		LightOverlay.Mesh old = new LightOverlay.Mesh();
		LightOverlay.build(c, LightOverlay.NUMBERS, old);
		assertEquals(corners(old), corners(north));
		// Looking south it's the north one turned half round (x and z mirrored about the block's middle).
		java.util.Set<String> turned = new java.util.TreeSet<String>();
		for (int i = 0; i < north.vertices; i++) {
			turned.add(Math.round((1 - north.pos[i * 3]) * 100) + "," + Math.round((1 - north.pos[i * 3 + 2]) * 100));
		}
		assertEquals(turned, corners(south));
		// A 7's top bar is at the far edge from you: north (-z) looking north, +x looking east, -x looking west.
		assertTrue(minZ(north) < 0.4f && maxZ(north) > 0.6f);
		assertEquals(north.vertices, east.vertices);
		assertTrue(farthest(east, 1, 0) > farthest(east, -1, 0), "the 7's bar lies east, away from you, looking east");
		assertTrue(farthest(west, -1, 0) > farthest(west, 1, 0), "the 7's bar lies west looking west");
		assertTrue(farthest(north, 0, -1) > farthest(north, 0, 1), "the 7's bar lies north looking north");
		for (LightOverlay.Mesh m : new LightOverlay.Mesh[] {north, south, east, west}) {
			for (int i = 0; i < m.vertices; i++) {
				assertTrue(m.pos[i * 3] >= 0f && m.pos[i * 3] <= 1f && m.pos[i * 3 + 2] >= 0f && m.pos[i * 3 + 2] <= 1f);
			}
		}
	}

	/** How many vertices sit at the far edge along (dx, dz): the 7's top bar makes that side heavier. */
	private static int farthest(LightOverlay.Mesh m, int dx, int dz) {
		float best = -9;
		for (int i = 0; i < m.vertices; i++) {
			best = Math.max(best, m.pos[i * 3] * dx + m.pos[i * 3 + 2] * dz);
		}
		int n = 0;
		for (int i = 0; i < m.vertices; i++) {
			if (Math.abs(m.pos[i * 3] * dx + m.pos[i * 3 + 2] * dz - best) < 1e-4f) {
				n++;
			}
		}
		return n;
	}

	private static float minZ(LightOverlay.Mesh m) {
		float v = 9;
		for (int i = 0; i < m.vertices; i++) {
			v = Math.min(v, m.pos[i * 3 + 2]);
		}
		return v;
	}

	private static float maxZ(LightOverlay.Mesh m) {
		float v = -9;
		for (int i = 0; i < m.vertices; i++) {
			v = Math.max(v, m.pos[i * 3 + 2]);
		}
		return v;
	}

	@Test
	void facingFollowsTheGameYaw() {
		assertEquals(LightOverlay.SOUTH, LightOverlay.facing(0));
		assertEquals(LightOverlay.WEST, LightOverlay.facing(90));
		assertEquals(LightOverlay.NORTH, LightOverlay.facing(180));
		assertEquals(LightOverlay.NORTH, LightOverlay.facing(-180));
		assertEquals(LightOverlay.EAST, LightOverlay.facing(-90));
		assertEquals(LightOverlay.EAST, LightOverlay.facing(270));
		assertEquals(LightOverlay.SOUTH, LightOverlay.facing(400));
		assertEquals(LightOverlay.WEST, LightOverlay.facing(44 + 90));
	}

	@Test
	void carpetCoversTheWholeTopAtItsOpacityAndDotsAreSmall() {
		LightOverlay.Mesh m = new LightOverlay.Mesh();
		LightOverlay.build(cells(2, 0, 3, LightOverlay.RED, 0), LightOverlay.CARPET, LightOverlay.NORTH, 50, m);
		assertEquals(20, m.vertices, "top and four sides");
		float minX = 9, maxX = -9;
		for (int v = 0; v < 4; v++) {
			minX = Math.min(minX, m.pos[v * 3]);
			maxX = Math.max(maxX, m.pos[v * 3]);
			assertEquals(LightOverlay.COLOR_RED & 0xFFFFFF, m.color[v] & 0xFFFFFF);
		}
		assertEquals(2f, minX);
		assertEquals(3f, maxX);
		assertEquals(Math.round(50 * 2.55f), m.color[0] >>> 24);
		LightOverlay.build(cells(2, 0, 3, LightOverlay.YELLOW, 0), LightOverlay.CARPET, LightOverlay.NORTH, 90, m);
		assertEquals(Math.round(90 * 2.55f), m.color[0] >>> 24);
		assertEquals(1f / 16f, m.pos[1], 1e-6f, "a 1/16 block tall slab");
		assertTrue((m.color[4] & 0xFF) < (m.color[0] & 0xFF) || (m.color[4] & 0xFF0000) < (m.color[0] & 0xFF0000), "sides darker");
		// Two neighbours: no side where they touch, so 2 * 5 quads - 2.
		LightOverlay.build(cells(0, 0, 0, LightOverlay.RED, 0, 1, 0, 0, LightOverlay.RED, 0), LightOverlay.CARPET, LightOverlay.NORTH, 50, m);
		assertEquals(4 * 8, m.vertices, "shared sides are left out");
		LightOverlay.build(cells(0, 0, 0, LightOverlay.GREEN, 0), LightOverlay.DOTS, m);
		assertEquals(4, m.vertices);
		for (int v = 0; v < 4; v++) {
			assertTrue(m.pos[v * 3] > 0.3f && m.pos[v * 3] < 0.7f);
		}
	}

	@Test
	void onlySpawnableShowsRedAlone() {
		assertTrue(LightOverlay.shown(LightOverlay.RED, false, true));
		assertTrue(!LightOverlay.shown(LightOverlay.YELLOW, true, true));
		assertTrue(!LightOverlay.shown(LightOverlay.GREEN, true, true));
		assertTrue(LightOverlay.shown(LightOverlay.YELLOW, false, false));
		assertTrue(LightOverlay.shown(LightOverlay.GREEN, true, false));
		assertTrue(!LightOverlay.shown(LightOverlay.GREEN, false, false));
	}

	@Test
	void rangesSnapToTheOfferedOnes() {
		assertEquals(8, LightOverlay.snap(4, LightOverlay.RANGES));
		assertEquals(16, LightOverlay.snap(16, LightOverlay.RANGES));
		assertEquals(32, LightOverlay.snap(30, LightOverlay.RANGES));
		assertEquals(64, LightOverlay.snap(500, LightOverlay.RANGES));
		assertEquals(12, LightOverlay.snap(12, LightOverlay.VERTICALS));
	}

	@Test
	void sectionKeysRoundTrip() {
		for (int[] p : new int[][] {{0, 0, 0}, {-1, -4, -1}, {1875000, 19, -1875000}, {-3, 7, 5}}) {
			long k = LightOverlay.key(p[0], p[1], p[2]);
			assertEquals(p[0], (int) (k >> 42));
			assertEquals(p[2], (int) (k << 22 >> 42));
			assertEquals(p[1], (int) (k << 44 >> 44));
		}
	}

	/** A flat world: a floor at y 63, dark (block light 0) except where {@link #lit} says. */
	private static final class World implements LightOverlay.Probe {
		int lit;
		int scans;
		int probes;
		Object id = new Object();
		/** The camera entity, when it isn't the player (null: the player's position). */
		double[] viewer;
		/** Busy time per block asked, to stand in for the game's real cost. */
		long spinNanos;
		/** Probes asked farther than this from the origin (x and z), counted to see the scan reach a new place. */
		int farFrom = Integer.MAX_VALUE;
		int farProbes;

		@Override
		public Object world() {
			return id;
		}

		@Override
		public double[] viewer() {
			return viewer;
		}

		@Override
		public boolean canSpawn(int x, int y, int z) {
			probes++;
			if (Math.abs(x) > farFrom || Math.abs(z) > farFrom) {
				farProbes++;
			}
			if (x == 0 && z == 0 && y == 64) {
				scans++;
			}
			if (spinNanos > 0) {
				long until = System.nanoTime() + spinNanos;
				while (System.nanoTime() < until) {
					// busy
				}
			}
			return y == 64;
		}

		@Override
		public int blockLight(int x, int y, int z) {
			return lit;
		}

		@Override
		public int skyLight(int x, int y, int z) {
			return 0;
		}

		@Override
		public int skyDarken() {
			return 0;
		}

		@Override
		public int blockLimit() {
			return 0;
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

	private static com.arcticlauncher.client.Platform platform(final World world, final double[] pos) {
		return (com.arcticlauncher.client.Platform) java.lang.reflect.Proxy.newProxyInstance(
				LightOverlayTest.class.getClassLoader(), new Class<?>[] {com.arcticlauncher.client.Platform.class}, (proxy, m, args) -> {
					switch (m.getName()) {
						case "lightOverlayWorks":
							return true;
						case "lightProbe":
							return world;
						case "position":
							return pos;
						case "camera":
							return null;
						case "isKeyDown":
							return false;
						default:
							Class<?> r = m.getReturnType();
							return r == boolean.class ? false : r == int.class ? 0 : r == float.class ? 0f : r == double.class ? 0d : r == long.class ? 0L : null;
					}
				});
	}

	private static com.arcticlauncher.client.config.ClientConfig config(int range) {
		com.arcticlauncher.client.config.ClientConfig c = new com.arcticlauncher.client.config.ClientConfig();
		c.lightOverlay = true;
		c.lightRange = range;
		c.lightVertical = 4;
		c.lightKey = "key.keyboard.unknown";
		return c;
	}

	/** Ticks until nothing is left to read but the background refresh. */
	private static void settle(LightOverlay o, com.arcticlauncher.client.Platform p, com.arcticlauncher.client.config.ClientConfig c) {
		for (int t = 0; t < 200; t++) {
			long before = o.reads();
			o.tick(p, c, false);
			if (o.reads() == before && t > 2) {
				return;
			}
		}
	}

	@Test
	void aBlockChangeNearbyIsReadAgainWithinAFewTicks() {
		World world = new World();
		com.arcticlauncher.client.config.ClientConfig c = config(8);
		com.arcticlauncher.client.Platform p = platform(world, new double[] {0.5, 64, 0.5, 180, 0});
		LightOverlay o = new LightOverlay();
		settle(o, p, c);
		assertTrue(o.mesh().vertices > 0);
		assertEquals(LightOverlay.COLOR_RED, o.mesh().color[0]);
		// A torch: everything lit.
		world.lit = 14;
		o.blockChanged(1, 64, 1);
		assertTrue(o.changePending());
		int before = world.scans;
		for (int t = 0; t <= LightOverlay.CHANGE_DELAY + LightOverlay.READ_REBUILD_TICKS; t++) {
			o.tick(p, c, false);
		}
		assertTrue(world.scans > before, "read again after the change");
		assertEquals(LightOverlay.COLOR_GREEN, o.mesh().color[0]);
		assertTrue(!o.changePending());
		// Far away changes touch nothing cached.
		o.blockChanged(500, 64, 500);
		assertTrue(!o.changePending());
	}

	@Test
	void turningOnAgainDrawsTheCacheOnTheNextFrame() {
		World world = new World();
		com.arcticlauncher.client.config.ClientConfig c = config(16);
		com.arcticlauncher.client.Platform p = platform(world, new double[] {0.5, 64, 0.5, 180, 0});
		LightOverlay o = new LightOverlay();
		settle(o, p, c);
		LightOverlay.Mesh shown = o.drawMesh(c);
		assertTrue(shown != null && shown.vertices > 0);
		o.toggle(c);
		assertEquals(null, o.drawMesh(c), "off: nothing drawn");
		for (int t = 0; t < 40; t++) {
			o.tick(p, c, false);
		}
		int probes = world.probes;
		o.toggle(c);
		// No tick in between: the very next frame has the same mesh.
		assertTrue(o.drawMesh(c) == shown);
		assertTrue(o.lastToggleNanos() >= 0);
		assertEquals(probes, world.probes, "nothing read to show it");
	}

	@Test
	void aNewRangeOrStyleComesFromTheCacheAndOnlyNewSectionsAreRead() {
		World world = new World();
		com.arcticlauncher.client.config.ClientConfig c = config(32);
		com.arcticlauncher.client.Platform p = platform(world, new double[] {0.5, 64, 0.5, 180, 0});
		LightOverlay o = new LightOverlay();
		settle(o, p, c);
		int wide = o.mesh().vertices;
		int probes = world.probes;
		c.lightRange = 8;
		c.lightStyle = LightOverlay.CARPET;
		o.tick(p, c, false);
		assertEquals(probes, world.probes, "smaller range and new style: no world reads");
		assertTrue(o.mesh().vertices < wide && o.mesh().vertices > 0);
		// Walking a few blocks rebuilds the mesh around you from the cache.
		p = platform(world, new double[] {5.5, 64, 0.5, 180, 0});
		o.tick(p, c, false);
		assertEquals(5, o.mesh().originX);
		assertEquals(probes, world.probes);
	}

	@Test
	void aSettledOverlayOnlyRefreshesInTheBackground() {
		World world = new World();
		com.arcticlauncher.client.config.ClientConfig c = config(64);
		c.lightVertical = 32;
		com.arcticlauncher.client.Platform p = platform(world, new double[] {0.5, 64, 0.5, 180, 0});
		LightOverlay o = new LightOverlay();
		settle(o, p, c);
		assertTrue(o.cachedSections() > 100, "sections " + o.cachedSections());
		// A second of play: only the background refresh, never everything again. Half is the bound, not a
		// quarter: settling takes more ticks on a slow machine, so more sections come due in the second.
		long before = o.reads();
		for (int t = 0; t < 20; t++) {
			o.tick(p, c, false);
		}
		assertTrue(o.reads() - before < o.cachedSections() / 2, "reads " + (o.reads() - before) + " of " + o.cachedSections());
	}

	@Test
	void anotherWorldDropsTheCache() {
		World world = new World();
		com.arcticlauncher.client.config.ClientConfig c = config(8);
		com.arcticlauncher.client.Platform p = platform(world, new double[] {0.5, 64, 0.5, 180, 0});
		LightOverlay o = new LightOverlay();
		settle(o, p, c);
		long reads = o.reads();
		int cached = o.cachedSections();
		world.id = new Object();
		world.lit = 14;
		settle(o, p, c);
		assertTrue(o.reads() - reads >= cached, "everything read again");
		assertEquals(LightOverlay.COLOR_GREEN, o.mesh().color[0]);
	}

	/** Every vertex of the mesh is within {@code range} (plus the block) of {@code v}, in world coordinates. */
	private static void assertAround(LightOverlay.Mesh m, double[] v, int range) {
		for (int i = 0; i < m.vertices; i++) {
			double wx = m.originX + m.pos[i * 3];
			double wz = m.originZ + m.pos[i * 3 + 2];
			assertTrue(Math.abs(wx - v[0]) <= range + 1.5 && Math.abs(wz - v[2]) <= range + 1.5,
					"vertex " + wx + "," + wz + " near viewer " + v[0] + "," + v[2]);
		}
	}

	@Test
	void theViewIsCenteredOnTheCameraEntityNotThePlayer() {
		// Spectating a player or a replay camera: the draw is relative to the camera entity, so the scan is too.
		World world = new World();
		world.viewer = new double[] {-200.5, 64, 90.5};
		com.arcticlauncher.client.config.ClientConfig c = config(8);
		com.arcticlauncher.client.Platform p = platform(world, new double[] {0.5, 64, 0.5, 180, 0});
		LightOverlay o = new LightOverlay();
		settle(o, p, c);
		assertTrue(o.mesh().vertices > 0);
		assertEquals(-201, o.mesh().originX);
		assertEquals(90, o.mesh().originZ);
		assertAround(o.mesh(), world.viewer, 8);
	}

	@Test
	void teleportDropsTheOldCellsAtOnceAndScansTheNewPlace() {
		World world = new World();
		com.arcticlauncher.client.config.ClientConfig c = config(8);
		com.arcticlauncher.client.Platform p = platform(world, new double[] {0.5, 64, 0.5, 180, 0});
		LightOverlay o = new LightOverlay();
		settle(o, p, c);
		assertTrue(o.mesh().vertices > 0, "cells shown before the teleport");
		world.farFrom = 400;
		double[] there = {500.5, 64, 500.5, 180, 0};
		p = platform(world, there);
		o.tick(p, c, false);
		// The first tick there: nothing left at the old spot, and the new place is being read.
		assertAround(o.mesh(), there, 8);
		assertTrue(world.farProbes > 0, "scan started at the new place");
		settle(o, p, c);
		assertTrue(o.mesh().vertices > 0, "the new place is shown");
		assertAround(o.mesh(), there, 8);
	}

	@Test
	void fastFlightAtTheLowestRangeKeepsMarkingAroundTheViewer() {
		// Elytra speed (3 blocks a tick) at the lowest range, with the world reads costing about what the game's do: the
		// sections nearest the viewer are read first and every read finishes, so the ground under the viewer is marked
		// most of the time and nothing is ever drawn out of range.
		World world = new World();
		world.spinNanos = 200;
		com.arcticlauncher.client.config.ClientConfig c = config(LightOverlay.RANGES[0]);
		LightOverlay o = new LightOverlay();
		int shown = 0;
		int ticks = 200;
		for (int t = 0; t < ticks; t++) {
			double[] at = {0.5 + 3 * t, 64, 0.5 + t, 180, 0};
			o.tick(platform(world, at), c, false);
			assertAround(o.mesh(), at, LightOverlay.RANGES[0]);
			if (t >= ticks / 2 && o.mesh().vertices > 0) {
				shown++;
			}
		}
		assertTrue(shown >= ticks / 4, "marked on " + shown + " of the last " + ticks / 2 + " ticks");
	}

	/** Stone at y 63 under the tested spots; the test puts other blocks into the mob's space above it. */
	private static final class FakeGrid implements SpawnSurface.Grid {
		final java.util.Set<String> solidTop = new java.util.HashSet<>();
		final java.util.Set<String> filled = new java.util.HashSet<>();
		int boxQueries;

		@Override
		public boolean supports(int x, int y, int z) {
			return solidTop.contains(x + "," + (y - 1) + "," + z);
		}

		@Override
		public boolean roomFor(int x, int y, int z) {
			boxQueries++;
			// The mob is 1.95 tall: its box reaches into the block above its feet, not the one above that.
			return !filled.contains(x + "," + y + "," + z) && !filled.contains(x + "," + (y + 1) + "," + z);
		}
	}

	@Test
	void glassStairsFencesAndSlabsAboveAFloorDoNotMakeASpot() {
		FakeGrid g = new FakeGrid();
		g.solidTop.add("0,63,0");
		assertTrue(SpawnSurface.canStandAt(g, 0, 64, 0), "open floor");
		// Glass (or a fence, ice, leaves, a top slab) sits in the block above the floor: the placement rule alone
		// still says yes (the floor has a solid top), but the mob's box would be inside it.
		g.filled.add("0,64,0");
		assertTrue(!SpawnSurface.canStandAt(g, 0, 64, 0), "block in the feet cell");
		g.filled.clear();
		g.filled.add("0,65,0");
		assertTrue(!SpawnSurface.canStandAt(g, 0, 64, 0), "ceiling one block too low");
		g.filled.clear();
		g.filled.add("0,66,0");
		assertTrue(SpawnSurface.canStandAt(g, 0, 64, 0), "two blocks of room is enough");
		// No floor: the box query isn't even asked (it's the expensive part).
		int before = g.boxQueries;
		assertTrue(!SpawnSurface.canStandAt(g, 5, 64, 5), "no floor");
		assertEquals(before, g.boxQueries);
	}
}
