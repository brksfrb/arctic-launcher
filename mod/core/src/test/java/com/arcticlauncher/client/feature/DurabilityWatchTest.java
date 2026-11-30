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
	private static Object[] row(String name, int left, int max, String slot, String tier) {
		return new Object[] {name, left, max, slot, tier};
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
	void materialFilter() {
		assertEquals("diamond", DurabilityWatch.tierOf("diamond_pickaxe"));
		assertEquals("netherite", DurabilityWatch.tierOf("netherite_chestplate"));
		assertEquals("other", DurabilityWatch.tierOf("iron_sword"));
		assertEquals("other", DurabilityWatch.tierOf("golden_diamond")); // only a prefix counts
		assertEquals("other", DurabilityWatch.tierOf(null));
		assertTrue(DurabilityWatch.watched("other", false));
		assertFalse(DurabilityWatch.watched("other", true));
		assertTrue(DurabilityWatch.watched("diamond", true));
		assertTrue(DurabilityWatch.watched("netherite", true));
		assertFalse(DurabilityWatch.watched(null, true));
	}

	@Test
	void oldConfigsKeepTenPercentAndDoNotBlock() {
		ClientConfig c = new ClientConfig();
		assertTrue(c.durabilityWarning);
		assertEquals(10, c.durabilityPercent);
		assertFalse(c.durabilityBlockUse);
		assertFalse(c.durabilityDiamondOnly);
	}

	@Test
	void warnsOnceUntilRepaired() {
		ClientConfig c = new ClientConfig();
		DurabilityWatch watch = new DurabilityWatch();
		List<Object[]> rows = holding(row("Pick", 5, 100, "mainhand", "iron"));
		assertEquals(1, watch.scan(rows, c).size());
		assertEquals(0, watch.scan(rows, c).size(), "same item, no second pop-up");
		rows.set(0, row("Pick", 4, 100, "mainhand", "iron"));
		assertEquals(0, watch.scan(rows, c).size(), "still low as it wears");
		rows.set(0, row("Pick", 100, 100, "mainhand", "iron"));
		assertEquals(0, watch.scan(rows, c).size(), "repaired");
		rows.set(0, row("Pick", 9, 100, "mainhand", "iron"));
		assertEquals(1, watch.scan(rows, c).size(), "low again after the repair");
	}

	@Test
	void popupUsesThePercentAndTheFilter() {
		ClientConfig c = new ClientConfig();
		List<Object[]> rows = holding(row("Pick", 20, 100, "mainhand", "other"), row("Helmet", 20, 100, "head", "diamond"));
		assertEquals(0, new DurabilityWatch().scan(rows, c).size(), "20% is above the default 10%");
		c.durabilityPercent = 20;
		assertEquals(2, new DurabilityWatch().scan(rows, c).size());
		c.durabilityDiamondOnly = true;
		List<Object[]> fresh = new DurabilityWatch().scan(rows, c);
		assertEquals(1, fresh.size());
		assertEquals("Helmet", fresh.get(0)[0]);
	}

	@Test
	void itemsScopeIgnoresDiamondOnly() {
		ClientConfig c = new ClientConfig();
		c.durabilityPercent = 20;
		c.durabilityDiamondOnly = true;
		c.durabilityScope = DurabilityWatch.SCOPE_ITEMS;
		c.durabilityItems = "iron_sword";
		List<Object[]> rows = new java.util.ArrayList<>();
		rows.add(new Object[] {"Sword", 20, 100, "mainhand", "other", "iron_sword"});
		assertEquals(1, new DurabilityWatch().scan(rows, c).size());
	}

	@Test
	void useBlockOnlyForTheHeldItemBelowTheThreshold() {
		ClientConfig c = new ClientConfig();
		List<Object[]> rows = holding(row("Sword", 5, 100, "mainhand", "other"));
		assertFalse(DurabilityWatch.useBlocked(c, rows), "off by default");
		c.durabilityBlockUse = true;
		assertTrue(DurabilityWatch.useBlocked(c, rows));
		c.durabilityWarning = false;
		assertFalse(DurabilityWatch.useBlocked(c, rows), "the tile is the master switch");
		c.durabilityWarning = true;
		assertFalse(DurabilityWatch.useBlocked(c, holding(row("Sword", 11, 100, "mainhand", "other"))));
		assertFalse(DurabilityWatch.useBlocked(c, holding(row("Helmet", 1, 100, "head", "diamond"))), "armor is never blocked");
		assertFalse(DurabilityWatch.useBlocked(c, holding(row("Shield", 1, 100, "offhand", "other"))));
		assertFalse(DurabilityWatch.useBlocked(c, holding()), "non-damageable items have no row");
		assertFalse(DurabilityWatch.useBlocked(c, (com.arcticlauncher.client.Platform) null));
		c.durabilityDiamondOnly = true;
		assertFalse(DurabilityWatch.useBlocked(c, rows), "iron ignored by the filter");
		assertTrue(DurabilityWatch.useBlocked(c, holding(row("Axe", 5, 100, "mainhand", "netherite"))));
	}

	private static Object[] held(String path, int left) {
		return new Object[] {path, left, 100, "mainhand", DurabilityWatch.tierOf(path), path};
	}

	@Test
	void kindsOfItems() {
		assertEquals(DurabilityWatch.TOOL, DurabilityWatch.kinds("iron_pickaxe"));
		assertEquals(DurabilityWatch.WEAPON, DurabilityWatch.kinds("diamond_sword"));
		assertEquals(DurabilityWatch.WEAPON, DurabilityWatch.kinds("bow"));
		assertEquals(DurabilityWatch.WEAPON, DurabilityWatch.kinds("iron_spear"));
		assertEquals(DurabilityWatch.WEAPON, DurabilityWatch.kinds("netherite_spear"));
		assertEquals(DurabilityWatch.TOOL | DurabilityWatch.WEAPON, DurabilityWatch.kinds("iron_axe"));
		assertEquals(DurabilityWatch.ARMOR, DurabilityWatch.kinds("netherite_boots"));
		assertEquals(DurabilityWatch.OTHER, DurabilityWatch.kinds("shield"));
		assertEquals(DurabilityWatch.OTHER, DurabilityWatch.kinds(null));
	}

	@Test
	void scopeByTypeAndByItem() {
		ClientConfig c = new ClientConfig();
		assertTrue(DurabilityWatch.inScope("shield", c), "all items by default");
		c.durabilityScope = DurabilityWatch.SCOPE_TYPES;
		c.durabilityArmor = false;
		c.durabilityOther = false;
		assertTrue(DurabilityWatch.inScope("iron_sword", c));
		assertTrue(DurabilityWatch.inScope("iron_pickaxe", c));
		assertFalse(DurabilityWatch.inScope("iron_helmet", c));
		assertFalse(DurabilityWatch.inScope("shield", c));
		c.durabilityWeapons = false;
		assertFalse(DurabilityWatch.inScope("iron_sword", c));
		assertTrue(DurabilityWatch.inScope("iron_axe", c), "an axe is also a tool");
		c.durabilityScope = DurabilityWatch.SCOPE_ITEMS;
		c.durabilityItems = "Minecraft:Diamond_Sword, bow";
		assertTrue(DurabilityWatch.inScope("diamond_sword", c));
		assertTrue(DurabilityWatch.inScope("bow", c));
		assertFalse(DurabilityWatch.inScope("iron_sword", c));
		assertFalse(DurabilityWatch.inScope(null, c));
		c.durabilityBlockUse = true;
		assertTrue(DurabilityWatch.useBlocked(c, holding(held("bow", 3))));
		assertFalse(DurabilityWatch.useBlocked(c, holding(held("iron_sword", 3))));
		assertEquals(0, new DurabilityWatch().scan(holding(held("iron_sword", 3)), c).size(), "no pop-up for unlisted items");
	}

	@Test
	void onceBlocksOnePressThenLetsTheNextThrough() {
		ClientConfig c = new ClientConfig();
		c.durabilityBlockUse = true;
		c.durabilityBlockMode = DurabilityWatch.MODE_ONCE;
		DurabilityWatch.Guard g = new DurabilityWatch.Guard();
		List<Object[]> rows = holding(held("iron_sword", 5));
		assertTrue(g.decide(c, rows, true, 1000));
		assertTrue(g.decide(c, rows, true, 1050), "same held press");
		assertTrue(g.decide(c, rows, false, 1100));
		assertFalse(g.decide(c, rows, true, 2000), "the next click goes through");
		assertFalse(g.decide(c, rows, true, 2050));
		assertFalse(g.decide(c, rows, true, 9000), "stays through while the item is the same");
		assertFalse(g.decide(c, holding(), true, 9100), "swapped away");
		assertTrue(g.decide(c, rows, true, 9200), "armed again");
	}

	@Test
	void timedBlocksForNSecondsFromTheFirstClick() {
		ClientConfig c = new ClientConfig();
		c.durabilityBlockUse = true;
		c.durabilityBlockMode = DurabilityWatch.MODE_TIMED;
		c.durabilityBlockSeconds = 3;
		DurabilityWatch.Guard g = new DurabilityWatch.Guard();
		List<Object[]> rows = holding(held("iron_sword", 5));
		assertTrue(g.decide(c, rows, false, 0), "asking before any click starts nothing");
		assertTrue(g.decide(c, rows, true, 10_000));
		assertTrue(g.decide(c, rows, true, 12_900));
		assertFalse(g.decide(c, rows, true, 13_000));
		assertFalse(g.decide(c, rows, true, 99_000));
		c.durabilityBlockSeconds = 500;
		assertEquals(60, DurabilityWatch.clampSeconds(c.durabilityBlockSeconds));
	}

	@Test
	void fullBlocksEveryClick() {
		ClientConfig c = new ClientConfig();
		c.durabilityBlockUse = true;
		DurabilityWatch.Guard g = new DurabilityWatch.Guard();
		List<Object[]> rows = holding(held("iron_sword", 5));
		for (long t = 0; t < 100_000; t += 5000) {
			assertTrue(g.decide(c, rows, true, t));
		}
	}
}
