package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Gfx;
import java.util.ArrayList;
import java.util.List;

/**
 * Fuel Info: hover the flame or the progress arrow of a furnace, smoker or blast furnace, or the fuel
 * bar or arrow of a brewing stand, to see how much it can still do and for how long; and (optionally)
 * see how many items a fuel smelts in its tooltip.
 *
 * <p>Everything here is plain arithmetic and text on numbers the game already has (the container's
 * synced properties and the fuel lookup the game itself uses), so it runs unchanged on every version.
 * The version adapters read the numbers and call {@link #drawFurnace} / {@link #drawBrewing}.
 */
public final class FuelInfo {
	public static final int TICKS_PER_SECOND = 20;
	public static final int STACK = 64;
	/** Ticks a furnace takes per item. */
	public static final int COOK_TICKS = 200;
	/** Ticks a smoker or blast furnace takes per item (they cook twice as fast). */
	public static final int FAST_COOK_TICKS = 100;
	/** The brewing stand's full brew, in ticks (20 s). */
	public static final int BREW_TICKS = 400;
	/** Brews one blaze powder charges. */
	public static final int BREWS_PER_POWDER = 20;

	/** What a hover is over. */
	public static final int NONE = 0;
	public static final int FLAME = 1;
	public static final int ARROW = 2;
	public static final int BREW_FUEL = 3;
	public static final int BREW_ARROW = 4;

	// Where the game draws each icon, from the top left of the container's panel (all versions:
	// 1.8.9 to 26.x): x, y, width, height. The flame is the 14 x 14 lit sprite, the arrow the 24 x 16 one.
	private static final int[] FLAME_BOX = {56, 36, 14, 14};
	private static final int[] ARROW_BOX = {79, 34, 24, 16};
	// The 18 x 4 blaze bar is hard to hit, so its box is 2 pixels taller above and below.
	private static final int[] BREW_FUEL_BOX = {60, 42, 18, 8};
	// The 9 x 28 arrow pointing down into the bottles.
	private static final int[] BREW_ARROW_BOX = {97, 16, 9, 28};

	/** A line shown muted (grey) rather than white. */
	private static final char MUTED = '\u0001';

	private FuelInfo() {}

	// --- hit tests -------------------------------------------------------------------------------

	private static boolean in(int[] box, int x, int y) {
		return x >= box[0] && y >= box[1] && x < box[0] + box[2] && y < box[1] + box[3];
	}

	/** What the cursor is over in a furnace panel ({@code x}, {@code y} from the panel's top left). */
	public static int furnaceHit(int x, int y) {
		return in(FLAME_BOX, x, y) ? FLAME : in(ARROW_BOX, x, y) ? ARROW : NONE;
	}

	/** What the cursor is over in a brewing stand panel. */
	public static int brewingHit(int x, int y) {
		return in(BREW_FUEL_BOX, x, y) ? BREW_FUEL : in(BREW_ARROW_BOX, x, y) ? BREW_ARROW : NONE;
	}

	// --- arithmetic ------------------------------------------------------------------------------

	/**
	 * Ticks one item takes. The game recomputes the furnace's synced total whenever the input slot
	 * changes, and falls back to 200 for every furnace kind when there is no recipe (also for an empty
	 * slot), so the synced number only means something with an item in the input slot; a smoker or blast
	 * furnace showing 200 while idle is that fallback, not a recipe, and gets its own default (100).
	 * While an item is actually cooking ({@code cookTime > 0}) the synced number is trusted.
	 */
	public static int cookTicks(boolean fast, int synced, int cookTime, int inputCount) {
		int def = fast ? FAST_COOK_TICKS : COOK_TICKS;
		if (synced <= 0 || inputCount <= 0) {
			return def;
		}
		if (fast && synced == COOK_TICKS && cookTime <= 0) {
			return def;
		}
		return synced;
	}

