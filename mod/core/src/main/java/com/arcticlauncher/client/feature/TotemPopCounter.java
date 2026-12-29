package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.notice.Notices;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks Totem of Undying pops per player in real time (from entity event 35),
 * resets each player's count on death (entity event 3) and all counts on
 * world/server change, and formats both nametag suffixes and local chat alerts.
 */
public final class TotemPopCounter {
	private static final Map<UUID, Integer> POPS = new ConcurrentHashMap<UUID, Integer>();
	private static volatile String lastWorld = "";

	private TotemPopCounter() {}

	/** Clears all tracked pops whenever the player changes worlds or disconnects. */
	public static void syncWorld(String worldKey) {
		String key = worldKey == null ? "" : worldKey;
		if (!key.equals(lastWorld)) {
			lastWorld = key;
			POPS.clear();
		}
	}

	/** Clears all tracked pops immediately. */
	public static void reset() {
		POPS.clear();
	}

	/** Intercepts the local {@code /resettotemcounter} chat command. */
	public static boolean intercept(String typed) {
		if (typed == null) {
			return false;
		}
		if ("/resettotemcounter".equals(typed.trim().toLowerCase(Locale.ROOT))) {
			reset();
			Notices.post(Lang.t("mods.totem_counter"), "Totem counter reset");
			return true;
		}
		return false;
	}

	/** Current tracked pop count for {@code player}. */
	public static int count(UUID player) {
		if (player == null) {
			return 0;
		}
		Integer n = POPS.get(player);
		return n == null ? 0 : n.intValue();
	}

	/**
	 * Records a totem pop for {@code player}. Returns a formatted local chat line
	 * when chat alerts are enabled, or {@code null} otherwise.
	 */
	public static String onPop(UUID player, String name, boolean self) {
		return onPop(player, name, self, ArcticClient.config());
	}

	static String onPop(UUID player, String name, boolean self, ClientConfig c) {
		if (player == null || c == null || !c.totemCounter || (self && !c.totemCounterSelf)) {
			return null;
		}
		int count = POPS.merge(player, 1, Integer::sum);
		if (!c.totemCounterChat) {
			return null;
		}
		String who = name == null || name.isEmpty() ? "?" : name;
		String template = count == 1 ? Lang.t("mods.totem_pop_one") : Lang.t("mods.totem_pop_many");
		return "\u00a7e" + who + " \u00a77" + template.replace("{count}", "\u00a7" + colour(count) + count + "\u00a77");
	}

	/**
	 * Clears {@code player}'s pop count on death. Returns a formatted local chat line
	 * if they had popped at least one totem and chat alerts are enabled, else {@code null}.
	 */
	public static String onDeath(UUID player, String name, boolean self) {
		return onDeath(player, name, self, ArcticClient.config());
	}

	static String onDeath(UUID player, String name, boolean self, ClientConfig c) {
		if (player == null) {
			return null;
		}
		Integer prev = POPS.remove(player);
		if (prev == null || prev.intValue() <= 0 || c == null || !c.totemCounter || !c.totemCounterChat
				|| (self && !c.totemCounterSelf)) {
			return null;
		}
		int count = prev.intValue();
		String who = name == null || name.isEmpty() ? "?" : name;
		String template = count == 1 ? Lang.t("mods.totem_died_one") : Lang.t("mods.totem_died_many");
		return "\u00a7e" + who + " \u00a77" + template.replace("{count}", "\u00a7" + colour(count) + count + "\u00a77");
	}

	/** Suffix placed after a player's name tag (e.g. {@code " §c-3"}), or {@code null}. */
	public static String nametagSuffix(UUID player, boolean self) {
		return nametagSuffix(player, self, ArcticClient.config());
	}

	static String nametagSuffix(UUID player, boolean self, ClientConfig c) {
		if (player == null || c == null || !c.totemCounter || !c.totemCounterNametag
				|| (self && !c.totemCounterSelf)) {
			return null;
		}
		int n = count(player);
		if (n <= 0) {
			return null;
		}
		return " \u00a7" + colour(n) + "-" + n + "\u00a7r";
	}

	static char colour(int pops) {
		if (pops <= 2) {
			return 'a';
		}
		if (pops <= 4) {
			return 'e';
		}
		return pops <= 7 ? '6' : 'c';
	}
}
