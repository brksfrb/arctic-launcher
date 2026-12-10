package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Widget;

/** A small muted "Troubleshoot" link at the foot of Cosmetics that opens the cosmetics check; Back returns here. */
final class TroubleLink extends Widget {
	static final int HEIGHT = 11;
	static final String PAGE = "lookscheck";
	private final Host host;
	private final String text = Lang.t("looks.troubleshoot");

	private TroubleLink(Host host) {
		this.host = host;
	}

	/** Add the link in the strip {@code HEIGHT} tall ending at {@code bottom}, from {@code x}. */
	static void add(Host host, int x, int bottom, int w) {
		host.add(new TroubleLink(host)).bounds(x, bottom - HEIGHT, Math.max(20, Math.min(w, 120)), HEIGHT);
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		String shown = com.arcticlauncher.client.gfx.Draw.fit(g, text, w);
		int color = hover > 0.5f ? s.text : s.muted;
		g.text(shown, x, y + 1, color, false);
		if (hover > 0.5f) g.fill(x, y + 10, x + Math.min(w, g.textWidth(shown)), y + 11, color);
	}

	@Override
	public boolean click(double mx, double my, int button) {
		if (button != Keys.MOUSE_LEFT) return false;
		ArcticClient.platform().openPage(Menus.page(PAGE, host.page()));
		return true;
	}
}
