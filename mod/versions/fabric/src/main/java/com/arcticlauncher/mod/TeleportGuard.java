//#if MC >= 1.21.2
package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.CrashGuard;
import java.util.Set;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;

/**
 * The teleport check of {@link CrashGuard} for 1.21.2 and later. A teleport there carries a position, a
 * movement and a view, each part absolute or relative, and with ROTATE_DELTA the player's movement is turned
 * by the change of view before the packet's movement is added. The game resolves all of that in one method;
 * this class calls that same method and checks what comes out, so the guard sees exactly what the game would set.
 */
public final class TeleportGuard {
	private TeleportGuard() {
	}

	/** {@code current} is the player now ({@code PositionMoveRotation.of(player)}); the rest is the packet. */
	public static boolean bad(PositionMoveRotation current, PositionMoveRotation change, Set<Relative> relatives) {
		PositionMoveRotation to = PositionMoveRotation.calculateAbsolute(current, change, relatives);
		Vec3 at = to.position();
		Vec3 moving = to.deltaMovement();
		return CrashGuard.badTeleportResult(at.x, at.y, at.z, moving.x, moving.y, moving.z);
	}
}
//#endif
