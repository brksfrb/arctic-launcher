package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ZoomCurveTest {
	@Test
	void everyCurveStartsAtZeroAndEndsAtOne() {
		for (int kind = 0; kind < 5; kind++) {
			assertEquals(0f, Features.curve(kind, 0f), 1e-6f, "kind " + kind);
			assertEquals(1f, Features.curve(kind, 1f), 1e-3f, "kind " + kind);
		}
	}

	@Test
	void easeOutIsFastAtFirstAndEaseInOutIsSlowAtBothEnds() {
		assertTrue(Features.curve(2, 0.25f) > 0.25f);
		assertTrue(Features.curve(3, 0.25f) < 0.25f);
		assertTrue(Features.curve(3, 0.75f) > 0.75f);
		assertEquals(0.5f, Features.curve(3, 0.5f), 1e-6f);
	}

	@Test
	void instantJumpsInTheMiddle() {
		assertEquals(0f, Features.curve(0, 0.4f));
		assertEquals(1f, Features.curve(0, 0.6f));
	}

	@Test
	void defaultsKeepTodaysZoomBehaviour() {
		assertEquals(0.25f, Features.defaultFactor(new com.arcticlauncher.client.config.ClientConfig().zoomLevel), 1e-6f);
		assertEquals(0.8f, Features.scrollStep(new com.arcticlauncher.client.config.ClientConfig().zoomScrollPercent), 1e-6f);
	}

	@Test
	void defaultFactorStaysInsideTheZoomLimits() {
		assertEquals(0.6f, Features.defaultFactor(1f), 1e-6f);
		assertEquals(0.03f, Features.defaultFactor(100f), 1e-6f);
		assertEquals(0.25f, Features.defaultFactor(Float.NaN), 1e-6f);
		assertEquals(0.5f, Features.defaultFactor(2f), 1e-6f);
	}

	@Test
	void scrollStepIsClamped() {
		assertEquals(0.95f, Features.scrollStep(-3), 1e-6f);
		assertEquals(0.5f, Features.scrollStep(999), 1e-6f);
	}
}
