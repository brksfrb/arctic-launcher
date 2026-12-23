package com.arcticlauncher.client.menu;

import java.util.ArrayList;
import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Ice;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.KeyButton;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.Scroll;
import com.arcticlauncher.client.ui.TextField;
import com.arcticlauncher.client.ui.Widget;

/** Catalog and recent features; a card opens its feature's settings page. */
final class ModsScreen extends Page {
	@Override protected boolean arcticMenuChrome() { return true; }
	private static final int GAP = 6;
	/** Narrowest a card gets per tile size (small, medium, big): the grid fits as many per row as this allows. */
	private static final int[] CARD_MIN = {54, 72, 104};
	private static final int CARD_H = 63;
	private static final int CARD_H_ROOMY = 71;
	/** Frosted cards per tile size (small, medium, big): room for the icon, the name and the pill inside the rim. */
	private static final int[] FROSTED_H = {66, 72, 80};
	/** The frosted header's height (title, Edit HUD, search, close). */
	private static final int HEADER = 18;
	private static final int RECENT_MAX = 4;
	private static final String[] FIRST = {
			"armorhider", "zoom", "freelook", "sprint", "sneak", "waypoints", "screenshots",
			"replays", "death", "durability", "leave", "reconnect"
	};
	private static final List<String> RECENT = new ArrayList<>();
	private static Mod.Category category = Mod.Category.ALL;
	private static String hudGroup = "mods.hud_group.all";

	private final TextField search = new TextField(Lang.t("mods.search_mods"), 32, TextField.ANY).clearable();
	private final List<KeyButton> keys = new ArrayList<>();
	/** The page that opened this one (Edit HUD, the hub…): Escape returns there; null closes the menu. */
	private final Page back;
	private MenuFrame frame;
	/** The feature opened last (its recent chip is highlighted). */
	private String selectedId = FIRST[0];
	private Scroll grid;
	private int gridTop;
	private String emptyMessage;
	private boolean resetGrid;
	private int cards;
	/** Built for the Arctic style's frosted look. */
	private boolean frosted;

	ModsScreen() {
		this(null);
	}

	ModsScreen(Page back) {
		this.back = back;
		search.onChange(() -> {
			resetGrid = true;
			rebuild();
		});
	}

	@Override
	public void render(Gfx g, int mx, int my) {
		if (ModsBench.active()) ModsBench.render(this, g, mx, my, () -> super.render(g, mx, my));
		else super.render(g, mx, my);
	}

	int cardCount() { return cards; }

	/** Where Escape goes: the page that opened Mods, or null when Mods was opened on its own. */
	Page back() {
		return back;
	}

	@Override
	protected Page escapeTo() {
		return back;
	}

	@Override public boolean pausesGame() { return false; }
	@Override protected boolean typesAnywhere() { return true; }

	@Override
	protected void build() {
		int offset = resetGrid || grid == null ? 0 : grid.offset();
		resetGrid = false;
		keys.clear();
		frame = new MenuFrame(width, height);
		frosted = arcticMenu();
		int x = frame.content, end = frame.end();
		if (frosted) {
			header(x, end);
		} else {
			plainHeader(x, end);
		}
		if (category == Mod.Category.NEW && !ModCatalog.hasLatest()) category = Mod.Category.ALL;
		Host navigation = host();
		int rows = frame.navigation(navigation, category, this::selectCategory, () -> Menus.open("account", this),
				null, id -> Menus.open(id, this));
		if (frosted) rows += 8;
		grid(x, end, rows, offset);
	}

