package com.arcticlauncher.client.style;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StyleAccentTest {
	@Test
	void zeroRestoresSameStyleInstance() {
		assertSame(Style.ARCTIC, Style.ARCTIC.withAccent(0));
		assertSame(Style.D4, Style.D4.withAccent(0xFF000000));
	}

	@Test
	void customAccentPreservesArcticIdentityChromeAndAdjustsContrastInk() {
		Style rose = Style.D4.withAccent(0xFFFB7185);
		assertTrue(rose.isArctic());
		assertTrue(rose.menuChrome);
		assertEquals(0xFFFB7185, rose.accent);
		assertEquals(0xFF061523, rose.onAccent);

		Style deepViolet = Style.D4.withAccent(0xFF3B1D8F);
		assertEquals(0xFFF5FAFF, deepViolet.onAccent);
		assertEquals(0xFF3B1D8F, deepViolet.accent);
	}
}
