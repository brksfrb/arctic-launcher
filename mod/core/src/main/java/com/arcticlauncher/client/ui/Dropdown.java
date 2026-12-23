package com.arcticlauncher.client.ui;

import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/**
 * A closed box showing the chosen option; a click opens a list of all of them (in columns, so long lists
 * fit) over the page. Picking one, or clicking anywhere else, closes it again.
 */
public final class Dropdown extends Widget {
	private static final int ITEM_H = 12;
	private static final int PAD = 3;
	private static final int MAX_ROWS = 8;

	private final String[] options;
	private final IntSupplier get;
	private final IntConsumer set;
	private final Runnable changed;
	private final Runnable closed;
	private final java.util.function.Consumer<Widget> adder;
	private Popup popup;

	/**
	 * @param addPopup puts the list's widget on the page (last, so it draws and clicks on top)
	 * @param changed runs after a pick (save, rebuild)
	 * @param closed runs when the list closes without a pick
	 */
	public Dropdown(String[] options, IntSupplier get, IntConsumer set, Runnable changed, java.util.function.Consumer<Widget> addPopup,
			Runnable closed) {
		this.options = options;
		this.get = get;
		this.set = set;
		this.changed = changed;
		this.closed = closed;
		this.adder = addPopup;
	}

	private int selected() {
		return Math.floorMod(get.getAsInt(), Math.max(1, options.length));
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		Skin.field(g, s, x, y, w, h, popup != null && popup.visible);
		if (hover > 0f) {
			Draw.outline(g, x, y, x + w, y + h, 2, Draw.alpha(s.accent, 0.3f + 0.4f * hover));
		}
		String text = Draw.fit(g, options[selected()], w - 18);
		g.text(text, x + 5, y + (h - 8) / 2, s.text, true);
		// A small down arrow.
		int cx = x + w - 9;
		int cy = y + h / 2 - 1;
		int color = popup != null && popup.visible ? s.accent : s.muted;
		for (int i = 0; i < 3; i++) {
			g.fill(cx - 3 + i, cy + i, cx + 4 - i, cy + i + 1, color);
		}
	}

	@Override
	public boolean click(double mx, double my, int button) {
		if (!enabled || button != Keys.MOUSE_LEFT) {
			return false;
		}
		if (popup == null) {
			popup = new Popup();
			adder.accept(popup);
		}
		popup.visible = true;
		return true;
	}

	/** The list: covers the whole page while open so a click outside closes it. */
	private final class Popup extends Widget {
		private int cols;
		private int rows;
		private int colW;
		/** Where the list was drawn last (clicks have no Gfx). */
		private int left;
		private int top;

		Popup() {
			bounds(-10000, -10000, 20000, 20000);
		}

		private void layout(Gfx g) {
			int widest = 0;
			for (String o : options) {
				widest = Math.max(widest, g.textWidth(o));
			}
			cols = Math.max(1, (options.length + MAX_ROWS - 1) / MAX_ROWS);
			rows = (options.length + cols - 1) / cols;
			colW = Math.max(Dropdown.this.w / cols, widest + 12);
		}

		private void place(Gfx g) {
			int total = cols * colW + PAD * 2;
			left = Math.max(2, Math.min(Dropdown.this.x, g.width() - total - 2));
			int height = rows * ITEM_H + PAD * 2;
			int below = Dropdown.this.y + Dropdown.this.h + 1;
			top = below + height > g.height() - 2 ? Math.max(2, Dropdown.this.y - height - 1) : below;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			if (!visible) {
				return;
			}
			layout(g);
			place(g);
			g.newLayer();
			int x1 = left + cols * colW + PAD * 2;
			int y1 = top + rows * ITEM_H + PAD * 2;
			Draw.round(g, left, top, x1, y1, 3, 0xFF000000 | s.skyTop);
			Skin.panel(g, s, left, top, x1, y1);
			int chosen = selected();
			for (int i = 0; i < options.length; i++) {
				int ix = left + PAD + (i / rows) * colW;
				int iy = top + PAD + (i % rows) * ITEM_H;
				boolean over = mx >= ix && mx < ix + colW && my >= iy && my < iy + ITEM_H;
				if (i == chosen) {
					Draw.round(g, ix, iy, ix + colW, iy + ITEM_H, 2, Draw.alpha(s.accent, 0.85f));
				} else if (over) {
					Draw.round(g, ix, iy, ix + colW, iy + ITEM_H, 2, s.buttonHover);
				}
				g.text(Draw.fit(g, options[i], colW - 8), ix + 4, iy + 2, i == chosen ? s.onAccent : s.text, i != chosen);
			}
		}

		@Override
		public boolean contains(double mx, double my) {
			return visible;
		}

		@Override
		public boolean click(double mx, double my, int button) {
			visible = false;
			int hit = -1;
			if (button == Keys.MOUSE_LEFT && cols > 0) {
				double lx = mx - left - PAD;
				double ly = my - top - PAD;
				if (lx >= 0 && ly >= 0 && ly < rows * ITEM_H) {
					int c = (int) (lx / colW);
					int r = (int) (ly / ITEM_H);
					int i = c * rows + r;
					if (c < cols && i < options.length) {
						hit = i;
					}
				}
			}
			if (hit >= 0) {
				set.accept(hit);
				changed.run();
			} else {
				closed.run();
			}
			return true;
		}
	}
}
