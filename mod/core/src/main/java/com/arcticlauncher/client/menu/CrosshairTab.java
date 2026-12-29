package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.CrosshairConfig;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.hud.Crosshair;
import com.arcticlauncher.client.share.ShareService;
import com.arcticlauncher.client.share.Shares;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Widget;

/** The crosshair: 3 preset slots, shape/custom pixel drawing grid, size, color and target colors, with a live preview. */
final class CrosshairTab implements MenuTab {
	private static final int PREVIEW = 80;
	private static final int GAP = 10;
	private static final int BTN_H = 18;
	private static final int CELL = 9;
	private static final String[] SHAPES = {
			"mods.crosshair.shape.cross", "mods.crosshair.shape.dot", "mods.crosshair.shape.circle",
			"mods.crosshair.shape.both", "mods.crosshair.shape.custom", "mods.crosshair.shape.picture"
	};

	private int bx;
	private int by;
	private boolean mirror = true;

	@Override
	public String title() {
		return Lang.t("mods.crosshair");
	}

	@Override
	public String hint() {
		return Lang.t("mods.your_own_crosshair_shape_size_color");
	}

	@Override
	public String status() {
		String s = ShareService.status();
		return s.isEmpty() ? null : s;
	}

	@Override
	public void build(final Host host, int x, int top, int w, int bottom) {
		final CrosshairConfig c = ArcticClient.config().crosshair;
		c.ensureSlots();
		Form f = new Form(host, x, top, w - PREVIEW - GAP, bottom);
		f.section(Lang.t("mods.crosshair_slots"));
		int slotRow = f.row(BTN_H + 4);
		int slotW = (f.w - 8) / CrosshairConfig.SLOT_COUNT;
		for (int i = 0; i < CrosshairConfig.SLOT_COUNT; i++) {
			final int slot = i;
			Button b = new Button(Lang.t("mods.crosshair_slot", i + 1), () -> {
				c.selectSlot(slot);
				host.rebuild();
			});
			b.selected(c.activeSlot == i);
			f.put(b, f.x + i * (slotW + 4), slotRow, slotW, BTN_H);
		}

		f.section(Lang.t("mods.shape"));
		f.choice(Lang.t("mods.shape"), Lang.all(SHAPES), () -> indexOf(c.style), i -> {
			c.style = CrosshairConfig.STYLES[i];
			c.saveActiveSlot();
			host.rebuild();
		});
		if ("image".equals(c.style)) {
			int row = f.row(BTN_H + 4);
			f.put(new Button(Lang.t("mods.open_the_folder_for", CrosshairConfig.IMAGE_FILE), () -> {
				com.arcticlauncher.client.feature.FolderOpener.open(Crosshair.imageFile().getParentFile());
			}), f.x, row, f.w, BTN_H);
		} else if ("custom".equals(c.style)) {
			int gridPx = CrosshairConfig.GRID * CELL;
			int gridRow = f.row(gridPx + 6);
			f.put(new GridEditor(c), f.x, gridRow, gridPx, gridPx);
			int btnX = f.x + gridPx + 8;
			int btnW = Math.max(68, f.w - gridPx - 8);
			Button mirrorBtn = new Button(Lang.t("mods.crosshair_mirror"), () -> {
				mirror = !mirror;
				host.rebuild();
			});
			mirrorBtn.selected(mirror);
			f.put(mirrorBtn, btnX, gridRow, btnW, BTN_H);
			f.put(new Button(Lang.t("mods.crosshair_clear"), c::clearGrid), btnX, gridRow + BTN_H + 4, btnW, BTN_H);
			f.put(new Button(Lang.t("mods.crosshair_reset"), () -> {
				c.customGrid = CrosshairConfig.defaultGrid();
				c.saveActiveSlot();
			}), btnX, gridRow + (BTN_H + 4) * 2, btnW, BTN_H);
			f.note(Lang.t("mods.crosshair_grid_hint"));
		} else {
			f.stepper(Lang.t("mods.size"), () -> c.size, v -> { c.size = (int) v; c.saveActiveSlot(); }, 1, 12, 1, "%.0f");
			f.stepper(Lang.t("mods.gap"), () -> c.gap, v -> { c.gap = (int) v; c.saveActiveSlot(); }, 0, 8, 1, "%.0f");
			f.stepper(Lang.t("mods.thickness"), () -> c.thickness, v -> { c.thickness = (int) v; c.saveActiveSlot(); }, 1, 4, 1, "%.0f");
		}
		f.section(Lang.t("mods.color"));
		f.swatches(Lang.t("mods.color"), CrosshairConfig.COLORS, () -> c.color, v -> { c.color = v; c.saveActiveSlot(); });
		f.toggle(Lang.t("mods.outline"), Lang.t("mods.a_dark_edge_so_it_shows_on_bright_blocks"), () -> c.outline, on -> { c.outline = on; c.saveActiveSlot(); });
		f.toggle(Lang.t("mods.color_by_target"), Lang.t("mods.red_on_players_orange_on_hostile_mobs_green"),
				() -> c.targetColors, on -> { c.targetColors = on; c.saveActiveSlot(); });
		f.section(Lang.t("mods.crosshair.dynamic_section"));
		f.toggle(Lang.t("mods.crosshair.dynamic"), Lang.t("mods.crosshair.dynamic_hint"), () -> c.dynamic, on -> c.dynamic = on);
		if (c.dynamic) {
			f.toggle(Lang.t("mods.crosshair.dynamic_hide_air"), Lang.t("mods.crosshair.dynamic_hide_air_hint"),
					() -> c.dynamicHideAir, on -> c.dynamicHideAir = on);
			f.toggle(Lang.t("mods.crosshair.dynamic_tool"), Lang.t("mods.crosshair.dynamic_tool_hint"),
					() -> c.dynamicToolIndicator, on -> c.dynamicToolIndicator = on);
			f.toggle(Lang.t("mods.crosshair.dynamic_brackets"), Lang.t("mods.crosshair.dynamic_brackets_hint"),
					() -> c.dynamicEntityBrackets, on -> c.dynamicEntityBrackets = on);
			f.toggle(Lang.t("mods.crosshair.dynamic_ranged"), Lang.t("mods.crosshair.dynamic_ranged_hint"),
					() -> c.dynamicRanged, on -> c.dynamicRanged = on);
		}
		f.done();
		bx = x + w - PREVIEW;
		by = top;
		Button share = new Button(Lang.t("mods.share"), () -> ShareService.share(Shares.CROSSHAIR));
		share.enabled = !ShareService.busy();
		host.add(share).bounds(bx, by + PREVIEW + 8, PREVIEW, BTN_H);
		host.add(new Button(Lang.t("mods.use_a_code"), () -> ArcticClient.platform().openPage(new SharePage())))
				.bounds(bx, by + PREVIEW + 8 + BTN_H + 4, PREVIEW, BTN_H);
	}

