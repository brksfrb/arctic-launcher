package com.arcticlauncher.legacy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LegacyBorderlessTest {
	@Test
	void borderlessOnlyWhenMaximizedOnWindows() {
		assertTrue(LegacyBorderless.wanted(true, "Windows 11"));
		assertTrue(LegacyBorderless.wanted(true, "Windows 10"));
		assertFalse(LegacyBorderless.wanted(false, "Windows 11"));
		assertFalse(LegacyBorderless.wanted(true, "Linux"));
		assertFalse(LegacyBorderless.wanted(true, "Mac OS X"));
		assertFalse(LegacyBorderless.wanted(true, ""));
	}

	@Test
	void borderlessWindowStaysFixedSoLwjglAddsNoSizingFrame() {
		assertFalse(LegacyBorderless.resizable(true, true));
		assertTrue(LegacyBorderless.resizable(true, false));
		assertFalse(LegacyBorderless.resizable(false, false));
	}

	@Test
	void leavingFullscreenRestoresTheScreenWhenBorderlessElseTheOldWindow() {
		assertArrayEquals(new int[] {2560, 1440}, LegacyBorderless.windowedSize(true, 854, 480, 2560, 1440));
		assertArrayEquals(new int[] {854, 480}, LegacyBorderless.windowedSize(false, 854, 480, 2560, 1440));
		// No usable desktop mode: keep the game's size rather than a 0x0 window.
		assertArrayEquals(new int[] {854, 480}, LegacyBorderless.windowedSize(true, 854, 480, 0, 0));
	}
}
