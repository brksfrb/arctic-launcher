package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.config.HudSlot;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.BrandMark;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.hud.Hud;
import com.arcticlauncher.client.hud.HudWidget;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Page;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.arcticlauncher.client.Lang;
/**
 * The menu key in a world: your HUD, live and movable. Drag a widget to move
 * it (it snaps to edges and to other widgets), drag its bottom-right corner
 * or scroll on it to resize it, right-click it for its settings. The bar in the middle opens Mods and the
 * other Arctic screens; drop a widget on the bar to take it off the HUD.
 */
public final class HudEditor extends Page {
	@Override protected boolean arcticMenuChrome() { return true; }
	private static final float SCALE_STEP = 0.1f;
	private static final int DRAG_START = 3;
	private static final float FADE_SPEED = 6f;
	private static final int HIGHLIGHT = Hud.GAP / 2;
	private static final int BAR_W = 300;
	private static final int BAR_H = 74;
	private static final int MODS_H = 24;
	private static final int SMALL_H = 16;
	private static final int GAP = 4;
	private static final int PAD = 8;
	private static final int MENU_W = 96;
	/** The resize corner: this many pixels in from a widget's bottom-right. */
	private static final int HANDLE = 6;
	/** Space either side of the help line inside its dark box. */
	private static final int HINT_PAD = 8;
	private static final float SCALE_SNAP = 0.05f;
	private static final String[][] SHORTCUTS = {
			{"mods.waypoints", "waypoints"}, {"mods.replays", "replays"}, {"mods.packs", "packs"}, {"mods.friends", "friends"},
	};

	private int bx;
	private int by;
	private boolean barPlaced;
	private boolean draggingBar;
	private int barGrabX;
	private int barGrabY;
	/** Bar opacity: 1 normally, faded while dragging. */
	private float shown = 1f;
	private long lastFrame;

	/** Being dragged. */
	private HudWidget dragging;
	private boolean moved;
	private int pressX;
	private int pressY;
	private int grabX;
	private int grabY;
	private int gestureButton;
	private HudSlot originalPlacement;
	/** Being resized from its corner: its top-left and unscaled size. */
	private HudWidget resizing;
	private int resizeX;
	private int resizeY;
	private float baseW;
	private float baseH;
	/** Right-click menu for this widget, at (menuX, menuY). */
	private HudWidget menuFor;
	private int menuX;
	private int menuY;

	private final List<Button> barButtons = new ArrayList<Button>();
	private Map<HudWidget, int[]> rects = new java.util.HashMap<HudWidget, int[]>();
	private List<Map.Entry<HudWidget, int[]>> sortedRects;
	private final Snapper snapper = new Snapper();

	@Override
	public boolean dimWorld() {
		return false;
	}

	/** The widgets are where they'll be on the HUD: no easing in. */
	@Override
	protected boolean animatesIn() {
		return false;
	}

	@Override
	public boolean pausesGame() {
		return false;
	}

	@Override
	protected void build() {
		if (!barPlaced) {
			bx = (width - BAR_W) / 2;
			by = (height - BAR_H) / 2;
		} else {
			clampBar();
		}
		barButtons.clear();
		// Mods returns here on Escape (not to what was open before Edit HUD).
		Button mods = new Button(Lang.t("mods.mods"), () -> Menus.mods(this)).primary();
		add(mods);
		barButtons.add(mods);
		for (String[] shortcut : SHORTCUTS) {
			// Not every version can play replays.
			if (!"replays".equals(shortcut[1]) || com.arcticlauncher.client.replay.Replays.canWatch()) {
				final String id = shortcut[1];
				Button b = new Button(Lang.t(shortcut[0]), () -> Menus.open(id, this));
				add(b);
				barButtons.add(b);
			}
		}
		layoutBarButtons();
		if (menuFor != null) {
			buildMenu();
		}
	}

	private void clampBar() {
		int maxX = Math.max(4, width - BAR_W - 4);
		int maxY = Math.max(4, height - BAR_H - 4);
		bx = Math.max(4, Math.min(maxX, bx));
		by = Math.max(4, Math.min(maxY, by));
	}

