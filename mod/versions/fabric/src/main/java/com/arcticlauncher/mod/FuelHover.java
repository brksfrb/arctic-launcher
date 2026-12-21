//#if MC >= 1.14
package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.FuelInfo;
import com.arcticlauncher.mod.mixin.ContainerPosAccess;
import com.arcticlauncher.mod.mixin.FurnaceMenuAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractFurnaceScreen;
import net.minecraft.client.gui.screens.inventory.BrewingStandScreen;
import net.minecraft.client.gui.screens.inventory.MenuAccess;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.BlastFurnaceMenu;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.inventory.SmokerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
//#if MC < 1.21.2
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
//#endif

/**
 * Fuel Info over the vanilla furnace, smoker, blast furnace and brewing stand screens: finds what the
 * cursor is over from the screen's own layout and hands the menu's synced numbers to {@link FuelInfo}.
 * Anything that is not exactly the vanilla layout (a modded screen, a menu with other slots, a missing
 * property) is skipped, and nothing here may ever throw into the game's render.
 */
public final class FuelHover {
	private FuelHover() {}

	/** Over the open screen's icons: the hover text beside the cursor (nothing when it is not over one). */
	public static void draw(GfxImpl g, int mouseX, int mouseY) {
		if (!FuelInfo.active()) {
			return;
		}
		try {
			Screen screen = Compat.screen();
			if (screen instanceof AbstractFurnaceScreen<?>) {
				furnace(g, screen, mouseX, mouseY);
			} else if (screen instanceof BrewingStandScreen) {
				brewing(g, screen, mouseX, mouseY);
			}
		} catch (RuntimeException | LinkageError e) {
			// A modded or changed screen: no hover, no crash.
		}
	}

	private static AbstractContainerMenu menu(Screen screen) {
		return screen instanceof MenuAccess<?> ? ((MenuAccess<?>) screen).getMenu() : null;
	}

	/** The slot of the menu at this spot of the panel, or null: how a screen with another layout is told apart. */
	private static Slot slotAt(AbstractContainerMenu menu, int x, int y) {
		for (Slot slot : menu.slots) {
			if (slot.x == x && slot.y == y) {
				return slot;
			}
		}
		return null;
	}

	private static void furnace(GfxImpl g, Screen screen, int mouseX, int mouseY) {
		int hit = FuelInfo.furnaceHit(mouseX - ((ContainerPosAccess) screen).arctic$left(),
				mouseY - ((ContainerPosAccess) screen).arctic$top());
		if (hit == FuelInfo.NONE) {
			return;
		}
		AbstractContainerMenu menu = menu(screen);
		if (!(menu instanceof AbstractFurnaceMenu) || menu.slots.size() < 3) {
			return;
		}
		Slot input = slotAt(menu, 56, 17);
		Slot fuel = slotAt(menu, 56, 53);
		ContainerData data = ((FurnaceMenuAccess) menu).arctic$data();
		if (input == null || fuel == null || data == null || data.getCount() < 4) {
			return;
		}
		ItemStack fuelStack = fuel.getItem();
		int raw = burnTicks(fuelStack);
		int fuelCount = raw > 0 ? fuelStack.getCount() : 0;
		ItemStack inputStack = input.getItem();
		boolean fast = menu instanceof SmokerMenu || menu instanceof BlastFurnaceMenu;
		FuelInfo.drawFurnace(g, mouseX, mouseY, hit, fast, data.get(0), raw, fuelCount, data.get(2), data.get(3),
				inputStack.isEmpty() ? 0 : inputStack.getCount());
	}

	private static void brewing(GfxImpl g, Screen screen, int mouseX, int mouseY) {
		int hit = FuelInfo.brewingHit(mouseX - ((ContainerPosAccess) screen).arctic$left(),
				mouseY - ((ContainerPosAccess) screen).arctic$top());
		if (hit == FuelInfo.NONE) {
			return;
		}
		AbstractContainerMenu menu = menu(screen);
		if (!(menu instanceof BrewingStandMenu) || menu.slots.size() < 5) {
			return;
		}
		BrewingStandMenu stand = (BrewingStandMenu) menu;
		Slot powder = slotAt(menu, 17, 17);
		if (powder == null) {
			return;
		}
		ItemStack stack = powder.getItem();
		int count = !stack.isEmpty() && stack.getItem() == Items.BLAZE_POWDER ? stack.getCount() : 0;
		FuelInfo.drawBrewing(g, mouseX, mouseY, hit, stand.getFuel(), count, stand.getBrewingTicks());
	}

	/**
	 * How long the game's own fuel table says a stack burns (0 when it is no fuel), per item. From 1.21.2
	 * the table is the level's (data-driven, synced to the client); before, the furnace block entity's
	 * map, which loaders extend (Fabric's FuelRegistry) and which holds tag fuels as items.
	 */
	public static int burnTicks(ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return 0;
		}
		//#if MC >= 26.3
		// 26.3 moved fuel onto the item (the cooking_fuel component). A fixed burn time is read here; one that
		// names a context provider needs a server loot context the client does not have, so it reads as no fuel.
		net.minecraft.world.item.component.CookingFuel fuel = stack.get(net.minecraft.core.component.DataComponents.COOKING_FUEL);
		return fuel != null && fuel.burnTime() instanceof net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt.Constant
				? Math.max(0, ((net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt.Constant) fuel.burnTime()).value())
				: 0;
		//#elif MC >= 1.21.2
		net.minecraft.world.level.Level level = Minecraft.getInstance().level;
		return level == null ? 0 : Math.max(0, level.fuelValues().burnDuration(stack));
		//#else
		Integer ticks = AbstractFurnaceBlockEntity.getFuel().get(stack.getItem());
		return ticks == null ? 0 : Math.max(0, ticks);
		//#endif
	}
}
//#endif