	/**
	 * A fuel's burn time in the unit the furnace counts its flame in. A smoker and a blast furnace burn
	 * fuel twice as fast, and the game halves the burn time it gives them (so the flame counter and the
	 * fuel are in the same unit, and an item still takes the same amount of fuel).
	 */
	public static int burnUnits(int rawBurnTicks, boolean fast) {
		int burn = Math.max(0, rawBurnTicks);
		return fast ? burn / 2 : burn;
	}

	/** Burn ticks in the flame plus every fuel item in the slot. */
	public static long totalBurn(int litTime, int rawBurnTicks, int fuelCount, boolean fast) {
		return (long) Math.max(0, litTime) + (long) burnUnits(rawBurnTicks, fast) * Math.max(0, fuelCount);
	}

	/** Whole items the burn time can smelt. */
	public static long itemsFor(long burnTicks, int cookTicks) {
		return cookTicks <= 0 || burnTicks <= 0 ? 0 : burnTicks / cookTicks;
	}

	/** Brews a blaze charge (0 to 20) and a stack of blaze powder can run. */
	public static long brewsFor(int charge, int powderCount) {
		return (long) Math.max(0, charge) + (long) BREWS_PER_POWDER * Math.max(0, powderCount);
	}

	// --- text ------------------------------------------------------------------------------------

	/** "1m 40s", "6s", "1h 5m": a tick count rounded up to whole seconds, zero parts left out. */
	public static String timeText(long ticks) {
		long seconds = ticks <= 0 ? 0 : (ticks + TICKS_PER_SECOND - 1) / TICKS_PER_SECOND;
		long h = seconds / 3600;
		long m = seconds % 3600 / 60;
		long s = seconds % 60;
		StringBuilder out = new StringBuilder();
		if (h > 0) {
			out.append(Lang.t("mods.fuel_info.hours", h));
		}
		if (m > 0) {
			out.append(out.length() > 0 ? " " : "").append(Lang.t("mods.fuel_info.minutes", m));
		}
		if (s > 0 || out.length() == 0) {
			out.append(out.length() > 0 ? " " : "").append(Lang.t("mods.fuel_info.seconds", s));
		}
		return out.toString();
	}

	/** "33 items", "1 item". */
	public static String itemsText(long items) {
		return Lang.plural("mods.fuel_info.items", items);
	}

	/**
	 * A count of items the way the game's players count: "1 stack and 33 items", "2 stacks", "12 items";
	 * with {@code raw} (Shift), just the number of items.
	 */
	public static String countText(long items, boolean raw) {
		if (raw || items < STACK) {
			return itemsText(items);
		}
		String stacks = Lang.plural("mods.fuel_info.stacks", items / STACK);
		long rest = items % STACK;
		return rest == 0 ? stacks : Lang.t("mods.fuel_info.stacks_and_items", stacks, itemsText(rest));
	}

	/** "0.5", "1.25", "3": a number of hundredths without a trailing zero. */
	static String decimal(long hundredths) {
		long whole = hundredths / 100;
		long frac = hundredths % 100;
		if (frac == 0) {
			return String.valueOf(whole);
		}
		return whole + "." + (frac % 10 == 0 ? String.valueOf(frac / 10) : (frac < 10 ? "0" : "") + frac);
	}

	/** What a fuel of {@code burnTicks} smelts, for its tooltip ("8 items", "0.5 items", "1 item"); null when it is no fuel. */
	public static String smeltsText(int burnTicks) {
		if (burnTicks <= 0) {
			return null;
		}
		if (burnTicks % COOK_TICKS == 0) {
			return itemsText(burnTicks / COOK_TICKS);
		}
		// burnTicks / 200 items = burnTicks / 2 hundredths; never show 0.
		long hundredths = Math.max(1, (burnTicks + 1) / 2);
		return Lang.t("mods.fuel_info.items_fraction", decimal(hundredths));
	}

	/** The tooltip line under a fuel item ("Smelts 8 items"), or null when it is no fuel. */
	public static String tooltipLine(int burnTicks) {
		String smelts = smeltsText(burnTicks);
		return smelts == null ? null : Lang.t("mods.fuel_info.smelts", smelts);
	}

