package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The Cosmetics screen's tabs and wearing rules: the launcher's (its cards.rs / panels.rs tests, here). */
class WardrobeTest {
	private static Cosmetics.Item item(String id, String slot, boolean legacy, boolean sculpted) {
		return new Cosmetics.Item(id, id.substring(0, 1).toUpperCase() + id.substring(1), slot, legacy, sculpted ? null : "m", sculpted ? null : "t", null, null,
				sculpted ? "mesh" : null);
	}

	/** The launcher test's catalog: cuboid items, then sculpted ones. */
	private static List<Wardrobe.Entry> catalog() {
		List<Cosmetics.Item> items = new ArrayList<Cosmetics.Item>();
		items.add(item("halo", "head", true, false));
		items.add(item("crown", "head", false, false));
		items.add(item("ring", "aura", false, false));
		items.add(item("old_cape", "cape", true, false));
		items.add(item("old_aura", "aura", true, false));
		items.add(item("mantle", "cape", false, false));
		items.add(item("gadget", "pocket", false, false));
		items.add(item("wings", "back", true, true));
		items.add(item("seraph", "back", false, true));
		return Wardrobe.entries(items);
	}

	private static List<String> ids(List<Wardrobe.Entry> entries) {
		List<String> out = new ArrayList<String>();
		for (Wardrobe.Entry e : entries) {
			out.add(e.id);
		}
		return out;
	}

	@Test
	void tabsAreTheLaunchersInItsOrder() {
		assertEquals(Arrays.asList("skins", "capes", "head", "face", "cape", "back", "shoulders", "arms", "body", "aura", "legacy"), Wardrobe.sections());
		assertFalse(Wardrobe.listsCosmetics(Wardrobe.SKINS));
		assertFalse(Wardrobe.listsCosmetics(Wardrobe.CAPES));
		assertTrue(Wardrobe.listsCosmetics("cape"), "3D capes are cosmetics");
		assertTrue(Wardrobe.listsCosmetics(Wardrobe.LEGACY));
	}

	@Test
	void anUnknownSlotCountsAsBody() {
		assertEquals("body", Wardrobe.slotKey("pocket"));
		assertEquals("body", Wardrobe.slotKey(null));
		assertEquals("aura", Wardrobe.slotKey("aura"));
		assertEquals("body", Wardrobe.sectionOf("pocket", false));
	}

	@Test
	void legacyItemsAreAllUnderLegacyWhateverTheirSlot() {
		List<Wardrobe.Entry> entries = catalog();
		// Sculpted ones first, each id once.
		assertEquals(Arrays.asList("wings", "seraph", "halo", "crown", "ring", "old_cape", "old_aura", "mantle", "gadget"), ids(entries));
		assertEquals(Arrays.asList("wings", "halo", "old_cape", "old_aura"), ids(Wardrobe.in(entries, Wardrobe.LEGACY, "", false, Collections.<String>emptyList())));
		// The slot tabs hold only current items.
		assertEquals(Arrays.asList("crown"), ids(Wardrobe.in(entries, "head", "", false, Collections.<String>emptyList())));
		assertEquals(Arrays.asList("seraph"), ids(Wardrobe.in(entries, "back", "", false, Collections.<String>emptyList())));
		assertEquals(Arrays.asList("mantle"), ids(Wardrobe.in(entries, "cape", "", false, Collections.<String>emptyList())));
		assertEquals(Arrays.asList("gadget"), ids(Wardrobe.in(entries, "body", "", false, Collections.<String>emptyList())));
		Map<String, Integer> counts = Wardrobe.counts(entries);
		assertEquals(4, counts.get(Wardrobe.LEGACY).intValue());
		assertEquals(1, counts.get("head").intValue());
		assertEquals(1, counts.get("aura").intValue());
		assertNull(counts.get("face"));
		// Every item is reachable in exactly one tab.
		int listed = 0;
		for (String section : Wardrobe.sections()) {
			listed += Wardrobe.in(entries, section, "", false, Collections.<String>emptyList()).size();
		}
		assertEquals(entries.size(), listed);
	}

