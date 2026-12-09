package com.arcticlauncher.client.ui;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ScrollTest {
	@Test void wheelPreservesCombinedAndPartialNotches() {
		Scroll scroll = new Scroll(0, 0, 100, 100, 100);
		scroll.extendTo(500); scroll.settle();
		assertTrue(scroll.wheel(50, 50, -3)); scroll.finishGlide();
		assertEquals(160, scroll.offset());
		assertTrue(scroll.wheel(50, 50, 0.5)); scroll.finishGlide();
		assertEquals(150, scroll.offset());
		assertFalse(scroll.wheel(50, 50, 0));
		assertFalse(scroll.wheel(150, 50, -1));
		assertEquals(150, scroll.offset());
	}
	@Test void draggingKeepsGrabPointAndClampsOutsideTrack() {
		Scroll scroll = new Scroll(10, 20, 110, 120, 0); scroll.extendTo(420); scroll.settle();
		Widget bar = scroll.bar();
		assertTrue(bar.click(113, 25, 0)); assertEquals(0, scroll.offset());
		assertTrue(bar.drag(500, 90, 0)); assertTrue(scroll.offset() > 200);
		bar.drag(500, 1000, 0); assertEquals(304, scroll.offset());
		bar.release(500, 1000, 0); assertFalse(bar.drag(113, 20, 0));
		assertEquals(304, scroll.offset());
		assertTrue(bar.click(113, 22, 0)); assertEquals(0, scroll.offset());
	}
	@Test void noOverflowAndRightClickDoNotScroll() {
		Scroll scroll = new Scroll(0, 0, 100, 100, 0);
		assertFalse(scroll.bar().contains(103, 20));
		scroll.extendTo(300); assertFalse(scroll.bar().click(103, 50, 1));
		assertEquals(0, scroll.offset()); assertTrue(scroll.wheel(50, 50, -1)); scroll.finishGlide();
		assertEquals(20, scroll.offset());
	}

	@Test void itemsKeepTheirRowWhileScrollingAndContentHeightCounts() {
		Scroll scroll = new Scroll(0, 10, 100, 110, 0);
		Widget[] rows = new Widget[10];
		for (int i = 0; i < rows.length; i++) {
			rows[i] = new Widget() {
				@Override protected void draw(com.arcticlauncher.client.gfx.Gfx g, com.arcticlauncher.client.style.Style s, int mx, int my, float dt) {}
			};
			rows[i].bounds(0, 10 + i * 30, 90, 26);
			scroll.add(rows[i]);
		}
		scroll.settle();
		assertTrue(scroll.wheel(50, 50, -100)); scroll.finishGlide();
		assertEquals(10 + 9 * 30 + 26 - 110 + 4, scroll.offset());
		for (int i = 0; i < rows.length; i++) {
			assertEquals(10 + i * 30 - scroll.offset(), rows[i].y);
		}
		assertTrue(rows[9].onScreen());
		assertFalse(rows[0].onScreen());
		assertTrue(scroll.wheel(50, 50, 100)); scroll.finishGlide();
		assertEquals(0, scroll.offset());
		assertEquals(10, rows[0].y);
	}

	@Test void boundsSetAfterAddStillKeepTheirRow() {
		Scroll scroll = new Scroll(0, 10, 100, 110, 0);
		Widget w = new Widget() {
			@Override protected void draw(com.arcticlauncher.client.gfx.Gfx g, com.arcticlauncher.client.style.Style s, int mx, int my, float dt) {}
		};
		scroll.add(w);
		w.bounds(0, 300, 90, 20);
		scroll.settle();
		assertTrue(scroll.wheel(50, 50, -100)); scroll.finishGlide();
		assertEquals(300 + 20 - 110 + 4, scroll.offset());
		assertEquals(300 - scroll.offset(), w.y);
	}
}