	/** Mods' own header in the frosted style: title on the left; Edit HUD, the search box and × on the right. */
	private void header(int x, int end) {
		int top = frame.top;
		add(new Button("×", this::close)).bounds(end - HEADER, top, HEADER, HEADER);
		int searchW = Math.min(150, Math.max(40, (end - x) / 3));
		int searchX = end - HEADER - 6 - searchW;
		search.icon("asset:icons/search");
		add(search).bounds(searchX, top, searchW, HEADER);
		String label = "§l" + Lang.t("mods.edit_hud").toUpperCase(java.util.Locale.ROOT);
		int editW = 30 + Lang.t("mods.edit_hud").length() * 7;
		if (ArcticClient.platform().hasFeatures() && searchX - x >= editW + 50) {
			Runnable edit = () -> ArcticClient.platform().openPage(back instanceof HudEditor ? back : new HudEditor());
			add(new Widget() {
				@Override
				protected void draw(Gfx g, Style s, int mx, int my, float dt) {
					Ice.tag(g, x, y, x + w, y + h, Draw.mix(0xC0142030, 0xE01C2C40, hover), Draw.mix(Ice.edge(), Ice.CYAN, hover * 0.8f));
					String text = Draw.fit(g, label, w - 26);
					int tw = g.textWidth(text);
					int ix = x + (w - tw - 14) / 2;
					grid(g, ix, y + (h - 9) / 2, Draw.mix(0xFFBFE6FF, 0xFFFFFFFF, hover));
					g.text(text, ix + 14, y + (h - 8) / 2 + 1, Ice.TEXT, false);
				}

				@Override
				public boolean click(double mx, double my, int button) {
					if (button != Keys.MOUSE_LEFT) return false;
					edit.run();
					return true;
				}
			}).bounds(searchX - 6 - editW, top, editW, HEADER);
		}
	}

	/** A 2×2 grid of rounded squares: the Edit HUD (layout) icon. */
	private static void grid(Gfx g, int x, int y, int color) {
		for (int i = 0; i < 4; i++) {
			int cx = x + i % 2 * 5, cy = y + i / 2 * 5;
			Draw.outline(g, cx, cy, cx + 4, cy + 4, 1, color);
		}
	}

	private void plainHeader(int x, int end) {
		int searchW = Math.min(120, Math.max(34, (end - x) / 3));
		int searchX = end - 20 - searchW;
		add(search).bounds(searchX, frame.top, searchW, 16);
		add(new Button("×", this::close)).bounds(end - 16, frame.top, 16, 16);
		if (ArcticClient.platform().hasFeatures() && searchX - x >= 90) {
			// Back to the HUD editor this was opened from, rather than stacking another one.
			add(new Button(Lang.t("mods.edit_hud"), () -> ArcticClient.platform().openPage(back instanceof HudEditor ? back : new HudEditor())))
					.bounds(searchX - 62, frame.top, 56, 16);
		}
	}

	private void grid(int x, int end, int rows, int offset) {
		if (end - x >= 220 && ArcticClient.platform().hasFeatures() && category == Mod.Category.CLIENT) {
			add(new Button(Lang.t("mods.presets"), () -> ArcticClient.platform().openPage(new Presets())))
					.bounds(x, rows, 56, 16);
			rows += 20;
		}
		if (category == Mod.Category.HUD) {
			int cx = x;
			for (String group : ModCatalog.HUD_GROUPS) {
				String label = Lang.t(group);
				int cw = Math.min(end - x, Math.max(30, label.length() * 5 + 8));
				if (cx + cw > end) {
					cx = x;
					rows += 19;
				}
				add(new Button(label, () -> {
					hudGroup = group;
					resetGrid = true;
					rebuild();
				}).selected(group.equals(hudGroup))).bounds(cx, rows, cw, 16);
				cx += cw + 4;
			}
			rows += 20;
		}
		List<Mod> mods = visible();
		gridTop = recent(x, rows, end);
		int bottom = Math.max(gridTop + 1, frame.bottom - 8);
		int gridW = Math.max(1, end - x);
		grid = new Scroll(x, gridTop, end, bottom, offset);
		add(grid.bar());
		int cols = columns(gridW, ArcticClient.config().modTileSize);
		int cardW = (gridW - (cols - 1) * GAP) / cols;
		int tile = Math.max(0, Math.min(FROSTED_H.length - 1, ArcticClient.config().modTileSize));
		int cardH = frosted ? FROSTED_H[tile] : cols >= 4 ? CARD_H : CARD_H_ROOMY;
		for (int i = 0; i < mods.size(); i++) {
			Mod mod = mods.get(i);
			ModCard card = new ModCard(mod, () -> open(mod), () -> toggled(mod));
			card.bounds(x + i % cols * (cardW + GAP), gridTop + i / cols * (cardH + GAP), cardW, cardH);
			grid.add(add(card));
		}
		cards = mods.size();
		grid.settle();
		emptyMessage = mods.isEmpty() ? Lang.t("mods.no_mods_match") + search.text() + "\"." : null;
	}

