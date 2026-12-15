package com.arcticlauncher.client.ui;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.CrashRecovery;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import java.util.ArrayList;
import java.util.List;

/** Shown after a crash the game was kept open through (see {@link CrashRecovery}). */
public final class CrashPage extends Page {
	private static final int BUTTON_W = 200;
	private static final int BUTTON_H = 20;
	private static final int GAP = 4;
	private static final int LINE_H = 10;
	private static final int SECTION_GAP = 8;
	/** Lines the explanation and the error may take: the layout is fixed, so nothing moves once drawn. */
	private static final int EXPLAIN_LINES = 3;
	private static final int ERROR_LINES = 5;

	private final String summary;
	private final String report;
	private final CrashRecovery.Game game;

	public CrashPage(String summary, String report, CrashRecovery.Game game) {
		this.summary = summary;
		this.report = report;
		this.game = game;
	}

	private int textHeight() {
		return LINE_H * (2 + EXPLAIN_LINES + ERROR_LINES) + SECTION_GAP * 3;
	}

	private int top() {
		return Math.max(10, (height - textHeight() - SECTION_GAP - BUTTON_H * 2 - GAP) / 2);
	}

	@Override
	protected void build() {
		int left = width / 2 - BUTTON_W / 2;
		int y = top() + textHeight() + SECTION_GAP;
		add(new Button(Lang.t("common.crash_back_to_title"), () -> ArcticClient.platform().openPage(ArcticClient.titleMenu())).primary())
				.bounds(left, y, BUTTON_W, BUTTON_H);
		add(new Button(Lang.t("common.crash_quit"), game::quit)).bounds(left, y + BUTTON_H + GAP, BUTTON_W, BUTTON_H);
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		int maxWidth = Math.min(width - 40, 360);
		int y = top();
		Draw.centered(g, Lang.t("common.crash_title"), width / 2, y, s.text, true);
		y += LINE_H + SECTION_GAP;
		for (String line : wrap(g, Lang.t("common.crash_explanation"), maxWidth, EXPLAIN_LINES)) {
			Draw.centered(g, line, width / 2, y, s.muted, false);
			y += LINE_H;
		}
		y = top() + LINE_H * (1 + EXPLAIN_LINES) + SECTION_GAP * 2;
		for (String line : wrap(g, summary, maxWidth, ERROR_LINES)) {
			Draw.centered(g, line, width / 2, y, 0xFFFF8080, false);
			y += LINE_H;
		}
		if (report != null) {
			y = top() + LINE_H * (1 + EXPLAIN_LINES + ERROR_LINES) + SECTION_GAP * 3;
			Draw.centered(g, Draw.fit(g, Lang.t("common.crash_report_saved", report), width - 20), width / 2, y, s.muted, false);
		}
	}

	private static List<String> wrap(Gfx g, String text, int maxWidth, int maxLines) {
		List<String> out = new ArrayList<String>();
		for (String paragraph : text.split("\n")) {
			StringBuilder line = new StringBuilder();
			for (String word : paragraph.split(" ")) {
				if (line.length() > 0 && g.textWidth(line + " " + word) > maxWidth) {
					out.add(line.toString());
					line = new StringBuilder(word);
				} else {
					line.append(line.length() > 0 ? " " : "").append(word);
				}
			}
			out.add(Draw.fit(g, line.toString(), maxWidth));
		}
		return out.size() > maxLines ? out.subList(0, maxLines) : out;
	}

	@Override
	public boolean ownBackground() {
		return true;
	}

	@Override
	public boolean closeOnEscape() {
		return false;
	}
}