	// --- the hover texts -------------------------------------------------------------------------

	/**
	 * The flame's text: how many items the flame and the fuel slot can still smelt, and for how long.
	 * Empty when there is nothing to burn.
	 */
	public static String[] flameLines(boolean fast, int litTime, int rawBurnTicks, int fuelCount, int cookTime,
			int cookSynced, int inputCount, boolean raw) {
		long burn = totalBurn(litTime, rawBurnTicks, fuelCount, fast);
		if (burn <= 0) {
			return new String[0];
		}
		int total = cookTicks(fast, cookSynced, cookTime, inputCount);
		// Progress already made on the item being cooked is not burned again.
		long done = cookTime > 0 && inputCount > 0 ? Math.min(cookTime, total) : 0;
		long items = itemsFor(burn + done, total);
		List<String> out = new ArrayList<String>();
		out.add(items == 0 ? Lang.t("mods.fuel_info.less_than_one") : Lang.t("mods.fuel_info.can_smelt", countText(items, raw)));
		out.add(Lang.t("mods.fuel_info.burns_for", timeText(burn)));
		if (!raw && items >= STACK) {
			out.add(MUTED + Lang.t("mods.fuel_info.shift_hint"));
		}
		return out.toArray(new String[0]);
	}

	/**
	 * The arrow's text: the time left on the item being smelted and on the whole input stack. Empty when
	 * nothing is smelting and the input slot is empty.
	 */
	public static String[] arrowLines(boolean fast, int cookTime, int cookSynced, int inputCount, boolean fueled) {
		if (cookTime <= 0 && inputCount <= 0) {
			return new String[0];
		}
		int total = cookTicks(fast, cookSynced, cookTime, inputCount);
		long current = cookTime > 0 ? Math.max(0, total - cookTime) : total;
		long items = Math.max(1, inputCount);
		long all = current + (items - 1) * total;
		List<String> out = new ArrayList<String>();
		out.add(Lang.t("mods.fuel_info.current_item", timeText(current)));
		if (items > 1) {
			out.add(Lang.plural("mods.fuel_info.input_stack", items, timeText(all)));
		}
		if (!fueled) {
			out.add(MUTED + Lang.t("mods.fuel_info.no_fuel"));
		}
		return out.toArray(new String[0]);
	}

	/** The blaze bar's text: how many brews the charge and the blaze powder can run. Empty when none. */
	public static String[] brewFuelLines(int charge, int powderCount) {
		long brews = brewsFor(charge, powderCount);
		if (brews <= 0) {
			return new String[0];
		}
		return new String[] {
				Lang.plural("mods.fuel_info.brews_left", brews),
				MUTED + Lang.t("mods.fuel_info.brew_charge", Math.max(0, charge), Math.max(0, powderCount)),
		};
	}

	/** The brewing arrow's text: the time the current brew has left. Empty when nothing brews. */
	public static String[] brewArrowLines(int brewTicks) {
		if (brewTicks <= 0) {
			return new String[0];
		}
		return new String[] {Lang.t("mods.fuel_info.brew_time_left", timeText(brewTicks))};
	}

	// --- drawing ---------------------------------------------------------------------------------

	/** Fuel Info is on (the mod's own switch). */
	public static boolean active() {
		ClientConfig c = ArcticClient.config();
		return c != null && c.fuelInfo;
	}

	/** The fuel line in item tooltips is on. */
	public static boolean tooltipActive() {
		ClientConfig c = ArcticClient.config();
		return c != null && c.fuelInfo && c.fuelInfoTooltip;
	}

	/** Shift is held (either one): the exact count of items instead of stacks. */
	public static boolean shiftHeld() {
		Platform p = ArcticClient.platform();
		return p != null && (p.isKeyDown("key.keyboard.left.shift") || p.isKeyDown("key.keyboard.right.shift"));
	}

