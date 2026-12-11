package net.minecraft.fake;

/** Like the 1.8.9-1.12.2 text field: draws what is typed, measures it for the cursor, draws "_". */
public class TextField {
	private final FontRenderer font;
	public String text = "";
	public int cursorX;

	public TextField(FontRenderer font) {
		this.font = font;
	}

	public void drawTextBox() {
		font.drawString(text, 0, 0, -1, true);
		cursorX = font.getStringWidth(text);
		if (cursorX >= 0) {
			font.drawString("_", cursorX, 0, -1, true);
			return;
		}
		cursorX = -1;
	}
}
