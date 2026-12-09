package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.ui.Page;

/**
 * Where the Arctic menu opens: the menu key in a world shows the HUD screen
 * (drag widgets, then Mods); elsewhere it's straight to the Mods screen.
 * Pages can also be opened by name ("friends", "packs", a mod's id…).
 */
public final class Menus {
	private Menus() {}

	/** What the menu key opens right now. */
	public static Page home() {
		if (ArcticClient.platform().inWorld() && ArcticClient.platform().hasFeatures()) {
			return new HudEditor();
		}
		return new ModsScreen();
	}

	/** The hub the Arctic button opens. */
	public static Page hub() {
		return new ArcticHub();
	}

	/** The number on the Arctic button: unread chat plus new features. */
	public static int badge() {
		return ArcticHub.badge();
	}

	public static void open() {
		ArcticClient.platform().openPage(home());
	}

	public static void mods() {
		ArcticClient.platform().openPage(new ModsScreen());
	}

	/** Mods, whose Escape returns to {@code from} (Edit HUD, the hub…) instead of closing the menu. */
	public static void mods(Page from) {
		ArcticClient.platform().openPage(modsPage(from));
	}

	/** {@link #mods(Page)}'s page, for tests and callers that open it themselves. */
	public static Page modsPage(Page from) {
		return new ModsScreen(from);
	}

	/** A page by name: a mod's id ("zoom", "hud.fps", "packs", "friends", …), or "mods". */
	public static Page page(String id) {
		return page(id, null);
	}

	/** {@link #page(String)}, whose back arrow returns to {@code from}. */
	static Page page(String id, Page from) {
		if ("mods".equals(id)) {
			return new ModsScreen(from);
		}
		if (MenuFrame.COSMETICS.equals(id)) {
			return new TabPage(new CosmeticsTab(), cosmetics(), from);
		}
		if (TroubleLink.PAGE.equals(id)) {
			// Not a catalog card: Cosmetics links here (Troubleshoot); the old id keeps working.
			return new TabPage(new LooksCheckTab(), new Mod(TroubleLink.PAGE, com.arcticlauncher.client.Lang.t("mods.cosmetics_check"),
					com.arcticlauncher.client.Lang.t("mods.why_cant_others_see_my_look_what_this_game"), "looks", Mod.Category.CLIENT, ""), from);
		}
		if (MenuFrame.ACCOUNTS.equals(id)) {
			return new TabPage(new AccountPage(), accounts(), from);
		}
		if (opensSettings(id)) {
			return settingsPage(from);
		}
		for (Mod m : ModCatalog.all()) {
			if (m.id.equals(id)) {
				return pageFor(m, from);
			}
		}
		return new ModsScreen();
	}

	/** Ids that open the client's Settings page: its own, and the old cards whose settings moved there. */
	private static final java.util.Set<String> SETTINGS_IDS = new java.util.HashSet<String>(java.util.Arrays.asList(
			MenuFrame.SETTINGS, "style", "menukey", "palette", "mojangblocklist"));

	static boolean opensSettings(String id) {
		return SETTINGS_IDS.contains(id);
	}

	/** The client's Settings page (Layout, Menu Style, Controls, Connection), whose back arrow returns to {@code from}. */
	static Page settingsPage(Page from) {
		return new TabPage(new SettingsTab(), settings(), from);
	}

	public static void open(String id) {
		ArcticClient.platform().openPage(page(id));
	}

	/** Open a page whose back arrow returns to {@code from}. */
	static void open(String id, Page from) {
		ArcticClient.platform().openPage(page(id, from));
	}

	/** For tests: the page {@link #selected()} opens, by an old tab's name too ("world", "features"…). */
	private static String selectedId = "mods";
	private static final String[][] OLD_TABS = {
			{"hud", "mods"}, {"features", "zoom"}, {"view", "chat"}, {"world", "outline"}, {"messages", "messages"},
			// Skins and emotes are chosen in the launcher; capes and cosmetics also on the in-game Cosmetics page.
			{"looks", MenuFrame.COSMETICS},
	};

	public static void select(String id) {
		String mapped = id;
		for (String[] pair : OLD_TABS) {
			if (pair[0].equals(id)) {
				mapped = pair[1];
			}
		}
		selectedId = mapped;
	}

	/** Packs on your packs or the Modrinth browser (with a search typed in). */
	public static void selectPacks(boolean browse, String search) {
		PacksTab.show(browse ? 1 : 0, search);
		selectedId = "packs";
	}

	/** Cosmetics on one of its tabs ("skins", "capes", a slot, "legacy"). */
	public static void selectCosmetics(String section) {
		if (GalleryView.withGallery(com.arcticlauncher.client.looks.Wardrobe.sections()).contains(section)) {
			CosmeticsTab.section = section;
		}
		selectedId = MenuFrame.COSMETICS;
	}

	/** Shaders on your packs or the Modrinth browser. */
	public static void selectShaders(boolean browse, String search) {
		PacksTab.showShaders(browse ? 1 : 0, search);
		selectedId = "packs";
	}

	/** The Friends page's screenshot self-test: open it on a view, maybe with a menu open. */
	public static void friendsDemo(String view) {
		FriendsTab.demo(view);
		open("friends");
	}

	public static Page selected() {
		return page(selectedId);
	}

	/** The Cosmetics page's header (not a card in the catalog: the sidebar button opens it). */
	private static Mod cosmetics() {
		return new Mod(MenuFrame.COSMETICS, com.arcticlauncher.client.Lang.t("mods.cosmetics"), "", "looks", Mod.Category.CLIENT, "");
	}

	/** The Accounts page's header (not a card in the catalog: the sidebar's account button opens it). */
	private static Mod accounts() {
		return new Mod(MenuFrame.ACCOUNTS, com.arcticlauncher.client.Lang.t("mods.accounts"), "", "account", Mod.Category.CLIENT, "");
	}

	/** The Settings page's header (opened from the sidebar button, not a card in the catalog). */
	static Mod settings() {
		return new Mod(MenuFrame.SETTINGS, com.arcticlauncher.client.Lang.t("mods.settings"),
				com.arcticlauncher.client.Lang.t("mods.settings_hint"), "settings", Mod.Category.CLIENT, "");
	}

	static Page pageFor(Mod m, Page from) {
		MenuTab tab = m.page != null ? m.page.get() : new ModSettingsTab(m);
		return new TabPage(tab, m, from);
	}
}
