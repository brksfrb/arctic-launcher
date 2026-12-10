package net.minecraft.fake;

/** Like ChatAllowedCharacters / SharedConstants: may this character be typed or pasted. */
public final class ChatChars {
	private ChatChars() {}

	public static boolean isAllowedChatCharacter(char c) {
		return c != '§' && c >= ' ' && c != 127;
	}

	public static boolean unrelated(char c) {
		return c != 'x';
	}
}
