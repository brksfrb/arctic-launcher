package net.minecraft.fake;

/** Two methods that look like "may this be typed". */
public final class ChatChars2 {
	private ChatChars2() {}

	public static boolean first(char c) {
		return c != '§' && c >= ' ' && c != 127;
	}

	public static boolean second(int c) {
		return c != '§' && c != 127;
	}
}
