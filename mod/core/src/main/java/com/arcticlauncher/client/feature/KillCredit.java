package com.arcticlauncher.client.feature;

/**
 * Decides whether the death of the creature you last hit is your kill. Clients are never told who
 * the killer was, so this follows what the client can see: you must have dealt the last hit, and
 * the target must die soon after it with no outside damage in between.
 *
 * <p>Damage shows up as a health drop or a new red hurt flash on the target. The first damage that
 * arrives shortly after your swing is your hit coming back from the server. Damage while the target
 * burns is the fire ticking (your Fire Aspect, or lava it walked into) and does not take the kill
 * from you, the same as the server's own "last hurt by player" credit. Any other damage before the
 * death means someone else hit it after you, so the kill is theirs unless you hit it again.
 *
 * <p>Pure bookkeeping on numbers the platform reads each tick, so it is identical on every version.
 */
final class KillCredit {
	/** A death this long after your last hit no longer counts (the server's own 100-tick memory). */
	static final long WINDOW_MS = 5000;
	/** Your own hit's damage has to come back from the server; allow for a slow connection. */
	static final long OWN_HIT_GRACE_MS = 1000;
	/** One hit can show its hurt flash and its health drop a tick or two apart. */
	static final long SAME_DAMAGE_MS = 150;

	private long hitAt;
	private boolean armed;
	private boolean ownDamagePending;
	private boolean stolen;
	private float lastHealth = Float.NaN;
	private int lastHurtTime = -1;
	private long lastDamageAt = Long.MIN_VALUE / 2;

	/** You swung at the target. Also the start of tracking whenever the target changes. */
	void hit(long now) {
		hitAt = now;
		armed = true;
		ownDamagePending = true;
		stolen = false;
		// The attacked creature may be a new one; read a fresh baseline on the next tick.
		lastHealth = Float.NaN;
		lastHurtTime = -1;
		lastDamageAt = Long.MIN_VALUE / 2;
	}

	/**
	 * One game tick: {@code vitals} is {health, hurtTime, burning} or null when unknown, {@code dead}
	 * whether the target has died. Returns true exactly once, on the tick a death is yours.
	 */
	boolean tick(long now, float[] vitals, boolean dead) {
		if (!armed) {
			return false;
		}
		if (vitals != null && vitals.length >= 3) {
			observe(now, vitals[0], (int) vitals[1], vitals[2] > 0);
		}
		if (dead) {
			armed = false;
			return !stolen && now - hitAt <= WINDOW_MS;
		}
		if (now - hitAt > WINDOW_MS) {
			armed = false;
		}
		return false;
	}

	private void observe(long now, float health, int hurtTime, boolean burning) {
		boolean damaged = (!Float.isNaN(lastHealth) && health < lastHealth - 0.001f)
				|| (lastHurtTime >= 0 && hurtTime > lastHurtTime);
		lastHealth = health;
		lastHurtTime = hurtTime;
		if (!damaged || now - lastDamageAt <= SAME_DAMAGE_MS) {
			return;
		}
		lastDamageAt = now;
		if (ownDamagePending && now - hitAt <= OWN_HIT_GRACE_MS) {
			ownDamagePending = false;
			return;
		}
		if (!burning) {
			stolen = true;
		}
	}
}
