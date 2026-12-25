package com.arcticlauncher.client.loading;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LoadingClockTest {
	@AfterEach
	void reset() {
		System.clearProperty(LoadingClock.HOLD_PROPERTY);
	}

	@Test
	void startupIsOpaqueFromTheFirstFrameUntilTheFadeOut() {
		assertEquals(1f, LoadingClock.alpha(false, -1, -1));
		assertFalse(LoadingClock.screenBelow(false, -1, -1));
		assertEquals(1f, LoadingClock.alpha(false, -1, 0));
	}

	@Test
	void aSeeThroughFrameAlwaysHasTheScreenBelow() {
		for (int in = 0; in < 1200; in++) {
			assertEquals(LoadingClock.alpha(true, in, -1) < 1f, LoadingClock.screenBelow(true, in, -1));
		}
		for (int out = 0; out < 600; out++) {
			assertEquals(LoadingClock.alpha(false, -1, out) < 1f, LoadingClock.screenBelow(false, -1, out));
		}
	}

	@Test
	void theFadeOutOnlyGoesDownAndEndsAtNothing() {
		float before = 1f;
		for (int out = 0; !LoadingClock.over(out); out++) {
			float alpha = LoadingClock.alpha(true, 5000, out);
			assertTrue(alpha <= before && alpha > 0f);
			before = alpha;
		}
		assertTrue(before < .01f, "a jump at the end: " + before);
		assertEquals(0f, LoadingClock.alpha(true, 5000, LoadingClock.FADE_OUT_MS));
	}

	@Test
	void aReloadShowsForASecondAndTheHoldForAsLongAsAsked() {
		assertTrue(LoadingClock.mayLeave(false, -1, 0, 0));
		assertFalse(LoadingClock.mayLeave(true, 999, 999, 0));
		assertTrue(LoadingClock.mayLeave(true, 1000, 1000, 0));
		assertFalse(LoadingClock.mayLeave(false, -1, 4999, 5000));
		assertTrue(LoadingClock.mayLeave(false, -1, 5000, 5000));
	}

	@Test
	void theHoldIsNothingUnlessSet() {
		assertEquals(0, LoadingClock.hold());
		System.setProperty(LoadingClock.HOLD_PROPERTY, "8000");
		assertEquals(8000, LoadingClock.hold());
		System.setProperty(LoadingClock.HOLD_PROPERTY, "soon");
		assertEquals(0, LoadingClock.hold());
		System.setProperty(LoadingClock.HOLD_PROPERTY, "-5");
		assertEquals(0, LoadingClock.hold());
	}
}
