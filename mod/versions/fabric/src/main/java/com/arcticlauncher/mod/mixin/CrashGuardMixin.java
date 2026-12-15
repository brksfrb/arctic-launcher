package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.CrashGuard;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drops server packets that would freeze or break the client (limits in {@link CrashGuard}); checked on arrival. */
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

	@Inject(method = "handleMovePlayer", at = @At("HEAD"), cancellable = true)
	private void arctic$guardPosition(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
		//#if MC >= 1.21.2
		Vec3 pos = packet.change().position();
		Vec3 motion = packet.change().deltaMovement();
		boolean bad = CrashGuard.badPosition(pos.x, pos.y, pos.z) || CrashGuard.badPosition(motion.x, motion.y, motion.z);
		//#else
		boolean bad = CrashGuard.badPosition(packet.getX(), packet.getY(), packet.getZ());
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
