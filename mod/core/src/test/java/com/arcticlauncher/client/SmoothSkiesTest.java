package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SmoothSkiesTest {
	@AfterEach
	void noShaders() {
		SmoothSkies.forceShaders = false;
	}

	/** Defaults: master on, Clear Skies and Remove Sky in the Void off. */
	private static ClientConfig defaults() {
		return new ClientConfig();
	}

	private static ClientConfig only(boolean clip, boolean voidDark, boolean fog, boolean clear, boolean removeSky) {
		ClientConfig c = new ClientConfig();
		c.skyFixClipping = clip;
		c.skyLowerVoid = voidDark;
		c.skySmoothFog = fog;
		c.skyClear = clear;
		c.skyRemoveInVoid = removeSky;
		return c;
	}

	@Test
	void defaults_match_the_spec() {
		ClientConfig c = defaults();
		assertTrue(c.smoothSkies);
		assertTrue(c.skyFixClipping && c.skyLowerVoid && c.skySmoothFog);
		assertFalse(c.skyClear);
		assertFalse(c.skyRemoveInVoid);
	}

	@Test
	void master_off_or_no_config_is_vanilla() {
		ClientConfig c = only(true, true, true, true, true);
		c.smoothSkies = false;
		assertFalse(SmoothSkies.on(c));
		assertEquals(64f, SmoothSkies.farPlane(64f, c));
		assertEquals(63.0, SmoothSkies.voidHorizon(63.0, -64, c));
		assertFalse(SmoothSkies.hideSky(-100, -64, c));
		assertEquals(461f, SmoothSkies.fogStart(461f, 512f, c));
		assertEquals(300f, SmoothSkies.skyFogEnd(300f, c));
		assertFalse(SmoothSkies.clearSkies(c));
		assertEquals(64f, SmoothSkies.farPlane(64f, null));
		assertEquals(63.0, SmoothSkies.voidHorizon(63.0, -64, null));
		assertFalse(SmoothSkies.hideSky(-100, -64, null));
	}

	@Test
	void each_sub_toggle_works_alone() {
		ClientConfig none = only(false, false, false, false, false);
		assertEquals(64f, SmoothSkies.farPlane(64f, none));
		assertEquals(63.0, SmoothSkies.voidHorizon(63.0, -64, none));
		assertEquals(461f, SmoothSkies.fogStart(461f, 512f, none));
		assertEquals(300f, SmoothSkies.skyFogEnd(300f, none));
		assertFalse(SmoothSkies.hideSky(-100, -64, none));

		assertEquals(SmoothSkies.SKY_REACH, SmoothSkies.farPlane(64f, only(true, false, false, false, false)));
		assertEquals(-60.0, SmoothSkies.voidHorizon(63.0, -64, only(false, true, false, false, false)));
		assertTrue(SmoothSkies.fogStart(461f, 512f, only(false, false, true, false, false)) < 461f);
		assertEquals(300f * Fog.NO_FOG_FACTOR, SmoothSkies.skyFogEnd(300f, only(false, false, false, true, false)));
		assertTrue(SmoothSkies.hideSky(-100, -64, only(false, false, false, false, true)));

		// the others stay vanilla while one is on
		ClientConfig clipOnly = only(true, false, false, false, false);
		assertEquals(63.0, SmoothSkies.voidHorizon(63.0, -64, clipOnly));
		assertEquals(461f, SmoothSkies.fogStart(461f, 512f, clipOnly));
		assertEquals(300f, SmoothSkies.skyFogEnd(300f, clipOnly));
		assertFalse(SmoothSkies.hideSky(-100, -64, clipOnly));
	}

	@Test
	void far_plane_is_raised_at_low_render_distances_only() {
		ClientConfig c = defaults();
		assertEquals(SmoothSkies.SKY_REACH, SmoothSkies.farPlane(2 * 16 * 4f, c), "2 chunks: 128 blocks");
		assertEquals(SmoothSkies.SKY_REACH, SmoothSkies.farPlane(4 * 16 * 2f, c), "1.8 sky pass at 4 chunks");
		assertEquals(1024f, SmoothSkies.farPlane(16 * 16 * 4f, c), "16 chunks: already beyond the sky");
		assertEquals(SmoothSkies.SKY_REACH, SmoothSkies.farPlane(SmoothSkies.SKY_REACH, c));
		assertTrue(Float.isNaN(SmoothSkies.farPlane(Float.NaN, c)), "garbage in stays the game's own value");
		assertEquals(Float.POSITIVE_INFINITY, SmoothSkies.farPlane(Float.POSITIVE_INFINITY, c));
	}

	@Test
	void void_darkness_follows_the_dimensions_lowest_block() {
		ClientConfig c = defaults();
		assertEquals(-60.0, SmoothSkies.voidHorizon(63.0, -64, c), "overworld 1.18+: min Y -64");
		assertEquals(4.0, SmoothSkies.voidHorizon(63.0, 0, c), "1.8 to 1.17 and the Nether: min Y 0");
		assertEquals(-60.0, SmoothSkies.voidHorizon(0.0, -64, c), "flat world horizon 0 is brought down too");
		assertEquals(-2044.0, SmoothSkies.voidHorizon(63.0, -2048, c), "custom deep dimension");
		assertEquals(63.0, SmoothSkies.voidHorizon(63.0, 2048, c), "never above vanilla");
		assertEquals(-64.0, SmoothSkies.voidHorizon(-64.0, -64, c), "a vanilla horizon already lower is kept");
		assertTrue(Double.isNaN(SmoothSkies.voidHorizon(Double.NaN, -64, c)));
		// the eye at sea level - 10 is no longer "in the void", at the bottom it is
		double h = SmoothSkies.voidHorizon(63.0, -64, c);
		assertFalse(53.0 < h);
		assertTrue(-62.0 < h);
	}

	@Test
	void remove_sky_only_below_the_lowest_block() {
		ClientConfig c = only(false, false, false, false, true);
		assertTrue(SmoothSkies.hideSky(-64.5, -64, c));
		assertFalse(SmoothSkies.hideSky(-64.0, -64, c), "at min Y is still inside the world");
		assertFalse(SmoothSkies.hideSky(10, -64, c));
		assertTrue(SmoothSkies.hideSky(-0.1, 0, c), "1.8: below y 0");
		assertFalse(SmoothSkies.hideSky(Double.NaN, 0, c));
		assertFalse(SmoothSkies.hideSky(-500, -64, defaults()), "off by default");
	}

	@Test
	void smooth_fog_start_moves_in_with_the_view_and_never_out() {
		ClientConfig c = defaults();
		assertEquals(1f, SmoothSkies.startRatio(100f));
		assertEquals(1f, SmoothSkies.startRatio(SmoothSkies.FOG_FROM));
		assertEquals(SmoothSkies.FOG_MIN_START_RATIO, SmoothSkies.startRatio(SmoothSkies.FOG_TO));
		assertEquals(SmoothSkies.FOG_MIN_START_RATIO, SmoothSkies.startRatio(4096f));
		assertEquals(0.75f, SmoothSkies.startRatio(320f), 1e-6f);
		// short views: the game's ramp stays
		assertEquals(96f, SmoothSkies.fogStart(96f, 128f, c));
		assertEquals(96f, SmoothSkies.fogStart(96f, 128f, c));
		// vanilla 1.8 ratio 0.75 at 32 chunks: pulled in to 0.5
		assertEquals(256f, SmoothSkies.fogStart(384f, 512f, c), 1e-3f);
		// 26.x: a 51-block ramp at 32 chunks becomes a long one
		assertEquals(256f, SmoothSkies.fogStart(461f, 512f, c), 1e-3f);
		// an already earlier start is never moved out
		assertEquals(20f, SmoothSkies.fogStart(20f, 512f, c));
		// not a usable pair: unchanged
		assertEquals(0f, SmoothSkies.fogStart(0f, 512f, c));
		assertEquals(-8f, SmoothSkies.fogStart(-8f, 512f, c));
		assertEquals(500f, SmoothSkies.fogStart(500f, 400f, c));
		assertEquals(Float.MAX_VALUE, SmoothSkies.fogStart(Float.MAX_VALUE, Float.MAX_VALUE, c));
		assertTrue(Float.isNaN(SmoothSkies.fogStart(Float.NaN, 512f, c)));
	}

	@Test
	void smooth_fog_and_the_fog_mod_combine_without_double_application() {
		ClientConfig c = defaults();
		c.fog = true;
		c.fogOff = false;
		c.fogScale = 2.0;
		float f = Fog.factor(c);
		float start = SmoothSkies.fogStart(461f, 512f, c);
		// smoothing first and stretching after equals stretching first and smoothing after: the ratio survives
		float a = Fog.stretch(start, f);
		float endA = Fog.stretch(512f, f);
		float b = SmoothSkies.fogStart(Fog.stretch(461f, f), endA, c);
		assertEquals(a / endA, b / endA, 1e-4f);
		assertEquals(0.5f, a / endA, 1e-4f);
		// "no fog at all" stays far away: never pulled back into view
		c.fogOff = true;
		float nf = Fog.factor(c);
		assertTrue(Fog.stretch(SmoothSkies.fogStart(461f, 512f, c), nf) > 100000f);
		// vanilla "no fog" (Float.MAX_VALUE end) is untouched
		assertEquals(Float.MAX_VALUE, SmoothSkies.fogStart(Float.MAX_VALUE, Float.MAX_VALUE, c));
	}

	@Test
	void clear_skies_pushes_the_sky_fog_out_of_sight() {
		ClientConfig c = only(false, false, false, true, false);
		assertEquals(300f * Fog.NO_FOG_FACTOR, SmoothSkies.skyFogEnd(300f, c));
		assertEquals(Fog.MAX_DISTANCE, SmoothSkies.skyFogEnd(5.0e6f, c), "capped at the game's maximum");
		assertEquals(Float.MAX_VALUE, SmoothSkies.skyFogEnd(Float.MAX_VALUE, c), "vanilla no-fog value kept");
		assertEquals(0f, SmoothSkies.skyFogEnd(0f, c));
		assertEquals(-1f, SmoothSkies.skyFogEnd(-1f, c));
		assertTrue(Float.isNaN(SmoothSkies.skyFogEnd(Float.NaN, c)));
		assertEquals(300f, SmoothSkies.skyFogEnd(300f, defaults()), "off by default");
	}

	@Test
	void a_shader_pack_makes_everything_vanilla() {
		ClientConfig c = only(true, true, true, true, true);
		assertTrue(SmoothSkies.on(c));
		SmoothSkies.forceShaders = true;
		assertFalse(SmoothSkies.on(c));
		assertEquals(64f, SmoothSkies.farPlane(64f, c));
		assertEquals(63.0, SmoothSkies.voidHorizon(63.0, -64, c));
		assertFalse(SmoothSkies.hideSky(-100, -64, c));
		assertEquals(461f, SmoothSkies.fogStart(461f, 512f, c));
		assertEquals(300f, SmoothSkies.skyFogEnd(300f, c));
	}

	@Test
	void only_the_plain_sky_fog_is_sky_fog() {
		float view = 256f;
		// the sky pass at the view distance: sky fog
		assertTrue(SmoothSkies.isPlainSkyFog(true, 0f, view, view));
		// lava with Fire Resistance (0..5), powder snow (0..2), blindness (0..~4): start 0 too, but not sky fog
		assertFalse(SmoothSkies.isPlainSkyFog(true, 0f, 5f, view));
		assertFalse(SmoothSkies.isPlainSkyFog(true, 0f, 2f, view));
		assertFalse(SmoothSkies.isPlainSkyFog(true, 0f, 4f, view));
		// the same numbers in the terrain pass, or a non-zero start, are never sky fog
		assertFalse(SmoothSkies.isPlainSkyFog(false, 0f, view, view));
		assertFalse(SmoothSkies.isPlainSkyFog(true, 0.25f, view, view));
		assertFalse(SmoothSkies.isPlainSkyFog(true, 0f, view, Float.NaN));
		assertFalse(SmoothSkies.isPlainSkyFog(true, 0f, 0f, 0f));
	}

	@Test
	void smooth_fog_leaves_lava_powder_snow_water_and_blindness_alone() {
		ClientConfig c = only(false, false, true, true, false);
		float[][] specials = {{0f, 5f}, {0f, 2f}, {0.25f, 1f}, {-8f, 96f}, {-8f, 24f}, {0f, 4f}, {1.25f, 5f}, {0.05f, 96f}};
		for (float[] f : specials) {
			assertEquals(f[0], SmoothSkies.fogStart(f[0], f[1], c));
			// legacy hooks pass the view distance as the end: a start this close never moves either
			assertEquals(f[0], SmoothSkies.fogStart(f[0], 512f, c));
		}
	}

	@Test
	void without_iris_there_is_no_shader_pack() {
		assertFalse(SmoothSkies.shadersActive());
	}
}
