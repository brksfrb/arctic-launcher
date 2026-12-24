package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.menu.MenuCustomizer;
import com.arcticlauncher.legacy.LegacyDisconnectText;
import com.arcticlauncher.legacy.LegacyMenuTweaks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.multiplayer.MultiplayerScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.arcticlauncher.client.Lang;
/** Extend the original menus without replacing their screens or existing buttons. */
@Mixin({TitleScreen.class, MultiplayerScreen.class, DisconnectedScreen.class})
abstract class NativeMenuMixin extends Screen {
	@Unique private final java.util.Map<ButtonWidget, Runnable> arctic$actions = new java.util.LinkedHashMap<>();
	@Unique private com.arcticlauncher.client.servers.DisconnectedPage arctic$reconnect;
	@Unique private ButtonWidget arctic$cancel;
	@Unique private ButtonWidget arctic$main;
	@Unique private ButtonWidget arctic$hud;
	@Unique private ButtonWidget arctic$replays;
	/** Opens the Menu Editor; placed after the player's changes (LegacyMenuTweaks). */
	@Unique private ButtonWidget arctic$edit;
	@Inject(method = "init", at = @At("TAIL"))
	private void arctic$init(CallbackInfo ci) {
		arctic$actions.clear(); arctic$reconnect = null; arctic$cancel = null;
		arctic$main = arctic$add(ArcticClient.hubLabel(), () -> ArcticClient.platform().openPage(ArcticClient.hub()));
		LegacyMenuTweaks.own(arctic$main, MenuCustomizer.HUB);
		arctic$edit = null;
		if ((Object) this instanceof TitleScreen && MenuCustomizer.enabled()) {
			arctic$edit = LegacyMenuTweaks.editButton(arctic$add(Lang.t("mods.edit_menu"), () -> LegacyMenuTweaks.edit((Screen) (Object) this, buttons)));
		}
		arctic$hud = null;
		arctic$replays = null;
		if ((Object) this instanceof TitleScreen && ArcticClient.style() == com.arcticlauncher.client.style.Style.ARCTIC) {
			arctic$hud = LegacyMenuTweaks.own(arctic$add(Lang.t("mods.edit_hud"),
					() -> ArcticClient.platform().openPage(new com.arcticlauncher.client.menu.HudEditor())), MenuCustomizer.EDIT_HUD);
			if (com.arcticlauncher.client.replay.Replays.canWatch()) {
				arctic$replays = LegacyMenuTweaks.own(arctic$add(Lang.t("mods.replays"),
						() -> com.arcticlauncher.client.menu.Menus.open("replays")), MenuCustomizer.REPLAYS);
			}
		}
		if ((Object) this instanceof MultiplayerScreen) {
			arctic$add(Lang.t("platform.arctic_servers"), () -> com.arcticlauncher.legacy.ServerMenus.open((Screen) (Object) this));
		} else if ((Object) this instanceof DisconnectedScreen) {
			arctic$add(Lang.t("platform.arctic_disconnect"), () -> com.arcticlauncher.legacy.ServerMenus.open((Screen) (Object) this));
			Screen screen = (Screen) (Object) this;
			String[] text = LegacyDisconnectText.read(screen);
			arctic$reconnect = new com.arcticlauncher.client.servers.DisconnectedPage(text[0], text[1],
					() -> MinecraftClient.getInstance().currentScreen == screen);
			if (arctic$reconnect.canReconnect()) {
				arctic$add(Lang.t("platform.reconnect"), arctic$reconnect::reconnect);
				arctic$cancel = arctic$add(Lang.t("platform.cancel_auto"), arctic$reconnect::cancelReconnect);
			}
		}
	}
	@Unique private ButtonWidget arctic$add(String label, Runnable action) {
		ButtonWidget button = new ButtonWidget(9500 + arctic$actions.size(), 4, 4, 76, 20, label);
		arctic$actions.put(button, action); buttons.add(button); return button;
	}
	@Inject(method = "buttonClicked", at = @At("HEAD"), cancellable = true)
	private void arctic$click(ButtonWidget button, CallbackInfo ci) {
		Runnable action = arctic$actions.get(button);
		if (action != null) { action.run(); ci.cancel(); }
	}
	@Inject(method = "render", at = @At("HEAD"))
	private void arctic$layout(int mouseX, int mouseY, float delta, CallbackInfo ci) {
		if (arctic$reconnect != null) {
			if (arctic$cancel != null) arctic$cancel.visible = arctic$reconnect.autoOn();
			arctic$reconnect.tickReconnect();
		}
		if ((Object) this instanceof TitleScreen) {
			LegacyMenuTweaks.before(buttons);
			arctic$place();
			LegacyMenuTweaks.after((Screen) (Object) this, MenuCustomizer.TITLE, buttons);
		} else {
			arctic$place();
		}
	}

