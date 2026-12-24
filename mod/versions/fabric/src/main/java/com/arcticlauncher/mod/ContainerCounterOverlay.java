//#if MC >= 1.14
package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.ContainerCounter;
import com.arcticlauncher.mod.mixin.ContainerPosAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
//#if MC >= 1.19.3
import net.minecraft.core.registries.BuiltInRegistries;
//#endif
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Draws the Arctic Chest Counter panel beside open storage container screens
 * (chests, barrels, shulker boxes, hoppers, ender chests, etc.).
 */
public final class ContainerCounterOverlay {
	private ContainerCounterOverlay() {}

	public static void draw(GfxImpl g) {
		ClientConfig c = ArcticClient.config();
		if (c == null || !c.containerCounter) {
			return;
		}
		try {
			Screen screen = Compat.screen();
			if (!(screen instanceof AbstractContainerScreen<?>)
					|| screen instanceof InventoryScreen
					|| screen instanceof CreativeModeInventoryScreen) {
				return;
			}
			Minecraft mc = Minecraft.getInstance();
			if (mc == null || mc.player == null) {
				return;
			}
			//#if MC >= 1.17
			Inventory playerInv = mc.player.getInventory();
			//#else
			Inventory playerInv = mc.player.inventory;
			//#endif
			AbstractContainerMenu menu = ((AbstractContainerScreen<?>) screen).getMenu();
			if (menu == null || menu.slots == null) {
				return;
			}
			ContainerCounter.Collector collector = new ContainerCounter.Collector();
			for (Slot slot : menu.slots) {
				if (slot == null || slot.container == playerInv) {
					continue;
				}
				ItemStack stack = slot.getItem();
				if (stack == null || stack.isEmpty()) {
					collector.slot(null, null, 0, 64);
				} else {
					String key = itemKey(stack.getItem());
					collector.slot(key, stack, stack.getCount(), stack.getMaxStackSize());
				}
			}
			ContainerCounter.Summary summary = collector.build();
			if (summary.entries.isEmpty()) {
				return;
			}
			ContainerPosAccess pos = (ContainerPosAccess) screen;
			int left = pos.arctic$left();
			int top = pos.arctic$top();
			int width = pos.arctic$imageWidth();
			ContainerCounter.draw(g, left + width, left, top, summary, c.containerCounterStacks);
		} catch (RuntimeException | LinkageError ignored) {
			// Never crash a modded or unexpected container screen.
		}
	}

	private static String itemKey(Item item) {
		//#if MC >= 1.19.3
		return BuiltInRegistries.ITEM.getKey(item).toString();
		//#else
		return net.minecraft.core.Registry.ITEM.getKey(item).toString();
		//#endif
	}
}
//#endif
