package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.style.NativeMenuButton;
import com.arcticlauncher.client.style.Style;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import com.arcticlauncher.client.menu.MenuCustomizer;
import com.arcticlauncher.client.menu.PauseMenuLayout;
import net.minecraft.client.gui.components.Button;

import com.arcticlauncher.client.Lang;
/** The "Arctic" button on the pause screen and the Vanilla title screen. */
public final class ArcticButton {
	private ArcticButton() {}

	private static final java.util.Set<Button> OWN = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Button, Boolean>());
	private static final java.util.Set<Button> MAIN = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Button, Boolean>());
	/** Arctic's title corner buttons, nearest the corner first (0 = Replays, 1 = Edit HUD). */
	private static final java.util.Map<Button, Integer> TITLE_CORNERS = new java.util.WeakHashMap<>();
	/** The Menu Editor's button: placed last, where the player's changes leave room. */
	private static final java.util.Set<Object> EDIT = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Object, Boolean>());
	private static final java.util.Map<Screen, Long> LAYOUTS = new java.util.WeakHashMap<>();
	/** The original width of an Options button that was split for Arctic. */
	private static final java.util.Map<AbstractWidget, OptionsSplit> OPTIONS_SPLITS = new java.util.WeakHashMap<>();
	private static final int OWN_IDS = 9500;
	private static final java.util.Map<net.minecraft.client.gui.screens.Screen, Runnable> TICKS = new java.util.WeakHashMap<>();

	public static boolean owns(Object button) {
		return OWN.contains(button);
	}

	static boolean edits(Object button) {
		return EDIT.contains(button);
	}

	/** What the Menu Editor calls one of Arctic's buttons, or null for the game's (and other mods'). */
	static String id(Object button) {
		if (MAIN.contains(button)) return MenuCustomizer.HUB;
		Integer corner = TITLE_CORNERS.get(button);
		return corner == null ? null : corner == 0 ? MenuCustomizer.REPLAYS : MenuCustomizer.EDIT_HUD;
	}

	/** Opens the Menu Editor on this screen (compact corner pencil icon). */
	public static Button createEdit(Screen screen) {
		Button button = create("✎", () -> MenuTweaks.edit(screen)); // i18n-ignore
		EDIT.add(button);
		return button;
	}

	public static Button create() {
		Button button = create(ArcticClient.hubLabel(), () -> ArcticClient.platform().openPage(ArcticClient.hub()));
		MAIN.add(button); return button;
	}
	public static Button create(String label, Runnable action) {
		Button made;
		//#if MC >= 1.19.3
		made = Button.builder(Compat.literal(label), b -> action.run()).bounds(4, 4, 76, 20).build();
		//#elif MC >= 1.16
		made = new Button(4, 4, 76, 20, Compat.literal(label), b -> action.run());
		//#elif MC >= 1.14
		made = new Button(4, 4, 76, 20, label, b -> action.run());
		//#else
		// 1.13: buttons are numbered, and a click is handled by the button itself (method_18374).
		made = new Button(OWN_IDS + OWN.size(), 4, 4, 76, 20, label) {
			@Override
			public void method_18374(double x, double y) {
				action.run();
			}
		};
		//#endif
		OWN.add(made); return made;
	}

	public static void addActions(net.minecraft.client.gui.screens.Screen screen, java.util.function.Consumer<Button> add) {
		add.accept(create());
		if (screen instanceof TitleScreen && MenuCustomizer.showPencil()) add.accept(createEdit(screen));
		if (screen.getClass() == TitleScreen.class && ArcticClient.style() == Style.ARCTIC) {
			if (ArcticClient.platform().hasFeatures()) {
				Button hud = create(Lang.t("mods.edit_hud"), () -> ArcticClient.platform().openPage(new com.arcticlauncher.client.menu.HudEditor()));
				TITLE_CORNERS.put(hud, 1);
				add.accept(hud);
			}
			if (com.arcticlauncher.client.replay.Replays.canWatch()) {
				Button replays = create(Lang.t("mods.replays"), () -> com.arcticlauncher.client.menu.Menus.open("replays"));
				TITLE_CORNERS.put(replays, 0);
				add.accept(replays);
			}
		}
		if (screen instanceof net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen) {
			add.accept(create(Lang.t("platform.arctic_servers"), () -> ServerMenus.open(screen)));
		} else if (screen instanceof net.minecraft.client.gui.screens.DisconnectedScreen) {
			add.accept(create(Lang.t("platform.arctic_disconnect"), () -> ServerMenus.open(screen)));
			com.arcticlauncher.client.servers.DisconnectedPage reconnect = new com.arcticlauncher.client.servers.DisconnectedPage(
					"", DisconnectText.reason(screen), () -> Compat.screen() == screen);
			if (reconnect.canReconnect()) {
				Button join = create(Lang.t("platform.reconnect"), reconnect::reconnect); add.accept(join);
				Button cancel = create(Lang.t("platform.cancel_auto"), reconnect::cancelReconnect); add.accept(cancel);
				TICKS.put(screen, () -> {
					Compat.visible(cancel, reconnect.autoOn());
					//#if MC >= 1.16
					join.setMessage(Compat.literal(reconnect.autoOn() ? Lang.t("platform.reconnect_2") + reconnect.countdown() : Lang.t("platform.reconnect")));
					//#else
					Compat.setRawLabel(join, reconnect.autoOn() ? Lang.t("platform.reconnect_2") + reconnect.countdown() : Lang.t("platform.reconnect"));
					//#endif
					reconnect.tickReconnect();
				});
			}
		}
	}

	/** Place Arctic controls after the screen and other mods have initialized. */
	public static void layout(net.minecraft.client.gui.screens.Screen screen) {
		Runnable tick = TICKS.get(screen); if (tick != null) tick.run();
		java.util.List<?> children = Compat.widgets(screen);
		String menu = MenuTweaks.menu(screen);
		long stamp = layoutStamp(screen, children);
		Long previous = LAYOUTS.get(screen);
		if (previous == null || stamp != previous.longValue()) {
			if (menu != null) MenuTweaks.restore(children);
			arrange(screen, children);
			if (menu != null) {
				MenuTweaks.apply(screen, menu, children);
				placeEdit(screen, children);
			}
			LAYOUTS.put(screen, layoutStamp(screen, children));
		}
		if (menu != null && MenuCustomizer.asked()) MenuTweaks.edit(screen);
	}

	private static void arrange(Screen screen, java.util.List<?> children) {
		boolean foundAction = false;
		for (int i = 0; i < children.size(); i++) {
			if (owns(children.get(i))) {
				foundAction = true;
				break;
			}
		}
		if (!foundAction) return;
		java.util.List<AbstractWidget> placed = new java.util.ArrayList<>();
		java.util.List<Button> ours = new java.util.ArrayList<>();
		for (Object child : children) {
			if (edits(child)) continue;
			if (child instanceof Button && owns(child)) ours.add((Button) child);
			else if (child instanceof AbstractWidget && Compat.visible((AbstractWidget) child)) placed.add((AbstractWidget) child);
		}
		if (screen instanceof PauseScreen) {
			for (AbstractWidget widget : placed) {
				OptionsSplit split = OPTIONS_SPLITS.get(widget);
				if (split == null) continue;
				int x = Compat.widgetX(widget);
				if (x != split.x || Compat.widgetWidth(widget) != split.halfWidth) {
					OPTIONS_SPLITS.remove(widget);
				} else if (pauseSlotFree(x + split.halfWidth, x + split.fullWidth,
						Compat.widgetY(widget), Compat.widgetHeight(widget), placed, widget)) {
					widget.setWidth(split.fullWidth);
					OPTIONS_SPLITS.remove(widget);
				}
			}
		}
		for (Button button : ours) {
			if (screen instanceof PauseScreen && MAIN.contains(button)) {
				// D4 puts Arctic next to Options; otherwise (or when that row is taken) a full-width row.
				if (ArcticClient.style() == Style.ARCTIC && screen.getClass() == PauseScreen.class) {
					Compat.visible(button, true);
					if (centerPauseAction(screen, button, placed)) {
						placed.add(button);
						continue;
					}
				}
				layoutPauseAction(screen, button, placed);
				if (Compat.visible(button)) placed.add(button);
				continue;
			}
			if (!Compat.visible(button)) continue;
			Integer corner = TITLE_CORNERS.get(button);
			if (corner != null && titleCorner(screen, button, cornerRank(ours, button, corner), placed)) {
				placed.add(button);
				continue;
			}
			if (ArcticClient.restyles() && screen instanceof net.minecraft.client.gui.screens.TitleScreen
					&& MAIN.contains(button) && centerTitleAction(screen, button, placed)) {
				placed.add(button); continue;
			}
			if (anywhere(screen, button, placed)) placed.add(button);
		}
	}

	/** The first free place, from the top left. */
	private static boolean anywhere(Screen screen, Button button, java.util.List<AbstractWidget> placed) {
		button.setWidth(76);
		for (int y = 4; y + 20 <= screen.height - 4; y += 24) {
			for (int x = 4; x + 76 <= screen.width - 4; x += 80) {
				if (!free(x, y, 76, placed, null, null)) continue;
				bounds(button, x, y, 76);
				return true;
			}
		}
		return false;
	}

	/** The Edit Menu button goes in the top right corner, beside whatever is there: it always shows, to undo the rest. */
	private static void placeEdit(Screen screen, java.util.List<?> children) {
		Button edit = null;
		for (Object child : children) {
			if (edits(child)) {
				edit = (Button) child;
				break;
			}
		}
		if (edit == null) return;
		int size = 20;
		int margin = 8;
		int corner = MenuCustomizer.pencilCorner();
		int x = (corner == 1 || corner == 3) ? Math.max(margin, screen.width - size - margin) : margin;
		int y = (corner == 2 || corner == 3) ? Math.max(margin, screen.height - size - margin) : margin;
		bounds(edit, x, y, size);
		//#if MC >= 1.20.2
		edit.setHeight(size);
		//#endif
	}

	private static long layoutStamp(Screen screen, java.util.List<?> children) {
		long stamp = ((long) screen.width << 32) ^ screen.height ^ ArcticClient.style().id.hashCode() ^ ((long) MenuCustomizer.revision() << 16);
		for (int i = 0; i < children.size(); i++) {
			Object child = children.get(i);
			if (!(child instanceof AbstractWidget)) continue;
			AbstractWidget widget = (AbstractWidget) child;
			stamp = stamp * 31 + System.identityHashCode(widget);
			stamp = stamp * 31 + Compat.widgetX(widget);
			stamp = stamp * 31 + Compat.widgetY(widget);
			stamp = stamp * 31 + Compat.widgetWidth(widget);
			stamp = stamp * 31 + Compat.widgetHeight(widget);
			stamp = stamp * 31 + (Compat.visible(widget) ? 1 : 0);
		}
		return stamp;
	}

	/** The place of a corner button among the Arctic ones that are present, counted from the corner. */
	private static int cornerRank(java.util.List<Button> ours, Button button, int order) {
		int rank = 0;
		for (Button other : ours) {
			Integer o = TITLE_CORNERS.get(other);
			if (other != button && o != null && o < order && Compat.visible(other)) rank++;
		}
		return rank;
	}

	private static boolean titleCorner(Screen screen, AbstractWidget widget, int slot, java.util.List<AbstractWidget> placed) {
		int x = screen.width - 6 - 76 - 80 * slot;
		if (x < 4 || !free(x, 6, 76, placed, widget, null)) return false;
		bounds(widget, x, 6, 76);
		//#if MC >= 1.20.2
		widget.setHeight(16);
		//#endif
		return true;
	}

	/** Fit Arctic into the native options row, keeping both original actions. */
	private static boolean centerPauseAction(Screen screen, Button arctic, java.util.List<AbstractWidget> placed) {
		AbstractWidget options = null, adjacent = null, advancements = null, stats = null;
		for (net.minecraft.client.gui.components.AbstractWidget widget : placed) {
			if (!(widget instanceof Button)) continue;
			String key = Compat.labelKey(widget, NativeMenuButton.LABELS);
			if ("menu.options".equals(key)) options = widget;
			if ("menu.shareToLan".equals(key) || "options.worldOptions.button".equals(key)) adjacent = widget;
			if ("gui.advancements".equals(key)) advancements = widget;
			if ("gui.stats".equals(key)) stats = widget;
		}
		if (options == null) return false;
		int x = Compat.widgetX(options), y = Compat.widgetY(options);
		if (adjacent == null || Compat.widgetY(adjacent) != y) {
			return splitOptionsRow(screen, arctic, options, advancements, stats, placed);
		}
		int right = Compat.widgetX(adjacent) + Compat.widgetWidth(adjacent);
		if (x < 0 || right > screen.width || Compat.widgetX(adjacent) <= x) return false;
		if (advancements != null && stats != null && Compat.widgetY(advancements) == Compat.widgetY(stats)
				&& (x != Compat.widgetX(advancements) || right != Compat.widgetX(stats) + Compat.widgetWidth(stats))) return false;
		//#if MC >= 26.1
		if (movePauseIcons(screen, y, placed)) {
			int leftWidth = (right - x - 4) / 2;
			bounds(options, x, y - 24, leftWidth);
			bounds(arctic, x + leftWidth + 4, y - 24, right - x - leftWidth - 4);
			bounds(adjacent, x, y, right - x);
			return true;
		}
		//#endif
		int third = (right - x - 8) / 3;
		if (third < 50 || !free(x + third + 4, y, third, placed, options, adjacent)) return false;
		options.setWidth(third);
		bounds(arctic, x + third + 4, y, third);
		bounds(adjacent, x + (third + 4) * 2, y, right - x - (third + 4) * 2);
		return true;
	}

	/** Match the two vanilla columns on a row with room for Arctic. */
	private static boolean splitOptionsRow(Screen screen, Button arctic, AbstractWidget options,
			AbstractWidget advancements, AbstractWidget stats, java.util.List<AbstractWidget> placed) {
		if (advancements == null || stats == null || Compat.widgetY(advancements) != Compat.widgetY(stats)) return false;
		int left = Compat.widgetX(advancements), rightX = Compat.widgetX(stats);
		int leftWidth = Compat.widgetWidth(advancements), rightWidth = Compat.widgetWidth(stats);
		int right = rightX + rightWidth;
		int fullWidth = right - left;
		int y = Compat.widgetY(options), height = Compat.widgetHeight(arctic);
		int optionsWidth = Compat.widgetWidth(options);
		if (left < 0 || leftWidth <= 0 || rightWidth <= 0 || rightX <= left + leftWidth || right > screen.width
				|| y < 0 || y + height > screen.height || Compat.widgetHeight(options) != height
				|| Compat.widgetX(options) != left || (optionsWidth != fullWidth && optionsWidth != leftWidth)) return false;
		if (!pauseSlotFree(rightX, right, y, height, placed, options)) return false;
		if (optionsWidth == fullWidth) {
			OPTIONS_SPLITS.put(options, new OptionsSplit(left, fullWidth, leftWidth));
			options.setWidth(leftWidth);
		}
		bounds(arctic, rightX, y, rightWidth);
		return true;
	}

	private static boolean pauseSlotFree(int left, int right, int y, int height,
			java.util.List<AbstractWidget> placed, AbstractWidget options) {
		for (AbstractWidget widget : placed) {
			if (widget == options) continue;
			int wx = Compat.widgetX(widget), wy = Compat.widgetY(widget);
			if (wx < right && wx + Compat.widgetWidth(widget) > left
					&& wy < y + height && wy + Compat.widgetHeight(widget) > y) return false;
		}
		return true;
	}

	private static final class OptionsSplit {
		final int x;
		final int fullWidth;
		final int halfWidth;

		OptionsSplit(int x, int fullWidth, int halfWidth) {
			this.x = x;
			this.fullWidth = fullWidth;
			this.halfWidth = halfWidth;
		}
	}

	//#if MC >= 26.1
	private static boolean movePauseIcons(Screen screen, int optionsY, java.util.List<AbstractWidget> placed) {
		int iconY = optionsY - 24;
		int newY = optionsY + 48;
		if (newY + 22 >= screen.height) return false;
		boolean found = false;
		for (AbstractWidget widget : placed) {
			if (widget.getY() != iconY) continue;
			if (!(widget instanceof net.minecraft.client.gui.components.SpriteIconButton)
					|| !free(widget.getX(), newY, widget.getWidth(), placed, widget, null)) return false;
			found = true;
		}
		if (!found) return false;
		for (AbstractWidget widget : placed) {
			if (widget.getY() == iconY) widget.setY(newY);
		}
		return true;
	}
	//#endif
	private static final java.util.List<String> PAUSE_KEYS = java.util.Arrays.asList(
			"menu.returnToGame", "menu.returnToMenu", "menu.disconnect");

	private static void layoutPauseAction(net.minecraft.client.gui.screens.Screen screen, Button arctic,
			java.util.List<AbstractWidget> placed) {
		AbstractWidget back = null, leave = null;
		for (AbstractWidget widget : placed) {
			if (!(widget instanceof Button)) continue;
			String key = Compat.labelKey(widget, PAUSE_KEYS);
			if ("menu.returnToGame".equals(key)) back = widget;
			if ("menu.returnToMenu".equals(key) || "menu.disconnect".equals(key)) leave = widget;
		}
		if (back == null) back = leave;
		if (back == null) {
			Compat.visible(arctic, false);
			return;
		}
		if (leave == null) leave = back;
		int x = Math.max(0, Compat.widgetX(back));
		int width = Math.min(screen.width, Compat.widgetX(back) + Compat.widgetWidth(back)) - x;
		PauseMenuLayout layout = new PauseMenuLayout(x, width, Compat.widgetHeight(arctic), screen.height);
		//#if MC < 1.20
		// These versions draw the Game Menu heading directly at y=40.
		layout.avoid(x, 40, width, 9);
		//#endif
		for (AbstractWidget widget : placed) {
			layout.avoid(Compat.widgetX(widget), Compat.widgetY(widget), Compat.widgetWidth(widget), Compat.widgetHeight(widget));
		}
		int y = layout.findY(Compat.widgetY(back), Compat.widgetY(leave) + Compat.widgetHeight(leave));
		Compat.visible(arctic, width > 0 && y >= 0);
		if (Compat.visible(arctic)) bounds(arctic, x, y, width);
	}

	/** Resize the two vanilla actions in place; their callbacks and third-party widgets stay intact. */
	private static boolean centerTitleAction(net.minecraft.client.gui.screens.Screen screen, Button arctic,
			java.util.List<net.minecraft.client.gui.components.AbstractWidget> placed) {
		net.minecraft.client.gui.components.AbstractWidget options = null, quit = null;
		for (net.minecraft.client.gui.components.AbstractWidget widget : placed) {
			// Newer versions return Button.Plain from the same vanilla builder used above.
			if (widget.getClass() != arctic.getClass()) continue;
			//#if MC >= 1.16
			String key = Compat.translationKey(widget.getMessage());
			if ("menu.options".equals(key)) options = widget;
			if ("menu.quit".equals(key)) quit = widget;
			//#else
			String label = Compat.rawLabel(widget);
			if (ArcticClient.platform().translate("menu.options", "Options...").equals(label)) options = widget;
			if (ArcticClient.platform().translate("menu.quit", "Quit Game").equals(label)) quit = widget;
			//#endif
		}
		if (options != null && quit != null && Compat.widgetY(options) == Compat.widgetY(quit)) {
			int left = Compat.widgetX(options), right = Compat.widgetX(quit) + Compat.widgetWidth(quit), y = Compat.widgetY(options);
			int third = (right - left - 8) / 3;
			if (third >= 50 && free(left + third + 4, y, third, placed, options, quit)) {
				options.setWidth(third);
				bounds(arctic, left + third + 4, y, third);
				bounds(quit, left + (third + 4) * 2, y, right - left - (third + 4) * 2);
				return true;
			}
		}
		// A mod changed the vanilla row: keep its layout and put our action in a free centered row.
		for (int y = screen.height / 4 + 48; y + 20 < screen.height - 16; y += 24) {
			if (free(screen.width / 2 - 38, y, 76, placed, null, null)) {
				bounds(arctic, screen.width / 2 - 38, y, 76); return true;
			}
		}
		return false;
	}

	private static boolean free(int x, int y, int width, java.util.List<net.minecraft.client.gui.components.AbstractWidget> placed,
			net.minecraft.client.gui.components.AbstractWidget exceptA, net.minecraft.client.gui.components.AbstractWidget exceptB) {
		for (net.minecraft.client.gui.components.AbstractWidget other : placed) {
			if (other == exceptA || other == exceptB) continue;
			int ox = Compat.widgetX(other), oy = Compat.widgetY(other);
			if (x < ox + Compat.widgetWidth(other) + 3 && x + width + 3 > ox && y < oy + Compat.widgetHeight(other) + 3 && y + 23 > oy) return false;
		}
		return true;
	}

	private static void bounds(net.minecraft.client.gui.components.AbstractWidget widget, int x, int y, int width) {
		//#if MC >= 1.19.3
		widget.setX(x); widget.setY(y);
		//#else
		widget.x = x; widget.y = y;
		//#endif
		widget.setWidth(width);
	}
}
