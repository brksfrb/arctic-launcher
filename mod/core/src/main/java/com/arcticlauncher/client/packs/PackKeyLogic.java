package com.arcticlauncher.client.packs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What a resource pack key does, without touching the game: which installed packs a key
 * reaches (bound to it directly, or in a group bound to it) and the pack list that results
 * from switching them. Several packs and groups may share one key.
 */
public final class PackKeyLogic {
	private PackKeyLogic() {}

	/** The outcome of a key press. */
	public static final class Change {
		/** Every pack that will be on afterwards, top first. */
		public final List<String> enabledTopFirst;
		/** The packs the key switched (installed ones only), in their list order. */
		public final List<PackInfo> affected;
		/** True when they were switched on, false when off. */
		public final boolean enabling;

		Change(List<String> enabledTopFirst, List<PackInfo> affected, boolean enabling) {
			this.enabledTopFirst = enabledTopFirst;
			this.affected = affected;
			this.enabling = enabling;
		}
	}

	/** The key a group's binding is saved under. */
	public static String groupId(String group) {
		return group == null ? "" : group.trim().toLowerCase(Locale.ROOT);
	}

	/**
	 * The installed packs {@code key} reaches, each once. Packs that are required or built in
	 * (no file) can't be switched and are left out; bindings to packs that aren't installed are
	 * ignored.
	 *
	 * @param installed   the packs the game has, enabled ones top first
	 * @param packKeys    pack file name to key
	 * @param groupKeys   group id ({@link #groupId}) to key
	 * @param groupOfFile pack file name to its group name, or null
	 */
	public static List<PackInfo> reached(String key, List<PackInfo> installed, Map<String, String> packKeys,
			Map<String, String> groupKeys, Map<String, String> groupOfFile) {
		List<PackInfo> out = new ArrayList<PackInfo>();
		if (key == null || installed == null) {
			return out;
		}
		java.util.Set<String> seen = new java.util.HashSet<String>();
		for (PackInfo p : installed) {
			if (p == null || p.file == null || p.required || !seen.add(p.id)) {
				continue;
			}
			String name = p.file.getName();
			boolean hit = key.equals(packKeys.get(name));
			if (!hit) {
				String group = groupOfFile.get(name);
				hit = group != null && key.equals(groupKeys.get(groupId(group)));
			}
			if (hit) {
				out.add(p);
			}
		}
		return out;
	}

	/**
	 * Switch the packs {@code key} reaches: if any is off they all go on (the newly enabled ones
	 * at the top, in list order; the packs already on keep their order), otherwise they all go
	 * off. Null when the key reaches no installed pack.
	 */
	public static Change toggle(String key, List<PackInfo> installed, Map<String, String> packKeys,
			Map<String, String> groupKeys, Map<String, String> groupOfFile) {
		List<PackInfo> set = reached(key, installed, packKeys, groupKeys, groupOfFile);
		if (set.isEmpty()) {
			return null;
		}
		boolean anyOff = false;
		for (PackInfo p : set) {
			anyOff |= !p.enabled;
		}
		List<String> next = new ArrayList<String>();
		if (anyOff) {
			for (PackInfo p : set) {
				if (!p.enabled) {
					next.add(p.id);
				}
			}
		}
		Map<String, Boolean> drop = new LinkedHashMap<String, Boolean>();
		for (PackInfo p : set) {
			drop.put(p.id, Boolean.TRUE);
		}
		for (PackInfo p : installed) {
			if (p.enabled && (anyOff || !drop.containsKey(p.id)) && !next.contains(p.id)) {
				next.add(p.id);
			}
		}
		return new Change(next, set, anyOff);
	}
}
