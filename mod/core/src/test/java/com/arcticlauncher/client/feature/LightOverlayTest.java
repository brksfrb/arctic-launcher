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
		return new LightOverlay.Cells(10, 64, -5, n, xyz, kind, light, 1);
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

	/** A flat stone floor at y=63 with air above, scanned around whatever the viewer says. */
	private static final class FakeProbe implements LightOverlay.Probe {
		double[] viewer = {0.5, 64, 0.5};
		Object world = "overworld";
		final java.util.Set<Long> blocked = new java.util.HashSet<>();

		static long key(int x, int y, int z) {
			return ((long) x & 0xFFFFF) << 40 | ((long) y & 0xFFFFF) << 20 | ((long) z & 0xFFFFF);
		}

		@Override
		public boolean canSpawn(int x, int y, int z) {
			return y == 64 && "overworld".equals(world) && !blocked.contains(key(x, y, z));
		}

		@Override
		public int blockLight(int x, int y, int z) {
			return 0;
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

		@Override
		public double[] viewer() {
			return viewer;
		}

		@Override
		public Object world() {
			return world;
		}
	}

	private static com.arcticlauncher.client.config.ClientConfig config() {
		com.arcticlauncher.client.config.ClientConfig c = new com.arcticlauncher.client.config.ClientConfig();
		c.lightOverlay = true;
		c.lightRange = 8;
		return c;
	}

	/** Ticks until a scan has finished and the mesh reflects it. */
	private static void settle(LightOverlay o, FakeProbe p, com.arcticlauncher.client.config.ClientConfig c) {
		for (int i = 0; i < 40; i++) {
			o.update(p, c);
		}
	}

	/** The mesh's quads must sit around the viewer, in world coordinates (origin + local position). */
	private static void assertAround(LightOverlay.Mesh m, double[] v, int range) {
		assertTrue(m.vertices > 0, "something is drawn");
		for (int i = 0; i < m.vertices; i++) {
			double wx = m.originX + m.pos[i * 3];
			double wz = m.originZ + m.pos[i * 3 + 2];
			assertTrue(Math.abs(wx - v[0]) <= range + 1 && Math.abs(wz - v[2]) <= range + 1,
					"vertex " + wx + "," + wz + " near viewer " + v[0] + "," + v[2]);
		}
	}

	@Test
	void scanIsCenteredOnTheViewerAndFollowsIt() {
		LightOverlay o = new LightOverlay();
		FakeProbe p = new FakeProbe();
		com.arcticlauncher.client.config.ClientConfig c = config();
		settle(o, p, c);
		assertAround(o.mesh(), p.viewer, 8);
		p.viewer = new double[] {40.5, 64, -30.5};
		settle(o, p, c);
		assertAround(o.mesh(), p.viewer, 8);
	}

	@Test
	void teleportDropsTheOldCellsAtOnce() {
		LightOverlay o = new LightOverlay();
		FakeProbe p = new FakeProbe();
		com.arcticlauncher.client.config.ClientConfig c = config();
		settle(o, p, c);
		assertTrue(o.mesh().vertices > 0);
		p.viewer = new double[] {500.5, 64, 500.5};
		o.update(p, c);
		// The scan around the new spot has begun but is not finished: nothing may be drawn at the old spot.
		LightOverlay.Mesh m = o.mesh();
		for (int i = 0; i < m.vertices; i++) {
			assertTrue(Math.abs(m.originX + m.pos[i * 3] - 500) < 20, "no leftover at the old position");
		}
	}

	@Test
	void anotherWorldDropsTheOldCells() {
		LightOverlay o = new LightOverlay();
		FakeProbe p = new FakeProbe();
		com.arcticlauncher.client.config.ClientConfig c = config();
		settle(o, p, c);
		assertTrue(o.mesh().vertices > 0);
		p.world = "nether";
		// Same coordinates, new dimension (no ground there): the old cells are void though the viewer did not move.
		o.update(p, c);
		assertEquals(0, o.mesh().vertices);
	}

	@Test
	void viewerIsNotAlwaysThePlayer() {
		// Spectating or a replay camera: the scan follows the camera entity the draw is relative to.
		LightOverlay o = new LightOverlay();
		FakeProbe p = new FakeProbe();
		p.viewer = new double[] {-200.5, 64, 90.5};
		com.arcticlauncher.client.config.ClientConfig c = config();
		settle(o, p, c);
		assertAround(o.mesh(), p.viewer, 8);
	}

	@Test
	void outsideAndRescanDistances() {
		assertTrue(!LightOverlay.outside(0, 64, 0, 3.5, 64, 3.5, 8));
		assertTrue(LightOverlay.outside(0, 64, 0, 9.5, 64, 0.5, 8));
		assertTrue(LightOverlay.outside(0, 64, 0, 0.5, 90, 0.5, 8));
		assertTrue(!LightOverlay.needsRescan(0, 64, 0, 2, 64, -2));
		assertTrue(LightOverlay.needsRescan(0, 64, 0, 3, 64, 0));
		assertTrue(LightOverlay.needsRescan(0, 64, 0, 0, 67, 0));
	}

	/** Stone at y=63 everywhere; the test puts other blocks into the cells above it. */
	private static final class FakeGrid implements SpawnSurface.Grid {
		final java.util.Set<Long> solidTop = new java.util.HashSet<>();
		final java.util.Set<Long> filled = new java.util.HashSet<>();

		@Override
		public boolean supports(int x, int y, int z) {
			return solidTop.contains(FakeProbe.key(x, y - 1, z));
		}

		@Override
		public boolean clear(int x, int y, int z) {
			return !filled.contains(FakeProbe.key(x, y, z));
		}
	}

	@Test
	void glassStairsFencesAndSlabsAboveAFloorDoNotMakeASpot() {
		FakeGrid g = new FakeGrid();
		g.solidTop.add(FakeProbe.key(0, 63, 0));
		assertTrue(SpawnSurface.canStandAt(g, 0, 64, 0), "open floor");
		// Glass (or a fence, ice, leaves, a top slab) sits in the block above the floor: the placement rule alone
		// still says yes (the floor has a solid top), but the mob's box would be inside it.
		g.filled.add(FakeProbe.key(0, 64, 0));
		assertTrue(!SpawnSurface.canStandAt(g, 0, 64, 0), "block in the feet cell");
		g.filled.clear();
		g.filled.add(FakeProbe.key(0, 65, 0));
		assertTrue(!SpawnSurface.canStandAt(g, 0, 64, 0), "ceiling one block too low");
		g.filled.clear();
		g.filled.add(FakeProbe.key(0, 66, 0));
		assertTrue(SpawnSurface.canStandAt(g, 0, 64, 0), "two blocks of room is enough");
		// The block below must have a solid top.
		assertTrue(!SpawnSurface.canStandAt(g, 5, 64, 5), "no floor");
		// The glass block itself is not a floor either (it has no solid top in the grid), nor is the air over it.
		g.filled.clear();
		g.filled.add(FakeProbe.key(0, 64, 0));
		assertTrue(!SpawnSurface.canStandAt(g, 0, 65, 0), "air above glass");
	}
}
