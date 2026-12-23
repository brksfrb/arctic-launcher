package com.arcticlauncher.client.gfx;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MenuFontShiftTest {
	@Test
	void shiftNeverReachesPastTheAtlasEdge() {
		assertEquals(0, MenuFont.atlasShift(0, 3));
		assertEquals(2, MenuFont.atlasShift(2, 3));
		assertEquals(1, MenuFont.atlasShift(16, 1));
		assertEquals(0, MenuFont.atlasShift(16, 0));
	}
}