	private void layoutBarButtons() {
		if (barButtons.isEmpty()) {
			return;
		}
		barButtons.get(0).bounds(bx + PAD, by + 22, BAR_W - PAD * 2, MODS_H);
		int n = barButtons.size() - 1;
		if (n <= 0) {
			return;
		}
		int sw = (BAR_W - PAD * 2 - GAP * (n - 1)) / n;
		for (int i = 0; i < n; i++) {
			barButtons.get(i + 1).bounds(bx + PAD + i * (sw + GAP), by + 22 + MODS_H + GAP, sw, SMALL_H);
		}
	}

	/** Right-click on a widget: its settings, or take it off. */
	private void buildMenu() {
		final HudWidget w = menuFor;
		int x = Math.min(menuX, width - MENU_W - 2);
		int y = Math.min(menuY, height - 42);
		add(new Button(Lang.t("mods.settings"), () -> {
			menuFor = null;
			Menus.open("hud." + w.id, this);
		})).bounds(x, y, MENU_W, 18);
		add(new Button(Lang.t("mods.remove"), () -> {
			hide(w);
			ArcticClient.saveConfig();
			menuFor = null;
			rebuild();
		})).bounds(x, y + 20, MENU_W, 18);
	}

	private boolean inBar(double mx, double my) {
		return mx >= bx && my >= by && mx < bx + BAR_W && my < by + BAR_H;
	}

	@Override
	public void render(Gfx g, int mx, int my) {
		long now = System.nanoTime();
		float dt = lastFrame == 0 ? 0f : Math.min(0.1f, (now - lastFrame) / 1e9f);
		lastFrame = now;
		// Legacy screens dispatch mouse movement during client ticks. The render
		// coordinates are refreshed every frame on both Legacy Fabric and Fabric.
		snapper.clear();
		updateGesture(mx, my);
		float target = dragging != null && moved ? 0.25f : 1f;
		shown += (target - shown) * Math.min(1f, dt * FADE_SPEED);
		for (Button b : barButtons) {
			b.visible = shown > 0.5f;
		}
		super.render(g, mx, my);
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		Hud hud = ArcticClient.hud();
		// Laid out as the editor shows it (the boss bar's stand-in has its own place).
		boolean menuText = g.menuText(false);
		boolean previousEdges = Draw.fancy;
		Draw.fancy = ArcticClient.config().fancy;
		try {
			hud.previewing(true);
			Map<HudWidget, int[]> layout = hud.layout(g);
			if (rects != layout || sortedRects == null) {
				rects = layout;
				sortedRects = hud.sorted(layout);
			}
			for (int i = 0; i < sortedRects.size(); i++) {
				Map.Entry<HudWidget, int[]> e = sortedRects.get(i);
				HudWidget w = e.getKey();
				int[] r = e.getValue();
				boolean over = w == dragging || w == resizing || w == menuFor || (dragging == null && resizing == null && !inBar(mx, my) && inside(r, mx, my));
				// One pixel out: half the gap between stacked widgets, so boxes touch but never overlap.
				int o = HIGHLIGHT;
				g.fill(r[0] - o, r[1] - o, r[0] + r[2] + o, r[1] + r[3] + o, Draw.alpha(0xFFFFFFFF, over ? 0.12f : 0.04f));
				Draw.outline(g, r[0] - o, r[1] - o, r[0] + r[2] + o, r[1] + r[3] + o, 1, Draw.alpha(over ? s.accent : s.text, over ? 0.9f : 0.3f));
				hud.draw(g, s, w, r, true);
				if (over) {
					// The resize corner: a small triangle at the bottom-right.
					int cx = r[0] + r[2] + o;
					int cy = r[1] + r[3] + o;
					for (int k = 0; k < HANDLE; k++) {
						g.fill(cx - k - 1, cy - HANDLE + k, cx, cy - HANDLE + k + 1, s.accent);
					}
				}
			}
		} finally {
			hud.previewing(false);
			g.menuText(menuText);
			Draw.fancy = previousEdges;
		}
		snapper.draw(g, s, width, height);
		drawBar(g, s, mx, my);
		String help = Lang.t("mods.drag_to_move_drag_the_corner_or_scroll_to");
		int hw = g.textWidth(help) / 2 + HINT_PAD;
		// Under the menu bar (or above it if the bar was dragged near the bottom).
		int hcx = Math.max(hw + 4, Math.min(width - hw - 4, bx + BAR_W / 2));
		int hy = by + BAR_H + 28 <= height ? by + BAR_H + 10 : Math.max(10, by - 18);
		Draw.round(g, hcx - hw, hy - 5, hcx + hw, hy + 13, 4, Draw.alpha(0xC0000000, shown));
		Draw.centered(g, help, hcx, hy, Draw.alpha(0xFFFFFFFF, shown), false);
	}

