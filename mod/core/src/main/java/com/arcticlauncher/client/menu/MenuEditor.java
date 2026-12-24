package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.MenuTweak;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.NativeMenuButton;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.TextField;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Edits the title or pause screen's buttons: drag one to move it (it snaps to the others), drag a corner to
 * resize it, right-click it (or click it again) to rename, hide or reset it. It shows stand-ins for the
 * screen's own buttons; {@link MenuCustomizer} changes the real ones when the screen comes back.
 */
public final class MenuEditor extends Page {
	private static final int MARGIN = 4;
	private static final int GAP = 4;
	private static final int DRAG_START = 3;
	/** The squares on a selected button's corners, and how far around them still counts. */
	private static final int HANDLE = 5;
	private static final int GRAB = 3;
	private static final int BAR_W = 360;
	private static final int BAR_H = 24;
	/** Under the title screen's corner buttons. */
	private static final int BAR_Y = 26;
	private static final int BAR_BUTTON = 74;
	private static final int BOX_W = 150;
	private static final int ROW = 18;
	private static final int PAD = 4;

	private final String menu;
	private final List<MenuButton> buttons;
	private final int fromW;
	private final int fromH;
	private final Map<MenuButton, NativeMenuButton> chrome = new HashMap<MenuButton, NativeMenuButton>();
	private final Snapper snapper = new Snapper(MARGIN, GAP);

	private MenuButton selected;
	/** The box with its name and switches is open. */
	private boolean details;
	private TextField name;
	private Button reset;
	private int[] box;
	private int barX;
	private int barY;
	private int barW;

	/** A press on a button: dragging moves it, or (with a corner) resizes it. */
	private boolean pressing;
	private boolean moved;
	private boolean wasSelected;
	private int gestureButton;
	/** -1 for the left (top) corner, 1 for the right (bottom), 0 when moving. */
	private int cornerX;
	private int cornerY;
	private int pressX;
	private int pressY;
	private int[] start;
	/** Something changed since the last save. */
	private boolean dirty;

	MenuEditor(String menu, List<MenuButton> buttons, int fromW, int fromH) {
		this.menu = menu;
		this.buttons = new ArrayList<MenuButton>(buttons);
		this.fromW = fromW;
		this.fromH = fromH;
	}

	@Override
	protected boolean animatesIn() {
		return false;
	}

	@Override
	protected void build() {
		name = null;
		box = null;
		barW = Math.min(BAR_W, width - 8);
		barX = (width - barW) / 2;
		barY = barY();
		if (!dragging()) {
			int x = barX + barW - PAD - BAR_BUTTON;
			add(new Button(Lang.t("common.done"), this::close).primary()).bounds(x, barY + 3, BAR_BUTTON, ROW);
			x -= BAR_BUTTON + GAP;
			add(new Button(Lang.t("mods.menu_reset_all"), () -> {
				MenuCustomizer.resetAll(menu);
				select(null, false);
				save();
			}).confirm(Lang.t("mods.sure"))).bounds(x, barY + 3, BAR_BUTTON, ROW);
			x -= BAR_BUTTON + GAP;
			add(new Button(Lang.t("mods.menu_layouts"), () -> ArcticClient.platform().openPage(new MenuLayouts(this)))).bounds(x, barY + 3, BAR_BUTTON, ROW);
		}
		if (selected != null && details) {
			buildDetails(selected);
		}
	}

	private void buildDetails(final MenuButton b) {
		int h = PAD * 2 + ROW + (b.icon ? 0 : ROW + PAD);
		int[] r = rect(b);
		int x = Math.max(2, Math.min(width - BOX_W - 2, r[0] + r[2] / 2 - BOX_W / 2));
		int y = r[1] + r[3] + HANDLE;
		if (y + h > height - 2) {
			y = Math.max(2, r[1] - HANDLE - h);
		}
		box = new int[] {x, y, BOX_W, h};
		int row = y + PAD;
		if (!b.icon) {
			name = new TextField(b.label, MenuTweak.MAX_LABEL, TextField.ANY).text(label(b)).clearable();
			name.onChange(() -> rename(b, name.text()));
			name.onEnter(() -> select(b, false));
			add(name).bounds(x + PAD, row, BOX_W - PAD * 2, ROW);
			focus(name);
			name.selectAll();
			row += ROW + PAD;
		}
		int half = (BOX_W - PAD * 3) / 2;
		add(new Button(Lang.t(hidden(b) ? "mods.show" : "mods.menu_hide"), () -> {
			MenuTweak t = MenuCustomizer.edit(menu, b.id);
			t.hidden = !t.hidden;
			save();
			rebuild();
		})).bounds(x + PAD, row, half, ROW);
		reset = add(new Button(Lang.t("common.reset"), () -> {
			MenuCustomizer.reset(menu, b.id);
			save();
			rebuild();
		}));
		reset.bounds(x + PAD * 2 + half, row, half, ROW);
	}

