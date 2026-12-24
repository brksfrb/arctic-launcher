package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.TextField;
import java.util.List;

/** The Menu Editor's saved layouts: save how the title and pause screens are now under a name, load one, delete one. */
final class MenuLayouts extends Page {
	private static final int PANEL_W = 300;
	private static final int ROW = 22;
	private static final int BUTTON_H = 18;
	private static final int BUTTON_W = 62;
	private static final int PAD = 10;
	private static final int GAP = 4;
	private static final int HEAD = 26;

	private final MenuEditor editor;
	private final TextField name = new TextField(Lang.t("common.name"), MenuCustomizer.MAX_NAME, TextField.ANY);
	private int px;
	private int py;
	private int panelH;

	MenuLayouts(MenuEditor editor) {
		this.editor = editor;
		name.onChange(this::rebuild);
		name.onEnter(this::save);
	}

	@Override
	protected Page escapeTo() {
		return editor;
	}

	@Override
	protected boolean animatesIn() {
		return false;
	}

	@Override
	protected void build() {
		final List<String> saved = MenuCustomizer.layouts();
		panelH = HEAD + ROW * (Math.max(1, saved.size()) + 2) + PAD;
		px = (width - PANEL_W) / 2;
		py = Math.max(4, (height - panelH) / 2);
		int right = px + PANEL_W - PAD;
		int y = py + HEAD;
		String typed = name.text().trim();
		boolean replaces = saved.contains(typed);
		add(name).bounds(px + PAD, y, PANEL_W - PAD * 2 - BUTTON_W - GAP, BUTTON_H);
		add(new Button(Lang.t(replaces ? "mods.replace" : "common.save"), this::save)
				.enabled(!typed.isEmpty() && (replaces || saved.size() < MenuCustomizer.MAX_LAYOUTS))).bounds(right - BUTTON_W, y, BUTTON_W, BUTTON_H);
		y += ROW;
		boolean loses = MenuCustomizer.unsaved();
		for (final String layout : saved) {
			Button load = new Button(Lang.t("mods.menu_load"), () -> {
				MenuCustomizer.loadLayout(layout);
				ArcticClient.saveConfig();
				ArcticClient.platform().openPage(editor);
			});
			// The changes on screen now aren't saved anywhere: ask first.
			add(loses ? load.confirm(Lang.t("mods.sure")) : load).bounds(right - BUTTON_W * 2 - GAP, y, BUTTON_W, BUTTON_H);
			add(new Button(Lang.t("common.delete"), () -> {
				MenuCustomizer.deleteLayout(layout);
				ArcticClient.saveConfig();
				rebuild();
			}).confirm(Lang.t("mods.sure"))).bounds(right - BUTTON_W, y, BUTTON_W, BUTTON_H);
			y += ROW;
		}
		if (saved.isEmpty()) {
			y += ROW;
		}
		add(new Button(Lang.t("common.back"), () -> ArcticClient.platform().openPage(editor))).bounds(right - BUTTON_W, y, BUTTON_W, BUTTON_H);
	}

	private void save() {
		if (MenuCustomizer.saveLayout(name.text())) {
			ArcticClient.saveConfig();
			name.text("");
			rebuild();
		}
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		Skin.panel(g, s, px, py, px + PANEL_W, py + panelH);
		g.text(Lang.t("mods.menu_layouts"), px + PAD, py + 10, s.text, false);
		int y = py + HEAD + ROW + 5;
		List<String> saved = MenuCustomizer.layouts();
		int room = PANEL_W - PAD * 2 - (BUTTON_W + GAP) * 2;
		for (String layout : saved) {
			g.text(Draw.fit(g, layout, room), px + PAD, y, s.text, false);
			y += ROW;
		}
		if (saved.isEmpty()) {
			g.text(Draw.fit(g, Lang.t("mods.menu_layouts_hint"), PANEL_W - PAD * 2), px + PAD, y, s.muted, false);
		}
	}
}