	@Test
	void anIdThatIsBothCuboidAndSculptedIsListedOnce() {
		List<Cosmetics.Item> items = new ArrayList<Cosmetics.Item>();
		items.add(item("visor", "face", false, false));
		items.add(new Cosmetics.Item("visor", "Visor", "face", false, "m", "t", null, null, "mesh"));
		List<Wardrobe.Entry> entries = Wardrobe.entries(items);
		assertEquals(1, entries.size());
		assertTrue(entries.get(0).sculpted);
	}

	@Test
	void searchAndTheEquippedFilterNarrowATab() {
		List<Wardrobe.Entry> entries = catalog();
		List<String> worn = Arrays.asList("halo", "seraph");
		assertEquals(Arrays.asList("halo"), ids(Wardrobe.in(entries, Wardrobe.LEGACY, "", true, worn)));
		assertEquals(Arrays.asList("old_cape", "old_aura"), ids(Wardrobe.in(entries, Wardrobe.LEGACY, " OLD ", false, worn)));
		assertTrue(Wardrobe.in(entries, "head", "", true, worn).isEmpty());
		assertTrue(Wardrobe.matches("Frost Wings", "wing"));
		assertTrue(Wardrobe.matches("Frost Wings", ""));
		assertTrue(Wardrobe.matches("Frost Wings", null));
		assertFalse(Wardrobe.matches("Frost Wings", "halo"));
	}

	@Test
	void oneItemPerSlotOnWear() {
		List<Wardrobe.Entry> entries = catalog();
		Wardrobe.Entry halo = Wardrobe.find(entries, "halo");
		Wardrobe.Entry crown = Wardrobe.find(entries, "crown");
		Wardrobe.Entry seraph = Wardrobe.find(entries, "seraph");
		// Wearing a legacy head item replaces the current head item, leaves other slots alone.
		assertEquals(Arrays.asList("seraph", "halo"), Wardrobe.wearAfter(entries, Arrays.asList("crown", "seraph"), halo, false));
		// A current item replaces a worn legacy one in the same slot.
		assertEquals(Arrays.asList("ring", "crown"), Wardrobe.wearAfter(entries, Arrays.asList("halo", "ring"), crown, false));
		// Clicking a worn one takes it off, and only it.
		assertEquals(Arrays.asList("ring"), Wardrobe.wearAfter(entries, Arrays.asList("ring", "seraph"), seraph, true));
		// Something worn that the catalog no longer lists stays on.
		assertEquals(Arrays.asList("retired", "seraph"), Wardrobe.wearAfter(entries, Arrays.asList("retired"), seraph, false));
		// Never the same slot twice, whatever is clicked in whatever order.
		List<String> worn = new ArrayList<String>();
		for (Wardrobe.Entry e : entries) {
			worn = Wardrobe.wearAfter(entries, worn, e, false);
		}
		List<String> slots = new ArrayList<String>();
		for (String id : worn) {
			String slot = Wardrobe.find(entries, id).slot;
			assertFalse(slots.contains(slot), "two in " + slot);
			slots.add(slot);
		}
		assertTrue(worn.size() <= 8, "the server takes at most 8");
	}

	@Test
	void aFlatCapeTakesOff3dCapes() {
		List<Wardrobe.Entry> entries = catalog();
		assertEquals(Arrays.asList("crown"), Wardrobe.withoutCapes(entries, Arrays.asList("crown", "mantle")));
		assertEquals(Arrays.asList("crown"), Wardrobe.withoutCapes(entries, Arrays.asList("old_cape", "crown")));
		assertNull(Wardrobe.withoutCapes(entries, Arrays.asList("crown", "seraph")), "nothing to take off: the cosmetics aren't sent");
	}
}