	@Unique private void arctic$place() {
		java.util.List<ButtonWidget> placed = new java.util.ArrayList<>();
		for (Object o : buttons) {
			ButtonWidget b = (ButtonWidget) o;
			if (!arctic$actions.containsKey(b) && b.visible) placed.add(b);
		}
		for (ButtonWidget button : arctic$actions.keySet()) {
			if (!button.visible || button == arctic$edit) continue;
			if (button == arctic$hud || button == arctic$replays) {
				// Nearest the corner first: Replays, then Edit HUD; only the ones present take a place.
				int x = width - 82 - 80 * (button == arctic$hud && arctic$replays != null && arctic$replays.visible ? 1 : 0);
				if (x >= 4 && arctic$free(x, 6, 76, placed, null, null)) {
					button.x = x;
					button.y = 6;
					placed.add(button);
					continue;
				}
			}
			if (button == arctic$main && (Object) this instanceof TitleScreen && ArcticClient.restyles() && arctic$center(button, placed)) {
				placed.add(button); continue;
			}
			((com.arcticlauncher.legacy.LegacyButtonBounds) button).arctic$width(76);
			boolean found = false;
			for (int y = 4; y + 20 <= height - 4 && !found; y += 24) {
				for (int x = 4; x + 76 <= width - 4; x += 80) {
					boolean free = true;
					for (ButtonWidget b : placed) {
						com.arcticlauncher.legacy.LegacyButtonBounds size = (com.arcticlauncher.legacy.LegacyButtonBounds) b;
						if (x < b.x + size.arctic$width() + 3 && x + 79 > b.x && y < b.y + size.arctic$height() + 3 && y + 23 > b.y) { free = false; break; }
					}
					if (free) { button.x = x; button.y = y; placed.add(button); found = true; break; }
				}
			}
		}
	}

	@Unique private boolean arctic$center(ButtonWidget main, java.util.List<ButtonWidget> placed) {
		ButtonWidget options = null, quit = null;
		for (ButtonWidget b : placed) {
			if (b.getClass() != ButtonWidget.class) continue;
			if (b.id == 0) options = b;
			if (b.id == 4) quit = b;
		}
		if (options != null && quit != null && options.y == quit.y) {
			int left = options.x, right = quit.x + ((com.arcticlauncher.legacy.LegacyButtonBounds) quit).arctic$width();
			int third = (right - left - 8) / 3;
			if (third >= 50 && arctic$free(left + third + 4, options.y, third, placed, options, quit)) {
				((com.arcticlauncher.legacy.LegacyButtonBounds) options).arctic$width(third);
				main.x = left + third + 4; main.y = options.y;
				((com.arcticlauncher.legacy.LegacyButtonBounds) main).arctic$width(third);
				quit.x = left + (third + 4) * 2;
				((com.arcticlauncher.legacy.LegacyButtonBounds) quit).arctic$width(right - quit.x);
				return true;
			}
		}
		for (int y = height / 4 + 48; y + 20 < height - 16; y += 24) {
			if (arctic$free(width / 2 - 38, y, 76, placed, null, null)) {
				main.x = width / 2 - 38; main.y = y;
				((com.arcticlauncher.legacy.LegacyButtonBounds) main).arctic$width(76); return true;
			}
		}
		return false;
	}

	@Unique private boolean arctic$free(int x, int y, int w, java.util.List<ButtonWidget> placed, ButtonWidget a, ButtonWidget b) {
		for (ButtonWidget other : placed) {
			if (other == a || other == b) continue;
			com.arcticlauncher.legacy.LegacyButtonBounds size = (com.arcticlauncher.legacy.LegacyButtonBounds) other;
			if (x < other.x + size.arctic$width() + 3 && x + w + 3 > other.x && y < other.y + size.arctic$height() + 3 && y + 23 > other.y) return false;
		}
		return true;
	}
}
