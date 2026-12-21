package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import org.junit.jupiter.api.Test;

class TitleFitTest {
	private static final float T = TitleFit.TITLE_SCALE;
	private static final float S = TitleFit.SUBTITLE_SCALE;

	private static void assertSane(float v) {
		assertFalse(Float.isNaN(v));
		assertFalse(Float.isInfinite(v));
		assertTrue(v > 0f, "scale " + v);
	}

	@Test
	void vanillaScalesAreTheGamesOwn() {
		assertEquals(4.0f, T);
		assertEquals(2.0f, S);
	}

	@Test
	void shortTextKeepsVanillaScale() {
		assertEquals(T, TitleFit.fit(T, 50, 427));
		assertEquals(S, TitleFit.fit(S, 50, 427));
	}

	@Test
	void textExactlyFillingTheBudgetIsNotShrunk() {
		// 427 * 0.9 = 384.3; 96 * 4 = 384 fits, 97 * 4 = 388 does not
		assertEquals(T, TitleFit.fit(T, 96, 427));
		assertTrue(TitleFit.fit(T, 97, 427) < T);
	}

	@Test
	void overflowShrinksToTheBudget() {
		float scale = TitleFit.fit(T, 200, 427);
		assertEquals(427 * TitleFit.FILL / 200f, scale, 1e-4f);
		assertTrue(200 * scale <= 427 * TitleFit.FILL + 1e-3f);
		assertTrue(scale < T);
	}

	@Test
	void shrunkTextAlwaysFitsWhenAboveTheFloor() {
		for (int screen = 100; screen <= 1000; screen += 37) {
			for (int width = 1; width <= 2000; width += 13) {
				for (float base : new float[] {T, S}) {
					float scale = TitleFit.fit(base, width, screen);
					assertSane(scale);
					assertTrue(scale <= base);
					if (scale > TitleFit.MIN_SCALE) {
						assertTrue(width * scale <= screen * TitleFit.FILL + 1e-2f, screen + "/" + width);
					}
				}
			}
		}
	}

	@Test
	void neverScalesUp() {
		assertEquals(T, TitleFit.fit(T, 1, 100000));
		assertEquals(S, TitleFit.fit(S, 1, 100000));
		assertTrue(TitleFit.fit(T, 150, 427) <= T);
	}

	@Test
	void titleAndSubtitleAreIndependent() {
		// the same width overflows the title at 4x but still fits the subtitle at 2x
		assertTrue(TitleFit.fit(T, 150, 427) < T);
		assertEquals(S, TitleFit.fit(S, 150, 427));
		// a wider one shrinks both, to the same absolute scale
		assertEquals(TitleFit.fit(T, 400, 427), TitleFit.fit(S, 400, 427), 1e-6f);
	}

	@Test
	void subtitleBelowItsBaseOnlyWhenTooWide() {
		assertEquals(S, TitleFit.fit(S, 190, 427));
		assertTrue(TitleFit.fit(S, 200, 427) < S);
	}

	@Test
	void emptyZeroAndNegativeWidthsKeepVanilla() {
		assertEquals(T, TitleFit.fit(T, 0, 427));
		assertEquals(T, TitleFit.fit(T, -5, 427));
		assertEquals(S, TitleFit.fit(S, Integer.MIN_VALUE, 427));
	}

	@Test
	void unusableScreenWidthKeepsVanilla() {
		assertEquals(T, TitleFit.fit(T, 100, 0));
		assertEquals(T, TitleFit.fit(T, 100, -20));
	}

	@Test
	void verySmallScreenClampsToTheFloor() {
		float scale = TitleFit.fit(T, 100, 10);
		assertEquals(TitleFit.MIN_SCALE, scale);
		assertEquals(TitleFit.MIN_SCALE, TitleFit.fit(S, 100, 1));
	}

	@Test
	void extremelyLongTextClampsToTheFloor() {
		assertEquals(TitleFit.MIN_SCALE, TitleFit.fit(T, Integer.MAX_VALUE, 427));
		assertEquals(TitleFit.MIN_SCALE, TitleFit.fit(S, 1_000_000, 427));
		assertSane(TitleFit.fit(T, Integer.MAX_VALUE, Integer.MAX_VALUE));
		assertSane(TitleFit.fit(T, Integer.MAX_VALUE, 1));
	}

	@Test
	void hugeScreenWidthDoesNotOverflow() {
		assertEquals(T, TitleFit.fit(T, 100, Integer.MAX_VALUE));
	}

	@Test
	void aVanillaScaleUnderTheFloorIsNeverRaised() {
		assertEquals(0.25f, TitleFit.fit(0.25f, 10_000, 100));
		assertEquals(0.25f, TitleFit.fit(0.25f, 1, 100));
	}

	@Test
	void unusableVanillaScalePassesThroughUnchanged() {
		assertEquals(0f, TitleFit.fit(0f, 100, 427));
		assertEquals(-1f, TitleFit.fit(-1f, 100, 427));
		assertTrue(Float.isNaN(TitleFit.fit(Float.NaN, 100, 427)));
		assertEquals(Float.POSITIVE_INFINITY, TitleFit.fit(Float.POSITIVE_INFINITY, 100, 427));
	}

	@Test
	void offReturnsExactlyVanilla() {
		assertEquals(T, TitleFit.scale(false, T, 5000, 427));
		assertEquals(S, TitleFit.scale(false, S, 5000, 100));
		assertEquals(T, TitleFit.scale(false, T, 0, 0));
	}

	@Test
	void onFitsOverflow() {
		assertTrue(TitleFit.scale(true, T, 5000, 427) < T);
		assertEquals(T, TitleFit.scale(true, T, 10, 427));
	}

	private static void setConfig(ClientConfig config) throws Exception {
		java.lang.reflect.Field f = ArcticClient.class.getDeclaredField("config");
		f.setAccessible(true);
		f.set(null, config);
	}

	@Test
	void settingDefaultsOnAndIsReadByTheHooks() throws Exception {
		assertTrue(new ClientConfig().titleFixer);
		ClientConfig config = new ClientConfig();
		config.titleFixer = false;
		setConfig(config);
		try {
			assertFalse(TitleFit.enabled());
			assertEquals(T, TitleFit.hudScale(T, 5000, 427));
			config.titleFixer = true;
			assertTrue(TitleFit.enabled());
			assertTrue(TitleFit.hudScale(T, 5000, 427) < T);
		} finally {
			setConfig(null);
		}
	}
}
