package com.arcticlauncher.client.packs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GalleryPictureTest {
	private static final String THUMB = "https://cdn.modrinth.com/data/x/images/a_350.webp";
	private static final String RAW = "https://cdn.modrinth.com/data/x/images/a.png";

	@Test
	void prefersTheOriginalWhenAllowed() {
		assertEquals(RAW, PackBrowser.pick(RAW, THUMB));
	}

	@Test
	void fallsBackToTheThumbnail() {
		assertEquals(THUMB, PackBrowser.pick("", THUMB));
		assertEquals(THUMB, PackBrowser.pick(null, THUMB));
		assertEquals(THUMB, PackBrowser.pick("https://evil.example/a.png", THUMB));
	}

	@Test
	void smallPicturesStayNearestBigOnesGoLinear() {
		assertFalse(PackIcons.smooth(259, 136));
		assertFalse(PackIcons.smooth(512, 288));
		assertTrue(PackIcons.smooth(1024, 576));
		assertTrue(PackIcons.smooth(300, 600));
	}
}
