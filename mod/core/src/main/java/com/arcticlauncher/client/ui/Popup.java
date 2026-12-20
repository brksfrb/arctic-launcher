package com.arcticlauncher.client.ui;

import java.util.ArrayList;
import java.util.List;

import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * A small menu over the page (a "⋯" menu, a dropdown's choices). Add it to
 * the page last so it draws on top; while it's open every click comes here,
 * and one outside it closes it.
 */
public final class Popup extends Widget {
	public static final int ITEM_H = 14;
	private static final int PAD = 2;
	private static final int DANGER = 0xFFF87171;
	private static final long CONFIRM_NS = 3_000_000_000L;

	private static final class Item {
		final String label;
		final Runnable action;
		final String confirm;
		final boolean chosen;

		Item(String label, Runnable action, String confirm, boolean chosen) {
			this.label = label;
			this.action = action;
			this.confirm = confirm;
			this.chosen = chosen;
		}
	}

	private final List<Item> items = new ArrayList<Item>();
	private final Runnable close;
	private int armed = -1;
	private long armedUntil;

	/** {@code close} runs on a click outside (and after a choice). */
	public Popup(Runnable close) {
		this.close = close;
	}

	public Popup item(String label, Runnable action) {
		return item(label, action, false);
	}

	/** {@code chosen} marks the current choice of a dropdown. */
	public Popup item(String label, Runnable action, boolean chosen) {
		items.add(new Item(label, action, null, chosen));
		return this;
	}

	/** A red item that asks again ({@code confirm}) before acting. */
	public Popup danger(String label, String confirm, Runnable action) {
		items.add(new Item(label, action, confirm, false));
		return this;
	}

	/** Its height for this many items. */
	public static int height(int count) {
		return count * ITEM_H + PAD * 2;
	}

	/** Put it at (x, y), {@code w} wide, kept inside the screen box {@code (0, 0, maxX, maxY)}. */
	public Popup place(int x, int y, int w, int maxX, int maxY) {
		int h = height(items.size());
		int px = Math.max(2, Math.min(x, maxX - w - 2));
		int py = y + h > maxY - 2 ? Math.max(2, y - h) : y;
		bounds(px, py, w, h);
		return this;
	}

	@Override
	public boolean contains(double mx, double my) {
		return true;
	}

	private boolean inside(double mx, double my) {
		return mx >= x && my >= y && mx < x + w && my < y + h;
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		// The Arctic menu's panel: its rounding and thin border, solid so the rows under it don't show through.
		boolean d4 = s == Style.D4;
		int radius = d4 ? 2 : 3;
		Draw.round(g, x + 1, y + 2, x + w + 1, y + h + 2, radius, 0x60000000);
		if (d4) {
			// Frosted like the window it opens over, solid so the rows under it don't show through.
			com.arcticlauncher.client.style.Ice.small(g, x, y, x + w, y + h, 0xFF0F1826);
		} else {
			Draw.round(g, x, y, x + w, y + h, radius, 0xF0000000 | (s.panel & 0xFFFFFF));
			Draw.outline(g, x, y, x + w, y + h, radius, Draw.alpha(s.accent, 0.6f));
		}
		boolean armedNow = armed >= 0 && System.nanoTime() < armedUntil;
		for (int i = 0; i < items.size(); i++) {
			Item it = items.get(i);
			int iy = y + PAD + i * ITEM_H;
			boolean over = inside(mx, my) && my >= iy && my < iy + ITEM_H;
			if (over) {
				Draw.round(g, x + 2, iy, x + w - 2, iy + ITEM_H, 2, d4 ? Draw.alpha(s.buttonHover, 0.9f) : Draw.alpha(s.accent, 0.25f));
			}
			String label = armedNow && armed == i ? it.confirm : it.label;
			int color = it.confirm != null ? DANGER : it.chosen ? s.accent : s.text;
			if (it.chosen) {
				Draw.round(g, x + 4, iy + 5, x + 7, iy + 8, 1, s.accent);
			}
			g.text(Draw.fit(g, label, w - 14), x + 10, iy + (ITEM_H - 8) / 2, color, false);
		}
	}

	@Override
	public boolean click(double mx, double my, int button) {
		if (!inside(mx, my) || button != Keys.MOUSE_LEFT) {
			close.run();
			return true;
		}
		int i = (int) ((my - y - PAD) / ITEM_H);
		if (i < 0 || i >= items.size()) {
			return true;
		}
		Item it = items.get(i);
		if (it.confirm != null && !(armed == i && System.nanoTime() < armedUntil)) {
			armed = i;
			armedUntil = System.nanoTime() + CONFIRM_NS;
			return true;
		}
		close.run();
		it.action.run();
		return true;
	}
}
