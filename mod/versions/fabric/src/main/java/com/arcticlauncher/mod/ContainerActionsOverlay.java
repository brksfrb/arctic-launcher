//#if MC >= 1.14
package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.InventorySort;
import com.arcticlauncher.client.feature.SlotLocks;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.mod.mixin.ContainerPosAccess;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * Clickable Inventory Management buttons beside open chests and inventories:
 * Sort, Take All, Deposit All, and Drop All.
 * Bulk actions (Take/Deposit/Drop) are Singleplayer-only by default and paced at 1 click per 3 ticks
 * if explicitly enabled on multiplayer (SMP) servers.
 */
public final class ContainerActionsOverlay {
	private static final int BTN = 16;
	private static final int GAP = 3;

	private static final int ACT_SORT = 0;
	private static final int ACT_TAKE = 1;
	private static final int ACT_DEPOSIT = 2;
	private static final int ACT_DROP = 3;

	private static final class Queued {
		final int slot;
		final int button;
		final ContainerInput input;

		Queued(int slot, int button, ContainerInput input) {
			this.slot = slot;
			this.button = button;
			this.input = input;
		}
	}

	private static List<Queued> queue;
	private static int queueIdx;
	private static int tickCooldown;
	private static int tickInterval = 1;

	private static int panelX, panelY;
	private static int[] activeActions = new int[0];
	private static long lastDrawnMs;

	private ContainerActionsOverlay() {}

	private static boolean isSingleplayer() {
		Minecraft mc = Minecraft.getInstance();
		return mc != null && mc.isLocalServer();
	}

	private static boolean allowBulk(ClientConfig c) {
		return isSingleplayer() || (c != null && c.inventoryQuickButtonsMp);
	}

	private static boolean hasExternalContainer(AbstractContainerMenu menu, Inventory playerInv) {
		for (Slot s : menu.slots) {
			if (s != null && s.container != playerInv) {
				return true;
			}
		}
		return false;
	}

	private static Inventory playerInv(Minecraft mc) {
		//#if MC >= 1.17
		return mc.player.getInventory();
		//#else
		return mc.player.inventory;
		//#endif
	}

	public static void draw(GfxImpl g, int mouseX, int mouseY) {
		ClientConfig c = ArcticClient.config();
		if (c == null || !c.inventorySort || !c.inventoryQuickButtons) {
			activeActions = new int[0];
			return;
		}
		Screen screen = Compat.screen();
		if (!(screen instanceof AbstractContainerScreen<?>) || screen instanceof CreativeModeInventoryScreen) {
			activeActions = new int[0];
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return;
		}
		AbstractContainerMenu menu = ((AbstractContainerScreen<?>) screen).getMenu();
		if (menu == null || menu.slots == null) {
			return;
		}
		boolean isChest = !(screen instanceof InventoryScreen) && hasExternalContainer(menu, playerInv(mc));
		boolean bulk = allowBulk(c);

		int[] actions;
		if (isChest) {
			actions = bulk ? new int[] {ACT_SORT, ACT_TAKE, ACT_DEPOSIT, ACT_DROP} : new int[] {ACT_SORT};
		} else {
			actions = bulk ? new int[] {ACT_SORT, ACT_DROP} : new int[] {ACT_SORT};
		}

		ContainerPosAccess pos = (ContainerPosAccess) screen;
		int bx = pos.arctic$left() + pos.arctic$imageWidth() + 4;
		int by = pos.arctic$top() + 4;
		if (bx + BTN > g.width() - 2) {
			bx = Math.max(2, pos.arctic$left() - BTN - 4);
		}

		panelX = bx;
		panelY = by;
		activeActions = actions;
		lastDrawnMs = System.currentTimeMillis();

		Style s = ArcticClient.style();
		int bg = s != null ? s.panel : 0xCC0D1520;
		int border = s != null ? s.border : 0x557DD3FC;
		int accent = s != null ? s.accent : 0xFF7DD3FC;
		int text = s != null ? s.text : 0xFFEAF2FA;

		String hoverTip = null;
		for (int i = 0; i < actions.length; i++) {
			int y = by + i * (BTN + GAP);
			boolean hov = mouseX >= bx && mouseX <= bx + BTN && mouseY >= y && mouseY <= y + BTN;
			Draw.round(g, bx, y, bx + BTN, y + BTN, 3, hov ? 0xDD1A2A3D : bg);
			Draw.outline(g, bx, y, bx + BTN, y + BTN, 3, hov ? accent : border);
			int fg = hov ? accent : text;
			drawIcon(g, actions[i], bx, y, fg);
			if (hov) {
				hoverTip = tooltip(actions[i], isChest);
			}
		}
		if (hoverTip != null) {
			int tw = g.textWidth(hoverTip) + 8;
			int tx = Math.min(g.width() - tw - 4, mouseX + 10);
			int ty = Math.max(4, mouseY - 12);
			Draw.round(g, tx, ty, tx + tw, ty + 14, 3, 0xEE0A111A);
			Draw.outline(g, tx, ty, tx + tw, ty + 14, 3, border);
			g.text(hoverTip, tx + 4, ty + 3, text, false);
		}
	}

