package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.CrashGuard;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.network.packet.s2c.play.ExplosionS2CPacket;
import net.minecraft.network.packet.s2c.play.ParticleS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drops server packets that would freeze or break the client (limits in {@link CrashGuard}). */
@Mixin(ClientPlayNetworkHandler.class)
abstract class CrashGuardMixin {
	@Inject(method = "onParticle", at = @At("HEAD"), cancellable = true)
	private void arctic$guardParticles(ParticleS2CPacket packet, CallbackInfo ci) {
		if (CrashGuard.badParticles(packet.getCount())) {
			ci.cancel();
		}
	}

	/**
	 * The handler runs twice: once on the network thread, where the game only hands the packet over to the client
	 * thread, and once there. The check needs the player, so it waits for the second run. A relative value is an
	 * offset from the player, so what is checked is where the player ends up, the way the game works it out.
	 */
	@Inject(method = "onPlayerPositionLook", at = @At("HEAD"), cancellable = true)
	private void arctic$guardPosition(PlayerPositionLookS2CPacket packet, CallbackInfo ci) {
		MinecraftClient client = MinecraftClient.getInstance();
		PlayerEntity player = client.player;
		if (player == null || !client.isOnThread()) {
			return;
		}
		Set<PlayerPositionLookS2CPacket.Flag> relative = packet.getFlags();
		if (CrashGuard.badTeleport(player.x, player.y, player.z, packet.getX(), packet.getY(), packet.getZ(),
				relative.contains(PlayerPositionLookS2CPacket.Flag.X), relative.contains(PlayerPositionLookS2CPacket.Flag.Y),
				relative.contains(PlayerPositionLookS2CPacket.Flag.Z))) {
			ci.cancel();
		}
	}

	@Inject(method = "onExplosion", at = @At("HEAD"), cancellable = true)
	private void arctic$guardExplosion(ExplosionS2CPacket packet, CallbackInfo ci) {
		if (CrashGuard.badExplosion(packet.getX(), packet.getY(), packet.getZ(),
				packet.getPlayerVelocityX(), packet.getPlayerVelocityY(), packet.getPlayerVelocityZ())) {
			ci.cancel();
		}
	}
}
