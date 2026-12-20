package com.arcticlauncher.legacy.mc17;

import net.minecraft.entity.effect.StatusEffect;

/** Status effects by the names 1.8 gave them ("speed"); 1.7.10 only numbers them. */
public final class Effects17 {
	/** By id - 1, as in 1.8's registry. */
	private static final String[] NAMES = {"speed", "slowness", "haste", "mining_fatigue", "strength", "instant_health",
			"instant_damage", "jump_boost", "nausea", "regeneration", "resistance", "fire_resistance", "water_breathing",
			"invisibility", "blindness", "night_vision", "hunger", "weakness", "poison", "wither", "health_boost",
			"absorption", "saturation"};

	private Effects17() {
	}

	public static StatusEffect byName(String name) {
		for (int i = 0; i < NAMES.length; i++) {
			if (NAMES[i].equals(name)) {
				int id = i + 1;
				return id < StatusEffect.STATUS_EFFECTS.length ? StatusEffect.STATUS_EFFECTS[id] : null;
			}
		}
		return null;
	}
}
