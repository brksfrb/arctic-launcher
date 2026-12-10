package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.PotionSwirl;
import com.arcticlauncher.legacy.PotionSwirlHook;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.entity.LivingEntity;
import net.minecraft.world.World;
import net.minecraft.client.particle.ParticleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LivingEntity.class)
public class LivingEntityPotionParticlesMixin {
	// Both normal and ambient status effects use this emission site.
	@WrapOperation(method = "tickStatusEffects", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/World;addParticle(Lnet/minecraft/client/particle/ParticleType;DDDDDD[I)V"))
	private void arctic$showPotionParticles(World world, ParticleType particle,
			double x, double y, double z, double dx, double dy, double dz, int[] params, Operation<Void> original) {
		LivingEntity entity = (LivingEntity) (Object) this;
		long mask = PotionSwirlHook.mask(entity);
		if (mask == 0) {
			original.call(world, particle, x, y, z, dx, dy, dz, params);
			return;
		}
		if (PotionSwirl.clean(mask) == PotionSwirl.ALL) {
			// Hide everything: the toggle as it was before the choice of effects.
			return;
		}
		PotionSwirl.Swirl swirl = PotionSwirlHook.swirl(entity, mask, particle, dx, dy, dz);
		if (swirl.hidden) {
			return;
		}
		if (swirl.changed) {
			// The game draws ambient (beacon) swirls a fifth as often as normal ones.
			if (swirl.thin && java.util.concurrent.ThreadLocalRandom.current().nextInt(5) != 0) {
				return;
			}
			original.call(world, PotionSwirlHook.type(swirl.ambient), x, y, z,
					(swirl.rgb >> 16 & 255) / 255.0, (swirl.rgb >> 8 & 255) / 255.0, (swirl.rgb & 255) / 255.0, params);
			return;
		}
		original.call(world, particle, x, y, z, dx, dy, dz, params);
	}
}
