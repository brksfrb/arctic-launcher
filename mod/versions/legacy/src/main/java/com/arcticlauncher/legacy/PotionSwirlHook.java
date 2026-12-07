package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.PotionSwirl;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.particle.ParticleType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.player.PlayerEntity;

/**
 * The version-specific half of hiding potion swirls per effect (the maths is {@link PotionSwirl}): the game
 * draws one blended swirl per entity, which this rebuilds from the effects that stay.
 */
public final class PotionSwirlHook {
	private PotionSwirlHook() {}

	/** The effects to hide on this entity, as a {@link PotionSwirl} mask; 0 when its swirl is left alone. */
	public static long mask(LivingEntity entity) {
		ClientConfig config = ArcticClient.config();
		if (config == null || !(entity instanceof PlayerEntity)) {
			return 0;
		}
		boolean own = entity == MinecraftClient.getInstance().player;
		if (!(own ? config.hideOwnPotionParticles : config.hideOtherPlayersPotionParticles)) {
			return 0;
		}
		return PotionSwirl.clean(own ? config.hideOwnPotionEffects : config.hideOtherPlayersPotionEffects);
	}

	/** What to draw in place of the game's blended swirl (its colour comes in as the particle's three velocity arguments). */
	public static PotionSwirl.Swirl swirl(LivingEntity entity, long mask, ParticleType particle, double r, double g, double b) {
		Collection<StatusEffectInstance> effects = entity.getStatusEffectInstances();
		List<StatusEffectInstance> shown = new ArrayList<StatusEffectInstance>();
		for (StatusEffectInstance effect : effects) {
			if (effect.shouldShowParticles()) {
				shown.add(effect);
			}
		}
		int n = shown.size();
		int[] bits = new int[n];
		int[] rgb = new int[n];
		int[] amp = new int[n];
		boolean[] ambient = new boolean[n];
		for (int i = 0; i < n; i++) {
			StatusEffectInstance effect = shown.get(i);
			//#if MC >= 1.9
			bits[i] = PotionSwirl.bitOfLegacyId(net.minecraft.entity.effect.StatusEffect.getIndex(effect.getStatusEffect()));
			rgb[i] = effect.getStatusEffect().getColor();
			//#else
			bits[i] = PotionSwirl.bitOfLegacyId(effect.getEffectId());
			rgb[i] = net.minecraft.entity.effect.StatusEffect.STATUS_EFFECTS[effect.getEffectId()].getColor();
			//#endif
			amp[i] = effect.getAmplifier();
			ambient[i] = effect.isAmbient();
		}
		int vanilla = (int) Math.round(r * 255) << 16 | (int) Math.round(g * 255) << 8 | (int) Math.round(b * 255);
		return PotionSwirl.recompute(mask, vanilla, particle == ParticleType.AMBIENT_MOB_SPELL, bits, rgb, amp, ambient);
	}

	public static ParticleType type(boolean ambient) {
		return ambient ? ParticleType.AMBIENT_MOB_SPELL : ParticleType.MOB_SPELL;
	}
}
