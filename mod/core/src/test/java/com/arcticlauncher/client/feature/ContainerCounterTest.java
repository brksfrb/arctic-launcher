package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ContainerCounterTest {
	@Test
	void aggregatesAndSortsDescendingByCount() {
		ContainerCounter.Collector c = new ContainerCounter.Collector();
		c.slot("minecraft:cobblestone", "cobble", 64, 64);
		c.slot("minecraft:diamond", "diamond", 12, 64);
		c.slot("minecraft:cobblestone", "cobble", 32, 64);
		c.slot(null, null, 0, 64);
		c.slot("minecraft:ender_pearl", "pearl", 16, 16);

		ContainerCounter.Summary s = c.build();
		assertEquals(5, s.totalSlots);
		assertEquals(4, s.filledSlots);
		assertEquals(124, s.totalItems);
		assertEquals(3, s.entries.size());
		assertEquals("minecraft:cobblestone", s.entries.get(0).key);
		assertEquals(96, s.entries.get(0).total);
		assertEquals("minecraft:ender_pearl", s.entries.get(1).key);
		assertEquals(16, s.entries.get(1).total);
		assertEquals("minecraft:diamond", s.entries.get(2).key);
		assertEquals(12, s.entries.get(2).total);
	}

	@Test
	void formatsPlainAndStacksCounts() {
		assertEquals("3,456", ContainerCounter.formatCount(3456, 64, false));
		assertEquals("54s", ContainerCounter.formatCount(3456, 64, true));
		assertEquals("1s+12", ContainerCounter.formatCount(76, 64, true));
		assertEquals("2s", ContainerCounter.formatCount(32, 16, true));
		assertEquals("12", ContainerCounter.formatCount(12, 64, true));
		assertEquals("5", ContainerCounter.formatCount(5, 1, true));
	}

	@Test
	void handlesEmptyContainer() {
		ContainerCounter.Collector c = new ContainerCounter.Collector();
		c.slot(null, null, 0, 64);
		ContainerCounter.Summary s = c.build();
		assertTrue(s.entries.isEmpty());
		assertEquals(0, s.filledSlots);
		assertEquals(1, s.totalSlots);
	}
}
