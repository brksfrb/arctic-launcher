package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CrashGuardTest {
	@Test
	void normalDataPasses() {
		assertFalse(CrashGuard.badParticles(0));
		assertFalse(CrashGuard.badParticles(20_000));
		assertFalse(CrashGuard.badPosition(29_999_999.5, -64, -29_999_999.5));
		assertFalse(CrashGuard.badPosition(0, 1.0e7, 0));
		assertFalse(CrashGuard.badExplosion(100.5, 64, -200, 0, 0, 0));
		assertFalse(CrashGuard.badExplosion(100.5, 64, -200, 3.5f, 12f, -3.5f));
	}

	@Test
	void brokenDataIsDropped() {
		assertTrue(CrashGuard.badParticles(Integer.MAX_VALUE));
		assertTrue(CrashGuard.badParticles(CrashGuard.MAX_PARTICLE_COUNT + 1));
		assertTrue(CrashGuard.badPosition(Double.NaN, 64, 0));
		assertTrue(CrashGuard.badPosition(0, Double.POSITIVE_INFINITY, 0));
		assertTrue(CrashGuard.badPosition(0, 64, Double.NEGATIVE_INFINITY));
		assertTrue(CrashGuard.badPosition(1.0e300, 64, 0));
		assertTrue(CrashGuard.badExplosion(Double.NaN, 64, 0, 0, 0, 0));
		assertTrue(CrashGuard.badExplosion(0, 64, 0, Float.NaN, 0, 0));
		assertTrue(CrashGuard.badExplosion(0, 64, 0, 0, Float.POSITIVE_INFINITY, 0));
		assertTrue(CrashGuard.badExplosion(0, 64, 0, 0, 0, -3.0e38f));
	}
}
