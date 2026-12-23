package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Ice;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Widget;

/** The card opens the feature's settings page; the ON/OFF footer switches it without opening anything. */
final class ModCard extends Widget {
	private static final int BAR = 12;
	private static final int GEAR = 9;
	/** The frosted card's pill: its height and how far it sits in from the card's edges. */
	private static final int PILL = 13;
	private static final int PILL_INSET = 6;

	private final Mod mod;
	private final Runnable open;
	private final String onLabel = Lang.t("mods.badge_on");
	private final String offLabel = Lang.t("mods.badge_off");
	private final String openLabel = Lang.t("mods.open");
	private final String enabledLabel = "§l" + Lang.t("common.enabled").toUpperCase(java.util.Locale.ROOT);
	private final String disabledLabel = Lang.t("common.disabled").toUpperCase(java.util.Locale.ROOT);
	private final String openCaps = "§l" + openLabel.toUpperCase(java.util.Locale.ROOT);
	private final Runnable toggled;
	private float toggle = -1f;
	/** Drawn frosted last frame (its switch is the taller pill). */
	private boolean frosted;

	ModCard(Mod mod, Runnable open) {
		this(mod, open, null);
	}

	/** {@code toggled} runs after the card's switch turned the feature on or off. */
	ModCard(Mod mod, Runnable open, Runnable toggled) {
		this.mod = mod;
		this.open = open;
		this.toggled = toggled;
	}

	private boolean onBar(double my) {
		return my >= (frosted ? y + h - PILL - PILL_INSET - 2 : y + h - BAR - 2);
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		frosted = s == Style.D4;
		if (frosted) {
			drawFrosted(g, s, mx, my, dt);
			return;
		}
		int base = s == Style.D4 ? 0xA8121C2B : s.button;
		int fill = Draw.mix(base, s.buttonHover, hover * 0.45f);
		int stroke = Draw.mix(s.border, s.accent, hover * 0.25f);
		Skin.outlined(g, x, y, x + w, y + h, 2, fill, stroke);
		int icon = h <= 63 ? 22 : 26;
		int iconY = y + 8;
		g.texture(mod.iconKey(), x + (w - icon) / 2, iconY, icon, icon, 0, 0, 32, 32, 32, 32);
		int center = x + w / 2;
		int titleY = iconY + icon + 3;
		Draw.centered(g, Draw.fitCentered(g, mod.name, w - 8, center, titleY), center, titleY, s.text, false);
		int by = y + h - BAR - 2;
		boolean on = mod.on();
		toggle = toggle < 0 ? (on ? 1f : 0f) : approach(toggle, on ? 1f : 0f, dt * 9f);
		float over = onBar(my) && contains(mx, my) ? hover * 0.2f : 0f;
		int barFill = Draw.mix(Draw.alpha(s.field, 0.55f), Draw.alpha(s.accent, 0.25f), toggle + (1f - toggle) * over);
		int barStroke = Draw.mix(Draw.alpha(s.muted, 0.48f), Draw.alpha(s.accent, 0.82f), toggle);
		Skin.outlined(g, x + 3, by, x + w - 3, y + h - 2, 1, barFill, barStroke);
		Draw.centered(g, mod.hasSwitch() ? (on ? onLabel : offLabel) : openLabel, center, by + 2,
				mod.hasSwitch() ? Draw.mix(s.muted, s.accent, toggle) : s.text, false);
		if (ModCatalog.isNew(mod.id)) {
			// The new-feature dot, top left (the settings gear is top right).
			Draw.disc(g, x + 7, y + 7, h <= 63 ? 3 : 4, s.accent);
		}
		if (mod.hasSettings()) {
			g.texture("asset:icons/settings", x + w - GEAR - 4, y + 4, GEAR, GEAR, 0, 0, 32, 32, 32, 32);
		}
		com.arcticlauncher.client.ui.Hints.offer(mod.description, x, y, w, h - BAR);
	}

