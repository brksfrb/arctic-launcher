package net.minecraft.fake;

/** Like the 1.13-1.15 font: draws §-coded strings, names the bidi classes. */
public class FlatFont {
	private static final String BIDI = "com/ibm/icu/text/ArabicShapingException";
	public String lastDrawn;

	public int drawShadow(String text, float x, float y, int color) {
		lastDrawn = text;
		return text.length();
	}

	public int width(String text) {
		return text.length();
	}

	public String bidi() {
		return BIDI;
	}
}
