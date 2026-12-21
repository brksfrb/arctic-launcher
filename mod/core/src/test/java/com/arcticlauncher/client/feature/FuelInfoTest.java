package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Lang;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class FuelInfoTest {
	private static final String MUTED = "\u0001";
	private static final int COAL = 1600;
	private static final int STICK = 100;

	@BeforeAll
	static void english() {
		Lang.init(null, "en");
	}

	private static String[] none() {
		return new String[0];
	}

	// --- time ---

	@Test
	void timeRoundsUpToWholeSecondsAndDropsZeroParts() {
		assertEquals("0s", FuelInfo.timeText(0));
		assertEquals("0s", FuelInfo.timeText(-5));
		assertEquals("1s", FuelInfo.timeText(1));
		assertEquals("1s", FuelInfo.timeText(20));
		assertEquals("2s", FuelInfo.timeText(21));
		assertEquals("20s", FuelInfo.timeText(400));
		assertEquals("1m", FuelInfo.timeText(1200));
		assertEquals("1m 40s", FuelInfo.timeText(2000));
		assertEquals("1h", FuelInfo.timeText(72000));
		assertEquals("1h 5m 3s", FuelInfo.timeText((3600 + 5 * 60 + 3) * 20L));
		assertEquals("1h 3s", FuelInfo.timeText((3600 + 3) * 20L));
	}

	// --- counts ---

	@Test
	void countsInStacksAndItems() {
		assertEquals("0 items", FuelInfo.countText(0, false));
		assertEquals("1 item", FuelInfo.countText(1, false));
		assertEquals("63 items", FuelInfo.countText(63, false));
		assertEquals("1 stack", FuelInfo.countText(64, false));
		assertEquals("1 stack and 1 item", FuelInfo.countText(65, false));
		assertEquals("1 stack and 33 items", FuelInfo.countText(97, false));
		assertEquals("2 stacks", FuelInfo.countText(128, false));
		assertEquals("2 stacks and 2 items", FuelInfo.countText(130, false));
	}

	@Test
	void shiftShowsTheRawCount() {
		assertEquals("97 items", FuelInfo.countText(97, true));
		assertEquals("64 items", FuelInfo.countText(64, true));
		assertEquals("1 item", FuelInfo.countText(1, true));
	}

	// --- furnace flame ---

	@Test
	void flameCountsTheBurningFuelAndTheFuelSlot() {
		// 1000 ticks left + 1 coal (1600) = 2600 ticks = 13 items (200 each); 13 * 200 = 2600.
		String[] lines = FuelInfo.flameLines(false, 1000, COAL, 1, 0, 0, 0, false);
		assertArrayEquals(new String[] {"Can smelt: 13 items", "Burns for: 2m 10s"}, lines);
	}

	@Test
	void flameShowsStacksAndTheShiftHint() {
		// 97 items: 8 coal = 12800 ticks = 64 items; + 33 * 200 = 6600 in the flame.
		String[] lines = FuelInfo.flameLines(false, 6600, COAL, 8, 0, 0, 0, false);
		assertEquals("Can smelt: 1 stack and 33 items", lines[0]);
		assertEquals("Burns for: 16m 10s", lines[1]);
		assertEquals(MUTED + "Hold Shift for the exact count", lines[2]);
		assertEquals(3, lines.length);
	}

	@Test
	void flameWithShiftShowsRawItemsAndNoHint() {
		String[] lines = FuelInfo.flameLines(false, 6600, COAL, 8, 0, 0, 0, true);
		assertArrayEquals(new String[] {"Can smelt: 97 items", "Burns for: 16m 10s"}, lines);
	}

	@Test
	void smokerAndBlastFurnaceKeepTheItemsPerFuelAndHalveTheTime() {
		// A smoker's flame counts in half units: coal gives 800, an item takes 100: 8 items, 40 s (not 80).
		assertEquals(800, FuelInfo.burnUnits(COAL, true));
		assertEquals(COAL, FuelInfo.burnUnits(COAL, false));
		String[] furnace = FuelInfo.flameLines(false, 0, COAL, 1, 0, 200, 1, false);
		String[] smoker = FuelInfo.flameLines(true, 0, COAL, 1, 0, 100, 1, false);
		assertArrayEquals(new String[] {"Can smelt: 8 items", "Burns for: 1m 20s"}, furnace);
		assertArrayEquals(new String[] {"Can smelt: 8 items", "Burns for: 40s"}, smoker);
	}

	@Test
	void unsyncedCookTimeFallsBackToTheKindsDefault() {
		assertEquals(200, FuelInfo.cookTicks(false, 0, 0, 1));
		assertEquals(100, FuelInfo.cookTicks(true, 0, 0, 1));
		assertEquals(100, FuelInfo.cookTicks(true, -1, 0, 1));
		assertEquals(300, FuelInfo.cookTicks(false, 300, 0, 1));
		// a datapack recipe that takes 300 ticks: 1600 / 300 = 5 items
		assertEquals("Can smelt: 5 items", FuelInfo.flameLines(false, 0, COAL, 1, 0, 300, 1, false)[0]);
		// a blast furnace with nothing synced yet
		assertEquals("Can smelt: 8 items", FuelInfo.flameLines(true, 0, COAL, 1, 0, 0, 0, false)[0]);
	}

	@Test
	void smokerWithTheGamesNoRecipeFallbackOf200UsesItsOwnDefault() {
		// The game syncs 200 for every furnace kind with an empty or recipe-less input slot.
		assertEquals(100, FuelInfo.cookTicks(true, 200, 0, 0));
		assertEquals(100, FuelInfo.cookTicks(true, 200, 0, 1));
		assertEquals(200, FuelInfo.cookTicks(false, 200, 0, 0));
		// coal in a smoker / blast furnace with an empty input: 8 items, not 4
		assertEquals("Can smelt: 8 items", FuelInfo.flameLines(true, 0, COAL, 1, 0, 200, 0, false)[0]);
		assertEquals("Can smelt: 8 items", FuelInfo.flameLines(true, 0, COAL, 1, 0, 200, 1, false)[0]);
		assertArrayEquals(new String[] {"Current item: 5s"}, FuelInfo.arrowLines(true, 0, 200, 1, true));
	}

	@Test
	void smokerWithAnActiveRecipeTrustsTheSyncedTime() {
		assertEquals(100, FuelInfo.cookTicks(true, 100, 10, 1));
		assertEquals(100, FuelInfo.cookTicks(true, 100, 0, 1));
		// a datapack recipe taking 200 that is cooking right now
		assertEquals(200, FuelInfo.cookTicks(true, 200, 40, 1));
		// a stale total from an emptied slot is ignored
		assertEquals(100, FuelInfo.cookTicks(true, 300, 40, 0));
		assertArrayEquals(new String[] {"Current item: 4s"}, FuelInfo.arrowLines(true, 20, 100, 1, true));
	}

	@Test
	void flameCountsProgressAlreadyMadeOnTheCurrentItem() {
		// 150 ticks left, 100 of 200 already cooked: 250 / 200 = 1 item; without progress 0.
		assertEquals("Can smelt: 1 item", FuelInfo.flameLines(false, 150, 0, 0, 100, 200, 1, false)[0]);
		assertEquals("Can smelt less than 1 item", FuelInfo.flameLines(false, 150, 0, 0, 0, 200, 1, false)[0]);
	}

	@Test
	void flameWithLessThanOneItemSaysSo() {
		String[] lines = FuelInfo.flameLines(false, 150, 0, 0, 0, 0, 0, false);
		assertEquals("Can smelt less than 1 item", lines[0]);
		assertEquals("Burns for: 8s", lines[1]);
	}

	@Test
	void flameOnlyBurningFuelCounts() {
		assertEquals("Can smelt: 5 items", FuelInfo.flameLines(false, 1000, 0, 0, 0, 0, 0, false)[0]);
		// a non-fuel in the fuel slot (burn time 0) adds nothing
		assertEquals("Can smelt: 5 items", FuelInfo.flameLines(false, 1000, 0, 16, 0, 0, 0, false)[0]);
	}

	@Test
	void flameIsEmptyWithNothingToBurn() {
		assertArrayEquals(none(), FuelInfo.flameLines(false, 0, COAL, 0, 0, 0, 0, false));
		assertArrayEquals(none(), FuelInfo.flameLines(false, 0, 0, 0, 0, 0, 0, true));
		assertArrayEquals(none(), FuelInfo.flameLines(true, -4, -1, -3, 0, 0, 0, false));
	}

	@Test
	void flameHandlesHugeFuelStacksWithoutOverflow() {
		// 64 lava buckets (20000 each) in a furnace: 1_280_000 ticks = 6400 items.
		String[] lines = FuelInfo.flameLines(false, 0, 20000, 64, 0, 0, 0, false);
		assertEquals("Can smelt: 100 stacks", lines[0]);
		assertEquals("Burns for: 17h 46m 40s", lines[1]);
		assertEquals(6400, FuelInfo.itemsFor(FuelInfo.totalBurn(0, 20000, 64, false), 200));
		assertEquals(Integer.MAX_VALUE * 2L, FuelInfo.totalBurn(Integer.MAX_VALUE, Integer.MAX_VALUE, 1, false));
	}

	// --- furnace arrow ---

	@Test
	void arrowShowsTheCurrentItemAndTheWholeStack() {
		// 50 ticks done of 200: 150 left = 8 s; 10 items: 8 s + 9 * 10 s = 98 s
		String[] lines = FuelInfo.arrowLines(false, 50, 200, 10, true);
		assertArrayEquals(new String[] {"Current item: 8s", "All 10 items: 1m 38s"}, lines);
	}

	@Test
	void arrowWithOneItemShowsOneLine() {
		assertArrayEquals(new String[] {"Current item: 10s"}, FuelInfo.arrowLines(false, 0, 200, 1, true));
		assertArrayEquals(new String[] {"Current item: 5s"}, FuelInfo.arrowLines(false, 100, 200, 1, true));
	}

	@Test
	void arrowIdleWithInputShowsAFullItem() {
		assertArrayEquals(new String[] {"Current item: 10s", "All 64 items: 10m 40s"}, FuelInfo.arrowLines(false, 0, 200, 64, true));
	}

	@Test
	void smokerAndBlastFurnaceSmeltTwiceAsFast() {
		assertArrayEquals(new String[] {"Current item: 5s", "All 64 items: 5m 20s"}, FuelInfo.arrowLines(true, 0, 100, 64, true));
		// before the first item syncs the kind's default is used
		assertArrayEquals(new String[] {"Current item: 5s"}, FuelInfo.arrowLines(true, 0, 0, 1, true));
		assertArrayEquals(new String[] {"Current item: 10s"}, FuelInfo.arrowLines(false, 0, 0, 1, true));
	}

	@Test
	void arrowWithoutFuelSaysSo() {
		String[] lines = FuelInfo.arrowLines(false, 0, 200, 3, false);
		assertEquals(3, lines.length);
		assertEquals(MUTED + "Out of fuel", lines[2]);
	}

	@Test
	void arrowIsEmptyWhenNothingSmelts() {
		assertArrayEquals(none(), FuelInfo.arrowLines(false, 0, 200, 0, true));
		assertArrayEquals(none(), FuelInfo.arrowLines(true, 0, 0, 0, false));
	}

	@Test
	void arrowKeepsShowingWhileTheLastItemFinishes() {
		// the input stack is gone but progress remains (a modded furnace): still the item's time
		assertArrayEquals(new String[] {"Current item: 5s"}, FuelInfo.arrowLines(false, 100, 200, 0, true));
		// progress past the total never goes negative
		assertArrayEquals(new String[] {"Current item: 0s"}, FuelInfo.arrowLines(false, 250, 200, 1, true));
	}

	// --- brewing stand ---

	@Test
	void blazeBarCountsChargeAndPowder() {
		assertEquals(20, FuelInfo.brewsFor(0, 1));
		assertEquals(41, FuelInfo.brewsFor(1, 2));
		assertEquals(1280 + 20, FuelInfo.brewsFor(20, 64));
		String[] lines = FuelInfo.brewFuelLines(12, 3);
		assertEquals("Fuel for 72 brews", lines[0]);
		assertEquals(MUTED + "Charge 12/20 + 3 blaze powder", lines[1]);
	}

	@Test
	void blazeBarSingularAndEmpty() {
		assertEquals("Fuel for 1 brew", FuelInfo.brewFuelLines(1, 0)[0]);
		assertArrayEquals(none(), FuelInfo.brewFuelLines(0, 0));
		assertArrayEquals(none(), FuelInfo.brewFuelLines(-3, -1));
		assertEquals("Fuel for 20 brews", FuelInfo.brewFuelLines(0, 1)[0]);
	}

	@Test
	void brewingArrowShowsTheTimeLeft() {
		assertArrayEquals(new String[] {"Time left: 20s"}, FuelInfo.brewArrowLines(400));
		assertArrayEquals(new String[] {"Time left: 10s"}, FuelInfo.brewArrowLines(200));
		assertArrayEquals(new String[] {"Time left: 1s"}, FuelInfo.brewArrowLines(1));
		assertArrayEquals(none(), FuelInfo.brewArrowLines(0));
		assertArrayEquals(none(), FuelInfo.brewArrowLines(-1));
	}

	// --- item tooltip ---

	@Test
	void tooltipFormatsWholeAndFractionalFuels() {
		assertEquals("Smelts 8 items", FuelInfo.tooltipLine(1600));
		assertEquals("Smelts 1 item", FuelInfo.tooltipLine(200));
		assertEquals("Smelts 100 items", FuelInfo.tooltipLine(20000));
		assertEquals("Smelts 12 items", FuelInfo.tooltipLine(2400));
		// sticks 100 ticks, wooden slabs 150, wool 100, carpet 67, 50 for a button
		assertEquals("Smelts 0.5 items", FuelInfo.tooltipLine(STICK));
		assertEquals("Smelts 0.75 items", FuelInfo.tooltipLine(150));
		assertEquals("Smelts 1.5 items", FuelInfo.tooltipLine(300));
		assertEquals("Smelts 0.25 items", FuelInfo.tooltipLine(50));
		assertEquals("Smelts 1.25 items", FuelInfo.tooltipLine(250));
		assertEquals("Smelts 0.34 items", FuelInfo.tooltipLine(67));
		assertEquals("Smelts 0.01 items", FuelInfo.tooltipLine(1));
		assertEquals("Smelts 0.05 items", FuelInfo.tooltipLine(10));
	}

	@Test
	void tooltipIsAbsentForNonFuel() {
		assertNull(FuelInfo.tooltipLine(0));
		assertNull(FuelInfo.tooltipLine(-100));
		assertNull(FuelInfo.smeltsText(0));
	}

	@Test
	void decimalsDropTrailingZeros() {
		assertEquals("0.5", FuelInfo.decimal(50));
		assertEquals("0.05", FuelInfo.decimal(5));
		assertEquals("2", FuelInfo.decimal(200));
		assertEquals("2.05", FuelInfo.decimal(205));
		assertEquals("2.5", FuelInfo.decimal(250));
		assertEquals("12.34", FuelInfo.decimal(1234));
	}

	// --- hover regions ---

	@Test
	void furnaceRegionsAreTheFlameAndTheArrow() {
		assertEquals(FuelInfo.FLAME, FuelInfo.furnaceHit(56, 36));
		assertEquals(FuelInfo.FLAME, FuelInfo.furnaceHit(69, 49));
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(70, 36));
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(56, 50));
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(55, 40));
		assertEquals(FuelInfo.ARROW, FuelInfo.furnaceHit(79, 34));
		assertEquals(FuelInfo.ARROW, FuelInfo.furnaceHit(102, 49));
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(103, 40));
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(90, 50));
		// the slots next to them are not hovers
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(56 + 8, 17 + 8));
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(116 + 8, 35 + 8));
		assertEquals(FuelInfo.NONE, FuelInfo.furnaceHit(-1, -1));
	}

	@Test
	void brewingRegionsAreTheBlazeBarAndTheArrow() {
		assertEquals(FuelInfo.BREW_FUEL, FuelInfo.brewingHit(60, 44));
		assertEquals(FuelInfo.BREW_FUEL, FuelInfo.brewingHit(77, 47));
		assertEquals(FuelInfo.NONE, FuelInfo.brewingHit(78, 44));
		assertEquals(FuelInfo.NONE, FuelInfo.brewingHit(59, 44));
		assertEquals(FuelInfo.BREW_ARROW, FuelInfo.brewingHit(97, 16));
		assertEquals(FuelInfo.BREW_ARROW, FuelInfo.brewingHit(105, 43));
		assertEquals(FuelInfo.NONE, FuelInfo.brewingHit(106, 20));
		assertEquals(FuelInfo.NONE, FuelInfo.brewingHit(97, 44));
		// the ingredient slot (79, 17) is no hover
		assertEquals(FuelInfo.NONE, FuelInfo.brewingHit(79 + 8, 17 + 8));
	}

	// --- the switch ---

	@Test
	void switchedOffShowsNothing() {
		assertArrayEquals(none(), FuelInfo.furnaceText(false, FuelInfo.FLAME, false, false, 1000, COAL, 8, 0, 200, 4));
		assertArrayEquals(none(), FuelInfo.furnaceText(false, FuelInfo.ARROW, false, false, 1000, COAL, 8, 50, 200, 4));
		assertArrayEquals(none(), FuelInfo.brewingText(false, FuelInfo.BREW_FUEL, 20, 4, 100));
		assertArrayEquals(none(), FuelInfo.brewingText(false, FuelInfo.BREW_ARROW, 20, 4, 100));
		assertNull(FuelInfo.itemLine(false, COAL));
		assertEquals("Smelts 8 items", FuelInfo.itemLine(true, COAL));
		assertNull(FuelInfo.itemLine(true, 0));
	}

	@Test
	void hoverTextFollowsTheRegion() {
		assertEquals("Can smelt: 8 items", FuelInfo.furnaceText(true, FuelInfo.FLAME, false, false, 0, COAL, 1, 0, 200, 0)[0]);
		assertEquals("Current item: 10s", FuelInfo.furnaceText(true, FuelInfo.ARROW, false, false, 0, COAL, 1, 0, 200, 1)[0]);
		assertArrayEquals(none(), FuelInfo.furnaceText(true, FuelInfo.NONE, false, false, 1000, COAL, 8, 0, 200, 4));
		assertArrayEquals(none(), FuelInfo.furnaceText(true, FuelInfo.BREW_FUEL, false, false, 1000, COAL, 8, 0, 200, 4));
		assertEquals("Fuel for 20 brews", FuelInfo.brewingText(true, FuelInfo.BREW_FUEL, 0, 1, 0)[0]);
		assertEquals("Time left: 5s", FuelInfo.brewingText(true, FuelInfo.BREW_ARROW, 0, 0, 100)[0]);
		assertArrayEquals(none(), FuelInfo.brewingText(true, FuelInfo.FLAME, 20, 4, 100));
		// shift reaches the flame text
		assertEquals("Can smelt: 97 items", FuelInfo.furnaceText(true, FuelInfo.FLAME, true, false, 6600, COAL, 8, 0, 200, 0)[0]);
	}

	@Test
	void withoutAClientNothingIsActive() {
		assertTrue(!FuelInfo.active());
		assertTrue(!FuelInfo.tooltipActive());
	}
}
