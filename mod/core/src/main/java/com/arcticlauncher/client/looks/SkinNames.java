package com.arcticlauncher.client.looks;

/**
 * The name a skin added in the game must have: the launcher's rule for a named skin
 * ({@code arctic_core::skins::name_problem}, which the server checks too). At least 3 characters
 * with a letter in them, and not a hash or a keyboard smash ("a3f9c2e81b", "qwrtpsdfg").
 */
public final class SkinNames {
	public static final int MAX = 32;
	private static final String VOWELS = "aeiouyAEIOUYàáâäèéêíîòóôöùúüıİ";

	private SkinNames() {}

	/** Why {@code name} isn't accepted (a text key), or null when it is. */
	public static String problem(String name) {
		String trimmed = name == null ? "" : name.trim();
		int chars = trimmed.codePointCount(0, trimmed.length());
		if (chars < 3) {
			return "looks.name_at_least_3_letters";
		}
		boolean letters = false;
		boolean oneWord = true;
		boolean hex = true;
		boolean asciiLetters = true;
		boolean vowels = false;
		for (int i = 0; i < trimmed.length(); ) {
			int c = trimmed.codePointAt(i);
			i += Character.charCount(c);
			letters |= Character.isLetter(c);
			oneWord &= !Character.isWhitespace(c);
			hex &= c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
			asciiLetters &= c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
			vowels |= VOWELS.indexOf(c) >= 0;
		}
		if (!letters) {
			return "looks.name_needs_letters";
		}
		if (oneWord && chars >= 8 && hex) {
			return "looks.name_is_a_file_code";
		}
		if (oneWord && chars >= 6 && asciiLetters && !vowels) {
			return "looks.name_is_not_a_name";
		}
		return null;
	}
}
