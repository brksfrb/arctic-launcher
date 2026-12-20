package com.arcticlauncher.legacy.mc17;

/**
 * 1.7.10 names its particles by string ("reddust", "blockcrack_1_0"); 1.8 gave the same list numbers. The
 * number a name has from 1.8 on (the order is the same), so the shared code can go by number.
 */
public final class Particles17 {
	/** 1.8's particle ids 0-38 by name; the last three take "_" and their arguments after it. */
	private static final String[] NAMES = {"explode", "largeexplode", "hugeexplosion", "fireworksSpark", "bubble", "splash", "wake",
			"suspended", "depthsuspend", "crit", "magicCrit", "smoke", "largesmoke", "spell", "instantSpell", "mobSpell", "mobSpellAmbient",
			"witchMagic", "dripWater", "dripLava", "angryVillager", "happyVillager", "townaura", "note", "portal", "enchantmenttable", "flame",
			"lava", "footstep", "cloud", "reddust", "snowballpoof", "snowshovel", "slime", "heart", "barrier", "iconcrack_", "blockcrack_",
			"blockdust_"};

	private Particles17() {}

	/** 1.8's id for a 1.7.10 particle name, or -1. */
	public static int id(String name) {
		if (name == null) {
			return -1;
		}
		for (int i = 0; i < NAMES.length; i++) {
			String n = NAMES[i];
			if (n.endsWith("_") ? name.startsWith(n) : name.equals(n)) {
				return i;
			}
		}
		return -1;
	}
}