	/** Cards per row for a grid {@code gridW} wide: as many as fit at the tile size's minimum width. */
	static int columns(int gridW, int tileSize) {
		int min = CARD_MIN[Math.max(0, Math.min(CARD_MIN.length - 1, tileSize))];
		return Math.max(1, (gridW + GAP) / (min + GAP));
	}

	static int columns(int gridW) {
		return columns(gridW, com.arcticlauncher.client.config.ClientConfig.TILE_MEDIUM);
	}

	private Host host() {
		return new Host() {
			@Override public Widget add(Widget w) { return ModsScreen.this.add(w); }
			@Override public void rebuild() { ModsScreen.this.rebuild(); }
			@Override public void listenKeys(KeyButton button) { keys.add(button); }
		};
	}

	static Mod.Category category() { return category; }

	void selectCategory(Mod.Category next) {
		category = next;
		if (next == Mod.Category.NEW) ModCatalog.markCategorySeen();
		resetGrid = true;
		if (frame != null) rebuild();
	}

	private int recent(int x, int y, int end) {
		if (end - x < 160 || frame.bottom - y < 70) return y;
		String recentLabel = Lang.t("mods.recent");
		int labelW = frosted ? recentLabel.length() * 6 + 6 : 35;
		add(new com.arcticlauncher.client.ui.Label(frosted ? recentLabel + ":" : recentLabel, com.arcticlauncher.client.ui.Label.Kind.MUTED))
				.bounds(x, y, labelW, 16);
		int cx = x + labelW + 1;
		List<Mod> all = ModCatalog.all();
		List<String> ids = new ArrayList<>(RECENT);
		for (String id : new String[] {"armorhider", "zoom", "freelook", "waypoints"}) {
			if (!ids.contains(id)) ids.add(id);
		}
		int shown = 0;
		for (String id : ids) {
			if (shown == RECENT_MAX) break;
			Mod mod = find(all, id);
			if (mod == null) continue;
			int cw = Math.min(frosted ? 100 : 90, mod.name.length() * 5 + (frosted ? 28 : 22));
			if (cx + cw > end) break;
			add(new Widget() {
				@Override
				protected void draw(Gfx g, Style s, int mx, int my, float dt) {
					boolean active = mod.id.equals(selectedId);
					if (s == Style.D4) {
						Ice.tag(g, x, y, x + w, y + h, Draw.mix(Ice.CHIP, 0xF41D2C3F, hover),
								active ? Draw.alpha(Ice.CYAN, 0.85f) : Draw.mix(Ice.edge(), 0xA0A8D8F8, hover));
						g.textureTinted(mod.iconKey(), x + 6, y + 3, 10, 10, 0, 0, 32, 32, 32, 32, active ? 0xFF9ADCFF : 0xFFCFE2F3);
						g.text(Draw.fit(g, mod.name, w - 23), x + 19, y + 4, Ice.TEXT, false);
						return;
					}
					int fill = active ? Draw.mix(s.button, s.buttonHover, 0.82f) : Draw.mix(s.field, s.buttonHover, hover);
					Skin.outlined(g, x, y, x + w, y + h, 2, fill, active ? s.accent : s.border);
					g.texture(mod.iconKey(), x + 4, y + 3, 10, 10, 0, 0, 32, 32, 32, 32);
					g.text(Draw.fit(g, mod.name, w - 17), x + 16, y + 4, s.text, false);
				}

				@Override
				public boolean click(double mx, double my, int button) {
					if (button != Keys.MOUSE_LEFT) return false;
					search.text("");
					category = Mod.Category.ALL;
					resetGrid = true;
					if (opens(mod)) {
						open(mod);
					} else {
						remember(mod);
						selectedId = mod.id;
						rebuild();
					}
					return true;
				}
			}).bounds(cx, y, cw, 16);
			cx += cw + 4;
			shown++;
		}
		return y + 20;
	}

