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
	/** {@link Platform#durability()} tiers the "diamond / netherite only" filter keeps. */
	public static final String DIAMOND = "diamond";
	public static final String NETHERITE = "netherite";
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

	/** Whether an item of this tier is watched: everything, or with the filter on only diamond (and netherite where the version has it). */
	public static boolean watched(String tier, boolean diamondOnly) {
		return !diamondOnly || DIAMOND.equals(tier) || NETHERITE.equals(tier);
	}

	/** The tier of the vanilla item with this registry path ("diamond_pickaxe", "netherite_chestplate"...): "diamond", "netherite" or "other". */
	public static String tierOf(String path) {
		if (path != null && path.startsWith("diamond_")) {
			return DIAMOND;
		}
		return path != null && path.startsWith("netherite_") ? NETHERITE : "other";
	}

	/** Whether a row of {@link Platform#durability()} is low under this config. */
	static boolean lowRow(Object[] item, ClientConfig c) {
		String tier = item.length > 4 ? (String) item[4] : null;
		String path = item.length > 5 ? (String) item[5] : null;
		return (c.durabilityScope == SCOPE_ITEMS || watched(tier, c.durabilityDiamondOnly)) && inScope(path, c) && low((Integer) item[1], (Integer) item[2], c.durabilityPercent);
	}

	public static final int TOOL = 1;
	public static final int WEAPON = 2;
	public static final int ARMOR = 4;
	public static final int OTHER = 8;
	public static final int MIN_SECONDS = 1;
	public static final int MAX_SECONDS = 60;
	public static final int MODE_FULL = 0;
	public static final int MODE_ONCE = 1;
	public static final int MODE_TIMED = 2;
	public static final int SCOPE_ALL = 0;
	public static final int SCOPE_TYPES = 1;
	public static final int SCOPE_ITEMS = 2;
	/** A click burst (one press, held down) is the clicks no more than this far apart (ms). */
	static final long SAME_PRESS_MS = 300;

	public static int clampSeconds(int s) {
		return Math.max(MIN_SECONDS, Math.min(MAX_SECONDS, s));
	}

	/** The kinds of item a registry path is (bit set of TOOL, WEAPON, ARMOR, OTHER); an axe is a tool and a weapon. */
	public static int kinds(String path) {
		if (path == null) {
			return OTHER;
		}
		int k = 0;
		if (path.endsWith("_helmet") || path.endsWith("_chestplate") || path.endsWith("_leggings") || path.endsWith("_boots")) {
			k |= ARMOR;
		}
		if (path.endsWith("_sword") || path.equals("bow") || path.equals("crossbow") || path.equals("trident") || path.equals("mace") || path.endsWith("_spear")
				|| path.endsWith("_axe") && !path.endsWith("_pickaxe")) {
			k |= WEAPON;
		}
		if (path.endsWith("_pickaxe") || path.endsWith("_axe") || path.endsWith("_shovel") || path.endsWith("_spade") || path.endsWith("_hoe")
				|| path.equals("shears") || path.equals("fishing_rod") || path.equals("flint_and_steel") || path.equals("brush")
				|| path.endsWith("_on_a_stick")) {
			k |= TOOL;
		}
		return k == 0 ? OTHER : k;
	}

	/** The registry names in a comma / space separated list, lower case, without "minecraft:". */
	public static Set<String> parseItems(String list) {
		Set<String> out = new java.util.LinkedHashSet<String>();
		if (list != null) {
			for (String part : list.split("[,;\\s]+")) {
				String id = part.trim().toLowerCase(java.util.Locale.ROOT);
				if (id.startsWith("minecraft:")) {
					id = id.substring("minecraft:".length());
				}
				if (!id.isEmpty()) {
					out.add(id);
				}
			}
		}
		return out;
	}

	/** Whether the item with this registry path is one the settings pick (type switches or the item list). */
	public static boolean inScope(String path, ClientConfig c) {
		if (c.durabilityScope == SCOPE_TYPES) {
			int k = kinds(path);
			return (k & TOOL) != 0 && c.durabilityTools || (k & WEAPON) != 0 && c.durabilityWeapons
					|| (k & ARMOR) != 0 && c.durabilityArmor || (k & OTHER) != 0 && c.durabilityOther;
		}
		if (c.durabilityScope == SCOPE_ITEMS) {
			return path != null && parseItems(c.durabilityItems).contains(path);
		}
		return true;
	}

	/** The block state of the running client (clicks come from the game's single input thread). */
	private static final Guard GUARD = new Guard();

	/**
	 * The block decision for one click. {@code press} is false for the game's per-tick "not clicking" calls
	 * (they are only asked, never counted). Armor is never blocked.
	 */
	public static boolean useBlocked(ClientConfig c, Platform platform, boolean press) {
		if (platform == null || !c.durabilityWarning || !c.durabilityBlockUse) {
			GUARD.reset();
			return false;
		}
		return GUARD.decide(c, platform.durability(), press, System.nanoTime() / 1000000L);
	}

	public static boolean useBlocked(ClientConfig c, Platform platform) {
		return useBlocked(c, platform, true);
	}

	/** Whether the held item is low and in scope, whatever the block mode ({@link Guard} adds the mode). */
	static boolean useBlocked(ClientConfig c, List<Object[]> rows) {
		return new Guard().decide(c, rows, true, 0);
	}

	static Object[] heldLow(ClientConfig c, List<Object[]> rows) {
		if (!c.durabilityWarning || !c.durabilityBlockUse) {
			return null;
		}
		for (Object[] item : rows) {
			if (MAIN_HAND.equals(item[3]) && lowRow(item, c)) {
				return item;
			}
		}
		return null;
	}

	/** {@link #useBlocked} for the running client; for the game's input hooks (a click). */
	public static boolean useBlocked() {
		return useBlocked(ArcticClient.config(), ArcticClient.platform());
	}

	/** For the per-tick hooks that also run when no button is down ({@code down} false): asked, never counted. */
	public static boolean useBlocked(boolean down) {
		return useBlocked(ArcticClient.config(), ArcticClient.platform(), down);
	}

	/** Drops the once / timed state when the held item stops being a low one (called every second). */
	public static void refresh(Platform platform, ClientConfig c) {
		GUARD.decide(c, platform.durability(), false, System.nanoTime() / 1000000L);
	}

	/**
	 * The once / for-N-seconds state. Per low held item (its name and registry path): the first click starts
	 * the block; once it is over (the click was let go for a moment, or N seconds passed) the item goes
	 * through until it is swapped out or repaired, which arms it again.
	 */
	static final class Guard {
		private String key;
		/** When the block began (ms), or -1 before the first click on this item. */
		private long started = -1;
		private long lastPress;
		private boolean over;
		void reset() {
			key = null;
			started = -1;
			over = false;
		}

		boolean decide(ClientConfig c, List<Object[]> rows, boolean press, long now) {
			Object[] item = heldLow(c, rows);
			if (item == null) {
				reset();
				return false;
			}
			if (c.durabilityBlockMode == MODE_FULL) {
				return true;
			}
			String k = item[0] + ":" + (item.length > 5 ? item[5] : null);
			if (!k.equals(key)) {
				reset();
				key = k;
			}
			if (over) {
				return false;
			}
			if (started < 0) {
				if (!press) {
					return true; // armed: asking only, a click would be blocked
				}
				started = now;
				lastPress = now;
				return true;
			}
			if (c.durabilityBlockMode == MODE_ONCE) {
				if (press) {
					if (now - lastPress > SAME_PRESS_MS) {
						over = true;
						return false;
					}
					lastPress = now;
				} else if (now - lastPress > SAME_PRESS_MS) {
					over = true; // let go: the next click goes through
					return false;
				}
				return true;
			}
			if (now - started >= clampSeconds(c.durabilityBlockSeconds) * 1000L) {
				over = true;
				return false;
			}
			return true;
		}
	}

	public void tick(Platform platform) {
		tick(platform, ArcticClient.config());
	}

	public void tick(Platform platform, ClientConfig c) {
		if (++ticks % EVERY != 0) {
			return;
		}
		if (c.durabilityBlockUse) {
			refresh(platform, c);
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
