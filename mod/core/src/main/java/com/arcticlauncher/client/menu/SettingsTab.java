package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.MenuKey;
import com.arcticlauncher.client.SearchKey;
import com.arcticlauncher.client.ui.KeyButton;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Label;

/**
 * The client's own settings, opened by the sidebar's Settings button: the Mods grid's tile size, how the menus look
 * (what the Menu Style card was), and the client's keys. Mods' settings stay on their cards.
 */
final class SettingsTab implements MenuTab {
	private static final int CARD_H = 66;
	private static final int GAP = 6;
	private static final int LINE = 12;

	@Override
	public String title() {
		return Lang.t("mods.settings");
	}

	@Override
	public String hint() {
		return Lang.t("mods.settings_hint");
	}

	@Override
	public void build(final Host host, int x, int top, int w, int bottom) {
		final ClientConfig c = ArcticClient.config();
		Form f = new Form(host, x, top, w, bottom);

		f.section(Lang.t("mods.layout"));
		f.choice(Lang.t("mods.tile_size"), new String[] {Lang.t("mods.tile_small"), Lang.t("mods.tile_medium"), Lang.t("mods.tile_big")},
				() -> Math.max(0, Math.min(ClientConfig.TILE_BIG, c.modTileSize)), c::pickTileSize);

		f.section(Lang.t("mods.menu_style"));
		f.note(Lang.t("mods.how_minecrafts_menus_look_changes_apply"));
		f.gap(4);
		Style[] all = Style.ALL;
		int cardW = (f.w - GAP * (all.length - 1)) / all.length;
		int cardsTop = f.row(CARD_H + 6);
		for (int i = 0; i < all.length; i++) {
			final Style style = all[i];
			boolean chosen = style.id.equals(ArcticClient.style().id);
			f.put(new StyleCard(style, chosen, () -> {
				c.style = style.id;
				ArcticClient.saveConfig();
				host.rebuild();
			}), x + i * (cardW + GAP), cardsTop, cardW, CARD_H);
		}
		Style chosen = ArcticClient.style();
		f.put(new Label(chosen.name, Label.Kind.ACCENT), x, f.row(LINE), f.w, LINE);
		f.put(new Label(Lang.t(chosen.description), Label.Kind.MUTED), x, f.row(LINE + 4), f.w, LINE);
		f.toggle(Lang.t("mods.fancy"), Lang.t("mods.smooth_font_and_rounded_smooth_shapes"), () -> c.fancy, on -> {
			c.fancy = on;
			ArcticClient.platform().setSmoothFont(on);
		});
		f.toggle(Lang.t("mods.smooth_edges"), Lang.t("mods.anti_aliased_letter_edges_off_every_pixel_of"), () -> c.fontAntialias, on -> {
			c.fontAntialias = on;
			ArcticClient.platform().reloadFonts();
		});
		if (ArcticClient.platform().hasLoadingScreen()) {
			f.toggle(Lang.t("mods.loading_screen"), Lang.t("mods.loading_screen_hint"), () -> c.arcticLoadingScreen, on -> c.arcticLoadingScreen = on);
		}

		f.section(Lang.t("mods.hud_style"));
		final String[][] hudStyles = com.arcticlauncher.client.hud.HudStyles.ALL;
		String[] hudStyleNames = new String[hudStyles.length];
		for (int i = 0; i < hudStyles.length; i++) {
			hudStyleNames[i] = Lang.t(hudStyles[i][1]);
		}
		f.choice(Lang.t("mods.style"), hudStyleNames, () -> {
			for (int i = 0; i < hudStyles.length; i++) {
				if (hudStyles[i][0].equals(c.hudStyle)) {
					return i;
				}
			}
			return -1;
		}, i -> {
			c.hudStyle = hudStyles[i][0];
			com.arcticlauncher.client.hud.HudStyles.apply(c.hudStyle, ArcticClient.hud(), ArcticClient.style());
		});
		for (String[] hs : hudStyles) {
			f.note(Lang.t(hs[1]) + ": " + Lang.t(hs[2]));
		}
		f.note(Lang.t("mods.change_single_widgets_on_their_own_pages"));

		f.section(Lang.t("mods.menu_editor"));
		f.toggle(Lang.t("mods.menu_editor"), Lang.t("mods.menu_editor_hint"), () -> c.menuEditor, on -> {
			c.menuEditor = on;
			MenuCustomizer.changed();
		});
		int btnGap = 8;
		int halfW = (f.w - btnGap) / 2;
		int btnY = f.row(26);
		f.put(new Button(Lang.t("mods.edit_title_screen"), () -> MenuCustomizer.openStandalone(MenuCustomizer.TITLE)), x, btnY, halfW, 22);
		f.put(new Button(Lang.t("mods.edit_pause_menu"), () -> MenuCustomizer.openStandalone(MenuCustomizer.PAUSE)), x + halfW + btnGap, btnY, f.w - halfW - btnGap, 22);
		f.toggle(Lang.t("mods.menu_editor_pencil"), Lang.t("mods.menu_editor_pencil_hint"), () -> c.menuEditorPencil, on -> {
			c.menuEditorPencil = on;
			MenuCustomizer.changed();
		});
		f.choice(Lang.t("mods.menu_editor_corner"), Lang.all("mods.corner_top_left", "mods.corner_top_right", "mods.corner_bottom_left", "mods.corner_bottom_right"),
				() -> c.menuEditorCorner, i -> {
					c.menuEditorCorner = i;
					MenuCustomizer.changed();
				});

		f.section(Lang.t("mods.controls"));
		f.key(Lang.t("mods.menu_key"), Lang.t("mods.also_in_minecrafts_controls_under_arctic_esc_restores"),
				Form.key(MenuKey::current, MenuKey::set));
		if (ArcticClient.platform().hasFeatures()) {
			f.comboKey(Lang.t("mods.search_shortcut"), Lang.t("mods.search_shortcut_hint"), new KeyButton.Binding() {
				@Override public String get() { return SearchKey.current(); }
				@Override public void set(String k) { SearchKey.set(k); }
				@Override public boolean combo() { return true; }
				@Override public String reset() { return SearchKey.DEFAULT; }
			}, SearchKey::conflict);
			f.toggle(Lang.t("mods.command_palette"), Lang.t("mods.command_palette_hint"), () -> c.commandPalette, on -> c.commandPalette = on);
		}

		f.done();
	}
}
