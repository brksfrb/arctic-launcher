package com.arcticlauncher.client.feature;

import java.util.HashMap;
import java.util.Map;

/**
 * Hide Potion Particles, per effect: which status effects' swirls to hide, and the colour maths that
 * keeps the swirl of the effects that stay.
 *
 * <p>A mask has one bit per entry of {@link #IDS} (the effect's registry path, the same on every version)
 * plus {@link #OTHER} for effects from mods and anything else not listed. A set bit hides that effect's
 * swirl. {@link #ALL} is what a config without the field gets, so the old toggles keep hiding everything.
 *
 * <p>Before 1.20.5 the game draws one blended swirl for all the effects an entity has (one colour and one
 * "all ambient" flag); {@link #recompute} rebuilds that blend from the effects that are not hidden.
 * From 1.20.5 each effect has a particle of its own and the adapters only decide, per particle, which bits
 * it belongs to ({@link #hidesAll}).
 */
public final class PotionSwirl {
	/** Effect registry paths, in the game's order. Instant effects (health, damage, saturation) have no swirl. */
	public static final String[] IDS = {"speed", "slowness", "haste", "mining_fatigue", "strength", "jump_boost", "nausea", "regeneration",
			"resistance", "fire_resistance", "water_breathing", "invisibility", "blindness", "night_vision", "hunger", "weakness", "poison",
			"wither", "health_boost", "absorption", "glowing", "levitation", "luck", "unluck", "slow_falling", "conduit_power", "dolphins_grace",
			"bad_omen", "hero_of_the_village", "darkness", "trial_omen", "raid_omen", "wind_charged", "weaving", "oozing", "infested"};
	/**
	 * The effect names of 1.8.9-1.13.2 ({@code effect.<name>}), by {@link #IDS} index; null where that effect
	 * only exists from 1.14 on (those only have {@code effect.minecraft.<id>}).
	 */
	private static final String[] LEGACY_KEYS = {"moveSpeed", "moveSlowdown", "digSpeed", "digSlowDown", "damageBoost", "jump", "confusion",
			"regeneration", "resistance", "fireResistance", "waterBreathing", "invisibility", "blindness", "nightVision", "hunger", "weakness",
			"poison", "wither", "healthBoost", "absorption", "glowing", "levitation", "luck", "unluck", "slowFalling", "conduitPower",
			"dolphinsGrace", null, null, null, null, null, null, null, null, null};
	/** The numeric ids of 1.8.9-1.13.2, by id (0 and the instant effects have no entry). */
	private static final String[] BY_LEGACY_ID = {null, "speed", "slowness", "haste", "mining_fatigue", "strength", null, null, "jump_boost",
			"nausea", "regeneration", "resistance", "fire_resistance", "water_breathing", "invisibility", "blindness", "night_vision", "hunger",
			"weakness", "poison", "wither", "health_boost", "absorption", null, "glowing", "levitation", "luck", "unluck", "slow_falling",
			"conduit_power", "dolphins_grace"};
	/** Bit for effects that are not in {@link #IDS}. */
	public static final int OTHER = IDS.length;
	/** Every bit: hide every effect's swirl (what the toggles did before they could pick). */
	public static final long ALL = (1L << (IDS.length + 1)) - 1;

	private PotionSwirl() {}

	/** The mask without bits that mean nothing (a hand-edited config). */
	public static long clean(long mask) {
		return mask & ALL;
	}

	public static boolean hides(long mask, int bit) {
		return bit >= 0 && bit <= OTHER && (mask >>> bit & 1L) != 0;
	}

	/** The mask with {@code bit} set (hidden) or cleared. */
	public static long with(long mask, int bit, boolean hidden) {
		return clean(hidden ? mask | 1L << bit : mask & ~(1L << bit));
	}

	/** Bit of an effect by registry path ("speed"); {@link #OTHER} for any other. */
	public static int bitOf(String path) {
		for (int i = 0; i < IDS.length; i++) {
			if (IDS[i].equals(path)) {
				return i;
			}
		}
		return OTHER;
	}

	/** Bit of an effect by the numeric id of 1.8.9-1.13.2; {@link #OTHER} for any other. */
	public static int bitOfLegacyId(int id) {
		return id > 0 && id < BY_LEGACY_ID.length && BY_LEGACY_ID[id] != null ? bitOf(BY_LEGACY_ID[id]) : OTHER;
	}

	/** Game translation key of an effect's name on 1.14 and later. */
	public static String key(int bit) {
		return "effect.minecraft." + IDS[bit];
	}

	/** Game translation key of an effect's name on 1.13.2 and earlier; null when it has none there. */
	public static String legacyKey(int bit) {
		return LEGACY_KEYS[bit] == null ? null : "effect." + LEGACY_KEYS[bit];
	}

	/** "mining_fatigue" as "Mining Fatigue": only used when the game can't name the effect. */
	public static String plainName(int bit) {
		StringBuilder out = new StringBuilder();
		for (String word : IDS[bit].split("_")) {
			out.append(out.length() == 0 ? "" : " ").append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
		}
		return out.toString();
	}

	/** The same mask for the effects of a particle that could belong to several effects: hidden only if all are. */
	public static boolean hidesAll(long mask, int[] bits) {
		if (bits == null || bits.length == 0) {
			return hides(mask, OTHER);
		}
		for (int bit : bits) {
			if (!hides(mask, bit)) {
				return false;
			}
		}
		return true;
	}

