package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.PotionSwirl;
import net.minecraft.client.Minecraft;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
//#if MC >= 1.20.5
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.particles.ColorParticleOption;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
//#else
import java.util.Collection;
import net.minecraft.world.effect.MobEffectInstance;
//#if MC >= 1.14
import net.minecraft.core.particles.ParticleTypes;
//#endif
//#endif

/**
 * The version-specific half of hiding potion swirls per effect (the maths is {@link PotionSwirl}).
 * Before 1.20.5 the game draws one blended swirl per entity, rebuilt here from the effects that stay;
 * from 1.20.5 every particle belongs to one effect and the ones that are hidden are swapped for a visible one.
 */
public final class PotionSwirlHook {
	private PotionSwirlHook() {}

	/** The effects to hide on this entity, as a {@link PotionSwirl} mask; 0 when its swirl is left alone. */
	public static long mask(LivingEntity entity) {
		ClientConfig config = ArcticClient.config();
		if (config == null || !(entity instanceof Player)) {
			return 0;
		}
		boolean own = entity == Minecraft.getInstance().player;
		if (!(own ? config.hideOwnPotionParticles : config.hideOtherPlayersPotionParticles)) {
			return 0;
		}
		return PotionSwirl.clean(own ? config.hideOwnPotionEffects : config.hideOtherPlayersPotionEffects);
	}

	//#if MC >= 1.20.5
	private static final int[] NONE = new int[0];
	/** The effects of each particle the game has handed out (their identity); only used on the client thread. */
	private static final Map<ParticleOptions, int[]> BITS = new WeakHashMap<ParticleOptions, int[]>();
	/** Effects by particle key; built on first use. */
	private static PotionSwirl.Owners owners;

	private static String key(ParticleOptions particle) {
		String type = String.valueOf(particle.getType());
		if (particle instanceof ColorParticleOption) {
			ColorParticleOption color = (ColorParticleOption) particle;
			return PotionSwirl.particleKey(type, Math.round(color.getRed() * 255), Math.round(color.getGreen() * 255), Math.round(color.getBlue() * 255));
		}
		return type;
	}

	/** Built once, on the first lookup of a particle nobody has asked about yet. */
	private static synchronized PotionSwirl.Owners owners() {
		if (owners == null) {
			PotionSwirl.Owners found = new PotionSwirl.Owners();
			for (MobEffect effect : BuiltInRegistries.MOB_EFFECT) {
				int bit = "minecraft".equals(BuiltInRegistries.MOB_EFFECT.getKey(effect).getNamespace())
						? PotionSwirl.bitOf(BuiltInRegistries.MOB_EFFECT.getKey(effect).getPath()) : PotionSwirl.OTHER;
				for (int ambient = 0; ambient < 2; ambient++) {
					found.add(key(new MobEffectInstance(BuiltInRegistries.MOB_EFFECT.wrapAsHolder(effect), 1, 0, ambient == 1, true).getParticleOptions()), bit);
				}
			}
			owners = found;
		}
		return owners;
	}

	/** The effects a particle can belong to; the key is worked out once per particle object, not per swirl. */
	private static int[] bitsOf(ParticleOptions particle) {
		int[] bits = BITS.get(particle);
		if (bits == null) {
			bits = owners().get(key(particle));
			BITS.put(particle, bits == null ? NONE : bits);
			return bits == null ? NONE : bits;
		}
		return bits;
	}

	private static boolean hidden(long mask, ParticleOptions particle) {
		return PotionSwirl.hidesAll(mask, bitsOf(particle));
	}

	private static boolean ambient(ParticleOptions particle) {
		// An ambient effect's swirl is the same particle, faint (the game gives it an alpha of 38 out of 255).
		return particle instanceof ColorParticleOption && ((ColorParticleOption) particle).getAlpha() < 0.5F;
	}

