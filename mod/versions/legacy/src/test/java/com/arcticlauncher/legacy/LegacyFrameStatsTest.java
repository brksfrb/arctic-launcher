package com.arcticlauncher.legacy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LegacyFrameStatsTest {
	private static final long MS = 1_000_000L;

	@Test
	void offByDefault() {
		assertFalse(LegacyFrameStats.ON);
	}

	@Test
	void reportsPhasesOncePerSecondWithTheWorstFrameBrokenDown() {
		LegacyFrameStats stats = new LegacyFrameStats();
		long t = 1_000 * MS;
		assertNull(stats.boundary(t));
		String line = null;
		for (int i = 0; i < 200 && line == null; i++) {
			boolean slow = i == 50;
			stats.started[LegacyFrameStats.TICK] = t;
			stats.stop(LegacyFrameStats.TICK, t + MS);
			stats.started[LegacyFrameStats.RENDER] = t + MS;
			stats.stop(LegacyFrameStats.RENDER, t + 3 * MS);
			stats.started[LegacyFrameStats.UPDATE] = t + 3 * MS;
			long updateEnd = t + (slow ? 63 : 4) * MS;
			stats.stop(LegacyFrameStats.UPDATE, updateEnd);
			t = updateEnd + MS;
			line = stats.boundary(t);
		}
		assertNotNull(line);
		assertTrue(line.contains("maxFrame=64.0ms"), line);
		assertTrue(line.contains("worst=update [tick=1.0 render=2.0 update=60.0 sync=0.0 other=1.0]"), line);
		assertTrue(line.contains("over20ms=1 over50ms=1"), line);
		assertTrue(line.startsWith("fps="), line);
		assertNull(stats.boundary(t + 5 * MS), "a new period starts empty");
	}

	@Test
	void aPhaseThatNeverEndedIsNotCounted() {
		LegacyFrameStats stats = new LegacyFrameStats();
		stats.boundary(0);
		stats.started[LegacyFrameStats.SYNC] = 5;
		stats.boundary(10 * MS);
		stats.stop(LegacyFrameStats.SYNC, 20 * MS);
		assertEquals(0, stats.started[LegacyFrameStats.SYNC]);
	}
}
