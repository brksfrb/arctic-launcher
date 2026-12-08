package com.arcticlauncher.client.looks;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Where vanilla puts the elytra's left wing: three angles about its shoulder pivot (the right wing is
 * the mirror image) and how far a crouch drops that pivot. Versions from 1.21.2 hand over the angles
 * their own elytra model would use; older ones compute them here from the same rules.
 */
public final class ElytraPose {
	private static final float FOLDED_X = 0.2617994f;
	private static final float FOLDED_Z = -0.2617994f;
	private static final Map<UUID, Eased> EASED = new HashMap<UUID, Eased>();

	public final float x;
	public final float y;
	public final float z;
	/** How far down the shoulder pivot sits, in model pixels (3 while crouching). */
	public final float pivot;

	private ElytraPose(float x, float y, float z, float pivot) {
		this.x = x;
		this.y = y;
		this.z = z;
		this.pivot = pivot;
	}

	/** The angles the game already worked out for this frame. */
	public static ElytraPose of(float rotX, float rotY, float rotZ, boolean crouching) {
		return new ElytraPose(rotX, rotY, rotZ, crouching ? 3f : 0f);
	}

	/**
	 * The rest pose and the glide pose vanilla aims for, with the same easing (a tenth of the way
	 * to the target every tick) kept per player, since vanilla's own model never runs for them.
	 */
	public static ElytraPose ease(UUID id, boolean flying, boolean crouching, double vx, double vy, double vz) {
		float x = FOLDED_X;
		float y = 0f;
		float z = FOLDED_Z;
		if (flying) {
			float dive = 1f;
			if (vy < 0) {
				double length = Math.sqrt(vx * vx + vy * vy + vz * vz);
				dive = 1f - (float) Math.pow(length == 0 ? 0 : -vy / length, 1.5);
			}
			x = dive * 0.34906584f + (1f - dive) * FOLDED_X;
			z = dive * -(float) (Math.PI / 2) + (1f - dive) * FOLDED_Z;
		} else if (crouching) {
			x = 0.6981317f;
			y = 0.08726646f;
			z = -(float) (Math.PI / 4);
		}
		long now = System.nanoTime();
		Eased state;
		synchronized (EASED) {
			if (EASED.size() > 512) {
				EASED.clear();
			}
			state = EASED.get(id);
			if (state == null) {
				state = new Eased(x, y, z, now);
				EASED.put(id, state);
			}
		}
		float ticks = Math.max(0f, Math.min(40f, (now - state.at) / 50e6f));
		float k = 1f - (float) Math.pow(0.9, ticks);
		state.x += (x - state.x) * k;
		state.y += (y - state.y) * k;
		state.z += (z - state.z) * k;
		state.at = now;
		return new ElytraPose(state.x, state.y, state.z, crouching && !flying ? 3f : 0f);
	}

	private static final class Eased {
		float x, y, z;
		long at;

		Eased(float x, float y, float z, long at) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.at = at;
		}
	}
}