	/** The Arctic style's card: frosted glass, the icon and name, a pill to switch or open. */
	private void drawFrosted(Gfx g, Style s, int mx, int my, float dt) {
		Ice.card(g, x, y, x + w, y + h, hover);
		int r = Ice.cardRadius();
		int center = x + w / 2;
		int icon = h >= 74 ? 24 : 20;
		int iconY = y + (h >= 74 ? 11 : 8);
		g.textureTinted(mod.iconKey(), center - icon / 2, iconY, icon, icon, 0, 0, 32, 32, 32, 32, 0xFFEAF5FF);
		int titleY = iconY + icon + 5;
		Draw.centered(g, Draw.fitCentered(g, mod.name, w - 10, center, titleY), center, titleY, Ice.TEXT, false);
		boolean on = mod.on();
		toggle = toggle < 0 ? (on ? 1f : 0f) : approach(toggle, on ? 1f : 0f, dt * 9f);
		boolean overBar = onBar(my) && contains(mx, my);
		int px0 = x + PILL_INSET, px1 = x + w - PILL_INSET;
		int py1 = y + h - PILL_INSET, py0 = py1 - PILL;
		int ty = py0 + (PILL - 8) / 2 + 1;
		if (mod.hasSwitch()) {
			float lift = overBar ? hover : 0f;
			int fill = Draw.mix(Draw.mix(Ice.DISABLED, 0xFF243142, lift), Ice.enabled(lift), toggle);
			int stroke = Draw.mix(Draw.mix(Ice.edge(), 0x909BD3F7, lift), 0x50FFFFFF, toggle);
			Ice.box(g, px0, py0, px1, py1, r, fill, stroke);
			boolean shownOn = toggle >= 0.5f;
			String label = Draw.fitCentered(g, shownOn ? enabledLabel : disabledLabel, px1 - px0 - 6, center, ty);
			Draw.centered(g, label, center, ty, shownOn ? 0xFFFFFFFF : 0xFF8A99AB, false);
		} else {
			Ice.box(g, px0, py0, px1, py1, r, Draw.mix(Ice.OPEN, 0xFF2B3A4D, hover), Draw.mix(Ice.frost() ? 0x709BD3F7 : Ice.edge(), 0xB0A8D8F8, hover));
			String label = Draw.fit(g, openCaps, px1 - px0 - 18);
			int lw = g.textWidth(label);
			int lx = center - (lw + 9) / 2;
			g.text(label, lx, ty, 0xFFDCEAF7, false);
			arrow(g, lx + lw + 3, ty + 3, 0xFFDCEAF7);
		}
		if (ModCatalog.isNew(mod.id)) {
			Ice.glow(g, x + 8, y + 8, Ice.CYAN);
		}
		if (mod.hasSettings()) {
			g.textureTinted("asset:icons/settings", x + w - GEAR - 5, y + 5, GEAR, GEAR, 0, 0, 32, 32, 32, 32,
					Draw.mix(0xFF8FA6BF, 0xFFE6F3FF, hover));
		}
		com.arcticlauncher.client.ui.Hints.offer(mod.description, x, y, w, h - PILL - PILL_INSET);
	}

	/** A small right arrow (→) from pixels, so it is the same in every game's font. */
	private static void arrow(Gfx g, int x, int y, int color) {
		g.fill(x, y, x + 5, y + 1, color);
		g.fill(x + 3, y - 2, x + 4, y + 3, color);
		g.fill(x + 4, y - 1, x + 5, y + 2, color);
		g.fill(x + 5, y, x + 6, y + 1, color);
	}

	@Override
	public boolean click(double mx, double my, int button) {
		if (button != Keys.MOUSE_LEFT) return false;
		ModCatalog.markSeen(mod.id);
		if (onBar(my) && mod.hasSwitch()) {
			mod.setOn(!mod.on());
			if (toggled != null) toggled.run();
		} else if (ModsScreen.opens(mod)) {
			open.run();
		}
		return true;
	}
}