	/** The text of a furnace hover ({@code hit}: {@link #furnaceHit}); empty when {@code on} is false. */
	static String[] furnaceText(boolean on, int hit, boolean raw, boolean fast, int litTime, int rawBurnTicks,
			int fuelCount, int cookTime, int cookSynced, int inputCount) {
		if (!on) {
			return new String[0];
		}
		if (hit == FLAME) {
			return flameLines(fast, litTime, rawBurnTicks, fuelCount, cookTime, cookSynced, inputCount, raw);
		}
		if (hit == ARROW) {
			return arrowLines(fast, cookTime, cookSynced, inputCount, litTime > 0 || fuelCount > 0);
		}
		return new String[0];
	}

	/** The text of a brewing stand hover ({@code hit}: {@link #brewingHit}); empty when {@code on} is false. */
	static String[] brewingText(boolean on, int hit, int charge, int powderCount, int brewTicks) {
		if (!on) {
			return new String[0];
		}
		return hit == BREW_FUEL ? brewFuelLines(charge, powderCount)
				: hit == BREW_ARROW ? brewArrowLines(brewTicks) : new String[0];
	}

	/** Draws the flame's or the arrow's text at the cursor. {@code hit}: {@link #furnaceHit}. */
	public static void drawFurnace(Gfx g, int mouseX, int mouseY, int hit, boolean fast, int litTime, int rawBurnTicks,
			int fuelCount, int cookTime, int cookSynced, int inputCount) {
		boolean on = active();
		tooltip(g, mouseX, mouseY, furnaceText(on, hit, on && shiftHeld(), fast, litTime, rawBurnTicks, fuelCount,
				cookTime, cookSynced, inputCount));
	}

	/** Draws the blaze bar's or the brewing arrow's text at the cursor. {@code hit}: {@link #brewingHit}. */
	public static void drawBrewing(Gfx g, int mouseX, int mouseY, int hit, int charge, int powderCount, int brewTicks) {
		tooltip(g, mouseX, mouseY, brewingText(active(), hit, charge, powderCount, brewTicks));
	}

	/** The tooltip line under a fuel item, or null when the option is off or the item is no fuel. */
	public static String itemLine(int burnTicks) {
		return itemLine(tooltipActive(), burnTicks);
	}

	static String itemLine(boolean on, int burnTicks) {
		return on ? tooltipLine(burnTicks) : null;
	}

	/** A small tooltip box in the game's own look beside the cursor. */
	private static void tooltip(Gfx g, int mouseX, int mouseY, String[] lines) {
		if (lines == null || lines.length == 0) {
			return;
		}
		String[] text = new String[lines.length];
		boolean[] muted = new boolean[lines.length];
		int w = 0;
		for (int i = 0; i < lines.length; i++) {
			muted[i] = !lines[i].isEmpty() && lines[i].charAt(0) == MUTED;
			text[i] = muted[i] ? lines[i].substring(1) : lines[i];
			w = Math.max(w, g.textWidth(text[i]));
		}
		int h = lines.length * 10 + 2;
		int x = mouseX + 12;
		if (x + w + 6 > g.width()) {
			x = Math.max(2, mouseX - 16 - w);
		}
		int y = Math.max(4, Math.min(g.height() - h - 4, mouseY - 12));
		g.newLayer();
		g.fill(x - 3, y - 4, x + w + 3, y + h + 2, 0xF0100010);
		g.fill(x - 4, y - 3, x - 3, y + h + 1, 0xF0100010);
		g.fill(x + w + 3, y - 3, x + w + 4, y + h + 1, 0xF0100010);
		g.gradient(x - 3, y - 3, x - 2, y + h + 1, 0x505000FF, 0x5028007F);
		g.gradient(x + w + 2, y - 3, x + w + 3, y + h + 1, 0x505000FF, 0x5028007F);
		g.fill(x - 3, y - 3, x + w + 3, y - 2, 0x505000FF);
		g.fill(x - 3, y + h + 1, x + w + 3, y + h + 2, 0x5028007F);
		for (int i = 0; i < text.length; i++) {
			g.text(text[i], x, y + i * 10, muted[i] ? 0xFFAAAAAA : 0xFFFFFFFF, true);
		}
	}
}
