package com.arcticlauncher.client.menu;

import java.util.ArrayList;
import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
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
		int x = frame.content, end = frame.end();
		int searchW = Math.min(120, Math.max(34, (end - x) / 3));
		int searchX = end - 20 - searchW;
		add(search).bounds(searchX, frame.top, searchW, 16);
		add(new Button("×", this::close)).bounds(end - 16, frame.top, 16, 16);
		if (ArcticClient.platform().hasFeatures() && searchX - x >= 90) {
			// Back to the HUD editor this was opened from, rather than stacking another one.
			add(new Button(Lang.t("mods.edit_hud"), () -> ArcticClient.platform().openPage(back instanceof HudEditor ? back : new HudEditor())))
					.bounds(searchX - 62, frame.top, 56, 16);
		}
		if (category == Mod.Category.NEW && !ModCatalog.hasLatest()) category = Mod.Category.ALL;
		if (category == Mod.Category.NEW) ModCatalog.markCategorySeen();
		Host navigation = host();
		int rows = frame.navigation(navigation, category, this::selectCategory, () -> Menus.open("account", this),
				null, id -> Menus.open(id, this));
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
		int cardH = cols >= 4 ? CARD_H : CARD_H_ROOMY;
		for (int i = 0; i < mods.size(); i++) {
			Mod mod = mods.get(i);
			ModCard card = new ModCard(mod, () -> open(mod));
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
		add(new com.arcticlauncher.client.ui.Label(Lang.t("mods.recent"), com.arcticlauncher.client.ui.Label.Kind.MUTED))
				.bounds(x, y, 35, 16);
		int cx = x + 36;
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
			int cw = Math.min(90, mod.name.length() * 5 + 22);
			if (cx + cw > end) break;
			add(new Widget() {
				@Override
				protected void draw(Gfx g, Style s, int mx, int my, float dt) {
					boolean active = mod.id.equals(selectedId);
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
		g.text(Lang.t("mods.mods"), frame.content, frame.top + 3, s.text, false);
		g.fill(frame.content, frame.top + 20, frame.end(), frame.top + 21, s.border);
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
