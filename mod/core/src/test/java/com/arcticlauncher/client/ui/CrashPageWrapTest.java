package com.arcticlauncher.client.ui;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The crash page's text: every language fits its lines, and a huge error costs no more than a short one. */
class CrashPageWrapTest {
	private static final int WIDTH = 360;
	private static final String JAPANESE = "\u554f\u984c\u304c\u767a\u751f\u3057\u305f\u305f\u3081\u3001\u30b2\u30fc\u30e0\u3067\u306f\u306a\u304f\u30ef\u30fc\u30eb\u30c9\u3092\u9589\u3058\u307e\u3057\u305f\u3002"
			+ "\u3053\u306e\u307e\u307e\u30d7\u30ec\u30a4\u3092\u7d9a\u3051\u3089\u308c\u307e\u3059\u3002\u8868\u793a\u304c\u304a\u304b\u3057\u3044\u5834\u5408\u306f\u30b2\u30fc\u30e0\u3092\u518d\u8d77\u52d5\u3057\u3066\u304f\u3060\u3055\u3044\u3002";

	/** Like the game's font: 6 a Latin character, 9 a wide one. Counts how often it is asked. */
	private static final class Font implements CrashPage.Measure {
		int asked;

		@Override
		public int width(String text) {
			asked++;
			int width = 0;
			for (int i = 0; i < text.length(); i++) {
				width += text.charAt(i) < 0x2E80 ? 6 : 9;
			}
			return width;
		}
	}

	private static String joined(List<String> lines) {
		StringBuilder all = new StringBuilder();
		for (String line : lines) {
			all.append(line);
		}
		return all.toString();
	}

	@Test void japaneseWithoutSpacesWrapsInsteadOfBeingCutOff() {
		Font font = new Font();
		assertTrue(font.width(JAPANESE) > WIDTH, "needs more than one line");
		List<String> lines = CrashPage.wrap(font, JAPANESE, WIDTH, 3);
		assertEquals(JAPANESE, joined(lines), "nothing lost");
		assertTrue(lines.size() > 1 && lines.size() <= 3, lines.toString());
		for (String line : lines) {
			assertTrue(font.width(line) <= WIDTH, line);
			assertFalse(line.startsWith("\u3002") || line.startsWith("\u3001"), "no line starts with punctuation: " + line);
		}
	}

	@Test void wordsStayWholeWhereThereAreSpaces() {
		List<String> lines = CrashPage.wrap(new Font(), "Something went wrong, so the world was closed instead of the game. You can keep playing.", 180, 5);
		assertEquals(java.util.Arrays.asList("Something went wrong, so the", "world was closed instead of", "the game. You can keep", "playing."), lines);
	}

	@Test void mixedTextBreaksAtEitherKind() {
		List<String> lines = CrashPage.wrap(new Font(), "Minecraft \u304c\u30af\u30e9\u30c3\u30b7\u30e5\u3057\u307e\u3057\u305f again", 90, 5);
		assertEquals("Minecraft\u304c\u30af\u30e9\u30c3\u30b7\u30e5\u3057\u307e\u3057\u305fagain", joined(lines).replace(" ", ""));
		assertTrue(lines.size() >= 2, lines.toString());
		for (String line : lines) {
			assertTrue(new Font().width(line) <= 90, line);
		}
	}

	@Test void aWordWiderThanALineIsCutNotDrawnPastTheEdge() {
		Font font = new Font();
		List<String> lines = CrashPage.wrap(font, "net.minecraft.client.renderer.entity.SomeVeryLongRendererClassName.render", 120, 5);
		assertEquals("net.minecraft.client.renderer.entity.SomeVeryLongRendererClassName.render", joined(lines));
		for (String line : lines) {
			assertTrue(font.width(line) <= 120, line);
		}
	}

	@Test void textThatDoesNotFitEndsInDots() {
		Font font = new Font();
		List<String> lines = CrashPage.wrap(font, "one two three four five six seven eight nine ten", 60, 2);
		assertEquals(2, lines.size());
		assertTrue(lines.get(1).endsWith("..."), lines.toString());
		assertTrue(font.width(lines.get(1)) <= 60, lines.toString());
		// And nothing is added to text that fits.
		assertEquals(java.util.Arrays.asList("one two", "three"), CrashPage.wrap(font, "one two three", 60, 2));
	}

	@Test void paragraphsStartNewLines() {
		assertEquals(java.util.Arrays.asList("NullPointerException: x", "a.b.C.render"), CrashPage.wrap(new Font(), "NullPointerException: x\na.b.C.render", WIDTH, 5));
	}

	@Test void aHugeMessageIsMeasuredNoMoreThanAShortOne() {
		StringBuilder words = new StringBuilder();
		StringBuilder solid = new StringBuilder();
		for (int i = 0; i < 20_000; i++) {
			words.append("word ");
			solid.append("wxyz\u6f22");
		}
		for (String text : new String[] {words.toString(), solid.toString()}) {
			Font font = new Font();
			List<String> lines = CrashPage.wrap(font, text, WIDTH, 5);
			assertEquals(5, lines.size());
			assertTrue(lines.get(4).endsWith("..."));
			assertTrue(font.asked <= 100, "measured " + font.asked + " times");
		}
	}

	@Test void surrogatePairsAreNeverSplit() {
		StringBuilder emoji = new StringBuilder();
		for (int i = 0; i < 40; i++) {
			emoji.append("\uD83D\uDE00");
		}
		for (String line : CrashPage.wrap(new Font(), emoji.toString(), 50, 3)) {
			String body = line.endsWith("...") ? line.substring(0, line.length() - 3) : line;
			assertEquals(0, body.length() % 2, line);
			assertFalse(body.isEmpty() || Character.isLowSurrogate(body.charAt(0)), line);
		}
	}
}
