package com.arcticlauncher.legacy.mixin;
//#if MC < 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.ParticleKinds;
import com.arcticlauncher.legacy.mc17.Particles17;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.render.WorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Particle Control, per kind, on 1.7.10: particles are made by name in the world renderer (1.8 numbers them,
 * see ParticleManagerMixin); a hidden kind is never created.
 */
@Mixin(WorldRenderer.class)
abstract class ParticleNamesLegacyMixin {
	@Inject(method = "spawnParticleInternal(Ljava/lang/String;DDDDDD)Lnet/minecraft/client/particle/Particle;", at = @At("HEAD"),
			cancellable = true)
	private void arctic$kind(String name, double x, double y, double z, double vx, double vy, double vz, CallbackInfoReturnable<Particle> cir) {
		if (ParticleKinds.hiddenLegacy(ArcticClient.config(), Particles17.id(name))) {
			cir.setReturnValue(null);
		}
	}
}
//#endif