	/** What to draw instead of the game's swirl. */
	public static final class Swirl {
		/** Draw nothing. */
		public final boolean hidden;
		/** Replacement colour (0xRRGGBB) when {@link #changed}. */
		public final int rgb;
		/** Replacement "beacon / ambient" flag when {@link #changed}. */
		public final boolean ambient;
		/** The blend is not the game's own (use {@link #rgb} and {@link #ambient}). */
		public final boolean changed;
		/** The flag went from normal to ambient: the game draws ambient swirls one in five times as often. */
		public final boolean thin;

		Swirl(boolean hidden, boolean changed, int rgb, boolean ambient, boolean thin) {
			this.hidden = hidden;
			this.changed = changed;
			this.rgb = rgb;
			this.ambient = ambient;
			this.thin = thin;
		}

		static final Swirl KEEP = new Swirl(false, false, 0, false, false);
		static final Swirl HIDE = new Swirl(true, false, 0, false, false);
	}

	/**
	 * The swirl of one entity whose effects are blended into one colour (before 1.20.5).
	 *
	 * @param mask       what to hide
	 * @param vanillaRgb the colour the game is about to draw (0xRRGGBB)
	 * @param vanillaAmbient the game's ambient flag
	 * @param bits       the effects the client knows the entity has, as {@link #bitOf}; only those with particles
	 * @param rgb        their colours; {@code amp} their amplifiers; {@code ambient} their ambient flags
	 */
	public static Swirl recompute(long mask, int vanillaRgb, boolean vanillaAmbient, int[] bits, int[] rgb, int[] amp, boolean[] ambient) {
		int n = bits == null ? 0 : bits.length;
		if (clean(mask) == ALL) {
			return Swirl.HIDE;
		}
		if (clean(mask) == 0 || n == 0 || !near(mix(rgb, amp, null), vanillaRgb)) {
			// Nothing to hide, or the client doesn't know all of the entity's effects (they only reach it when it comes into
			// view): the game's colour can't be taken apart, so it stays.
			return Swirl.KEEP;
		}
		boolean[] keep = new boolean[n];
		int kept = 0;
		boolean allAmbient = true;
		for (int i = 0; i < n; i++) {
			keep[i] = !hides(mask, bits[i]);
			if (keep[i]) {
				kept++;
				allAmbient &= ambient[i];
			}
		}
		if (kept == 0) {
			return Swirl.HIDE;
		}
		if (kept == n) {
			return Swirl.KEEP;
		}
		return new Swirl(false, true, mix(rgb, amp, keep), allAmbient, isThin(vanillaAmbient, allAmbient));
	}

	/**
	 * Whether the swirl that is left must be drawn one time in five: the game chose its emission rate from the
	 * entity's whole set of effects ({@code vanillaAmbient}: all of them ambient), but what stays is all ambient
	 * (beacon swirls are drawn a fifth as often) and that was not true of the whole.
	 */
	public static boolean isThin(boolean vanillaAmbient, boolean keptAllAmbient) {
		return keptAllAmbient && !vanillaAmbient;
	}

	/** Key of a particle in {@link Owners}: its type and, for coloured ones, its colour (0-255 a channel). */
	public static String particleKey(String type, int r, int g, int b) {
		return type + ":" + r + "," + g + "," + b;
	}

	/**
	 * Which effects can make a given particle (1.20.5 and later: every effect's particle is told apart only by
	 * its type and colour, so two effects can share one). Filled by the adapter from the game's effect registry.
	 */
	public static final class Owners {
		private final Map<String, int[]> bits = new HashMap<String, int[]>();

		/** Records that the effect {@code bit} makes the particle {@code key}. */
		public void add(String key, int bit) {
			int[] old = bits.get(key);
			if (old == null) {
				bits.put(key, new int[] {bit});
				return;
			}
			for (int b : old) {
				if (b == bit) {
					return;
				}
			}
			int[] grown = java.util.Arrays.copyOf(old, old.length + 1);
			grown[old.length] = bit;
			bits.put(key, grown);
		}

		/** The effects (as bits) that make {@code key}; null when no effect is known to. */
		public int[] get(String key) {
			return bits.get(key);
		}
	}

	/** The game's colour mix: each effect weighs amplifier + 1. 0 when nothing is left. */
	public static int mix(int[] rgb, int[] amp, boolean[] use) {
		float r = 0;
		float g = 0;
		float b = 0;
		int weight = 0;
		for (int i = 0; i < rgb.length; i++) {
			if (use != null && !use[i]) {
				continue;
			}
			int w = amp[i] + 1;
			r += w * (rgb[i] >> 16 & 255) / 255.0F;
			g += w * (rgb[i] >> 8 & 255) / 255.0F;
			b += w * (rgb[i] & 255) / 255.0F;
			weight += w;
		}
		if (weight == 0) {
			return 0;
		}
		return (int) (r / weight * 255.0F) << 16 | (int) (g / weight * 255.0F) << 8 | (int) (b / weight * 255.0F);
	}

	/** Same colour, give or take one step a channel (the older versions add the weights up in a different order). */
	static boolean near(int a, int b) {
		return Math.abs((a >> 16 & 255) - (b >> 16 & 255)) <= 1 && Math.abs((a >> 8 & 255) - (b >> 8 & 255)) <= 1
				&& Math.abs((a & 255) - (b & 255)) <= 1;
	}
}