	private final class GridEditor extends Widget {
		private final CrosshairConfig cfg;
		private int paintMode = -1;

		GridEditor(CrosshairConfig cfg) {
			this.cfg = cfg;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			g.fill(x, y, x + w, y + h, 0xCC10141C);
			int mid = CrosshairConfig.GRID / 2;
			for (int gy = 0; gy < CrosshairConfig.GRID; gy++) {
				for (int gx = 0; gx < CrosshairConfig.GRID; gx++) {
					int cx0 = x + gx * CELL;
					int cy0 = y + gy * CELL;
					boolean centerAxis = gx == mid || gy == mid;
					if (centerAxis) {
						g.fill(cx0, cy0, cx0 + CELL, cy0 + CELL, gx == mid && gy == mid ? 0x337DD3FC : 0x16FFFFFF);
					}
					if (cfg.gridPixel(gx, gy)) {
						g.fill(cx0 + 1, cy0 + 1, cx0 + CELL - 1, cy0 + CELL - 1, cfg.color);
					}
					g.fill(cx0, cy0, cx0 + CELL, cy0 + 1, 0x22FFFFFF);
					g.fill(cx0, cy0, cx0 + 1, cy0 + CELL, 0x22FFFFFF);
				}
			}
			if (contains(mx, my)) {
				int gx = (mx - x) / CELL;
				int gy = (my - y) / CELL;
				if (gx >= 0 && gx < CrosshairConfig.GRID && gy >= 0 && gy < CrosshairConfig.GRID) {
					Draw.outline(g, x + gx * CELL, y + gy * CELL, x + (gx + 1) * CELL, y + (gy + 1) * CELL, 1, 0xAAFFFFFF);
				}
			}
			Draw.outline(g, x, y, x + w, y + h, 1, s.border);
		}

		@Override
		public boolean click(double mx, double my, int button) {
			if (!contains(mx, my)) return false;
			int gx = (int) ((mx - x) / CELL);
			int gy = (int) ((my - y) / CELL);
			if (gx < 0 || gx >= CrosshairConfig.GRID || gy < 0 || gy >= CrosshairConfig.GRID) return false;
			boolean on = button == 1 ? false : !cfg.gridPixel(gx, gy);
			paintMode = on ? 1 : 0;
			apply(gx, gy, on);
			return true;
		}

		@Override
		public boolean drag(double mx, double my, int button) {
			if (paintMode < 0 || !contains(mx, my)) return false;
			int gx = (int) ((mx - x) / CELL);
			int gy = (int) ((my - y) / CELL);
			if (gx < 0 || gx >= CrosshairConfig.GRID || gy < 0 || gy >= CrosshairConfig.GRID) return false;
			apply(gx, gy, paintMode == 1);
			return true;
		}

		@Override
		public void release(double mx, double my, int button) {
			paintMode = -1;
		}

		private void apply(int gx, int gy, boolean on) {
			cfg.setGridPixel(gx, gy, on);
			if (mirror) {
				int mx = CrosshairConfig.GRID - 1 - gx;
				int my = CrosshairConfig.GRID - 1 - gy;
				cfg.setGridPixel(mx, gy, on);
				cfg.setGridPixel(gx, my, on);
				cfg.setGridPixel(mx, my, on);
			}
		}
	}

	private static int indexOf(String style) {
		for (int i = 0; i < CrosshairConfig.STYLES.length; i++) {
			if (CrosshairConfig.STYLES[i].equals(style)) {
				return i;
			}
		}
		return 0;
	}

	/** The crosshair on a sky-and-grass backdrop, like in game. */
	@Override
	public void draw(Gfx g, Style s, int mx, int my) {
		g.gradient(bx, by, bx + PREVIEW, by + PREVIEW, 0xFF7FB2FF, 0xFFB5D3FF);
		g.fill(bx, by + PREVIEW * 2 / 3, bx + PREVIEW, by + PREVIEW, 0xFF5E9E3B);
		Draw.outline(g, bx, by, bx + PREVIEW, by + PREVIEW, 1, s.border);
		Crosshair.preview(g, ArcticClient.config().crosshair, bx + PREVIEW / 2, by + PREVIEW / 2);
	}

	@Override
	public String state() {
		return ShareService.busy() + ":" + ArcticClient.config().crosshair.activeSlot + "|" + ArcticClient.config().crosshair.dynamic;
	}
}