	private static void drawIcon(GfxImpl g, int action, int x, int y, int col) {
		if (action == ACT_SORT) {
			// 3 descending horizontal bars (sort icon)
			g.fill(x + 3, y + 4, x + 13, y + 6, col);
			g.fill(x + 3, y + 7, x + 10, y + 9, col);
			g.fill(x + 3, y + 10, x + 7, y + 12, col);
		} else if (action == ACT_TAKE) {
			// Down arrow
			g.fill(x + 7, y + 3, x + 9, y + 11, col);
			g.fill(x + 5, y + 9, x + 11, y + 10, col);
			g.fill(x + 6, y + 10, x + 10, y + 11, col);
			g.fill(x + 7, y + 11, x + 9, y + 12, col);
		} else if (action == ACT_DEPOSIT) {
			// Up arrow
			g.fill(x + 7, y + 5, x + 9, y + 13, col);
			g.fill(x + 7, y + 4, x + 9, y + 5, col);
			g.fill(x + 6, y + 5, x + 10, y + 6, col);
			g.fill(x + 5, y + 6, x + 11, y + 7, col);
		} else if (action == ACT_DROP) {
			// Small X (drop all)
			for (int i = 0; i < 8; i++) {
				g.fill(x + 4 + i, y + 4 + i, x + 5 + i, y + 5 + i, col);
				g.fill(x + 11 - i, y + 4 + i, x + 12 - i, y + 5 + i, col);
			}
		}
	}

	private static String tooltip(int action, boolean isChest) {
		if (action == ACT_SORT) return Lang.t(isChest ? "mods.inv_btn_sort_chest" : "mods.inv_btn_sort_inv");
		if (action == ACT_TAKE) return Lang.t("mods.inv_btn_take_all");
		if (action == ACT_DEPOSIT) return Lang.t("mods.inv_btn_deposit_all");
		return Lang.t(isChest ? "mods.inv_btn_drop_chest" : "mods.inv_btn_drop_inv");
	}

	public static boolean click(double mx, double my) {
		if (System.currentTimeMillis() - lastDrawnMs > 400L || activeActions.length == 0) {
			return false;
		}
		for (int i = 0; i < activeActions.length; i++) {
			int y = panelY + i * (BTN + GAP);
			if (mx >= panelX && mx <= panelX + BTN && my >= y && my <= y + BTN) {
				trigger(activeActions[i]);
				return true;
			}
		}
		return false;
	}

	private static void trigger(int action) {
		ClientConfig c = ArcticClient.config();
		if (c == null || InventorySort.running() || queue != null) {
			return;
		}
		Screen screen = Compat.screen();
		if (!(screen instanceof AbstractContainerScreen<?>) || screen instanceof CreativeModeInventoryScreen) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return;
		}
		Inventory inv = playerInv(mc);
		AbstractContainerMenu menu = ((AbstractContainerScreen<?>) screen).getMenu();
		if (menu == null || menu.slots == null) {
			return;
		}
		boolean isChest = !(screen instanceof InventoryScreen) && hasExternalContainer(menu, inv);

		if (action == ACT_SORT) {
			List<Integer> picked = new ArrayList<>();
			for (int i = 0; i < menu.slots.size(); i++) {
				Slot s = menu.slots.get(i);
				if (isChest) {
					if (s.container != inv) picked.add(i);
				} else if (s.container == inv) {
					int at = InventorySlots.index(s);
					if (at >= 9 && at <= 35 && !SlotLocks.locked(c, at)) picked.add(i);
				}
			}
			int[] arr = new int[picked.size()];
			for (int i = 0; i < arr.length; i++) arr[i] = picked.get(i);
			InventorySort.startOn(arr, ArcticClient.platform());
			return;
		}

		if (!allowBulk(c)) {
			return;
		}
		List<Queued> plan = new ArrayList<>();
		for (int i = 0; i < menu.slots.size(); i++) {
			Slot s = menu.slots.get(i);
			if (s == null || !s.hasItem()) continue;
			ItemStack st = s.getItem();
			if (st == null || st.isEmpty()) continue;

			if (action == ACT_TAKE && isChest && s.container != inv) {
				plan.add(new Queued(i, 0, ContainerInput.QUICK_MOVE));
			} else if (action == ACT_DEPOSIT && isChest && s.container == inv) {
				int at = InventorySlots.index(s);
				if (at >= 9 && at <= 35 && !SlotLocks.locked(c, at)) {
					plan.add(new Queued(i, 0, ContainerInput.QUICK_MOVE));
				}
			} else if (action == ACT_DROP) {
				if (isChest && s.container != inv) {
					plan.add(new Queued(i, 1, ContainerInput.THROW));
				} else if (!isChest && s.container == inv) {
					int at = InventorySlots.index(s);
					if (at >= 9 && at <= 35 && !SlotLocks.locked(c, at)) {
						plan.add(new Queued(i, 1, ContainerInput.THROW));
					}
				}
			}
		}
		if (!plan.isEmpty()) {
			queue = plan;
			queueIdx = 0;
			tickInterval = isSingleplayer() ? 1 : 3;
			tickCooldown = 0;
		}
	}

	public static void tick() {
		if (queue == null) {
			return;
		}
		Screen screen = Compat.screen();
		if (!(screen instanceof AbstractContainerScreen<?>) || screen instanceof CreativeModeInventoryScreen) {
			queue = null;
			return;
		}
		if (tickCooldown > 0) {
			tickCooldown--;
			return;
		}
		if (queueIdx >= queue.size()) {
			queue = null;
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		AbstractContainerMenu menu = ((AbstractContainerScreen<?>) screen).getMenu();
		if (mc == null || mc.gameMode == null || mc.player == null || menu == null) {
			queue = null;
			return;
		}
		Queued q = queue.get(queueIdx++);
		//#if MC >= 26.1
		mc.gameMode.handleContainerInput(menu.containerId, q.slot, q.button, q.input, mc.player);
		//#else
		mc.gameMode.handleInventoryMouseClick(menu.containerId, q.slot, q.button, q.input, mc.player);
		//#endif
		tickCooldown = tickInterval - 1;
	}
}
//#endif
