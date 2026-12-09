package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BoatRotationSkipTest {
	private static final String BOAT = "com.arcticlauncher.mod.mixin.BoatRotationMixin";

	@Test
	void skipsOnlyBoatRotationAndOnlyWithBoatView360() {
		assertTrue(GlassRenderMixinPlugin.skipsBoatRotation(BOAT, "boatview360"::equals));
		assertFalse(GlassRenderMixinPlugin.skipsBoatRotation(BOAT, id -> false));
		assertFalse(GlassRenderMixinPlugin.skipsBoatRotation("com.arcticlauncher.mod.mixin.GlassRenderMixin", id -> true));
	}
}
