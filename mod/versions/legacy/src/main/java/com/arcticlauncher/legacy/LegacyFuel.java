package com.arcticlauncher.legacy;

import com.arcticlauncher.client.feature.FuelInfo;
import net.minecraft.block.entity.FurnaceBlockEntity;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.BrewingStandScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.inventory.slot.Slot;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandler;
//#if MC >= 1.8
import net.minecraft.inventory.Inventory;
//#endif
//#if MC >= 1.9
import net.minecraft.item.Items;
//#endif

/**
 * Fuel Info over the vanilla furnace and brewing stand screens (the game has no smoker or blast furnace
 * before 1.14) and in item tooltips. The hovers read the numbers the container syncs to its inventory
 * ({@code getProperty}); anything that is not exactly the vanilla layout is skipped, and nothing here
 * may throw into the game's render. 1.7.10 gets the tooltip only (its screens read the block entity).
 */
public final class LegacyFuel {
	private LegacyFuel() {}

	/**
	 * Over the open container screen's icons: the hover text beside the cursor. {@code left}, {@code top}:
	 * where the panel starts on the screen.
	 */
	public static void draw(Screen screen, ScreenHandler handler, int left, int top, int mouseX, int mouseY) {
		//#if MC >= 1.8
		if (!FuelInfo.active() || handler == null) {
			return;
		}
		try {
			if (screen instanceof FurnaceScreen) {
				furnace(handler, mouseX - left, mouseY - top, mouseX, mouseY);
			} else if (screen instanceof BrewingStandScreen) {
				brewing(handler, mouseX - left, mouseY - top, mouseX, mouseY);
			}
		} catch (RuntimeException | LinkageError e) {
			// A modded or changed screen: no hover, no crash.
		}
		//#endif
	}

	//#if MC >= 1.8
	/** The slot at this spot of the panel, or null: how a screen with another layout is told apart. */
	private static Slot slotAt(ScreenHandler handler, int x, int y) {
		for (Slot slot : handler.slots) {
			if (slot.x == x && slot.y == y) {
				return slot;
			}
		}
		return null;
	}

	private static int count(ItemStack stack) {
		//#if MC >= 1.11
		return stack.isEmpty() ? 0 : stack.getCount();
		//#else
		return stack == null ? 0 : stack.count;
		//#endif
	}

	private static void furnace(ScreenHandler handler, int x, int y, int mouseX, int mouseY) {
		int hit = FuelInfo.furnaceHit(x, y);
		if (hit == FuelInfo.NONE || handler.slots.size() < 3) {
			return;
		}
		Slot input = slotAt(handler, 56, 17);
		Slot fuel = slotAt(handler, 56, 53);
		if (input == null || fuel == null || input.inventory != fuel.inventory) {
			return;
		}
		Inventory data = fuel.inventory;
		// 0: flame left, 1: flame total, 2: cook time, 3: cook total
		if (data.getProperties() < 4) {
			return;
		}
		int raw = burnTicks(fuel.getStack());
		FuelInfo.drawFurnace(new LegacyGfx(), mouseX, mouseY, hit, false, data.getProperty(0), raw,
				raw > 0 ? count(fuel.getStack()) : 0, data.getProperty(2), data.getProperty(3), count(input.getStack()));
	}

	private static void brewing(ScreenHandler handler, int x, int y, int mouseX, int mouseY) {
		int hit = FuelInfo.brewingHit(x, y);
		if (hit == FuelInfo.NONE || handler.slots.size() < 4) {
			return;
		}
		Slot ingredient = slotAt(handler, 79, 17);
		if (ingredient == null || ingredient.inventory.getProperties() < 1) {
			return;
		}
		Inventory data = ingredient.inventory;
		int charge = 0;
		int powder = 0;
		//#if MC >= 1.9
		// Blaze powder fuel came with 1.9: property 1 is its charge, and the slot at (17, 17) holds the powder.
		Slot fuel = slotAt(handler, 17, 17);
		if (fuel == null || data.getProperties() < 2) {
			return;
		}
		charge = data.getProperty(1);
		ItemStack stack = fuel.getStack();
		powder = stack != null && stack.getItem() == Items.BLAZE_POWDER ? count(stack) : 0;
		//#else
		if (hit == FuelInfo.BREW_FUEL) {
			return;
		}
		//#endif
		FuelInfo.drawBrewing(new LegacyGfx(), mouseX, mouseY, hit, charge, powder, data.getProperty(0));
	}
	//#endif

	/** How long the game's own fuel table says a stack burns (0 when it is no fuel); Forge extends the same call. */
	public static int burnTicks(ItemStack stack) {
		//#if MC >= 1.11
		if (stack == null || stack.isEmpty()) {
		//#else
		if (stack == null) {
		//#endif
			return 0;
		}
		return Math.max(0, FurnaceBlockEntity.getBurnTime(stack));
	}

	/** The tooltip line ("§7Smelts 8 items") for a fuel item, or null. */
	public static String tooltipLine(ItemStack stack) {
		try {
			String text = FuelInfo.itemLine(burnTicks(stack));
			return text == null ? null : "§7" + text;
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}
}
