package net.minecraft.fake;

/** Like the 1.8.9-1.12.2 font renderer: draws and measures what it is given. */
public class FontRenderer {
	private static final String UNICODE_PAGE = "textures/font/unicode_page_%02x.png";
	public String lastDrawn;
	public float lastX;

	public int drawString(String text, float x, float y, int color, boolean shadow) {
		lastDrawn = text;
		lastX = x;
		return text.length();
	}

	public int getStringWidth(String text) {
		if (text == null) {
			return 0;
		}
		return text.length();
	}

	public String page(int page) {
		return String.format(UNICODE_PAGE, page);
	}
}
