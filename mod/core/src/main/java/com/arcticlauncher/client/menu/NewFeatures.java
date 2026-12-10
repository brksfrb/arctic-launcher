package com.arcticlauncher.client.menu;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Which features are new in the latest release, and which "new" dots the player has already cleared.
 * Pure logic (no game or config classes): the seen state is a list of strings kept in the client config.
 */
final class NewFeatures {
	/** The release under development. The next release only changes this. */
	static final String LATEST_RELEASE = "0.7.0";

	/** Feature id (a HUD widget without its "hud." prefix) to the release that added it; absent: it predates the list. */
	private static final Map<String, String> ADDED_IN = new HashMap<String, String>();

	static {
		put("0.2.2", "entities", "worldtime");
		put("0.3.0", "itemphysics", "motionblur");
		put("0.4.0", "bossbar", "controller", "reconnect", "tiers");
		put("0.4.9", "chatfeed", "chathistory", "emoji", "emotes", "lookscheck");
		put("0.5.0", "debugscreen", "hitboxes", "pingtags", "saturation", "tabglow");
		put("0.6.0", "aimed", "alloc", "badgetags", "blocking", "chunkborders", "cooldowns", "cpu", "damagetint", "dynamicfps", "dynfov", "falldamage", "fog", "frametime", "glint", "gpu", "helditem", "horse", "hotbarscroll", "invsearch", "invsort", "items2d", "lanauto", "lightoverlay", "lows", "mobsize", "nohurtcam", "ofcapes", "oldanimations", "ownnametag", "palette", "particles", "pearl", "pickupfeed", "portalscreens", "quickplay", "rangeindicator", "shinypots", "shulkerpeek", "slotlocks", "snaplook", "soundchanger", "syscpu", "sysram", "tabping", "teamview", "titles", "tnttimer", "tooltipscroll", "vram", "watermark");
		put("0.6.5", "offlinefriends");
		put("0.6.7", "armorhider", "enchantdescriptions", "hideotherplayerspotionparticles", "hideownpotionparticles", "mojangblocklist");
		put("0.7.0", "boatrotation", "panorama");
	}

	private NewFeatures() {}

	private static void put(String version, String... ids) {
		for (String id : ids) {
			ADDED_IN.put(id, version);
		}
	}

	/** The release that added a feature, or null when unknown (it came with the first releases). */
	static String addedIn(String id) {
		if (id == null) return null;
		return ADDED_IN.get(id.startsWith("hud.") ? id.substring(4) : id);
	}

	/** Whether a feature added in {@code addedIn} belongs to the latest release. */
	static boolean isLatest(String addedIn) {
		return LATEST_RELEASE.equals(addedIn);
	}

	/** Whether any of the given features (by their addedIn) is new; the New entry is hidden when none is. */
	static boolean anyNew(List<String> addedInOfFeatures) {
		for (String v : addedInOfFeatures) {
			if (isLatest(v)) return true;
		}
		return false;
	}

	static String featureKey(String id, String version) {
		return id + "@" + version;
	}

	static String categoryKey(String version) {
		return "#new@" + version;
	}

	private static boolean has(List<String> seen, String key) {
		return seen != null && seen.contains(key);
	}

	/** The dot on a feature's tile: it is new in the latest release and was not opened or switched yet. */
	static boolean featureDot(String addedIn, String id, List<String> seen) {
		return isLatest(addedIn) && !has(seen, featureKey(id, addedIn));
	}

	/** The dot on the New sidebar entry: until the category is opened once for this release. */
	static boolean categoryDot(List<String> seen) {
		return !has(seen, categoryKey(LATEST_RELEASE));
	}

	/** Clears a feature's dot; returns the list to keep (a new one if {@code seen} was null) and whether it changed. */
	static boolean markFeature(String addedIn, String id, List<String> seen) {
		if (!featureDot(addedIn, id, seen)) return false;
		seen.add(featureKey(id, addedIn));
		return true;
	}

	static boolean markCategory(List<String> seen) {
		if (!categoryDot(seen)) return false;
		seen.add(categoryKey(LATEST_RELEASE));
		return true;
	}
}
