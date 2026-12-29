package com.arcticlauncher.client.style;

import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;

/** Chrome for a real Minecraft button. Input, focus and narration stay on the original widget. */
public final class NativeMenuButton {
	public static final Collection<String> LABELS = Collections.unmodifiableList(Arrays.asList(
			"menu.returnToGame", "menu.singleplayer", "menu.multiplayer", "menu.online", "menu.quit",
			"menu.options", "menu.disconnect", "menu.returnToMenu", "menu.shareToLan", "menu.feedback",
			"menu.sendFeedback", "menu.reportBugs", "menu.playerReporting", "gui.advancements", "gui.stats",
			"options.worldOptions.button", "menu.playdemo", "menu.resetdemo", "options.language", "options.accessibility"));

	private long lastFrame;
	private float hover;
	private String fitted;
	private String lastLabel;
	private int lastWidth;
	private boolean lastFancy;

	public void draw(Gfx g, int x, int y, int w, int h, String label, boolean primary, boolean active, boolean over) {
		long now = System.nanoTime();
		float dt = lastFrame == 0 ? 0 : Math.min(0.08f, (now - lastFrame) / 1e9f);
		lastFrame = now;
		hover += ((over ? 1f : 0f) - hover) * Math.min(1f, dt * 14f);
		Style s = com.arcticlauncher.client.ArcticClient.buttonStyle();
		boolean fancy = Draw.TEST_MENU_FANCY;
		boolean previousText = g.menuText(fancy);
		boolean previousEdges = Draw.fancy;
		Draw.fancy = com.arcticlauncher.client.ArcticClient.config().fancy || fancy;
		try {
			if (primary) Skin.primary(g, s, x, y, w, h, active, hover);
			else Skin.button(g, s, x, y, w, h, active, hover);
			if (!label.equals(lastLabel) || w != lastWidth || fancy != lastFancy) {
				fitted = Draw.fit(g, label, w - 6);
				lastLabel = label;
				lastWidth = w;
				lastFancy = fancy;
			}
			Draw.centered(g, fitted, x + w / 2, y + (h - 8) / 2, active ? (primary ? s.onAccent : s.text) : s.muted, false);
		} finally {
			g.menuText(previousText);
			Draw.fancy = previousEdges;
		}
	}

	/** The two corner icons of the title screen. */
	public enum Glyph { GLOBE, PERSON }

	/** A square hollow button with a light icon: the language and accessibility buttons. */
	public void drawIcon(Gfx g, int x, int y, int w, int h, Glyph glyph, boolean active, boolean over) {
		long now = System.nanoTime();
		float dt = lastFrame == 0 ? 0 : Math.min(0.08f, (now - lastFrame) / 1e9f);
		lastFrame = now;
		hover += ((over ? 1f : 0f) - hover) * Math.min(1f, dt * 14f);
		Style s = com.arcticlauncher.client.ArcticClient.buttonStyle();
		boolean previousEdges = Draw.fancy;
		Draw.fancy = com.arcticlauncher.client.ArcticClient.config().fancy || Draw.TEST_MENU_FANCY;
		try {
			Skin.button(g, s, x, y, w, h, active, hover);
			int color = active ? s.text : s.muted;
			int size = Math.max(8, Math.min(w, h) * 3 / 5);
			size -= size & 1;
			int left = x + (w - size) / 2, top = y + (h - size) / 2;
			if (glyph == Glyph.GLOBE) globe(g, left, top, size, color);
			else person(g, left, top, size, color);
		} finally {
			Draw.fancy = previousEdges;
		}
	}

	/** A hollow globe: circle, meridian ellipse, equator and two latitude lines, all 1px strokes. */
	private static void globe(Gfx g, int x, int y, int size, int color) {
		int cx = x + size / 2, cy = y + size / 2, r = size / 2;
		Draw.outline(g, x, y, x + size, y + size, r, color);
		Draw.outline(g, cx - size / 4, y, cx + size / 4, y + size, size / 4, color);
		g.fill(x + 1, cy, x + size - 1, cy + 1, color);
		int dy = size / 4;
		int half = (int) Math.round(Math.sqrt((double) r * r - (double) dy * dy));
		g.fill(cx - half, cy - dy, cx + half, cy - dy + 1, color);
		g.fill(cx - half, cy + dy, cx + half, cy + dy + 1, color);
	}

	/** A hollow accessibility figure: circle outline, head dot, arms and legs, all thin strokes. */
	private static void person(Gfx g, int x, int y, int size, int color) {
		int cx = x + size / 2, cy = y + size / 2, r = size / 2;
		Draw.outline(g, x, y, x + size, y + size, r, color);
		int u = Math.max(1, size / 8);
		g.fill(cx, y + u * 2 - 1, cx + 1, y + u * 2, color);
		g.fill(cx - 1, y + u * 2 - 1, cx + 2, y + u * 2 + 2, color);
		g.fill(x + u * 2, cy - u, x + size - u * 2, cy - u + 1, color);
		g.fill(cx, cy - u, cx + 1, cy + u, color);
		g.fill(cx - u, cy + u, cx - u + 1, y + size - u * 2 + 1, color);
		g.fill(cx + u, cy + u, cx + u + 1, y + size - u * 2 + 1, color);
	}
}
