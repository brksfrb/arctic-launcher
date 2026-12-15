package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CrashGuardTest {
	@Test
	void normalDataPasses() {
		assertFalse(CrashGuard.badParticles(0));
		assertFalse(CrashGuard.badParticles(20_000));
		assertFalse(absoluteTeleport(29_999_999.5, -64, -29_999_999.5));
		assertFalse(absoluteTeleport(0, 1.0e7, 0));
		assertFalse(CrashGuard.badExplosion(100.5, 64, -200, 0, 0, 0));
		assertFalse(CrashGuard.badExplosion(100.5, 64, -200, 3.5f, 12f, -3.5f));
	}

	@Test
	void brokenDataIsDropped() {
		assertTrue(CrashGuard.badParticles(Integer.MAX_VALUE));
		assertTrue(CrashGuard.badParticles(CrashGuard.MAX_PARTICLE_COUNT + 1));
		assertTrue(absoluteTeleport(Double.NaN, 64, 0));
		assertTrue(absoluteTeleport(0, Double.POSITIVE_INFINITY, 0));
		assertTrue(absoluteTeleport(0, 64, Double.NEGATIVE_INFINITY));
		assertTrue(absoluteTeleport(1.0e300, 64, 0));
		assertTrue(CrashGuard.badExplosion(Double.NaN, 64, 0, 0, 0, 0));
		assertTrue(CrashGuard.badExplosion(0, 64, 0, Float.NaN, 0, 0));
		assertTrue(CrashGuard.badExplosion(0, 64, 0, 0, Float.POSITIVE_INFINITY, 0));
		assertTrue(CrashGuard.badExplosion(0, 64, 0, 0, 0, -3.0e38f));
	}

	/** A relative teleport is an offset from the player: both ends in the world means it passes, however long the jump. */
	@Test
	void relativeTeleportAcrossTheWorldPasses() {
		// X = -20 million to X = +20 million
		assertFalse(CrashGuard.badTeleport(-2.0e7, 64, 0, 4.0e7, 0, 0, true, true, true));
		// border to border, every axis
		assertFalse(CrashGuard.badTeleport(-2.9999999e7, -2.0e7, 2.9999999e7, 5.9999998e7, 4.0e7, -5.9999998e7, true, true, true));
		// only one axis relative: the others are places, not offsets
		assertFalse(CrashGuard.badTeleport(2.5e7, 64, 100, -5.0e7, 70, -2.5e7, true, false, false));
		assertFalse(CrashGuard.badTeleport(100, 64, 2.5e7, 2.5e7, 0, -5.0e7, false, true, true));
		// the usual small ones
		assertFalse(CrashGuard.badTeleport(2.9e7, 64, -2.9e7, 0, 0, 0, true, true, true));
		assertFalse(CrashGuard.badTeleport(12.5, 64, -7.5, 0, 1.25, 0, true, true, true));
	}

	@Test
	void relativeTeleportOutOfTheWorldIsDropped() {
		// a small offset that still lands outside
		assertTrue(CrashGuard.badTeleport(2.9e7, 64, 0, 4.0e6, 0, 0, true, false, false));
		assertTrue(CrashGuard.badTeleport(0, 64, -2.0e7, 0, 0, -2.0e7, false, false, true));
		// the same numbers as an absolute teleport are a place outside the world
		assertTrue(CrashGuard.badTeleport(-2.0e7, 64, 0, 4.0e7, 64, 0, false, false, false));
		assertTrue(CrashGuard.badTeleport(0, 64, 0, Double.NaN, 0, 0, true, true, true));
		assertTrue(CrashGuard.badTeleport(0, 64, 0, 0, Double.POSITIVE_INFINITY, 0, true, true, true));
		assertTrue(CrashGuard.badTeleport(0, 64, 0, 0, 0, -1.0e300, true, true, true));
	}

	/** 1.21.2+: the game resolves the teleport, the guard only looks at where and how fast the player ends up. */
	@Test
	void resolvedTeleportIsCheckedAsItIs() {
		assertFalse(CrashGuard.badTeleportResult(12.5, 64, -7.5, 0, -0.08, 0));
		assertFalse(CrashGuard.badTeleportResult(2.9999999e7, -64, -2.9999999e7, 0.2, -3.9, 0.1));
		// a turned movement keeps its speed: 100 blocks per tick along X is 100 along Z after a quarter turn
		assertFalse(CrashGuard.badTeleportResult(0, 64, 0, 0, 0, 100));
		assertTrue(CrashGuard.badTeleportResult(3.3e7, 64, 0, 0, 0, 0));
		assertTrue(CrashGuard.badTeleportResult(0, Double.NaN, 0, 0, 0, 0));
		assertTrue(CrashGuard.badTeleportResult(0, 64, 0, Double.NaN, 0, 0));
		assertTrue(CrashGuard.badTeleportResult(0, 64, 0, 0, Double.NEGATIVE_INFINITY, 0));
		assertTrue(CrashGuard.badTeleportResult(0, 64, 0, 0, 0, 1.0e300));
	}

	private static boolean absoluteTeleport(double x, double y, double z) {
		return CrashGuard.badTeleport(5, 70, -5, x, y, z, false, false, false);
	}
}
