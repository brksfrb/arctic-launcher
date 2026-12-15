//#if MC >= 1.21.2
package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.Set;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

/** Teleports as the game's own classes resolve them (1.21.2+), turned movement included. */
class TeleportGuardTest {
	private static final Set<Relative> NONE = EnumSet.noneOf(Relative.class);
	private static final Set<Relative> ALL_RELATIVE = EnumSet.of(Relative.X, Relative.Y, Relative.Z, Relative.Y_ROT, Relative.X_ROT,
			Relative.DELTA_X, Relative.DELTA_Y, Relative.DELTA_Z, Relative.ROTATE_DELTA);
	private static final Set<Relative> TURNED_MOVEMENT = EnumSet.of(Relative.DELTA_X, Relative.DELTA_Y, Relative.DELTA_Z, Relative.ROTATE_DELTA);
	private static final Vec3 SPAWN = new Vec3(8.5, 64, 8.5);

	private static PositionMoveRotation state(Vec3 position, Vec3 movement, float yRot, float xRot) {
		return new PositionMoveRotation(position, movement, yRot, xRot);
	}

	@Test
	void ordinaryTeleportsPass() {
		PositionMoveRotation player = state(SPAWN, new Vec3(0.1, -0.08, 0.2), 30, 10);
		// an absolute teleport that stops the player
		assertFalse(TeleportGuard.bad(player, state(new Vec3(-1200.5, 70, 340.5), Vec3.ZERO, 90, 0), NONE));
		// the server correcting a position: everything relative, nothing changes
		assertFalse(TeleportGuard.bad(player, state(Vec3.ZERO, Vec3.ZERO, 0, 0), ALL_RELATIVE));
		// through a portal or a gateway: a new place and view, the movement kept and turned with the view
		assertFalse(TeleportGuard.bad(player, state(new Vec3(2.9999e7, 80, -2.9999e7), Vec3.ZERO, -150, 0), TURNED_MOVEMENT));
		assertFalse(TeleportGuard.bad(player, state(new Vec3(0, 1.25, 0), Vec3.ZERO, 180, -45), ALL_RELATIVE));
		// an elytra dive (the game's fastest ordinary movement and then some), turned every way
		PositionMoveRotation diving = state(SPAWN, new Vec3(60, -70, 45), 0, 60);
		for (float yaw = -180; yaw <= 180; yaw += 22.5f) {
			for (float pitch = -90; pitch <= 90; pitch += 22.5f) {
				assertFalse(TeleportGuard.bad(diving, state(SPAWN, Vec3.ZERO, yaw, pitch), TURNED_MOVEMENT), yaw + " " + pitch);
			}
		}
	}

	/** A relative position is an offset: both ends in the world means it passes, however long the jump. */
	@Test
	void relativePositionIsResolvedFromThePlayer() {
		PositionMoveRotation west = state(new Vec3(-2.0e7, 64, 0), Vec3.ZERO, 0, 0);
		assertFalse(TeleportGuard.bad(west, state(new Vec3(4.0e7, 0, 0), Vec3.ZERO, 0, 0), ALL_RELATIVE));
		assertTrue(TeleportGuard.bad(west, state(new Vec3(4.0e7, 64, 0), Vec3.ZERO, 0, 0), NONE));
		assertTrue(TeleportGuard.bad(west, state(new Vec3(-2.0e7, 0, 0), Vec3.ZERO, 0, 0), EnumSet.of(Relative.X)));
		assertTrue(TeleportGuard.bad(west, state(new Vec3(Double.NaN, 0, 0), Vec3.ZERO, 0, 0), ALL_RELATIVE));
	}

	/**
	 * The movement is turned by the change of view before the packet's movement is added. Here the player moves
	 * east at 30 million and the view turns half way round: the movement points west, and the packet's 30 million
	 * east brings it to a stop. Adding without turning would give 60 million and drop a packet the game handles.
	 */
	@Test
	void turnedMovementIsAddedAfterTheTurn() {
		PositionMoveRotation player = state(SPAWN, new Vec3(3.0e7, 0, 0), 0, 0);
		assertFalse(TeleportGuard.bad(player, state(SPAWN, new Vec3(3.0e7, 0, 0), 180, 0), TURNED_MOVEMENT));
		// the same with the view given as an offset
		Set<Relative> turnedRelativeView = EnumSet.copyOf(TURNED_MOVEMENT);
		turnedRelativeView.add(Relative.Y_ROT);
		assertFalse(TeleportGuard.bad(state(SPAWN, new Vec3(3.0e7, 0, 0), 90, 0), state(SPAWN, new Vec3(3.0e7, 0, 0), 180, 0), turnedRelativeView));
		// and for a turn up or down: forward movement, view from level to straight down, the push cancels it
		PositionMoveRotation north = state(SPAWN, new Vec3(0, 0, 3.0e7), 0, 0);
		assertFalse(TeleportGuard.bad(north, state(SPAWN, new Vec3(0, 3.0e7, 0), 0, 90), TURNED_MOVEMENT));
		// without the turn the same numbers do add up, and that is still dropped
		assertTrue(TeleportGuard.bad(player, state(SPAWN, new Vec3(3.0e7, 0, 0), 180, 0),
				EnumSet.of(Relative.DELTA_X, Relative.DELTA_Y, Relative.DELTA_Z)));
	}

	/**
	 * The other way round: each axis of this movement is inside the limit, but a 45 degree turn lines it up
	 * with one axis at 35 million. The game would set that, so the guard has to see it.
	 */
	@Test
	void movementTurnedPastTheLimitIsDropped() {
		PositionMoveRotation diagonal = state(SPAWN, new Vec3(2.5e7, 0, 2.5e7), 45, 0);
		assertTrue(TeleportGuard.bad(diagonal, state(SPAWN, Vec3.ZERO, 0, 0), TURNED_MOVEMENT));
		assertTrue(TeleportGuard.bad(diagonal, state(SPAWN, Vec3.ZERO, 90, 0), TURNED_MOVEMENT));
		// not turned, it stays as it is
		assertFalse(TeleportGuard.bad(diagonal, state(SPAWN, Vec3.ZERO, 45, 0), TURNED_MOVEMENT));
		assertFalse(TeleportGuard.bad(diagonal, state(SPAWN, Vec3.ZERO, 0, 0), EnumSet.of(Relative.DELTA_X, Relative.DELTA_Y, Relative.DELTA_Z)));
	}

	@Test
	void brokenMovementIsDropped() {
		PositionMoveRotation player = state(SPAWN, new Vec3(0.1, -0.08, 0.2), 30, 10);
		assertTrue(TeleportGuard.bad(player, state(SPAWN, new Vec3(Double.NaN, 0, 0), 0, 0), NONE));
		assertTrue(TeleportGuard.bad(player, state(SPAWN, new Vec3(0, Double.NEGATIVE_INFINITY, 0), 0, 0), ALL_RELATIVE));
		assertTrue(TeleportGuard.bad(player, state(SPAWN, new Vec3(0, 0, 1.0e300), 0, 0), TURNED_MOVEMENT));
	}
}
//#endif