	private void drawBar(Gfx g, Style s, int mx, int my) {
		// Where the widget is being dragged (the same as the mouse, when a mouse drags it).
		boolean removing = dragging != null && moved && inBar(mx, my);
		float a = removing ? 1f : shown;
		Skin.panel(g, s, bx, by, bx + BAR_W, by + BAR_H);
		if (removing) {
			Draw.outline(g, bx, by, bx + BAR_W, by + BAR_H, 2, s.accent);
			Draw.centered(g, Lang.t("mods.drop_here_to_take_it_off"), bx + BAR_W / 2, by + BAR_H / 2 - 4, s.accent, false);
			return;
		}
		if (a < 0.5f) {
			return;
		}
		BrandMark.draw(g, bx + PAD, by + 6, 12);
		g.text("§lArctic", bx + PAD + 16, by + 8, s.text, false); // i18n-ignore: the brand
		String version = ArcticClient.platform().minecraftVersion();
		g.text(version, bx + BAR_W - PAD - g.textWidth(version), by + 8, s.muted, false);
	}

	/** Scale the widget so its bottom-right corner follows the mouse (top-left stays). */
	private void resize(Hud hud, int mouseX, int mouseY) {
		float k = Math.max((mouseX - resizeX) / baseW, (mouseY - resizeY) / baseH);
		k = Math.round(k / SCALE_SNAP) * SCALE_SNAP;
		k = Math.max(Hud.MIN_SCALE, Math.min(Hud.MAX_SCALE, k));
		hud.slot(resizing).scale = k;
		int[] rect = {resizeX, resizeY, Math.round(baseW * k), Math.round(baseH * k)};
		hud.place(resizing, rect, resizeX, resizeY, width, height);
	}

	private static boolean onHandle(int[] r, double mx, double my) {
		return mx >= r[0] + r[2] - HANDLE && mx <= r[0] + r[2] + 2 && my >= r[1] + r[3] - HANDLE && my <= r[1] + r[3] + 2;
	}

	/** Follow the mouse, snapping to the screen and the other widgets. */
	private void placeDragged(Hud hud, int mouseX, int mouseY) {
		int[] me = rects.get(dragging);
		if (me == null) {
			return;
		}
		List<int[]> others = new ArrayList<int[]>();
		for (Map.Entry<HudWidget, int[]> e : rects.entrySet()) {
			if (e.getKey() != dragging) {
				others.add(e.getValue());
			}
		}
		int x = snapper.x(mouseX - grabX, me[2], width, others);
		int y = snapper.y(mouseY - grabY, me[3], height, others);
		hud.place(dragging, me, x, y, width, height);
	}

	private static boolean inside(int[] r, double mx, double my) {
		return mx >= r[0] && my >= r[1] && mx < r[0] + r[2] && my < r[1] + r[3];
	}

	private HudWidget placedAt(double mx, double my) {
		HudWidget found = null;
		for (HudWidget w : ArcticClient.hud().widgets()) {
			int[] r = rects.get(w);
			if (r != null && inside(r, mx, my)) {
				found = w;
			}
		}
		return found;
	}

