package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LangDetectTest {
	private static void is(String lang, String text) {
		LangDetect.Result r = LangDetect.detect(text);
		assertEquals(lang, r.code, text);
		assertTrue(r.confident(), text + " -> " + r.confidence);
	}

	@Test
	void scriptsAreRecognised() {
		is("ko", "안녕하세요 여러분");
		is("ja", "こんにちは、元気ですか");
		is("zh", "大家好，有人想一起玩吗");
		is("ar", "مرحبا بكم في الخادم");
		is("hi", "आप कैसे हैं");
	}

	@Test
	void wordsDecideTheLatinAndCyrillicLanguages() {
		is("en", "hey does anyone want to play with me and my friends");
		is("de", "ich habe keine Ahnung, was das soll");
		is("fr", "je ne sais pas ce que tu veux dire");
		is("es", "no sé qué quieres hacer ahora, pero está bien");
		is("pt", "não sei o que você quer fazer agora");
		is("tr", "bu çok güzel bir sunucu ama ben gelemem");
		is("pl", "cześć, nie mam pojęcia co to jest");
		is("ru", "привет, как дела? я не знаю что это");
		is("uk", "привіт, я не знаю що це і як це робити");
	}

	@Test
	void shortOrMixedTextIsNotTrusted() {
		for (String t : new String[] {"gg", "lol", "ez", "ok thanks", "xD", "123 456", "", "Steve", "https://example.com/de/die/der", "mvp++ noob"}) {
			assertFalse(LangDetect.detect(t).confident(), t);
		}
	}

	@Test
	void sameLanguageMatchesTheBaseCode() {
		assertTrue(LangDetect.isLanguage("大家好，有人想一起玩吗", "zh-CN"));
		assertTrue(LangDetect.isLanguage("大家好，有人想一起玩吗", "zh-TW"));
		assertTrue(LangDetect.isLanguage("hey does anyone want to play with me", "en"));
		assertFalse(LangDetect.isLanguage("hey does anyone want to play with me", "de"));
		assertFalse(LangDetect.isLanguage("ich habe keine Ahnung, was das soll", "en"));
	}
}