	/** The bar's place: the first of a few that covers no button. */
	private int barY() {
		int[] places = {BAR_Y, 2, height - BAR_H - 16, height / 2 - BAR_H / 2};
		for (int y : places) {
			boolean free = true;
			for (MenuButton b : buttons) {
				int[] r = rect(b);
				free &= r[0] >= barX + barW || r[0] + r[2] <= barX || r[1] >= y + BAR_H || r[1] + r[3] <= y;
			}
			if (free) {
				return y;
			}
		}
		return BAR_Y;
	}

	// ---- The buttons -----------------------------------------------------------------

	private MenuTweak tweak(MenuButton b) {
		return MenuCustomizer.tweak(menu, b.id);
	}

	/** Where a button is now: {x, y, w, h}. */
	int[] rect(MenuButton b) {
		int[] r = MenuCustomizer.carry(b.x, b.y, b.w, b.h, fromW, fromH, width, height);
		return MenuCustomizer.rect(tweak(b), r[0], r[1], r[2], r[3], width, height);
	}

	String label(MenuButton b) {
		MenuTweak t = tweak(b);
		return t != null && t.label != null && !b.icon ? t.label : b.label;
	}

	private boolean hidden(MenuButton b) {
		MenuTweak t = tweak(b);
		return t != null && t.hidden;
	}

	/** Empty or the game's own words: back to the game's (which follow the language). */
	private void rename(MenuButton b, String text) {
		MenuCustomizer.edit(menu, b.id).label = text.trim().isEmpty() || text.equals(b.label) ? null : text;
		dirty = true;
	}

	private MenuButton buttonAt(double mx, double my) {
		if (selected != null && inside(rect(selected), mx, my)) {
			return selected;
		}
		for (int i = buttons.size() - 1; i >= 0; i--) {
			if (inside(rect(buttons.get(i)), mx, my)) {
				return buttons.get(i);
			}
		}
		return null;
	}

	private static boolean inside(int[] r, double mx, double my) {
		return r != null && mx >= r[0] && my >= r[1] && mx < r[0] + r[2] && my < r[1] + r[3];
	}

	private void select(MenuButton b, boolean open) {
		if (dirty) {
			save();
		}
		selected = b;
		details = open && b != null;
		rebuild();
	}

	private void save() {
		dirty = false;
		ArcticClient.saveConfig();
	}

	// ---- Mouse and keys --------------------------------------------------------------

	private boolean dragging() {
		return pressing && moved;
	}

	@Override
	public boolean mouseClicked(double mx, double my, int button) {
		if (pressing) {
			return true;
		}
		if (super.mouseClicked(mx, my, button) || inside(box, mx, my) || inside(new int[] {barX, barY, barW, BAR_H}, mx, my)) {
			return true;
		}
		int[] corner = button == Keys.MOUSE_LEFT ? cornerAt(mx, my) : null;
		MenuButton b = corner != null ? selected : buttonAt(mx, my);
		if (b == null) {
			select(null, false);
			return true;
		}
		if (button == Keys.MOUSE_RIGHT) {
			select(b, true);
			return true;
		}
		if (button != Keys.MOUSE_LEFT) {
			return true;
		}
		wasSelected = b == selected && !details;
		select(b, false);
		pressing = true;
		moved = false;
		gestureButton = button;
		cornerX = corner == null ? 0 : corner[0];
		cornerY = corner == null ? 0 : corner[1];
		pressX = (int) mx;
		pressY = (int) my;
		start = rect(b);
		return true;
	}