	@Override
	public boolean mouseClicked(double mx, double my, int button) {
		if (dragging != null || resizing != null || draggingBar) {
			return true;
		}
		if (super.mouseClicked(mx, my, button)) {
			return true;
		}
		if (menuFor != null) {
			menuFor = null;
			rebuild();
		}
		if (inBar(mx, my)) {
			if (button == Keys.MOUSE_LEFT) {
				draggingBar = true;
				gestureButton = button;
				barGrabX = (int) mx - bx;
				barGrabY = (int) my - by;
			}
			return true;
		}
		HudWidget w = placedAt(mx, my);
		if (w == null) {
			return false;
		}
		if (button == Keys.MOUSE_RIGHT) {
			menuFor = w;
			menuX = (int) mx;
			menuY = (int) my;
			rebuild();
			return true;
		}
		gestureButton = button;
		originalPlacement = ArcticClient.hud().slot(w).copy();
		int[] r = rects.get(w);
		if (onHandle(r, mx, my)) {
			float scale = originalPlacement.scale;
			resizing = w;
			resizeX = r[0];
			resizeY = r[1];
			baseW = Math.max(1f, r[2] / scale);
			baseH = Math.max(1f, r[3] / scale);
			return true;
		}
		dragging = w;
		moved = false;
		pressX = (int) mx;
		pressY = (int) my;
		grabX = (int) mx - r[0];
		grabY = (int) my - r[1];
		return true;
	}

	private void updateGesture(int mx, int my) {
		if (draggingBar) {
			bx = mx - barGrabX;
			by = my - barGrabY;
			clampBar();
			barPlaced = true;
			layoutBarButtons();
		} else if (resizing != null) {
			resize(ArcticClient.hud(), mx, my);
		} else if (dragging != null) {
			moved |= Math.abs(mx - pressX) > DRAG_START || Math.abs(my - pressY) > DRAG_START;
			if (moved) {
				placeDragged(ArcticClient.hud(), mx, my);
			}
		}
	}

	@Override
	public boolean mouseDragged(double mx, double my, int button) {
		return draggingBar || dragging != null || resizing != null || super.mouseDragged(mx, my, button);
	}

	@Override
	public boolean mouseReleased(double mx, double my, int button) {
		if (!draggingBar && dragging == null && resizing == null) {
			return super.mouseReleased(mx, my, button);
		}
		if (button != gestureButton) {
			return true;
		}
		// A release can arrive before the next render, including a quick press and drag.
		updateGesture((int) mx, (int) my);
		if (dragging != null && moved && inBar(mx, my)) {
			hide(dragging);
		}
		if (moved || resizing != null) {
			ArcticClient.saveConfig();
		}
		clearGesture();
		return true;
	}

	private void clearGesture() {
		draggingBar = false;
		dragging = null;
		resizing = null;
		moved = false;
		originalPlacement = null;
	}

	private void hide(HudWidget w) {
		HudSlot slot = ArcticClient.hud().slot(w);
		slot.enabled = false;
		// It was dropped on the bar, so that spot is under the bar: showing it again lays it out
		// where it would have gone, never back under the bar where it can't be grabbed.
		slot.placed = false;
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double amount) {
		if (draggingBar || dragging != null || resizing != null) {
			return true;
		}
		HudWidget w = placedAt(mx, my);
		if (w == null) {
			return false;
		}
		HudSlot slot = ArcticClient.hud().slot(w);
		float next = Math.round((slot.scale + (amount > 0 ? SCALE_STEP : -SCALE_STEP)) * 10) / 10f;
		slot.scale = Math.max(Hud.MIN_SCALE, Math.min(Hud.MAX_SCALE, next));
		ArcticClient.saveConfig();
		return true;
	}

	@Override
	protected boolean menuKey() {
		close();
		return true;
	}

	@Override
	public void removed() {
		if (originalPlacement != null) {
			HudSlot slot = ArcticClient.hud().slot(dragging != null ? dragging : resizing);
			slot.placed = originalPlacement.placed;
			slot.ax = originalPlacement.ax;
			slot.ay = originalPlacement.ay;
			slot.dx = originalPlacement.dx;
			slot.dy = originalPlacement.dy;
			slot.scale = originalPlacement.scale;
		}
		clearGesture();
		super.removed();
	}
}
