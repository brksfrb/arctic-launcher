package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.PotionSwirl;
import com.arcticlauncher.mod.PotionSwirlHook;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.core.particles.ParticleOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
//#if MC >= 1.20.5
import java.util.List;
import net.minecraft.network.syncher.EntityDataAccessor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
//#endif

@Mixin(LivingEntity.class)
public class LivingEntityPotionParticlesMixin {
	//#if MC >= 1.20.5
	/** What the server says the entity's effects look like: one particle per visible effect. */
	@Shadow
	@Final
	private static EntityDataAccessor<List<ParticleOptions>> DATA_EFFECT_PARTICLES;
	/** The game's "every effect is ambient" flag: it sets how often the entity emits a swirl at all. */
	@Shadow
	@Final
	private static EntityDataAccessor<Boolean> DATA_EFFECT_AMBIENCE_ID;
	//#endif

	// Both normal and ambient status effects use this emission site.
	@com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "tickEffects", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/level/Level;addParticle(Lnet/minecraft/core/particles/ParticleOptions;DDDDDD)V"))
	private void arctic$showPotionParticles(Level world, ParticleOptions particle,
			double x, double y, double z, double dx, double dy, double dz,
			com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
		LivingEntity entity = (LivingEntity) (Object) this;
		long mask = PotionSwirlHook.mask(entity);
		if (mask == 0) {
			original.call(world, particle, x, y, z, dx, dy, dz);
			return;
		}
		if (PotionSwirl.clean(mask) == PotionSwirl.ALL) {
			// Hide everything: the toggle as it was before the choice of effects.
			return;
		}
		//#if MC >= 1.20.5
		ParticleOptions pick = PotionSwirlHook.pick(entity, mask, particle, entity.getEntityData().get(DATA_EFFECT_PARTICLES),
				entity.getEntityData().get(DATA_EFFECT_AMBIENCE_ID));
		if (pick != null) {
			original.call(world, pick, x, y, z, dx, dy, dz);
		}
		//#else
		PotionSwirl.Swirl swirl = PotionSwirlHook.swirl(entity, mask, dx, dy, dz);
		if (swirl.hidden) {
			return;
		}
		if (swirl.changed) {
			// The game draws ambient (beacon) swirls a fifth as often as normal ones. Where the other flavour can't be
			// drawn (1.13.2) the game's particle stays, so it also stays at the game's rate.
			if (swirl.thin && PotionSwirlHook.CAN_SWITCH && java.util.concurrent.ThreadLocalRandom.current().nextInt(5) != 0) {
				return;
			}
			original.call(world, PotionSwirlHook.type(swirl.ambient, particle), x, y, z,
					(swirl.rgb >> 16 & 255) / 255.0, (swirl.rgb >> 8 & 255) / 255.0, (swirl.rgb & 255) / 255.0);
			return;
		}
		original.call(world, particle, x, y, z, dx, dy, dz);
		//#endif
	}
}