	/**
	 * The particle to draw for the one the game picked: it, or another of the entity's visible ones; null for
	 * none. {@code vanillaAmbient} is the game's "all effects ambient" flag, which sets how often it emits.
	 */
	public static ParticleOptions pick(LivingEntity entity, long mask, ParticleOptions picked, List<ParticleOptions> all, boolean vanillaAmbient) {
		int kept = 0;
		boolean allAmbient = true;
		for (int i = 0; i < all.size(); i++) {
			ParticleOptions option = all.get(i);
			if (!hidden(mask, option)) {
				kept++;
				allAmbient &= ambient(option);
			}
		}
		if (all.isEmpty()) {
			return hidden(mask, picked) ? null : picked;
		}
		if (kept == 0 || PotionSwirl.isThin(vanillaAmbient, allAmbient) && entity.getRandom().nextInt(5) != 0) {
			return null;
		}
		if (!hidden(mask, picked)) {
			return picked;
		}
		int skip = entity.getRandom().nextInt(kept);
		for (int i = 0; i < all.size(); i++) {
			ParticleOptions option = all.get(i);
			if (!hidden(mask, option) && skip-- == 0) {
				return option;
			}
		}
		return null;
	}
	//#else
	/** Bit of an effect: its registry path before 1.19.3 / 1.14, the numeric id on 1.13.2. */
	private static int bit(MobEffectInstance instance) {
		//#if MC >= 1.19.3
		net.minecraft.world.effect.MobEffect effect = instance.getEffect();
		net.minecraft.resources.ResourceLocation id = net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.getKey(effect);
		return id != null && "minecraft".equals(id.getNamespace()) ? PotionSwirl.bitOf(id.getPath()) : PotionSwirl.OTHER;
		//#elif MC >= 1.14
		net.minecraft.world.effect.MobEffect effect = instance.getEffect();
		net.minecraft.resources.ResourceLocation id = net.minecraft.core.Registry.MOB_EFFECT.getKey(effect);
		return id != null && "minecraft".equals(id.getNamespace()) ? PotionSwirl.bitOf(id.getPath()) : PotionSwirl.OTHER;
		//#else
		return PotionSwirl.bitOfLegacyId(net.minecraft.world.effect.MobEffect.getId(instance.getEffect()));
		//#endif
	}

	/** What to draw in place of the game's blended swirl (its colour comes in as the particle's three velocity arguments). */
	public static PotionSwirl.Swirl swirl(LivingEntity entity, long mask, double r, double g, double b) {
		Collection<MobEffectInstance> effects = entity.getActiveEffects();
		int n = 0;
		boolean allAmbient = !effects.isEmpty();
		for (MobEffectInstance effect : effects) {
			allAmbient &= effect.isAmbient();
			if (effect.isVisible()) {
				n++;
			}
		}
		int[] bits = new int[n];
		int[] rgb = new int[n];
		int[] amp = new int[n];
		boolean[] ambient = new boolean[n];
		int i = 0;
		for (MobEffectInstance effect : effects) {
			if (effect.isVisible()) {
				bits[i] = bit(effect);
				rgb[i] = effect.getEffect().getColor();
				amp[i] = effect.getAmplifier();
				ambient[i] = effect.isAmbient();
				i++;
			}
		}
		int vanilla = (int) Math.round(r * 255) << 16 | (int) Math.round(g * 255) << 8 | (int) Math.round(b * 255);
		return PotionSwirl.recompute(mask, vanilla, allAmbient, bits, rgb, amp, ambient);
	}

	/** Whether {@link #type} can draw the other ambient flavour (1.13.2 cannot: only the game's own particle exists there). */
	//#if MC >= 1.14
	public static final boolean CAN_SWITCH = true;
	//#else
	public static final boolean CAN_SWITCH = false;
	//#endif

	/** The swirl particle with the ambient flag {@code ambient}; 1.13.2 has no name for the two in its mappings and keeps the game's own. */
	public static ParticleOptions type(boolean ambient, ParticleOptions vanilla) {
		//#if MC >= 1.14
		return ambient ? ParticleTypes.AMBIENT_ENTITY_EFFECT : ParticleTypes.ENTITY_EFFECT;
		//#else
		return vanilla;
		//#endif
	}
	//#endif
}
