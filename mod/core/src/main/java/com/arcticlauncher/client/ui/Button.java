package com.arcticlauncher.client.ui;

import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;

/** A labelled button; {@link #primary()} makes it the accent-filled one. */
public class Button extends Widget {
	private final String label;
	private final Runnable action;
	private static final long CONFIRM_NS = 3_000_000_000L;
	private static final int DANGER = 0xFFF87171;

	private boolean primary;
	private boolean selected;
	/** Drawn as the Arctic menu's (pause-menu shaped) button even on a page outside the menu. */
	private boolean menuStyle;
	/** When set, the first click shows this and only a second click acts. */
	private String confirm;
	private long armedUntil;
	/** Shown when the mouse rests on it (why it's off, say), or null. */
	private String tip;

	public Button(String label, Runnable action) {
		this.label = label;
		this.action = action;
	}

	public Button primary() {
		primary = true;
		return this;
	}

	/** Draw as the chosen one of a group (tabs). */
	public Button selected(boolean on) {
		selected = on;
		return this;
	}

	/** Ask before acting: the first click shows {@code prompt} for a few seconds. */
	public Button confirm(String prompt) {
		confirm = prompt;
		return this;
	}

	protected boolean armed() {
		return confirm != null && System.nanoTime() < armedUntil;
	}

	/** Under the Arctic style, draw like the Arctic menu's buttons (dark navy, thin light-blue outline). */
	public Button menuStyle() {
		menuStyle = true;
		return this;
	}

	/** A tooltip, shown even while the button is off. */
	public Button tip(String text) {
		tip = text;
		return this;
	}

	public Button enabled(boolean on) {
		enabled = on;
		return this;
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		if (menuStyle && s.isArctic()) s = com.arcticlauncher.client.ArcticClient.buttonStyle();
		int textColor;
		if (primary || selected) {
			Skin.primary(g, s, x, y, w, h, enabled, hover);
			textColor = enabled ? s.onAccent : s.muted;
		} else {
			Skin.button(g, s, x, y, w, h, enabled, hover);
			textColor = enabled ? s.text : s.muted;
		}
		boolean armed = armed();
		if (armed) {
			Draw.outline(g, x, y, x + w, y + h, 2, DANGER);
			textColor = DANGER;
		}
		String text = Draw.fitCentered(g, armed ? confirm : label, w - 6, x + w / 2, y + (h - 8) / 2);
		Draw.centered(g, text, x + w / 2, y + (h - 8) / 2, textColor, !(primary || selected));
		if (tip != null && contains(mx, my)) {
			Hints.offer(tip, x, y, w, h);
		}
	}

	@Override
	public boolean click(double mx, double my, int button) {
		if (!enabled || button != Keys.MOUSE_LEFT) {
			return false;
		}
		if (confirm != null && !armed()) {
			armedUntil = System.nanoTime() + CONFIRM_NS;
			return true;
		}
		armedUntil = 0;
		action.run();
		return true;
	}
}
