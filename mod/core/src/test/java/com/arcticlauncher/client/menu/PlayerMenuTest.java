package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Which entry of the player menu's wheel the mouse points at. */
class PlayerMenuTest {
	private static final int W = 480;
	private static final int H = 270;

	@Test
	void theFirstEntryIsAtTheTopAndTheRestGoClockwise() {
		assertEquals(0, PlayerMenu.pointed(W / 2.0, H / 2.0 - 90, W, H, 4));
		assertEquals(1, PlayerMenu.pointed(W / 2.0 + 90, H / 2.0, W, H, 4));
		assertEquals(2, PlayerMenu.pointed(W / 2.0, H / 2.0 + 90, W, H, 4));
		assertEquals(3, PlayerMenu.pointed(W / 2.0 - 90, H / 2.0, W, H, 4));
		// Just left of straight up still belongs to the first entry.
		assertEquals(0, PlayerMenu.pointed(W / 2.0 - 10, H / 2.0 - 90, W, H, 4));
	}

	@Test
	void theMiddleAndAnEmptyWheelPointAtNothing() {
		assertEquals(-1, PlayerMenu.pointed(W / 2.0, H / 2.0, W, H, 4));
		assertEquals(-1, PlayerMenu.pointed(W / 2.0 + 20, H / 2.0 + 20, W, H, 4));
		assertEquals(-1, PlayerMenu.pointed(W / 2.0, H / 2.0 - 90, W, H, 0));
		assertEquals(-1, PlayerMenu.pointed(-1, -1, W, H, 4));
	}

	@Test
	void aSingleEntryTakesTheWholeRing() {
		assertEquals(0, PlayerMenu.pointed(W / 2.0, H / 2.0 + 90, W, H, 1));
		assertEquals(0, PlayerMenu.pointed(W / 2.0 - 90, H / 2.0, W, H, 1));
	}

	@Test
	void releaseChoosesTheActionOnce() {
		PlayerMenu.Selection selection = new PlayerMenu.Selection();
		double x = W / 2.0 + 90;
		double y = H / 2.0;
		assertEquals(1, selection.highlight(x, y, W, H, 4));
		assertEquals(1, selection.release(x, y, W, H, 4));
		assertEquals(-1, selection.release(x, y, W, H, 4));
	}

	@Test
	void returningToTheDeadZoneCancelsEvenBetweenFrames() {
		PlayerMenu.Selection selection = new PlayerMenu.Selection();
		assertEquals(1, selection.highlight(W / 2.0 + 90, H / 2.0, W, H, 4));
		assertEquals(-1, selection.release(W / 2.0 + 5, H / 2.0, W, H, 4));
	}

	@Test
	void escapeCancelsTheHoldAndIgnoresTheLaterRelease() {
		PlayerMenu.Selection selection = new PlayerMenu.Selection();
		double x = W / 2.0;
		double y = H / 2.0 - 90;
		assertEquals(0, selection.highlight(x, y, W, H, 4));
		selection.cancel();
		assertEquals(-1, selection.highlight(x, y, W, H, 4));
		assertEquals(-1, selection.release(x, y, W, H, 4));
	}

	@Test
	void aTapBeforeTheFirstFrameCannotChooseAnAction() {
		PlayerMenu.Selection selection = new PlayerMenu.Selection();
		assertEquals(-1, selection.release(W / 2.0, H / 2.0 - 90, W, H, 4));
	}
}
