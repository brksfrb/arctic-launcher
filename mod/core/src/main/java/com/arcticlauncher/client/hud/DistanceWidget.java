package com.arcticlauncher.client.hud;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DistanceCounter;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * Distance Counter's readout: how many blocks away the point is ("Distance: 12"), across the ground ("XZ: 9") and per
 * axis ("X: +8  Y: 0  Z: -4"). Hidden in the game while no point is set (unless the player wants it kept); the editor
 * shows a sample.
 */
final class DistanceWidget extends HudWidget {
	static final String ID = "distance";
	private static final int PAD = 5;
	private static final int LINE = 10;
	/** At least as wide as the text boxes, so it lines up with them in a column. */
	private static final int MIN_WIDTH = 58;
	private static final String[] NONE = new String[0];

	/** The lines this draw shows (empty: nothing), worked out in {@link #content}. */
	private String[] lines = NONE;
	private String joined = "";
	/** The lines last measured, and their widths. */
	private String measuredFor;
	private boolean measuredFancy;
	private float measuredScale;
	private int widest;

	DistanceWidget() {
		super(ID, Lang.t("hud.distance_counter"), Lang.t("hud.distance_counter_help"), false, Column.LEFT);
	}

	/** What to show now: the sample in the editor, the live readout, "Distance: --" when kept without a point, or nothing. */
	static String[] linesFor(boolean preview, String[] live, ClientConfig c) {
		if (live != null) {
			return live;
		}
		if (c == null) {
			return NONE;
		}
		if (preview) {
			return DistanceCounter.sample(c);
		}
		return c.distanceCounter && c.distanceShowIdle ? new String[] {Lang.t("hud.distance_total") + "--"} : NONE;
	}

	@Override
	public boolean needsGame() {
		return true;
	}

	@Override
	public Object content(boolean preview) {
		ClientConfig c = ArcticClient.config();
		String[] now = linesFor(preview, ArcticClient.distanceCounter().readout(ArcticClient.platform(), c), c);
		if (now != lines) {
			String j = String.join("\n", now);
			lines = now;
			joined = j;
		}
		return joined;
	}

	private void measure(Gfx g) {
		boolean fancy = com.arcticlauncher.client.gfx.Draw.fancy;
		if (joined.equals(measuredFor) && measuredFancy == fancy && measuredScale == g.pixelScale()) {
			return;
		}
		int w = 0;
		for (String line : lines) {
			w = Math.max(w, g.textWidth(line));
		}
		widest = w;
		measuredFor = joined;
		measuredFancy = fancy;
		measuredScale = g.pixelScale();
	}

	@Override
	public int width(Gfx g) {
		if (lines.length == 0) {
			return 0;
		}
		measure(g);
		return background() ? Math.max(MIN_WIDTH, widest + PAD * 2) : widest;
	}

	@Override
	public int height() {
		return lines.length == 0 ? 0 : lines.length * LINE + (background() ? 6 : 0);
	}

	@Override
	public void render(Gfx g, Style s, boolean preview) {
		if (lines.length == 0) {
			return;
		}
		int w = width(g);
		int h = height();
		panel(g, s, 0, 0, w, h);
		int x = background() ? PAD : 0;
		int y = background() ? 4 : 1;
		for (String line : lines) {
			drawLabelled(g, line, x, y);
			y += LINE;
		}
	}

	/**
	 * A line with its own labels: each word ending in a colon is a label, in the accent color (a word followed by a
	 * lone colon too, as in French "Distance : 12").
	 */
	private void drawLabelled(Gfx g, String text, int x, int y) {
		java.util.List<String> tokens = new java.util.ArrayList<String>();
		java.util.List<String> words = new java.util.ArrayList<String>();
		int i = 0;
		while (i < text.length()) {
			int word = i;
			while (word < text.length() && text.charAt(word) != ' ') word++;
			int end = word;
			while (end < text.length() && text.charAt(end) == ' ') end++;
			tokens.add(text.substring(i, end));
			words.add(text.substring(i, word));
			i = end;
		}
		int at = x;
		for (int t = 0; t < tokens.size(); t++) {
			String word = words.get(t);
			boolean label = word.endsWith(":") || t + 1 < words.size() && ":".equals(words.get(t + 1));
			g.text(tokens.get(t), at, y, label ? accent() : text(), shadow());
			at += g.textWidth(tokens.get(t));
		}
	}
}
