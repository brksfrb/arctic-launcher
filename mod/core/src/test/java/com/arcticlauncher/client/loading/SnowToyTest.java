package com.arcticlauncher.client.loading;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SnowToyTest {
	private static final float DT = 1 / 60f;

	private static SnowToy toy() {
		return new SnowToy(1920, 1080);
	}

	private static int within(SnowToy t, float x, float y, float r) {
		int n = 0;
		for (int i = 0; i < SnowToy.FLAKES; i++) {
			if (Math.hypot(t.x[i] - x, t.y[i] - y) < r) n++;
		}
		return n;
	}

	private static float speed(SnowToy t) {
		float sum = 0;
		for (int i = 0; i < SnowToy.FLAKES; i++) sum += (float) Math.hypot(t.vx[i], t.vy[i]);
		return sum / SnowToy.FLAKES;
	}

	@Test
	void nothingHappensUntilTheMouseMoves() {
		SnowToy t = toy();
		for (int i = 0; i < 120; i++) t.frame(DT, 0, 0, false);
		assertFalse(t.cursor);
		assertEquals(0, t.trailCount);
		t.frame(DT, 40, 10, false);
		assertTrue(t.cursor);
	}

	@Test
	void aSwipeThrowsSnowAlongAndLeavesATrailThatFades() {
		SnowToy t = toy();
		t.frame(DT, 100, 540, false);
		float calm = speed(t);
		for (int i = 1; i <= 30; i++) t.frame(DT, 100 + i * 55, 540, false);
		assertTrue(t.trailCount > 10);
		assertTrue(speed(t) > calm * 1.3f, calm + " -> " + speed(t));
		for (int i = 0; i < 60; i++) t.frame(DT, 1750, 540, false);
		assertEquals(0, t.trailCount);
	}

	@Test
	void holdingGathersSnowAndLettingGoThrowsItOut() {
		SnowToy t = toy();
		t.frame(DT, 900, 500, false);
		int before = within(t, 960, 540, 200);
		for (int i = 0; i < 150; i++) t.frame(DT, 960, 540, true);
		int held = within(t, 960, 540, 200);
		assertTrue(t.holding && t.charge == 1f);
		assertTrue(held > before + 15, before + " -> " + held);
		t.frame(DT, 960, 540, false);
		assertFalse(t.holding);
		assertTrue(t.waveAge < SnowToy.WAVE_LIFE);
		for (int i = 0; i < 40; i++) t.frame(DT, 960, 540, false);
		assertTrue(within(t, 960, 540, 200) < held / 2);
	}

	@Test
	void sparksAreCaughtByTheCursor() {
		SnowToy t = toy();
		for (int i = 0; i < 90; i++) t.frame(DT, 5, 5, false);
		assertEquals(0, t.caught);
		int spark = -1;
		for (int i = 0; i < SnowToy.SPARKS; i++) if (t.sparkLight(i) > 0f) spark = i;
		assertTrue(spark >= 0);
		t.frame(DT, t.sx[spark], t.sy[spark], false);
		assertEquals(1, t.caught);
	}

	@Test
	void stallsAndResizesKeepEverythingFinite() {
		SnowToy t = toy();
		for (int i = 0; i < 2000; i++) {
			if (i == 700) t.resize(640, 1080);
			t.frame(i % 97 == 0 ? 3f : DT, (i * 137) % 1920, (i * 71) % 1080, i % 50 < 25);
		}
		for (int i = 0; i < SnowToy.FLAKES; i++) {
			assertTrue(t.x[i] >= -41 && t.x[i] <= 681 && t.y[i] >= -161 && t.y[i] <= 1121, t.x[i] + ", " + t.y[i]);
			assertTrue(Math.abs(t.vx[i]) <= 1501 && Math.abs(t.turn[i]) <= 360);
		}
	}
}