	/** Whether a card opens a page: its settings, or (a switch-only feature) its switch and toggle key. */
	static boolean opens(Mod mod) {
		return mod.hasSettings() || mod.hasSwitch();
	}

	private static void remember(Mod mod) {
		RECENT.remove(mod.id);
		RECENT.add(0, mod.id);
		if (RECENT.size() > RECENT_MAX) RECENT.remove(RECENT_MAX);
		ModCatalog.markSeen(mod.id);
	}

	/** A card's switch was used: it goes to the front of Recent. */
	private void toggled(Mod mod) {
		remember(mod);
		selectedId = mod.id;
		if (frosted) rebuild();
	}

	private void open(Mod mod) {
		remember(mod);
		selectedId = mod.id;
		ArcticClient.platform().openPage(Menus.pageFor(mod, this));
	}

	private static Mod find(List<Mod> mods, String id) {
		for (Mod mod : mods) if (id.equals(mod.id)) return mod;
		return null;
	}

	private List<Mod> visible() {
		List<Mod> filtered = new ArrayList<>();
		for (Mod mod : ModCatalog.all()) {
			if (category == Mod.Category.NEW ? !NewFeatures.isLatest(mod.addedIn) : category != Mod.Category.ALL && !inCategory(mod.category)) continue;
			if (category == Mod.Category.HUD && !"mods.hud_group.all".equals(hudGroup) && !hudGroup.equals(mod.group)) continue;
			if (mod.matches(search.text())) filtered.add(mod);
		}
		if (category != Mod.Category.ALL || !search.text().trim().isEmpty()) return filtered;
		List<Mod> ordered = new ArrayList<>(filtered.size());
		for (String id : FIRST) {
			Mod mod = find(filtered, id);
			if (mod != null) {
				ordered.add(mod);
				filtered.remove(mod);
			}
		}
		ordered.addAll(filtered);
		return ordered;
	}

	private static boolean inCategory(Mod.Category value) {
		if (category == Mod.Category.GAMEPLAY) {
			return value == Mod.Category.GAMEPLAY || value == Mod.Category.COMBAT || value == Mod.Category.INVENTORY
					|| value == Mod.Category.MOVEMENT || value == Mod.Category.TOOLS;
		}
		return category == value || category == Mod.Category.SOCIAL && value == Mod.Category.PLAYERS;
	}

	@Override
	protected void drawChrome(Gfx g, Style s) {
		frame.draw(g, s);
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		if (frosted) {
			String title = "§l" + Lang.t("mods.mods").toUpperCase(java.util.Locale.ROOT);
			g.text(title, frame.content + 2, frame.top + 5, Ice.TEXT, false);
			Ice.glow(g, frame.content + 2 + g.textWidth(title) + 6, frame.top + 8, Ice.CYAN);
			g.fill(frame.content, frame.top + HEADER + 6, frame.end(), frame.top + HEADER + 7, Ice.divider());
		} else {
			g.text(Lang.t("mods.mods"), frame.content, frame.top + 3, s.text, false);
			g.fill(frame.content, frame.top + 20, frame.end(), frame.top + 21, s.border);
		}
		if (emptyMessage != null) {
			Draw.centered(g, Draw.fit(g, emptyMessage, frame.end() - frame.content), (frame.content + frame.end()) / 2, gridTop + 20, s.muted, false);
		}
		grid.drawBar(g, s);
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double amount) {
		return grid != null && grid.wheel(mx, my, amount);
	}

	@Override
	public boolean keyPressed(int key, int nativeKey) {
		for (KeyButton button : keys) if (button.keyPressed(key, nativeKey)) return true;
		// Esc closes the menu even while the search has the keyboard (typing focuses it on its own).
		if (key == Keys.ESCAPE && typing()) focus(null);
		return super.keyPressed(key, nativeKey);
	}

	@Override
	public boolean charTyped(int codepoint) {
		if (!typing() && codepoint > ' ') focus(search);
		return super.charTyped(codepoint);
	}

	@Override protected boolean menuKey() { close(); return true; }
	@Override public void close() { ArcticClient.saveConfig(); super.close(); }
}
