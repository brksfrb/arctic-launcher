package com.arcticlauncher.client.feature;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.notice.Notices;

import com.arcticlauncher.client.Lang;
/** A pop-up when worn armor or the held tool is about to break (once per item until repaired). */
public final class DurabilityWatch {
	/** The threshold a config without one (or with a nonsense one) gets, in percent. */
	public static final int DEFAULT_PERCENT = 10;
	public static final int MIN_PERCENT = 1;
	public static final int MAX_PERCENT = 50;
	/** Material tiers, weakest first; a tool or armor piece of any other material (leather, copper, turtle...) is {@link #OTHER}. */
	public static final String[] TIERS = {"wood", "stone", "gold", "iron", "diamond", "netherite"};
	public static final String OTHER = "other";
	/** Item types the picker offers, in order; {@link #typeOf} says which one an item is. */
	public static final String[] TYPES = {"pickaxe", "axe", "shovel", "hoe", "sword", "bow", "crossbow", "trident", "mace",
			"fishing_rod", "shears", "flint_and_steel", "shield", "elytra", "helmet", "chestplate", "leggings", "boots"};
	/** The registry path of the tool the picker checks for to know a type or tier exists on this version. */
	private static final String[] TIER_PREFIX = {"wooden_", "stone_", "golden_", "iron_", "diamond_", "netherite_"};
	/** {@link #applies} modes: filter by type and material, or only the chosen items. */
	public static final int MODE_TYPES = 0;
	public static final int MODE_ITEMS = 1;
	/** The row's slot name for the item in the main hand. */
	public static final String MAIN_HAND = "mainhand";
	/** Checked this often (ticks). */
	private static final int EVERY = 20;

	private final Set<String> warned = new HashSet<String>();
	private int ticks;

	/** Whether {@code left} of {@code max} is at or below {@code percent} (whole numbers, no rounding). */
	public static boolean low(int left, int max, int percent) {
		return max > 0 && (long) left * 100 <= (long) max * clampPercent(percent);
	}

	public static int clampPercent(int percent) {
		return Math.max(MIN_PERCENT, Math.min(MAX_PERCENT, percent));
	}

	/** The type of the vanilla item with this registry path ("diamond_pickaxe" is "pickaxe"), or null for an item that is none of {@link #TYPES}. */
	public static String typeOf(String path) {
		if (path == null) {
			return null;
		}
		for (String type : TYPES) {
			if (path.equals(type) || path.endsWith("_" + type)) {
				return type;
			}
		}
		return null;
	}

	/** The material tier of the vanilla item with this registry path ("diamond_pickaxe" is "diamond"), or {@link #OTHER}. */
	public static String tierOf(String path) {
		if (path != null) {
			for (int i = 0; i < TIERS.length; i++) {
				if (path.startsWith(TIER_PREFIX[i])) {
					return TIERS[i];
				}
			}
		}
		return OTHER;
	}

	/** The item that stands for a type, to tell whether the type exists on this version. */
	public static String sampleOfType(String type) {
		return type.equals("pickaxe") || type.equals("axe") || type.equals("shovel") || type.equals("hoe") || type.equals("sword")
				|| type.equals("helmet") || type.equals("chestplate") || type.equals("leggings") || type.equals("boots")
				? "iron_" + type : type;
	}

	/** The item that stands for a tier to tell whether it exists on this version. */
	public static String sampleOfTier(String tier) {
		for (int i = 0; i < TIERS.length; i++) {
			if (TIERS[i].equals(tier)) {
				return TIER_PREFIX[i] + "pickaxe";
			}
		}
		return null;
	}

	/** Add {@code id} to the list, or take it off when it is there. */
	public static void flip(List<String> list, String id) {
		if (!list.remove(id)) {
			list.add(id);
		}
	}

	/** Whether the item with this registry path is watched under {@code c}: by type and material, or by being chosen. */
	public static boolean applies(String path, ClientConfig c) {
		if (c.durabilityMode == MODE_ITEMS) {
			return path != null && c.durabilityItems.contains(path);
		}
		if (!c.durabilityTypes.isEmpty() && !c.durabilityTypes.contains(typeOf(path))) {
			return false;
		}
		return c.durabilityTiers.isEmpty() || c.durabilityTiers.contains(tierOf(path));
	}

	/** Whether a row of {@link Platform#durability()} is low under this config. */
	static boolean lowRow(Object[] item, ClientConfig c) {
		String path = item.length > 4 ? (String) item[4] : null;
		return applies(path, c) && low((Integer) item[1], (Integer) item[2], c.durabilityPercent);
	}

	/**
	 * Whether using (mining, attacking, interacting with) the item in hand is blocked: the switch is on
	 * and that item is damageable, watched and at or below the threshold. Armor is never blocked.
	 */
	public static boolean useBlocked(ClientConfig c, Platform platform) {
		return c.durabilityWarning && c.durabilityBlockUse && platform != null && useBlocked(c, platform.durability());
	}

	/** {@link #useBlocked(ClientConfig, Platform)} for rows already read from {@link Platform#durability()}. */
	static boolean useBlocked(ClientConfig c, List<Object[]> rows) {
		if (!c.durabilityWarning || !c.durabilityBlockUse) {
			return false;
		}
		for (Object[] item : rows) {
			if (MAIN_HAND.equals(item[3]) && lowRow(item, c)) {
				return true;
			}
		}
		return false;
	}

	/** {@link #useBlocked} for the running client; for the game's input hooks. */
	public static boolean useBlocked() {
		return useBlocked(ArcticClient.config(), ArcticClient.platform());
	}

	public void tick(Platform platform) {
		tick(platform, ArcticClient.config());
	}

	public void tick(Platform platform, ClientConfig c) {
		if (++ticks % EVERY != 0) {
			return;
		}
		for (Object[] item : scan(platform.durability(), c)) {
			Notices.post(Lang.t("hud.is_about_to_break", item[0]), Lang.t("hud.of_durability_left", item[1], item[2]));
		}
	}

	/** The rows that just got low under {@code c}: each item shows up once, until it is repaired or swapped out. */
	List<Object[]> scan(List<Object[]> items, ClientConfig c) {
		Set<String> low = new HashSet<String>();
		List<Object[]> fresh = new ArrayList<Object[]>();
		for (Object[] item : items) {
			if (lowRow(item, c)) {
				String key = item[3] + ":" + item[0];
				low.add(key);
				if (warned.add(key)) {
					fresh.add(item);
				}
			}
		}
		// Repaired or swapped: warn again next time it gets low.
		warned.retainAll(low);
		return fresh;
	}
}
