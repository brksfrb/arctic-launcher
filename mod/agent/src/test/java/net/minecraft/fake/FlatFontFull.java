package net.minecraft.fake;

import java.util.Collections;
import java.util.List;

/** The string entry points of the 1.15.2 FontRenderer (public and private), each noting the text it got. */
public class FlatFontFull {
	private static final String BIDI = "com/ibm/icu/text/ArabicShapingException";
	public String seen;

	public int drawShadow(String text, float x, float y, int color) {
		seen = text;
		return 0;
	}

	public int draw(String text, float x, float y, int color) {
		seen = text;
		return render(text, x, y, color);
	}

	public String bidiReorder(String text) {
		seen = text;
		return text;
	}

	public int renderString(String text, float x, float y, int color, boolean shadow, Object matrix, Object buffer, boolean seeThrough, int a, int b) {
		seen = text;
		return 0;
	}

	public int width(String text) {
		seen = text;
		return 0;
	}

	public float charWidth(char c) {
		return 0;
	}

	public String trim(String text, int width) {
		seen = text;
		return text;
	}

	public String trim(String text, int width, boolean reverse) {
		seen = text;
		return text;
	}

	public void drawSplit(String text, int x, int y, int width, int color) {
		seen = text;
	}

	public int wordHeight(String text, int width) {
		seen = text;
		return 0;
	}

	public List<String> list(String text, int width) {
		seen = text;
		return Collections.singletonList(text);
	}

	public String wrap(String text, int width) {
		seen = text;
		return text;
	}

	public int size(String text, int width) {
		seen = text;
		return 0;
	}

	public int wrapPos(String text, int width, int from, boolean flag) {
		seen = text;
		return 0;
	}

	private int render(String text, float x, float y, int color) {
		return text.length();
	}

	public String bidi() {
		return BIDI;
	}
}
