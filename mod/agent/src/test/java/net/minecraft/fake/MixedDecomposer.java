package net.minecraft.fake;

/** Two sinks: three methods take SinkB, two take SinkA; one method names § without comparing it. */
public final class MixedDecomposer {
	public interface SinkA {
		boolean accept(String s);
	}

	public interface SinkB {
		boolean accept(String s);
	}

	private MixedDecomposer() {}

	/** Names the surrogate methods the transformer looks for. */
	public static int codePoint(char c) {
		return Character.isHighSurrogate(c) && Character.isLowSurrogate(c) ? Character.toCodePoint(c, c) : c;
	}

	public static boolean aPlain(String text, SinkA sink) {
		return sink.accept(text);
	}

	public static boolean aFormatted(String text, int skip, SinkA sink) {
		return text.charAt(0) == '§' ? sink.accept("code") : sink.accept(text);
	}

	public static boolean bPlain(String text, SinkB sink) {
		return sink.accept(text);
	}

	public static boolean bBackwards(String text, SinkB sink) {
		return sink.accept(text);
	}

	public static boolean bFormatted(String text, int skip, SinkB sink) {
		return text.charAt(0) == '§' ? sink.accept("code") : sink.accept(text);
	}

	/** Has 167 as a value, never compares it. */
	public static boolean bNumber(String text, SinkB sink) {
		return sink.accept(text + (char) 167);
	}
}
