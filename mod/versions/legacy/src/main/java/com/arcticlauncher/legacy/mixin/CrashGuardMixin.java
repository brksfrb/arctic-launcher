package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.CrashGuard;
import net.minecraft.client.network.ClientPlayNetworkHandler;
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

	@Inject(method = "onPlayerPositionLook", at = @At("HEAD"), cancellable = true)
	private void arctic$guardPosition(PlayerPositionLookS2CPacket packet, CallbackInfo ci) {
		if (CrashGuard.badPosition(packet.getX(), packet.getY(), packet.getZ())) {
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