	/** The selected button's corner here ({-1 or 1 across, -1 or 1 down}), or null. */
	private int[] cornerAt(double mx, double my) {
		if (selected == null || selected.fixedSize) {
			return null;
		}
		int[] r = rect(selected);
		// Inward no further than a third, so a small button can still be moved.
		int inX = Math.min(GRAB, r[2] / 3);
		int inY = Math.min(GRAB, r[3] / 3);
		int across = mx >= r[0] - HANDLE && mx < r[0] + inX ? -1 : mx >= r[0] + r[2] - inX && mx < r[0] + r[2] + HANDLE ? 1 : 0;
		int down = my >= r[1] - HANDLE && my < r[1] + inY ? -1 : my >= r[1] + r[3] - inY && my < r[1] + r[3] + HANDLE ? 1 : 0;
		return across == 0 || down == 0 ? null : new int[] {across, down};
	}

	@Override
	public void render(Gfx g, int mx, int my) {
		// Older versions report mouse movement once a tick; here it's every frame.
		snapper.clear();
		follow(mx, my);
		super.render(g, mx, my);
	}

	/** Move or resize the pressed button to where the mouse is. */
	private void follow(int mx, int my) {
		if (!pressing) {
			return;
		}
		if (!moved) {
			if (Math.abs(mx - pressX) < DRAG_START && Math.abs(my - pressY) < DRAG_START) {
				return;
			}
			moved = true;
			// The bar makes room.
			rebuild();
		}
		List<int[]> others = new ArrayList<int[]>();
		for (MenuButton b : buttons) {
			if (b != selected && !hidden(b)) {
				others.add(rect(b));
			}
		}
		int dx = mx - pressX;
		int dy = my - pressY;
		if (cornerX == 0) {
			int x = snapper.x(start[0] + dx, start[2], width, others);
			int y = snapper.y(start[1] + dy, start[3], height, others);
			put(Math.max(0, Math.min(width - start[2], x)), Math.max(0, Math.min(height - start[3], y)), start[2], start[3], false);
			return;
		}
		// The dragged corner's edges follow the mouse; the opposite ones stay.
		int left = start[0];
		int right = start[0] + start[2];
		int top = start[1];
		int bottom = start[1] + start[3];
		if (cornerX < 0) {
			left = clamp(snapper.edgeX(left + dx, others), Math.max(0, right - MenuTweak.MAX_W), right - MenuTweak.MIN_W);
		} else {
			right = clamp(snapper.edgeX(right + dx, others), left + MenuTweak.MIN_W, Math.min(width, left + MenuTweak.MAX_W));
		}
		if (cornerY < 0) {
			top = clamp(snapper.edgeY(top + dy, others), Math.max(0, bottom - MenuTweak.MAX_H), bottom - MenuTweak.MIN_H);
		} else {
			bottom = clamp(snapper.edgeY(bottom + dy, others), top + MenuTweak.MIN_H, Math.min(height, top + MenuTweak.MAX_H));
		}
		put(left, top, right - left, bottom - top, true);
	}

	private static int clamp(int v, int min, int max) {
		return Math.max(min, Math.min(max, v));
	}

	private void put(int x, int y, int w, int h, boolean resized) {
		MenuTweak t = MenuCustomizer.edit(menu, selected.id);
		if (resized) {
			t.w = w;
			t.h = h;
		}
		MenuCustomizer.place(t, x, y, w, h, width, height);
		dirty = true;
	}

	@Override
	public boolean mouseDragged(double mx, double my, int button) {
		return pressing || super.mouseDragged(mx, my, button);
	}

	@Override
	public boolean mouseReleased(double mx, double my, int button) {
		if (!pressing) {
			return super.mouseReleased(mx, my, button);
		}
		if (button != gestureButton) {
			return true;
		}
		// A release can arrive before the next frame, even in a quick press and drag.
		follow((int) mx, (int) my);
		pressing = false;
		snapper.clear();
		// A plain click on a button that was already selected opens its box.
		select(selected, !moved && wasSelected && cornerX == 0);
		moved = false;
		return true;
	}

	@Override
	public boolean keyPressed(int key, int nativeKey) {
		if (key == Keys.ESCAPE && details) {
			select(selected, false);
			return true;
		}
		if (selected != null && !pressing && !typing()) {
			int dx = key == Keys.LEFT ? -1 : key == Keys.RIGHT ? 1 : 0;
			int dy = key == Keys.UP ? -1 : key == Keys.DOWN ? 1 : 0;
			if (dx != 0 || dy != 0) {
				int[] r = rect(selected);
				put(clamp(r[0] + dx, 0, width - r[2]), clamp(r[1] + dy, 0, height - r[3]), r[2], r[3], false);
				rebuild();
				return true;
			}
		}
		return super.keyPressed(key, nativeKey);
	}

