package com.arcticlauncher.client.hud;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

import com.arcticlauncher.client.Lang;
/**
 * A part of the game's own HUD (the scoreboard, the boss bar) that the HUD editor can move,
 * resize and turn off like a widget. The game still draws it: the version adapter reports where
 * it would go and draws it where this says ({@link Hud#vanillaPlacement}). Until it's moved it
 * stays where the game puts it.
 */
final class VanillaPart extends HudWidget {
	/** Not reported for this long: the game isn't showing it (no scoreboard, no boss). */
	private static final long SHOWN_MS = 1000;

	private final int sampleW;
	private final int sampleH;
	private volatile int[] natural;
	private volatile long seenAt;

	VanillaPart(String id, String name, String description, int sampleW, int sampleH) {
		super(id, name, description, true, Column.RIGHT);
		this.sampleW = sampleW;
		this.sampleH = sampleH;
	}

	@Override
	public boolean needsGame() {
		return true;
	}

	/** Where the game would draw it this frame. */
	void saw(int x, int y, int w, int h) {
		natural = new int[] {x, y, w, h};
		seenAt = System.currentTimeMillis();
	}

	/** Where the game draws it now, or null when it isn't on screen (or this is a settings card's preview box). */
	private int[] showing() {
		if (ArcticClient.hud().inCard()) {
			return null;
		}
		int[] n = natural;
		return n != null && System.currentTimeMillis() - seenAt < SHOWN_MS ? n : null;
	}

	@Override
	public int width(Gfx g) {
		int[] n = showing();
		return n != null ? n[2] : sampleW;
	}

	@Override
	public int height() {
		int[] n = showing();
		return (n != null ? n[3] : sampleH) + (VanillaParts.BOSSBAR.equals(id) ? BOSSBAR_BREATH : 0);
	}

	/** Pixels kept free under a boss bar, so a widget stacked below it doesn't touch it. */
	private static final int BOSSBAR_BREATH = 4;

	private int[] room(int[] rect) {
		if (VanillaParts.BOSSBAR.equals(id)) {
			rect[3] += BOSSBAR_BREATH;
		}
		return rect;
	}

	@Override
	public int[] home(Gfx g) {
		int[] n = showing();
		if (n != null) {
			return room(n.clone());
		}
		if (!ArcticClient.hud().previewing()) {
			// Nothing on screen: keep no room for it.
			return new int[] {0, 0, 0, 0};
		}
		if (VanillaParts.BOSSBAR.equals(id)) {
			return room(new int[] {(g.width() - sampleW) / 2, 3, sampleW, sampleH});
		}
		if (VanillaParts.TABLIST.equals(id)) {
			return new int[] {(g.width() - sampleW) / 2, 10, sampleW, sampleH};
		}
		return new int[] {g.width() - sampleW - 1, (g.height() - sampleH) / 2, sampleW, sampleH};
	}

	@Override
	public void render(Gfx g, Style s, boolean preview) {
		// The game draws the real one; the editor shows a stand-in when there's none to see.
		if (!preview || showing() != null) {
			return;
		}
		if (VanillaParts.BOSSBAR.equals(id)) {
			// The game's own look: the name over a 182 x 5 bar, a dark tray with a one-pixel rim and the
			// colour (pink here) filling it, lighter on top and darker below.
			Draw.centered(g, Lang.t("hud.boss_bar"), sampleW / 2, 0, 0xFFFFFFFF, true);
			g.fill(0, 9, sampleW, 14, 0xFF1B1B1B);
			g.fill(1, 10, sampleW - 1, 13, 0xFF4A4A4A);
			int fill = (sampleW - 2) * 2 / 3;
			g.fill(1, 10, 1 + fill, 13, 0xFFEF4FB5);
			g.fill(1, 10, 1 + fill, 11, 0xFFF9A6DC);
			g.fill(1, 12, 1 + fill, 13, 0xFFB93388);
			return;
		}
		if (VanillaParts.TABLIST.equals(id)) {
			g.fill(0, 0, sampleW, sampleH, 0x80000000);
			Draw.centered(g, Lang.t("hud.tab_list"), sampleW / 2, 2, 0xFFFFFFFF, false);
			for (int i = 0; i < 3; i++) {
				int ry = 12 + i * 9;
				g.fill(2, ry, sampleW - 2, ry + 8, 0x33FFFFFF);
				g.text("Player" + (i + 1), 6, ry, 0xFFEAF2FA, false); // i18n-ignore
				g.fill(sampleW - 14, ry + 4, sampleW - 12, ry + 7, 0xFF55FF55);
				g.fill(sampleW - 11, ry + 3, sampleW - 9, ry + 7, 0xFF55FF55);
				g.fill(sampleW - 8, ry + 1, sampleW - 6, ry + 7, 0xFF55FF55);
			}
			return;
		}
		g.fill(0, 0, sampleW, 10, 0x66000000);
		g.fill(0, 10, sampleW, sampleH, 0x4D000000);
		Draw.centered(g, Lang.t("hud.scoreboard"), sampleW / 2, 1, 0xFFFFFFFF, false);
		String[] rows = {Lang.t("hud.kills"), Lang.t("hud.coins"), Lang.t("hud.team")};
		for (int i = 0; i < rows.length; i++) {
			int y = 11 + i * 9;
			g.text(rows[i], 2, y, 0xFFAAAAAA, false);
			String score = String.valueOf(12 - i * 4);
			g.text(score, sampleW - 2 - g.textWidth(score), y, 0xFFFF5555, false);
		}
	}
}
