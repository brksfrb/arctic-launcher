package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class DurabilityWatchTest {
	private static Object[] row(String name, int left, int max, String slot, String item) {
		return new Object[] {name, left, max, slot, item};
	}

	private static List<Object[]> holding(Object[]... rows) {
		return new ArrayList<Object[]>(Arrays.asList(rows));
	}

	@Test
	void thresholdIsInclusiveAndFollowsThePercent() {
		assertTrue(DurabilityWatch.low(10, 100, 10));
		assertFalse(DurabilityWatch.low(11, 100, 10));
		assertTrue(DurabilityWatch.low(156, 1561, 10)); // 156*100 = 15600 <= 15610
		assertFalse(DurabilityWatch.low(157, 1561, 10));
		assertTrue(DurabilityWatch.low(25, 100, 25));
		assertFalse(DurabilityWatch.low(26, 100, 25));
		assertFalse(DurabilityWatch.low(0, 0, 10), "no max, nothing to wear out");
		assertTrue(DurabilityWatch.low(0, 59, 1));
	}

	@Test
	void percentIsClamped() {
		assertEquals(1, DurabilityWatch.clampPercent(0));
		assertEquals(1, DurabilityWatch.clampPercent(-5));
		assertEquals(50, DurabilityWatch.clampPercent(90));
		assertEquals(10, DurabilityWatch.clampPercent(10));
		assertTrue(DurabilityWatch.low(1, 100, 0), "0 counts as the lowest step");
	}

	@Test
	void typesAndTiersComeFromTheRegistryPath() {
		assertEquals("pickaxe", DurabilityWatch.typeOf("diamond_pickaxe"));
		assertEquals("axe", DurabilityWatch.typeOf("netherite_axe"), "an axe is not a pickaxe");
		assertEquals("chestplate", DurabilityWatch.typeOf("iron_chestplate"));
		assertEquals("helmet", DurabilityWatch.typeOf("turtle_helmet"));
		assertEquals("bow", DurabilityWatch.typeOf("bow"));
		assertEquals("crossbow", DurabilityWatch.typeOf("crossbow"), "not a bow");
		assertEquals("flint_and_steel", DurabilityWatch.typeOf("flint_and_steel"));
		assertEquals("fishing_rod", DurabilityWatch.typeOf("fishing_rod"));
		assertEquals(null, DurabilityWatch.typeOf("carrot_on_a_stick"));
		assertEquals(null, DurabilityWatch.typeOf(null));
		assertEquals("wood", DurabilityWatch.tierOf("wooden_hoe"));
		assertEquals("stone", DurabilityWatch.tierOf("stone_shovel"));
		assertEquals("gold", DurabilityWatch.tierOf("golden_boots"));
		assertEquals("iron", DurabilityWatch.tierOf("iron_sword"));
		assertEquals("diamond", DurabilityWatch.tierOf("diamond_pickaxe"));
		assertEquals("netherite", DurabilityWatch.tierOf("netherite_chestplate"));
		assertEquals("other", DurabilityWatch.tierOf("bow"));
		assertEquals("other", DurabilityWatch.tierOf("leather_helmet"));
		assertEquals("other", DurabilityWatch.tierOf("my_diamond_pickaxe")); // only a prefix counts
		assertEquals("other", DurabilityWatch.tierOf(null));
		for (String type : DurabilityWatch.TYPES) {
			assertEquals(type, DurabilityWatch.typeOf(DurabilityWatch.sampleOfType(type)), type);
		}
		for (String tier : DurabilityWatch.TIERS) {
			assertEquals(tier, DurabilityWatch.tierOf(DurabilityWatch.sampleOfTier(tier)), tier);
		}
	}

	@Test
	void nothingPickedWatchesEverything() {
		ClientConfig c = new ClientConfig();
		assertTrue(DurabilityWatch.applies("wooden_pickaxe", c));
		assertTrue(DurabilityWatch.applies("elytra", c));
		assertTrue(DurabilityWatch.applies("carrot_on_a_stick", c));
	}

	@Test
	void typesAndMaterialsNarrowTogether() {
		ClientConfig c = new ClientConfig();
		c.durabilityTypes.add("pickaxe");
		assertTrue(DurabilityWatch.applies("wooden_pickaxe", c));
		assertFalse(DurabilityWatch.applies("wooden_axe", c));
		assertFalse(DurabilityWatch.applies("elytra", c));
		c.durabilityTiers.add("diamond");
		c.durabilityTiers.add("netherite");
		assertFalse(DurabilityWatch.applies("wooden_pickaxe", c));
		assertTrue(DurabilityWatch.applies("diamond_pickaxe", c));
		assertTrue(DurabilityWatch.applies("netherite_pickaxe", c));
		assertFalse(DurabilityWatch.applies("diamond_axe", c));
		c.durabilityTypes.clear();
		assertTrue(DurabilityWatch.applies("diamond_axe", c), "any type of a chosen material");
		assertFalse(DurabilityWatch.applies("bow", c), "no material, so not a chosen one");
	}

	@Test
	void chosenItemsModeWatchesOnlyThoseItems() {
		ClientConfig c = new ClientConfig();
		c.durabilityMode = DurabilityWatch.MODE_ITEMS;
		c.durabilityTypes.add("pickaxe");
		assertFalse(DurabilityWatch.applies("diamond_pickaxe", c), "nothing chosen, nothing watched; the type chips are not used");
		c.durabilityItems.add("elytra");
		assertTrue(DurabilityWatch.applies("elytra", c));
		assertFalse(DurabilityWatch.applies("diamond_pickaxe", c));
		assertFalse(DurabilityWatch.applies(null, c));
	}

	@Test
	void flipAddsAndRemoves() {
		List<String> list = new ArrayList<String>();
		DurabilityWatch.flip(list, "bow");
		assertEquals(Arrays.asList("bow"), list);
		DurabilityWatch.flip(list, "bow");
		assertTrue(list.isEmpty());
	}

	@Test
	void oldConfigsKeepTenPercentAndDoNotBlock() {
		ClientConfig c = new ClientConfig();
		assertTrue(c.durabilityWarning);
		assertEquals(10, c.durabilityPercent);
		assertFalse(c.durabilityBlockUse);
		assertFalse(c.durabilityDiamondOnly);
		assertEquals(DurabilityWatch.MODE_TYPES, c.durabilityMode);
		assertTrue(c.durabilityTypes.isEmpty() && c.durabilityTiers.isEmpty() && c.durabilityItems.isEmpty());
	}

	@Test
	void warnsOnceUntilRepaired() {
		ClientConfig c = new ClientConfig();
		DurabilityWatch watch = new DurabilityWatch();
		List<Object[]> rows = holding(row("Pick", 5, 100, "mainhand", "iron_pickaxe"));
		assertEquals(1, watch.scan(rows, c).size());
		assertEquals(0, watch.scan(rows, c).size(), "same item, no second pop-up");
		rows.set(0, row("Pick", 4, 100, "mainhand", "iron_pickaxe"));
		assertEquals(0, watch.scan(rows, c).size(), "still low as it wears");
		rows.set(0, row("Pick", 100, 100, "mainhand", "iron_pickaxe"));
		assertEquals(0, watch.scan(rows, c).size(), "repaired");
		rows.set(0, row("Pick", 9, 100, "mainhand", "iron_pickaxe"));
		assertEquals(1, watch.scan(rows, c).size(), "low again after the repair");
	}

	@Test
	void popupUsesThePercentAndTheFilter() {
		ClientConfig c = new ClientConfig();
		List<Object[]> rows = holding(row("Pick", 20, 100, "mainhand", "bow"), row("Helmet", 20, 100, "head", "diamond_helmet"));
		assertEquals(0, new DurabilityWatch().scan(rows, c).size(), "20% is above the default 10%");
		c.durabilityPercent = 20;
		assertEquals(2, new DurabilityWatch().scan(rows, c).size());
		c.durabilityTiers.add("diamond");
		List<Object[]> fresh = new DurabilityWatch().scan(rows, c);
		assertEquals(1, fresh.size());
		assertEquals("Helmet", fresh.get(0)[0]);
	}

	@Test
	void useBlockOnlyForTheHeldItemBelowTheThreshold() {
		ClientConfig c = new ClientConfig();
		List<Object[]> rows = holding(row("Sword", 5, 100, "mainhand", "bow"));
		assertFalse(DurabilityWatch.useBlocked(c, rows), "off by default");
		c.durabilityBlockUse = true;
		assertTrue(DurabilityWatch.useBlocked(c, rows));
		c.durabilityWarning = false;
		assertFalse(DurabilityWatch.useBlocked(c, rows), "the tile is the master switch");
		c.durabilityWarning = true;
		assertFalse(DurabilityWatch.useBlocked(c, holding(row("Sword", 11, 100, "mainhand", "bow"))));
		assertFalse(DurabilityWatch.useBlocked(c, holding(row("Helmet", 1, 100, "head", "diamond_helmet"))), "armor is never blocked");
		assertFalse(DurabilityWatch.useBlocked(c, holding(row("Shield", 1, 100, "offhand", "bow"))));
		assertFalse(DurabilityWatch.useBlocked(c, holding()), "non-damageable items have no row");
		assertFalse(DurabilityWatch.useBlocked(c, (com.arcticlauncher.client.Platform) null));
		c.durabilityTiers.add("diamond");
		c.durabilityTiers.add("netherite");
		assertFalse(DurabilityWatch.useBlocked(c, rows), "a bow is no chosen material");
		assertTrue(DurabilityWatch.useBlocked(c, holding(row("Axe", 5, 100, "mainhand", "netherite_axe"))));
	}
}
