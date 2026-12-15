package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.CrashGuard;
import com.arcticlauncher.mod.Compat;
//#if MC >= 1.21.2
import java.util.Set;
//#endif
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
//#if MC >= 1.21.2
import net.minecraft.world.entity.Relative;
//#endif
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drops server packets that would freeze or break the client (limits in {@link CrashGuard}). */
@Mixin(ClientPacketListener.class)
abstract class CrashGuardMixin {
	@Inject(method = "handleParticleEvent", at = @At("HEAD"), cancellable = true)
	private void arctic$guardParticles(ClientboundLevelParticlesPacket packet, CallbackInfo ci) {
		//#if MC >= 26.3
		int count = packet.count();
		//#else
		int count = packet.getCount();
		//#endif
		if (CrashGuard.badParticles(count)) {
			ci.cancel();
		}
	}

	/**
	 * The handler runs twice: once on the network thread, where the game only hands the packet over to the client
	 * thread, and once there. The check needs the player, so it waits for the second run. A relative value is an
	 * offset from the player, so what is checked is where the player ends up, the way the game works it out.
	 */
	@Inject(method = "handleMovePlayer", at = @At("HEAD"), cancellable = true)
	private void arctic$guardPosition(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
		Minecraft mc = Minecraft.getInstance();
		Player player = mc.player;
		if (player == null || !mc.isSameThread()) {
			return;
		}
		//#if MC >= 1.21.2
		if (player.isPassenger()) {
			return; // the game ignores the position while riding and only confirms the teleport
		}
		Set<Relative> relative = packet.relatives();
		Vec3 pos = packet.change().position();
		Vec3 motion = packet.change().deltaMovement();
		Vec3 moving = player.getDeltaMovement();
		boolean bad = CrashGuard.badTeleport(player.getX(), player.getY(), player.getZ(), pos.x, pos.y, pos.z,
				relative.contains(Relative.X), relative.contains(Relative.Y), relative.contains(Relative.Z))
				|| CrashGuard.badTeleportMotion(moving.x, moving.y, moving.z, motion.x, motion.y, motion.z,
						relative.contains(Relative.DELTA_X), relative.contains(Relative.DELTA_Y), relative.contains(Relative.DELTA_Z));
		//#else
		boolean relativeX = false;
		boolean relativeY = false;
		boolean relativeZ = false;
		// By name: the flag type was renamed over the years, its values were not.
		for (Enum<?> flag : packet.getRelativeArguments()) {
			String name = flag.name();
			relativeX |= name.equals("X");
			relativeY |= name.equals("Y");
			relativeZ |= name.equals("Z");
		}
		boolean bad = CrashGuard.badTeleport(Compat.x(player), Compat.y(player), Compat.z(player),
				packet.getX(), packet.getY(), packet.getZ(), relativeX, relativeY, relativeZ);
		//#endif
		if (bad) {
			ci.cancel();
		}
	}

	@Inject(method = "handleExplosion", at = @At("HEAD"), cancellable = true)
	private void arctic$guardExplosion(ClientboundExplodePacket packet, CallbackInfo ci) {
		//#if MC >= 26.4
		Vec3 at = packet.center();
		Vec3 push = Vec3.ZERO; // the push moved out of this packet
		boolean bad = CrashGuard.badExplosion(at.x, at.y, at.z, push.x, push.y, push.z);
		//#elif MC >= 1.21.2
		Vec3 at = packet.center();
		Vec3 push = packet.playerKnockback().orElse(Vec3.ZERO);
		boolean bad = CrashGuard.badExplosion(at.x, at.y, at.z, push.x, push.y, push.z);
		//#else
		boolean bad = CrashGuard.badExplosion(packet.getX(), packet.getY(), packet.getZ(),
				packet.getKnockbackX(), packet.getKnockbackY(), packet.getKnockbackZ());
		//#endif
		if (bad) {
			ci.cancel();
		}
	}
}
