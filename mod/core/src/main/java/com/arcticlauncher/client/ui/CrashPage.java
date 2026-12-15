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

	private final String report;
	private final CrashRecovery.Game game;
	// Wrapped once, not every frame.
	private final Wrapped explanation = new Wrapped(Lang.t("common.crash_explanation"), EXPLAIN_LINES);
	private final Wrapped error;

	public CrashPage(String summary, String report, CrashRecovery.Game game) {
		this.error = new Wrapped(summary, ERROR_LINES);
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
		for (String line : explanation.lines(g, maxWidth)) {
			Draw.centered(g, line, width / 2, y, s.muted, false);
			y += LINE_H;
		}
		y = top() + LINE_H * (1 + EXPLAIN_LINES) + SECTION_GAP * 2;
		for (String line : error.lines(g, maxWidth)) {
			Draw.centered(g, line, width / 2, y, 0xFFFF8080, false);
			y += LINE_H;
		}
		if (report != null) {
			y = top() + LINE_H * (1 + EXPLAIN_LINES + ERROR_LINES) + SECTION_GAP * 3;
			Draw.centered(g, Draw.fit(g, Lang.t("common.crash_report_saved", report), width - 20), width / 2, y, s.muted, false);
		}
	}

	/** The wrapped lines of one text, kept while the width they were wrapped to stays. */
	private static final class Wrapped {
		private final String text;
		private final int maxLines;
		private int width = -1;
		private List<String> lines;

		Wrapped(String text, int maxLines) {
			this.text = text;
			this.maxLines = maxLines;
		}

		List<String> lines(final Gfx g, int maxWidth) {
			if (lines == null || width != maxWidth) {
				lines = wrap(new Measure() {
					@Override
					public int width(String line) {
						return g.textWidth(line);
					}
				}, text, maxWidth, maxLines);
				width = maxWidth;
			}
			return lines;
		}
	}

	/** How wide a line of text draws. */
	interface Measure {
		int width(String text);
	}

	/** No more of a paragraph than this is looked at for one line (far more than fits on any screen). */
	private static final int LINE_SCAN = 512;
	private static final String DOTS = "...";

	/**
	 * {@code text} as at most {@code maxLines} lines no wider than {@code maxWidth}. Lines break at
	 * spaces, between the characters of Chinese and Japanese text (which has no spaces), and inside
	 * a word that is wider than a line by itself. Text that doesn't fit ends in "...". The text is
	 * measured a few times per line, however long it is.
	 */
	static List<String> wrap(Measure measure, String text, int maxWidth, int maxLines) {
		List<String> out = new ArrayList<String>();
		boolean more = false;
		String[] paragraphs = text.split("\n");
		for (int p = 0; p < paragraphs.length && !more; p++) {
			String paragraph = paragraphs[p];
			int start = 0;
			do {
				while (start < paragraph.length() && paragraph.charAt(start) == ' ') {
					start++;
				}
				if (out.size() == maxLines) {
					more = start < paragraph.length() || p + 1 < paragraphs.length;
					break;
				}
				int end = lineEnd(measure, paragraph, start, maxWidth);
				int stop = end;
				while (stop > start && paragraph.charAt(stop - 1) == ' ') {
					stop--;
				}
				out.add(paragraph.substring(start, stop));
				start = end;
			} while (start < paragraph.length());
		}
		if (more && !out.isEmpty()) {
			String last = out.get(out.size() - 1);
			int end = last.length();
			while (end > 0 && measure.width(last.substring(0, end) + DOTS) > maxWidth) {
				end = last.offsetByCodePoints(end, -1);
			}
			out.set(out.size() - 1, last.substring(0, end) + DOTS);
		}
		return out;
	}

	/** Where the line that starts at {@code start} ends: the last place to break it that still fits. */
	private static int lineEnd(Measure measure, String text, int start, int maxWidth) {
		int limit = Math.min(text.length(), start + LINE_SCAN);
		if (limit < text.length() && Character.isLowSurrogate(text.charAt(limit))) {
			limit--;
		}
		if (limit == text.length() && measure.width(text.substring(start)) <= maxWidth) {
			return limit;
		}
		// The most characters that fit (widths only grow with length, so halving finds it).
		int fits = start;
		int low = start + 1;
		int high = limit;
		while (low <= high) {
			int mid = (low + high) >>> 1;
			if (measure.width(text.substring(start, mid)) <= maxWidth) {
				fits = mid;
				low = mid + 1;
			} else {
				high = mid - 1;
			}
		}
		if (fits < text.length() && Character.isLowSurrogate(text.charAt(fits)) && fits > start) {
			fits--;
		}
		if (fits == text.length()) {
			return fits;
		}
		for (int at = fits; at > start; at--) {
			if (breakable(text, at)) {
				return at;
			}
		}
		// One word wider than the line: cut it (at least one character, or this never ends).
		return fits > start ? fits : text.offsetByCodePoints(start, 1);
	}

	/** Whether a line may end before the character at {@code at}. */
	private static boolean breakable(String text, int at) {
		if (text.charAt(at) == ' ') {
			return true;
		}
		if (Character.isLowSurrogate(text.charAt(at)) && Character.isHighSurrogate(text.charAt(at - 1))) {
			return false;
		}
		int before = text.codePointBefore(at);
		int after = text.codePointAt(at);
		// Not before closing punctuation, nor after opening (a line doesn't start with "。").
		if (NO_LINE_START.indexOf(after) >= 0 || NO_LINE_END.indexOf(before) >= 0) {
			return false;
		}
		return spaceless(before) || spaceless(after);
	}

	private static final String NO_LINE_START = "\u3001\u3002\uFF0C\uFF0E\uFF01\uFF1F\uFF1A\uFF1B\uFF09\u300D\u300F\u3011\u3009\u300B\u30FC\u30FB";
	private static final String NO_LINE_END = "\uFF08\u300C\u300E\u3010\u3008\u300A";

	/** Chinese and Japanese writing: no spaces between words, a line may break after any character. */
	private static boolean spaceless(int codePoint) {
		Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
		if (script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA) {
			return true;
		}
		Character.UnicodeBlock block = Character.UnicodeBlock.of(codePoint);
		return block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS;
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
