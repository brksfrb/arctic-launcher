package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.BrandMark;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.ui.Widget;

/** Shared frame and navigation for the catalog and full settings. */
final class MenuFrame {
	private static final Mod.Category[] BASE = {
			Mod.Category.ALL, Mod.Category.HUD, Mod.Category.VISUAL, Mod.Category.GAMEPLAY,
			Mod.Category.CHAT, Mod.Category.SOCIAL, Mod.Category.CLIENT
	};
	private static final String[] BASE_ICONS = {
			"asset:icons/mods", "asset:icons/hud", "asset:icons/light", "asset:icons/movement",
			"asset:icons/chat", "asset:icons/friends", "asset:icons/settings"
	};
	/** Sidebar buttons at the bottom, above the account card: page id, label key, icon. */
	static final String SOCIAL = "friends";
	static final String COSMETICS = "cosmetics";
	/** The account card under them opens the Accounts page (the old "account" tile's id still works). */
	static final String ACCOUNTS = "account";
	/** The client's own settings: a button of the same kind, right below the account card. */
	static final String SETTINGS = "settings";
	private static final String[][] PAGES = {
			{SOCIAL, "mods.social", "asset:icons/friends"},
			{COSMETICS, "mods.cosmetics", "asset:icons/looks"},
	};
	private static final String[] SETTINGS_PAGE = {SETTINGS, "mods.settings", "asset:icons/settings"};
	/** Room kept between the category list and the sidebar buttons. */
	private static final int SPLIT = 6;
	/** The sidebar's categories: New (under All) only while the latest release added something. */
	final Mod.Category[] cats;
	private final String[] icons;
	final int x, y, right, bottom, content, top;
	private final int divider;
	final boolean sidebar;
	/** Sidebar rows: pitch between rows, and the account card's height (0: none). */
	final int pitch, account;

	int listTop() {
		return top + 34;
	}

	/** The Settings button: the last row, under the account card. */
	private int settingsTop() {
		return bottom - 8 - (pitch - 2);
	}

	/** The account card sits right above Settings. */
	private int accountTop() {
		return settingsTop() - 2 - account;
	}

	/** The Social and Cosmetics buttons sit at the bottom, stacked right above the account card (or Settings). */
	int pagesTop() {
		int below = account > 0 ? accountTop() : settingsTop();
		return below - PAGES.length * pitch;
	}

	private static boolean showNew() {
		try {
			return ModCatalog.hasLatest();
		} catch (RuntimeException e) {
			return false;
		}
	}

	MenuFrame(int width, int height) {
		this(width, height, showNew());
	}

	MenuFrame(int width, int height, boolean withNew) {
		int n = BASE.length + (withNew ? 1 : 0);
		cats = new Mod.Category[n];
		icons = new String[n];
		for (int i = 0, j = 0; i < BASE.length; i++, j++) {
			cats[j] = BASE[i];
			icons[j] = BASE_ICONS[i];
			if (withNew && i == 0) {
				cats[++j] = Mod.Category.NEW;
				icons[j] = "asset:icons/glint";
			}
		}
		x = width >= 450 ? 10 : 4;
		y = height >= 260 ? 10 : 4;
		right = Math.max(x + 1, width - x);
		bottom = Math.max(y + 1, height - y);
		sidebar = width >= 400 && height >= 200;
		divider = x + 132;
		content = sidebar ? divider + 10 : x + 8;
		top = y + 8;
		// Rows as roomy as fit with the account card, then a slim card, then none.
		int rows = cats.length + PAGES.length + 1;
		int p = 15, a = 0;
		search:
		for (int[] pass : new int[][] {{40, 20}, {26, 20}, {40, 15}, {26, 15}, {0, 15}}) {
			for (int pp = 24; pp >= pass[1]; pp--) {
				int end = listTop() + rows * pp + SPLIT;
				if (end <= (pass[0] == 0 ? bottom - 8 : bottom - 12 - pass[0])) {
					p = pp;
					a = pass[0];
					break search;
				}
			}
		}
		pitch = p;
		account = a;
	}

	/** The New entry's dot, until the category was opened once for this release. */
	private static boolean dot(Mod.Category category) {
		return category == Mod.Category.NEW && ModCatalog.categoryDot();
	}

	int end() {
		return right - 8;
	}

