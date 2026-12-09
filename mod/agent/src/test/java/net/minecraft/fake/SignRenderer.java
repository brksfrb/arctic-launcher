package net.minecraft.fake;

/** Like the 1.8.9-1.12.2 sign renderer: the line being edited is drawn as "> line <". */
public class SignRenderer {
	private final FontRenderer font;

	public SignRenderer(FontRenderer font) {
		this.font = font;
	}

	public void render(String[] lines, int editing) {
		for (int i = 0; i < lines.length; i++) {
			String s = i == editing ? "> " + lines[i] + " <" : lines[i];
			font.drawString(s, -font.getStringWidth(s) / 2, i * 10, 0, false);
		}
	}
}
