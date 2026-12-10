package com.arcticlauncher.client.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RideableHudTest {
	/** {mount max health, jump bar 0/1, your max health plus absorption, your armor}. */
	private static final float[] HORSE = {30f, 1f, 20f, 0f};
	private static final float[] STRIDER = {20f, 0f, 20f, 0f};

	@Test
	void offOrNotMountedShowsNothing() {
		assertFalse(RideableHud.showHunger(false, HORSE));
		assertFalse(RideableHud.showXp(false, HORSE));
		assertFalse(RideableHud.showHunger(true, null));
		assertFalse(RideableHud.showXp(true, null));
	}

	@Test
	void jumpingMountsGetHungerAndXp() {
		assertTrue(RideableHud.showHunger(true, HORSE));
		assertTrue(RideableHud.showXp(true, HORSE));
	}

	@Test
	void mountsWithoutJumpBarKeepTheGamesXpSoOnlyHungerIsAdded() {
		assertTrue(RideableHud.showHunger(true, STRIDER));
		assertFalse(RideableHud.showXp(true, STRIDER));
	}

	@Test
	void hungerSitsAboveEveryRowOfMountHearts() {
		assertEquals(1, RideableHud.mountRows(20f));
		assertEquals(2, RideableHud.mountRows(30f));
		// The game rounds (max health + 0.5) / 2 down: 21 health is still 10 hearts, 22 is 11.
		assertEquals(1, RideableHud.mountRows(21f));
		assertEquals(2, RideableHud.mountRows(22f));
		// At most 30 hearts, 3 rows.
		assertEquals(3, RideableHud.mountRows(500f));
		assertEquals(49, RideableHud.hungerAbove(20f));
		assertEquals(59, RideableHud.hungerAbove(30f));
	}

	@Test
	void playerColumnFollowsTheGamesHeartRows() {
		assertEquals(39, RideableHud.playerAbove(20f, 0));
		assertEquals(49, RideableHud.playerAbove(20f, 5));
		// 40 health plus absorption: 2 rows, 10 apart.
		assertEquals(49, RideableHud.playerAbove(40f, 0));
		// 60: 3 rows squeezed to 9 apart.
		assertEquals(57, RideableHud.playerAbove(60f, 0));
	}

	@Test
	void xpBarMovesJustAboveTheTallerColumn() {
		// A 15-heart horse: hunger starts 59 up; the bar (29 up in the game) ends a pixel below it.
		assertEquals(36, RideableHud.xpShift(HORSE));
		// A 10-heart mount, you with 3 heart rows and armor (67 up): your column is the taller one.
		assertEquals(67 + 6 - 29, RideableHud.xpShift(new float[] {20f, 1f, 60f, 5f}));
	}
}
