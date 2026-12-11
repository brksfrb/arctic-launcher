package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Toggle;
import com.arcticlauncher.client.ui.Widget;

/** One status effect as a tile: its game icon, its name and a checkbox; a click anywhere on it flips the checkbox. */
final class EffectTile extends Widget {
	private static final int ICON = 18;
	private static final int BOX = 9;

	private final String name;
	private final Object icon;
	private final Toggle.Binding binding;

	EffectTile(String name, Object icon, Toggle.Binding binding) {
		this.name = name;
		this.icon = icon;
		this.binding = binding;
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		boolean on = binding.get();
		Draw.round(g, x, y, x + w, y + h, 2, Draw.mix(on ? s.panel : s.button, s.buttonHover, hover * 0.6f));
		Draw.outline(g, x, y, x + w, y + h, 2, on ? Draw.alpha(s.accent, 0.8f) : Draw.mix(s.border, s.accent, hover * 0.5f));
		int ix = x + (w - ICON) / 2;
		int iy = y + 6;
		if (icon != null) {
			g.sprite(icon, ix, iy, ICON, ICON);
		} else {
			Draw.centered(g, "?", x + w / 2, iy + 5, s.muted, false);
		}
		Skin.checkbox(g, s, x + w - BOX - 4, y + 4, BOX, on, hover > 0.5f);
		int room = w - 8;
		Draw.centered(g, Draw.fitCentered(g, name, room, x + w / 2, y + h - 14), x + w / 2, y + h - 14, on ? s.text : s.muted, false);
	}

	@Override
	public boolean click(double mx, double my, int button) {
		if (!enabled || button != Keys.MOUSE_LEFT) {
			return false;
		}
		binding.set(!binding.get());
		return true;
	}
}
