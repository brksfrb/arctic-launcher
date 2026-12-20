package com.arcticlauncher.legacy.mc17;

import net.minecraft.enchantment.Enchantment;
import net.minecraft.util.Identifier;

/** Enchantments by the names 1.8 gave them ("minecraft:sharpness"); 1.7.10 has none. */
public final class Enchants17 {
	private Enchants17() {
	}

	public static Identifier id(Enchantment e) {
		String name = e == Enchantment.PROTECTION ? "protection"
				: e == Enchantment.FIRE_PROTECTION ? "fire_protection"
				: e == Enchantment.FEATHER_FALLING ? "feather_falling"
				: e == Enchantment.BLAST_PROTECTION ? "blast_protection"
				: e == Enchantment.PROJECTILE_PROTECTION ? "projectile_protection"
				: e == Enchantment.RESPIRATION_ ? "respiration"
				: e == Enchantment.AQUA_AFFINITY ? "aqua_affinity"
				: e == Enchantment.THORNS ? "thorns"
				: e == Enchantment.SHARPNESS ? "sharpness"
				: e == Enchantment.SMITE ? "smite"
				: e == Enchantment.BANE_OF_ARTHROPODS ? "bane_of_arthropods"
				: e == Enchantment.KNOCK_BACK ? "knockback"
				: e == Enchantment.FIRE_ASPECT ? "fire_aspect"
				: e == Enchantment.LOOTING ? "looting"
				: e == Enchantment.EFFICIENCY ? "efficiency"
				: e == Enchantment.SILK_TOUCH ? "silk_touch"
				: e == Enchantment.UNBREAKING ? "unbreaking"
				: e == Enchantment.FORTUNE ? "fortune"
				: e == Enchantment.POWER ? "power"
				: e == Enchantment.PUNCH ? "punch"
				: e == Enchantment.FLAME ? "flame"
				: e == Enchantment.INFINITY ? "infinity"
				: e == Enchantment.LUCK_OF_THE_SEA ? "luck_of_the_sea"
				: e == Enchantment.LURE ? "lure" : null;
		return name == null ? null : new Identifier("minecraft", name);
	}
}
