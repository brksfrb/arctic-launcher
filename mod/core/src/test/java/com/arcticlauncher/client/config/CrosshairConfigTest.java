package com.arcticlauncher.client.config;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CrosshairConfigTest {
	@Test
	void slotsSaveAndRestoreIndependently() {
		CrosshairConfig c = new CrosshairConfig();
		c.ensureSlots();
		c.style = "cross";
		c.size = 9;
		c.color = 0xFFF87171;
		c.selectSlot(1);
		assertEquals("dot", c.style);
		c.style = "circle";
		c.size = 4;
		c.selectSlot(2);
		assertEquals("custom", c.style);
		c.clearGrid();
		c.setGridPixel(7, 7, true);
		assertTrue(c.gridPixel(7, 7));
		assertFalse(c.gridPixel(0, 0));
		c.selectSlot(0);
		assertEquals("cross", c.style);
		assertEquals(9, c.size);
		assertEquals(0xFFF87171, c.color);
		c.selectSlot(1);
		assertEquals("circle", c.style);
		assertEquals(4, c.size);
		c.selectSlot(2);
		assertTrue(c.gridPixel(7, 7));
	}
}