	@Override
	protected boolean menuKey() {
		close();
		return true;
	}

	@Override
	public void removed() {
		pressing = false;
		moved = false;
		if (dirty) {
			save();
		}
		super.removed();
	}

	// ---- Drawing ---------------------------------------------------------------------

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		if (!ownBackground()) {
			// Not every version dims the world behind a page.
			g.fill(0, 0, width, height, 0x60000000);
		}
		MenuButton over = pressing || inside(box, mx, my) ? null : buttonAt(mx, my);
		for (MenuButton b : buttons) {
			if (b != selected) {
				drawButton(g, s, b, b == over);
			}
		}
		if (selected != null) {
			drawButton(g, s, selected, true);
			int[] r = rect(selected);
			Draw.outline(g, r[0] - 1, r[1] - 1, r[0] + r[2] + 1, r[1] + r[3] + 1, 0, s.accent);
			if (!selected.fixedSize) {
				handle(g, s, r[0], r[1]);
				handle(g, s, r[0] + r[2], r[1]);
				handle(g, s, r[0], r[1] + r[3]);
				handle(g, s, r[0] + r[2], r[1] + r[3]);
			}
		}
		snapper.draw(g, s, width, height);
		if (dragging()) {
			int[] r = rect(selected);
			String at = cornerX == 0 ? r[0] + ", " + r[1] : r[2] + " × " + r[3];
			Draw.centered(g, at, width / 2, height - 12, s.text, true);
			return;
		}
		Skin.panel(g, s, barX, barY, barX + barW, barY + BAR_H);
		int room = barW - (BAR_BUTTON + GAP) * 3 - PAD * 2;
		String title = Lang.t(MenuCustomizer.PAUSE.equals(menu) ? "mods.pause_screen" : "mods.title_screen");
		g.text(Draw.fit(g, title, room), barX + PAD + 2, barY + 8, s.text, false);
		Draw.centered(g, Draw.fit(g, Lang.t("mods.menu_editor_help"), width - 8), width / 2, height - 12, s.text, true);
		if (box != null) {
			// Typing a name is a change too.
			reset.enabled = tweak(selected) != null;
			Skin.panel(g, s, box[0], box[1], box[0] + box[2], box[1] + box[3]);
		}
	}

	private static void handle(Gfx g, Style s, int cx, int cy) {
		int o = HANDLE / 2;
		g.fill(cx - o - 1, cy - o - 1, cx + o + 2, cy + o + 2, 0xFF000000);
		g.fill(cx - o, cy - o, cx + o + 1, cy + o + 1, s.accent);
	}

	private void drawButton(Gfx g, Style s, MenuButton b, boolean over) {
		int[] r = rect(b);
		int x = r[0], y = r[1], w = r[2], h = r[3];
		String label = label(b);
		if (b.icon && b.glyph == null && !label.isEmpty()) {
			// Another picture button: its first letter stands in for the picture.
			label = label.substring(0, label.offsetByCodePoints(0, 1));
		}
		if (hidden(b)) {
			// A ghost: only its outline and faint words.
			Draw.outline(g, x, y, x + w, y + h, 2, Draw.alpha(over ? s.accent : s.muted, 0.6f));
			Draw.centered(g, Draw.fit(g, label, w - 6), x + w / 2, y + (h - 8) / 2, Draw.alpha(s.muted, 0.6f), false);
			return;
		}
		if (s == Style.ARCTIC || b.glyph != null) {
			NativeMenuButton look = chrome.get(b);
			if (look == null) {
				look = new NativeMenuButton();
				chrome.put(b, look);
			}
			if (b.glyph != null) {
				look.drawIcon(g, x, y, w, h, b.glyph, true, over);
			} else {
				look.draw(g, x, y, w, h, label, b.primary(), true, over);
			}
			return;
		}
		Skin.button(g, ArcticClient.buttonStyle(), x, y, w, h, true, over ? 1f : 0f);
		Draw.centered(g, Draw.fit(g, label, w - 6), x + w / 2, y + (h - 8) / 2, s.text, true);
	}
}
