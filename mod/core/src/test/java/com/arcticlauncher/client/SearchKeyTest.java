package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SearchKeyTest {
	@Test
	void defaultIsCtrlK() {
		assertEquals("ctrl+key.keyboard.k", SearchKey.DEFAULT);
		assertTrue(SearchKey.matches(SearchKey.DEFAULT, "key.keyboard.k", true, false, false));
		assertFalse(SearchKey.matches(SearchKey.DEFAULT, "key.keyboard.k", false, false, false));
		assertFalse(SearchKey.matches(SearchKey.DEFAULT, "key.keyboard.k", true, true, false));
	}

	@Test
	void serializesAndParses() {
		String combo = SearchKey.format(true, true, true, "key.keyboard.f2");
		assertEquals("ctrl+shift+alt+key.keyboard.f2", combo);
		SearchKey.Combo c = SearchKey.parse(combo);
		assertTrue(c.ctrl && c.shift && c.alt);
		assertEquals("key.keyboard.f2", c.key);
		assertEquals("key.keyboard.m", SearchKey.format(false, false, false, "key.keyboard.m"));
	}

	@Test
	void plainKeyAndModifiers() {
		assertTrue(SearchKey.matches("key.keyboard.m", "key.keyboard.m", false, false, false));
		assertFalse(SearchKey.matches("key.keyboard.m", "key.keyboard.m", true, false, false));
		assertTrue(SearchKey.matches("shift+alt+key.keyboard.s", "key.keyboard.s", false, true, true));
	}

	@Test
	void unusableFallsBackToDefault() {
		assertEquals(SearchKey.DEFAULT, SearchKey.normalize(null));
		assertEquals(SearchKey.DEFAULT, SearchKey.normalize("garbage"));
		assertEquals(SearchKey.DEFAULT, SearchKey.normalize("ctrl+key.keyboard.left.shift"));
		assertEquals(SearchKey.DEFAULT, SearchKey.normalize("key.keyboard.escape"));
		assertEquals(SearchKey.DEFAULT, SearchKey.normalize("ctrl+key.keyboard.v"));
		assertEquals("ctrl+key.keyboard.j", SearchKey.normalize("ctrl+key.keyboard.j"));
		assertTrue(SearchKey.isModifier("key.keyboard.right.control"));
		assertFalse(SearchKey.isModifier("key.keyboard.k"));
	}

	@Test
	void comboCannotTakeTextEditingKeys() {
		for (String k : new String[] {"left", "right", "up", "down", "delete", "home", "end", "f", "p", "backspace", "a", "c", "v", "x", "tab", "enter"}) {
			for (String mods : new String[] {"ctrl+", "shift+", "ctrl+shift+", "alt+"}) {
				assertFalse(SearchKey.allowed(mods + "key.keyboard." + k), mods + k);
			}
		}
		assertTrue(SearchKey.allowed("ctrl+key.keyboard.k"));
		assertTrue(SearchKey.allowed("ctrl+key.keyboard.j"));
	}

	@Test
	void sharesReservedListWithMenuKey() {
		for (String k : MenuKey.RESERVED) {
			if (!k.equals("k")) {
				assertFalse(SearchKey.allowed("ctrl+key.keyboard." + k), k);
			}
		}
	}
}
