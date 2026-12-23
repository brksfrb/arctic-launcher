package com.arcticlauncher.client.menu;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.packs.PackGroups;
import com.arcticlauncher.client.packs.PackInfo;
import com.arcticlauncher.client.packs.PackKeyLogic;
import com.arcticlauncher.client.ui.KeyButton;

/**
 * Keys that turn resource packs and resource pack groups on and off in game. Saved in
 * {@link ClientConfig#packKeys} (by pack file name) and {@link ClientConfig#packGroupKeys}
 * (by group). The same key may be given to any number of packs and groups: pressing it
 * switches them all together with one reload. Polled once per tick like {@link ToggleKeys}.
 */
public final class PackKeys {
	private static final String UNBOUND = KeyButton.UNBOUND;
	/** Ticks to wait after a change before the next one: the reload runs for a moment. */
	private static final int COOLDOWN_TICKS = 60;

	private static final Map<String, Boolean> wasDown = new HashMap<String, Boolean>();
	private static int cooldown;

	private PackKeys() {}

	private static boolean bound(String key) {
		return key != null && !UNBOUND.equals(key);
	}

	static String getPack(String fileName) {
		String key = ArcticClient.config().packKeys.get(fileName);
		return bound(key) ? key : UNBOUND;
	}

	static void setPack(String fileName, String key) {
		put(ArcticClient.config().packKeys, fileName, key);
	}

	static String getGroup(String group) {
		String key = ArcticClient.config().packGroupKeys.get(PackKeyLogic.groupId(group));
		return bound(key) ? key : UNBOUND;
	}

	static void setGroup(String group, String key) {
		put(ArcticClient.config().packGroupKeys, PackKeyLogic.groupId(group), key);
	}

	private static void put(Map<String, String> map, String id, String key) {
		if (bound(key)) {
			map.put(id, key);
		} else {
			map.remove(id);
		}
	}

	/** Forget the keys of groups that no longer exist. */
	static void pruneGroups(List<String> existing) {
		java.util.Set<String> keep = new java.util.HashSet<String>();
		for (String name : existing) {
			keep.add(PackKeyLogic.groupId(name));
		}
		if (ArcticClient.config().packGroupKeys.keySet().retainAll(keep)) {
			ArcticClient.saveConfig();
		}
	}

	/** Once per tick in a world. {@code screenOpen}: chat, a menu, a key being bound: the keys do nothing. */
	public static void tick(Platform platform, ClientConfig c, boolean screenOpen) {
		if (cooldown > 0) {
			cooldown--;
		}
		if (c.packKeys.isEmpty() && c.packGroupKeys.isEmpty()) {
			if (!wasDown.isEmpty()) {
				wasDown.clear();
			}
			return;
		}
		java.util.Set<String> keys = new java.util.LinkedHashSet<String>();
		for (String k : c.packKeys.values()) {
			if (bound(k)) {
				keys.add(k);
			}
		}
		for (String k : c.packGroupKeys.values()) {
			if (bound(k)) {
				keys.add(k);
			}
		}
		wasDown.keySet().retainAll(keys);
		for (String key : keys) {
			// A key held while a screen was up must be let go and pressed again.
			boolean down = screenOpen || platform.isKeyDown(key);
			Boolean was = wasDown.put(key, down);
			if (down && !screenOpen && (was == null || !was) && cooldown == 0) {
				try {
					press(platform, c, key);
				} catch (RuntimeException e) {
					// The pack list isn't ready: nothing to switch.
				}
			}
		}
	}

	private static void press(Platform platform, ClientConfig c, String key) {
		List<PackInfo> installed = platform.resourcePacks();
		Map<String, String> groupOfFile = new HashMap<String, String>();
		if (!c.packGroupKeys.isEmpty()) {
			PackGroups groups = PackGroups.load(platform.configDir());
			for (PackInfo p : installed) {
				if (p.file != null) {
					String g = groups.groupOf(PackGroups.RESOURCE, p.file.getName());
					if (g != null) {
						groupOfFile.put(p.file.getName(), g);
					}
				}
			}
		}
		final PackKeyLogic.Change change = PackKeyLogic.toggle(key, installed, c.packKeys, c.packGroupKeys, groupOfFile);
		if (change == null) {
			return;
		}
		cooldown = COOLDOWN_TICKS;
		PacksTab.keepPending(change);
		platform.runOnGameThread(() -> platform.setResourcePacks(change.enabledTopFirst));
		StringBuilder names = new StringBuilder();
		for (PackInfo p : change.affected) {
			names.append(names.length() == 0 ? "" : ", ").append(p.title);
		}
		Notices.post(names + ": " + (change.enabling ? "On" : Lang.t("mods.off")), "");
	}
}