	/**
	 * The categories, the Social and Cosmetics buttons, the account card and Settings.
	 * {@code page} is the sidebar page shown now (null: none); {@code openPage}
	 * opens one by id ({@link #SOCIAL}, {@link #COSMETICS}, {@link #SETTINGS}).
	 */
	int navigation(Host host, Mod.Category selected, java.util.function.Consumer<Mod.Category> change, Runnable openAccount,
			String page, java.util.function.Consumer<String> openPage) {
		if (!sidebar) {
			String[][] pages = {PAGES[0], PAGES[1], SETTINGS_PAGE};
			int cells = cats.length + pages.length;
			int cell = Math.max(1, (end() - content) / cells);
			for (int i = 0; i < cats.length; i++) {
				final Mod.Category category = cats[i];
				host.add(new com.arcticlauncher.client.ui.Button(category.title() + (dot(category) ? " \u2022" : ""), () -> change.accept(category))
						.selected(page == null && category == selected)).bounds(content + i * cell, top + 24, cell - 1, 16).chrome = true;
			}
			for (int i = 0; i < pages.length; i++) {
				final String id = pages[i][0];
				host.add(new com.arcticlauncher.client.ui.Button(Lang.t(pages[i][1]), () -> openPage.accept(id))
						.selected(id.equals(page))).bounds(content + (cats.length + i) * cell, top + 24, cell - 1, 16).chrome = true;
			}
			return top + 44;
		}
		for (int i = 0; i < cats.length; i++) {
			int index = i;
			Mod.Category category = cats[index];
			host.add(new Widget() {
				@Override
				protected void draw(Gfx g, Style s, int mx, int my, float dt) {
					boolean active = page == null && selected == category;
					if (active || hover > 0) {
						int fill = active ? Draw.alpha(s.accent, 0.22f) : Draw.alpha(s.buttonHover, hover);
						Draw.round(g, x, y, x + w, y + h, 3, fill);
					}
					if (active) {
						g.fill(x, y + 4, x + 2, y + h - 4, s.accent);
					}
					g.texture(icons[index], x + 7, y + (h - 10) / 2, 11, 11, 0, 0, 32, 32, 32, 32);
					g.text(Draw.fit(g, category.title(), w - 38), x + 22, y + (h - 8) / 2, active ? s.accent : s.muted, false);
					if (dot(category)) {
						Draw.disc(g, x + w - 9, y + h / 2, h >= 16 ? 3 : 2, s.accent);
					}
				}

				@Override
				public boolean click(double mx, double my, int button) {
					if (button != Keys.MOUSE_LEFT) return false;
					change.accept(category);
					return true;
				}
			}).bounds(x + 6, listTop() + i * pitch, divider - x - 12, pitch - 2).chrome = true;
		}
		for (int i = 0; i <= PAGES.length; i++) {
			final String[] entry = i < PAGES.length ? PAGES[i] : SETTINGS_PAGE;
			final String id = entry[0];
			final String label = Lang.t(entry[1]);
			final String icon = entry[2];
			int rowTop = i < PAGES.length ? pagesTop() + i * pitch : settingsTop();
			host.add(new Widget() {
				@Override
				protected void draw(Gfx g, Style s, int mx, int my, float dt) {
					boolean active = id.equals(page);
					// The pause-menu button, outlined in the accent while its page is open.
					Skin.button(g, s, x, y, w, h, true, active ? 1f : hover);
					if (active) Draw.outline(g, x, y, x + w, y + h, 2, s.accent);
					int iconSize = Math.min(11, h - 4);
					g.texture(icon, x + 7, y + (h - iconSize) / 2, iconSize, iconSize, 0, 0, 32, 32, 32, 32);
					g.text(Draw.fit(g, label, w - 26), x + 22, y + (h - 8) / 2, active ? s.accent : s.text, false);
				}

				@Override
				public boolean click(double mx, double my, int button) {
					if (button != Keys.MOUSE_LEFT) return false;
					openPage.accept(id);
					return true;
				}
			}).bounds(x + 6, rowTop, divider - x - 12, pitch - 2).chrome = true;
		}
		if (account > 0) {
			String player = ArcticClient.platform().playerName();
			String accounts = Lang.t("mods.accounts");
			host.add(new Widget() {
				@Override
				protected void draw(Gfx g, Style s, int mx, int my, float dt) {
					boolean active = ACCOUNTS.equals(page);
					Skin.button(g, s, x, y, w, h, true, active ? 1f : hover);
					if (active) Draw.outline(g, x, y, x + w, y + h, 2, s.accent);
					int icon = h >= 30 ? 16 : 12;
					g.texture("asset:icons/account", x + 4, y + (h - icon) / 2, icon, icon, 0, 0, 32, 32, 32, 32);
					if (h >= 30) {
						g.text(Draw.fit(g, player, w - 27), x + 23, y + 6, s.text, false);
						g.text(Draw.fit(g, accounts, w - 27), x + 23, y + 20, s.muted, false);
					} else {
						g.text(Draw.fit(g, player, w - 23), x + 19, y + (h - 8) / 2, s.text, false);
					}
				}

				@Override
				public boolean click(double mx, double my, int button) {
					if (button != Keys.MOUSE_LEFT) return false;
					openAccount.run();
					return true;
				}
			}).bounds(x + 6, accountTop(), divider - x - 12, account).chrome = true;
		}
		return top + 24;
	}

	void draw(Gfx g, Style s) {
		Skin.panel(g, s, x, y, right, bottom);
		if (!sidebar) return;
		g.gradient(x + 2, y + 2, divider, bottom - 2, 0x9C081120, 0x78050C17);
		int line = Draw.alpha(s.border, 0.55f);
		g.fill(divider, top, divider + 1, bottom - 8, line);
		g.fill(x + 6, top + 24, divider - 6, top + 25, line);
		int split = pagesTop() - SPLIT / 2 - 1;
		g.fill(x + 6, split, divider - 6, split + 1, line);
		BrandMark.draw(g, x + 9, top + 3, 14);
		g.text("§lArctic", x + 29, top + 1, s.text, false); // i18n-ignore: brand
		g.text(Lang.t("mods.client"), x + 29, top + 12, s.muted, false);
	}
}
