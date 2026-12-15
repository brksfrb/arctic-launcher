package com.arcticlauncher.client.feature;

import org.apache.logging.log4j.LogManager;

/**
 * Always-on guards against server data that freezes or breaks the client. Each check answers "drop this
 * packet?"; the limits sit far above anything a real server sends, so normal play is never touched.
 */
public final class CrashGuard {
	/** The particle engine keeps a few thousand particles at most; the spawn loop still runs once per count. */
	public static final int MAX_PARTICLE_COUNT = 100_000;
	/** The world border cannot go past 30 million blocks; this leaves room above it. */
	public static final double MAX_COORDINATE = 3.2e7;
	/** Blocks per tick. Real knockback is single digits. */
	public static final double MAX_KNOCKBACK = 1.0e4;
	private static final long LOG_EVERY_NANOS = 10_000_000_000L;

	private static long lastLog;
	private static boolean logged;

	private CrashGuard() {
	}

	/** A particle packet whose count would stall the client in the spawn loop. */
	public static boolean badParticles(int count) {
		return count > MAX_PARTICLE_COUNT && dropped("particles", "count " + count);
	}

	/**
	 * A teleport that would leave the player at a position that is NaN, infinite or far outside any world.
	 * A relative part is an offset from where the player is now, so only the place the player ends up is
	 * checked: a jump from one side of the world to the other is a 60 million block offset and is fine.
	 * Call on the client thread, with the player's current position. For the versions before 1.21.2, which
	 * add the offset inside the packet handler; later ones use {@link #badTeleportResult}.
	 */
	public static boolean badTeleport(double currentX, double currentY, double currentZ, double x, double y, double z,
			boolean relativeX, boolean relativeY, boolean relativeZ) {
		double toX = resolve(currentX, x, relativeX);
		double toY = resolve(currentY, y, relativeY);
		double toZ = resolve(currentZ, z, relativeZ);
		return !inWorld(toX, toY, toZ) && dropped("position", toX + ", " + toY + ", " + toZ);
	}

	/**
	 * A teleport on 1.21.2 and later, where it also sets the player's movement and may turn it with the view.
	 * The numbers are the position and movement the game itself resolved from the packet (its own
	 * {@code PositionMoveRotation.calculateAbsolute}), so nothing is worked out a second time here.
	 * Broken means NaN, infinite, outside any world or faster than anything moves.
	 */
	public static boolean badTeleportResult(double x, double y, double z, double moveX, double moveY, double moveZ) {
		if (!inWorld(x, y, z)) {
			return dropped("position", x + ", " + y + ", " + z);
		}
		return !inWorld(moveX, moveY, moveZ) && dropped("position", "movement " + moveX + ", " + moveY + ", " + moveZ);
	}

	/** What the game does with one teleport axis: a relative value is added to the current one. */
	static double resolve(double current, double value, boolean relative) {
		return relative ? current + value : value;
	}

	/** An explosion at a broken position or with a broken push on the player. */
	public static boolean badExplosion(double x, double y, double z, double pushX, double pushY, double pushZ) {
		if (inWorld(x, y, z) && within(pushX, MAX_KNOCKBACK) && within(pushY, MAX_KNOCKBACK) && within(pushZ, MAX_KNOCKBACK)) {
			return false;
		}
		return dropped("explosion", "at " + x + ", " + y + ", " + z + " push " + pushX + ", " + pushY + ", " + pushZ);
	}

	static boolean inWorld(double x, double y, double z) {
		return within(x, MAX_COORDINATE) && within(y, MAX_COORDINATE) && within(z, MAX_COORDINATE);
	}

	/** False for NaN and infinities too. */
	static boolean within(double value, double limit) {
		return Math.abs(value) <= limit;
	}

	/** Always true; logs at most one line every ten seconds. */
	private static synchronized boolean dropped(String what, String detail) {
		long now = System.nanoTime();
		if (!logged || now - lastLog >= LOG_EVERY_NANOS) {
			logged = true;
			lastLog = now;
			try {
				LogManager.getLogger("Arctic").warn("Dropped a bad {} packet from the server ({})", what, detail);
			} catch (Throwable ignored) {
				// logging must never be the reason a guard fails
			}
		}
		return true;
	}
}
