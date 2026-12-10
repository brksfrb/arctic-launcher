package net.minecraft.fake;

/** Like 1.16+ StringDecomposer: static iterate methods taking a string and a sink; nothing else. */
public final class StringDecomposer {
	public interface Sink {
		boolean accept(int index, int codePoint);
	}

	public static final class Collect implements Sink {
		public final StringBuilder text = new StringBuilder();

		@Override
		public boolean accept(int index, int codePoint) {
			text.appendCodePoint(codePoint);
			return true;
		}
	}

	private StringDecomposer() {}

	public static boolean iterate(String text, Sink sink) {
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			int cp = c;
			if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
				cp = Character.toCodePoint(c, text.charAt(++i));
			}
			if (!sink.accept(i, cp)) {
				return false;
			}
		}
		return true;
	}

	/** Reads § codes (drops them here; the real one turns them into styles). */
	public static boolean iterateFormatted(String text, int skip, Sink sink) {
		StringBuilder plain = new StringBuilder();
		for (int i = skip; i < text.length(); i++) {
			if (text.charAt(i) == '§') {
				i++;
			} else {
				plain.append(text.charAt(i));
			}
		}
		return iterate(plain.toString(), sink);
	}

	public static String other(String text) {
		return text;
	}
}
