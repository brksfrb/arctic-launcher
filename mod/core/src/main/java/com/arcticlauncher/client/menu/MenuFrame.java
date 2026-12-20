package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.BrandMark;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Frost;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Ice;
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
		return top + 30;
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
		x = width >= 450 ? 14 : 5;
		y = height >= 260 ? 15 : 5;
		right = Math.max(x + 1, width - x);
		bottom = Math.max(y + 1, height - y);
		sidebar = width >= 400 && height >= 200;
		divider = x + (width >= 560 ? 124 : 114);
		content = sidebar ? divider + 8 : x + 6;
		top = y + 7;
		// Rows as roomy as fit with the account card, then a slim card, then none.
		int rows = cats.length + PAGES.length + 1;
		int p = 14, a = 0;
		search:
		for (int[] pass : new int[][] {{36, 18}, {22, 18}, {36, 14}, {22, 14}, {0, 14}}) {
			for (int pp = 20; pp >= pass[1]; pp--) {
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
					if (s == Style.D4) {
						row(g, x, y, w, h, icons[index], category.title(), active, hover, dot(category));
						return;
					}
					if (active || hover > 0) {
						int fill = active ? 0xFF153F56 : Draw.alpha(s.buttonHover, hover);
						Draw.round(g, x, y, x + w, y + h, 2, fill);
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
					if (s == Style.D4) {
						row(g, x, y, w, h, icon, label, active, hover, false);
						return;
					}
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
					if (s == Style.D4) {
						accountCard(g, x, y, w, h, player, accounts, active, hover);
						return;
					}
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

	/** A sidebar row in the frosted style: icon and label, the open one a pill with a glowing dot. */
	private static void row(Gfx g, int x, int y, int w, int h, String icon, String label, boolean active, float hover, boolean dot) {
		if (active) {
			Ice.box(g, x, y, x + w, y + h, 5, Ice.ACTIVE, Ice.CYAN);
			Ice.glow(g, x + w - 9, y + h / 2, Ice.CYAN);
		} else if (hover > 0f) {
			Ice.box(g, x, y, x + w, y + h, 5, Draw.alpha(0xFF15263A, hover), Draw.alpha(Ice.EDGE, hover));
		}
		int size = Math.min(11, h - 4);
		int ink = active ? Ice.TEXT : Draw.mix(0xFFA9BCD0, Ice.TEXT, hover);
		g.textureTinted(icon, x + 7, y + (h - size) / 2, size, size, 0, 0, 32, 32, 32, 32, active ? 0xFF9ADCFF : ink);
		g.text(Draw.fit(g, label, w - 38), x + 23, y + (h - 8) / 2, ink, false);
		if (dot && !active) Ice.glow(g, x + w - 9, y + h / 2, Ice.CYAN);
	}

	/** The account card: the player's face, name and "Accounts". */
	private static void accountCard(Gfx g, int x, int y, int w, int h, String player, String accounts, boolean active, float hover) {
		Ice.box(g, x, y, x + w, y + h, 5, Draw.mix(0xF0111B28, 0xF4182638, hover), active ? Ice.CYAN : Draw.mix(Ice.EDGE, 0xA0A8D8F8, hover));
		int size = h >= 30 ? 20 : 12;
		int hx = x + 6, hy = y + (h - size) / 2;
		face(g, player, hx, hy, size);
		int tx = hx + size + 6;
		if (h >= 30) {
			g.text(Ice.bold(g, player, x + w - tx - 5), tx, y + h / 2 - 9, Ice.TEXT, false);
			g.text(Draw.fit(g, accounts, x + w - tx - 4), tx, y + h / 2 + 2, Ice.MUTED, false);
		} else {
			g.text(Draw.fit(g, player, x + w - tx - 4), tx, y + (h - 8) / 2, Ice.TEXT, false);
		}
	}

	/** The player's skin face (with its hat layer) when known, else their initial on an ice tile. */
	private static void face(Gfx g, String player, int x, int y, int size) {
		com.arcticlauncher.client.social.Social social = ArcticClient.social();
		java.util.UUID id = ArcticClient.platform().playerId();
		com.arcticlauncher.client.social.FriendHeads.Head head = social == null || id == null ? null
				: social.heads().head(id.toString().replace("-", ""));
		if (head != null) {
			g.texture(head.key, x, y, size, size, 8, 8, 8, 8, head.texW, head.texH);
			if (head.texH == 64) g.texture(head.key, x, y, size, size, 40, 8, 8, 8, head.texW, head.texH);
			Draw.outline(g, x - 1, y - 1, x + size + 1, y + size + 1, 0, Ice.EDGE);
			return;
		}
		Ice.box(g, x, y, x + size, y + size, 3, 0xFF1D4C6E, Ice.EDGE);
		String initial = player == null || player.isEmpty() ? "?" : player.substring(0, 1).toUpperCase(java.util.Locale.ROOT);
		Draw.centered(g, initial, x + size / 2 + 1, y + (size - 8) / 2, Ice.TEXT, true);
	}

	/** Under "ARCTIC CLIENT": the client's version (from the launcher), else the game's. */
	private static String version() {
		String version = System.getProperty("arctic.launcher");
		if (version != null && !version.isEmpty()) return "v" + version; // i18n-ignore: version
		String game = ArcticClient.platform().minecraftVersion();
		return game == null ? "" : game;
	}

	void draw(Gfx g, Style s) {
		if (s == Style.D4) {
			drawFrosted(g);
			return;
		}
		Skin.panel(g, s, x, y, right, bottom);
		if (!sidebar) return;
		g.fill(x + 1, y + 1, divider, bottom - 1, 0xBD070F1A);
		g.fill(divider, top, divider + 1, bottom - 8, s.border);
		g.fill(x + 6, top + 24, divider - 6, top + 25, s.border);
		int split = pagesTop() - SPLIT / 2 - 1;
		g.fill(x + 6, split, divider - 6, split + 1, s.border);
		BrandMark.draw(g, x + 9, top + 3, 14);
		g.text("§lArctic", x + 29, top + 1, s.text, false); // i18n-ignore: brand
		g.text(Lang.t("mods.client"), x + 29, top + 12, s.muted, false);
	}

	/** The frosted window: navy glass, a deeper sidebar, an ice rim and the brand. */
	private void drawFrosted(Gfx g) {
		Draw.smooth(g, x, y, right, bottom, 6, Ice.PANEL);
		if (sidebar) {
			Draw.smooth(g, x, y, divider, bottom, 6, Ice.SIDEBAR);
			// Square on the right, where the content pane starts.
			g.fill(divider - 6, y, divider, bottom, Ice.SIDEBAR);
		}
		Frost.rim(g, x, y, right, bottom, Math.min(34, Math.min(right - x, bottom - y) / 3), 6, 0xF2FFFFFF);
		Draw.smoothOutline(g, x, y, right, bottom, 6, Ice.HAIRLINE);
		if (!sidebar) return;
		g.fill(divider, top, divider + 1, bottom - 8, Ice.DIVIDER);
		int split = pagesTop() - SPLIT / 2 - 1;
		g.fill(x + 10, split, divider - 10, split + 1, Ice.DIVIDER);
		BrandMark.draw(g, x + 10, top + 2, 15);
		int room = divider - x - 34;
		g.text(Ice.bold(g, "ARCTIC CLIENT", room), x + 30, top + 2, Ice.TEXT, false); // i18n-ignore: brand
		g.text(Draw.fit(g, version(), room), x + 30, top + 13, Ice.MUTED, false);
	}
}
