package com.arcticlauncher.client.looks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The Cosmetics screen's tabs and its rules for wearing things, the same as the launcher's
 * Cosmetics tab (its {@code Section}, {@code SLOTS}, {@code section_counts} and {@code wear_after}):
 * Skins, Capes, one tab for each cosmetic slot in the launcher's order, and Legacy for every
 * retired item whatever its slot. One cosmetic is worn per slot, as the server requires.
 */
public final class Wardrobe {
	public static final String SKINS = "skins";
	public static final String CAPES = "capes";
	public static final String LEGACY = "legacy";
	/** Cosmetic slots in the order they're listed. */
	public static final List<String> SLOTS = Collections.unmodifiableList(
			Arrays.asList("head", "face", "cape", "back", "shoulders", "arms", "body", "aura"));
	/** The slot 3D capes are in: wearing a flat cape takes these off. */
	public static final String CAPE_SLOT = "cape";

	/** A cosmetic as the tabs list it. */
	public static final class Entry {
		public final String id;
		public final String name;
		/** The slot it is worn in (as the catalog names it). */
		public final String slot;
		public final boolean legacy;
		/** Has a sculpted model (listed first). */
		public final boolean sculpted;

		public Entry(String id, String name, String slot, boolean legacy, boolean sculpted) {
			this.id = id;
			this.name = name;
			this.slot = slot;
			this.legacy = legacy;
			this.sculpted = sculpted;
		}

		/** The tab it is listed in. */
		public String section() {
			return sectionOf(slot, legacy);
		}
	}

	private Wardrobe() {}

	/** Every tab, in order: Skins, Capes, the slots, Legacy. */
	public static List<String> sections() {
		List<String> out = new ArrayList<String>();
		out.add(SKINS);
		out.add(CAPES);
		out.addAll(SLOTS);
		out.add(LEGACY);
		return out;
	}

	/** Whether a tab lists cosmetics (not skins or capes). */
	public static boolean listsCosmetics(String section) {
		return !SKINS.equals(section) && !CAPES.equals(section);
	}

	/** The slot a catalog slot name belongs to (unknown ones count as body). */
	public static String slotKey(String slot) {
		return SLOTS.contains(slot) ? slot : "body";
	}

	/** The tab a cosmetic is in: Legacy for a retired one, else its slot's. */
	public static String sectionOf(String slot, boolean legacy) {
		return legacy ? LEGACY : slotKey(slot);
	}

	/** The catalog as the tabs list it: sculpted cosmetics first, each id once. */
	public static List<Entry> entries(List<Cosmetics.Item> items) {
		List<Entry> out = new ArrayList<Entry>();
		Set<String> seen = new HashSet<String>();
		for (int pass = 0; pass < 2; pass++) {
			for (Cosmetics.Item item : items) {
				boolean sculpted = item.mesh != null;
				if (sculpted == (pass == 0) && seen.add(item.id)) {
					out.add(new Entry(item.id, item.name, item.slot, item.legacy, sculpted));
				}
			}
		}
		return out;
	}

	/** How many cosmetics each tab holds. */
	public static Map<String, Integer> counts(List<Entry> entries) {
		Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
		for (Entry e : entries) {
			Integer n = counts.get(e.section());
			counts.put(e.section(), n == null ? 1 : n + 1);
		}
		return counts;
	}

	/** A tab's cosmetics, narrowed by the search box and the "Equipped" filter. */
	public static List<Entry> in(List<Entry> entries, String section, String search, boolean equippedOnly, Collection<String> worn) {
		List<Entry> out = new ArrayList<Entry>();
		for (Entry e : entries) {
			if (e.section().equals(section) && matches(e.name, search) && (!equippedOnly || worn.contains(e.id))) {
				out.add(e);
			}
		}
		return out;
	}

	/** Whether a name contains what's typed (any case; nothing typed matches all). */
	public static boolean matches(String name, String search) {
		String wanted = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
		return wanted.isEmpty() || (name != null && name.toLowerCase(Locale.ROOT).contains(wanted));
	}

	/**
	 * What you'd wear after clicking {@code item}: the rest, plus it in its own slot (replacing what that
	 * slot held, in whichever tab it was picked), or nothing there when it is taken off.
	 */
	public static List<String> wearAfter(List<Entry> entries, List<String> worn, Entry item, boolean isWorn) {
		List<String> next = new ArrayList<String>();
		for (String id : worn) {
			Entry other = find(entries, id);
			if (other == null || !other.slot.equals(item.slot)) {
				if (!id.equals(item.id)) {
					next.add(id);
				}
			}
		}
		if (!isWorn) {
			next.add(item.id);
		}
		return next;
	}

	/** {@code worn} without 3D capes (a flat cape was picked), or null when it wears none. */
	public static List<String> withoutCapes(List<Entry> entries, List<String> worn) {
		List<String> next = new ArrayList<String>();
		for (String id : worn) {
			Entry e = find(entries, id);
			if (e == null || !CAPE_SLOT.equals(e.slot)) {
				next.add(id);
			}
		}
		return next.size() == worn.size() ? null : next;
	}

	public static Entry find(List<Entry> entries, String id) {
		for (Entry e : entries) {
			if (e.id.equals(id)) {
				return e;
			}
		}
		return null;
	}
}
