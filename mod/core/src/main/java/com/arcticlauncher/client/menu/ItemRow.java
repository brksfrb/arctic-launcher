package com.arcticlauncher.client.menu;

import java.util.function.BooleanSupplier;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Widget;

/** One item in a picker list: its icon, its name and a box that is ticked while it is chosen; a click flips it. */
final class ItemRow extends Widget {
	static final int HEIGHT = 20;
	private static final int BOX = 10;

	private final String path;
	private final String name;
	private final BooleanSupplier chosen;
	private final Runnable toggle;
	private Object stack;
	private boolean stackLooked;

	ItemRow(String path, BooleanSupplier chosen, Runnable toggle) {
		this.path = path;
		this.name = nameOf(path);
		this.chosen = chosen;
		this.toggle = toggle;
	}

	/** "diamond_pickaxe" as "Diamond Pickaxe". */
	static String nameOf(String path) {
		StringBuilder out = new StringBuilder(path.length());
		boolean start = true;
		for (int i = 0; i < path.length(); i++) {
			char c = path.charAt(i);
			if (c == '_') {
				out.append(' ');
				start = true;
			} else {
				out.append(start ? Character.toUpperCase(c) : c);
				start = false;
			}
		}
		return out.toString();
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		if (hover > 0f) {
			Draw.round(g, x, y, x + w, y + h, 2, Draw.alpha(s.buttonHover, 0.5f * hover));
		}
		if (!stackLooked) {
			stack = ArcticClient.platform().sampleItem(path);
			stackLooked = stack != null;
		}
		if (stack != null) {
			g.itemIcon(stack, x + 4, y + (h - 16) / 2);
		}
		int ty = y + (h - 8) / 2;
		int boxX = x + w - BOX - 6;
		g.text(Draw.fit(g, name, boxX - (x + 26) - 4, x + 26, ty), x + 26, ty, s.text, false);
		Skin.checkbox(g, s, boxX, y + (h - BOX) / 2, BOX, chosen.getAsBoolean(), hover > 0.5f);
	}

	@Override
	public boolean click(double mx, double my, int button) {
		if (!enabled || button != Keys.MOUSE_LEFT) {
			return false;
		}
		toggle.run();
		return true;
	}
}
