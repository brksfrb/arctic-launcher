package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** The name a skin must be given: the launcher's and the server's rule (their tests' names). */
class SkinNamesTest {
	@Test
	void skinNamesMustBeRealNames() {
		for (String good : new String[] {"Ice Knight", "Kedi", "Zombie 2", "ab1", "Şövalye", "Rhythm", "Neo", "  Fox  ", "Ниндзя", "Crystal Wolf 3"}) {
			assertNull(SkinNames.problem(good), good);
		}
		for (String bad : new String[] {"", " ", "ab", " a ", "123", "1234567890", "a3f9c2e81b", "deadbeef", "qwrtpsdfg", "xkcdbrfg", null}) {
			assertNotNull(SkinNames.problem(bad), String.valueOf(bad));
		}
	}

	@Test
	void eachProblemHasItsOwnWords() {
		assertEquals("looks.name_at_least_3_letters", SkinNames.problem("ab"));
		assertEquals("looks.name_needs_letters", SkinNames.problem("12345"));
		assertEquals("looks.name_is_a_file_code", SkinNames.problem("a3f9c2e81b"));
		assertEquals("looks.name_is_not_a_name", SkinNames.problem("qwrtpsdfg"));
		// Two words, or a short one, are not a smash or a code.
		assertNull(SkinNames.problem("bcd fgh"));
		assertNull(SkinNames.problem("brrr"));
		assertNull(SkinNames.problem("cafe"));
	}
}
