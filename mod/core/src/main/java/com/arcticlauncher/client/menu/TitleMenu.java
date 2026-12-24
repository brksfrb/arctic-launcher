package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.MenuAction;
import com.arcticlauncher.client.config.MenuTweak;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.NativeMenuButton;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Page;
import java.util.ArrayList;
import java.util.List;

import com.arcticlauncher.client.Lang;
/** Arctic's title screen, in place of Minecraft's. */
public final class TitleMenu extends Page {
	private static final int BUTTON_W = 200;
	private static final int BUTTON_H = 20;
	private static final int GAP = 4;

	/** The buttons as laid out before the player's changes, for the Menu Editor. */
	private final List<MenuButton> laidOut = new ArrayList<MenuButton>();

	@Override
	public boolean ownBackground() {
		return true;
	}

	@Override
	public boolean closeOnEscape() {
		return false;
	}

	@Override
	public boolean pausesGame() {
		return false;
	}

	private int buttonsTop() {
		return height / 4 + 48;
	}

	/** The game's own word for it in the player's language (these buttons stand in for its own). */
	private static String tr(String key, String english) {
		return ArcticClient.platform().translate(key, english);
	}

	@Override
	protected void build() {
		laidOut.clear();
		int left = width / 2 - BUTTON_W / 2;
		int y = buttonsTop();
		button("menu.singleplayer", tr("menu.singleplayer", "Singleplayer"), run(MenuAction.SINGLEPLAYER), left, y, BUTTON_W);
		y += BUTTON_H + GAP;
		button("menu.multiplayer", tr("menu.multiplayer", Lang.t("mods.multiplayer")), run(MenuAction.MULTIPLAYER), left, y, BUTTON_W);
		y += BUTTON_H + GAP;
		button("menu.online", tr("menu.online", Lang.t("mods.realms")), run(MenuAction.REALMS), left, y, BUTTON_W);
		y += BUTTON_H + GAP * 3;
		int third = (BUTTON_W - GAP * 2) / 3;
		// Vanilla's spot: a square icon button just left of Options.
		place(MenuButton.picture("options.language", "", left - BUTTON_H - GAP, y, BUTTON_H, BUTTON_H, false), new Button("", run(MenuAction.LANGUAGE)) {
			private final NativeMenuButton chrome = new NativeMenuButton();

			@Override
			protected void draw(Gfx g, Style s, int mx, int my, float dt) {
				boolean over = mx >= x && my >= y && mx < x + w && my < y + h;
				chrome.drawIcon(g, x, y, w, h, NativeMenuButton.Glyph.GLOBE, enabled, over);
			}
		});
		button("menu.options", tr("menu.options", Lang.t("mods.options")), run(MenuAction.OPTIONS), left, y, third);
		button(MenuCustomizer.HUB, ArcticClient.hubLabel(), new Runnable() {
			@Override
			public void run() {
				ArcticClient.platform().openPage(ArcticClient.hub());
			}
		}, left + third + GAP, y, third);
		button("menu.quit", tr("menu.quit", Lang.t("mods.quit")), run(MenuAction.QUIT), left + (third + GAP) * 2, y, BUTTON_W - (third + GAP) * 2);
		if (MenuCustomizer.enabled()) {
			corner(Lang.t("mods.edit_menu"), () -> MenuCustomizer.open(MenuCustomizer.TITLE, laidOut, width, height), width - 6);
		}
	}

	private void button(String id, String label, Runnable action, int x, int y, int w) {
		MenuButton b = MenuButton.text(id, label, x, y, w, BUTTON_H);
		MenuTweak t = MenuCustomizer.tweak(MenuCustomizer.TITLE, id);
		Button widget = new Button(t != null && t.label != null ? t.label : label, action);
		place(b, b.primary() ? widget.primary() : widget);
	}

	/** Add a button where the player put it (see {@link MenuCustomizer}), unless they hid it. */
	private void place(MenuButton b, Button widget) {
		laidOut.add(b);
		MenuTweak t = MenuCustomizer.tweak(MenuCustomizer.TITLE, b.id);
		int[] r = MenuCustomizer.rect(t, b.x, b.y, b.w, b.h, width, height);
		add(widget).bounds(r[0], r[1], r[2], r[3]);
		widget.visible = t == null || !t.hidden;
	}

	/** A small button in the top-right corner, right edge at {@code right}. */
	private void corner(String label, Runnable action, int right) {
		int w = 76;
		add(new Button(label, action)).bounds(right - w, 6, w, 16);
	}

	private static Runnable run(final MenuAction action) {
		return new Runnable() {
			@Override
			public void run() {
				ArcticClient.platform().action(action);
			}
		};
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		TitleBranding.draw(g, width, height);
	}

	@Override
	protected void drawAbove(Gfx g, Style s, int mx, int my) {
		int y = height - 12;
		g.text("Arctic Client", 6, y, s.muted, true);
		String who = ArcticClient.platform().playerName();
		g.text(who, width - 6 - g.textWidth(who), y, s.muted, true);
	}
}
