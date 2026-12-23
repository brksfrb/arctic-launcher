package com.arcticlauncher.client.nbt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class NbtTabCompletionTest {
	private static final NbtTabCompletion.Source LEGACY = new NbtTabCompletion.Source() {
		@Override
		public List<NbtAutocomplete.Suggestion> suggest(String text, int cursor) {
			return NbtAutocomplete.suggest(text, cursor, false, "1.8.9", true, NbtSchema.get());
		}
	};

	@Test
	void tabCyclesThroughMatchingTagsAndWraps() {
		NbtTabCompletion tab = new NbtTabCompletion();
		String line = "/summon Zombie ~ ~ ~ {No";
		NbtTabCompletion.Result first = tab.tab(line, line.length(), LEGACY);
		assertEquals("/summon Zombie ~ ~ ~ {NoAI:", first.text);
		assertEquals(first.text.length(), first.cursor);
		assertEquals("[boolean]", tab.current().label);
		NbtTabCompletion.Result second = tab.tab(first.text, first.cursor, LEGACY);
		assertEquals("/summon Zombie ~ ~ ~ {NoGravity:", second.text);
		NbtTabCompletion.Result third = tab.tab(second.text, second.cursor, LEGACY);
		assertEquals(first.text, third.text, "wraps around");
		assertEquals(2, tab.size());
	}

	@Test
	void anEditStartsANewCycleWithValues() {
		NbtTabCompletion tab = new NbtTabCompletion();
		String line = "/summon Zombie ~ ~ ~ {NoA";
		NbtTabCompletion.Result r = tab.tab(line, line.length(), LEGACY);
		assertEquals("/summon Zombie ~ ~ ~ {NoAI:", r.text);
		// Tab again on the completed key: the cycle has one entry and stays.
		assertEquals(r.text, tab.tab(r.text, r.cursor, LEGACY).text);
		// Typing something else: values for NoAI.
		String typed = r.text + "1";
		NbtTabCompletion.Result value = tab.tab(typed, typed.length(), LEGACY);
		assertEquals("/summon Zombie ~ ~ ~ {NoAI:1b", value.text);
	}

	@Test
	void cursorInTheMiddleKeepsTheRest() {
		NbtTabCompletion tab = new NbtTabCompletion();
		String line = "/summon Zombie ~ ~ ~ {Cus,Silent:1b}";
		NbtTabCompletion.Result r = tab.tab(line, line.indexOf(','), LEGACY);
		assertTrue(r.text.startsWith("/summon Zombie ~ ~ ~ {CustomName:"), r.text);
		assertTrue(r.text.endsWith(",Silent:1b}"), r.text);
		assertEquals(r.text.indexOf(','), r.cursor);
	}

	@Test
	void outsideNbtTheGameKeepsTab() {
		NbtTabCompletion tab = new NbtTabCompletion();
		assertNull(tab.tab("/tp Ste", 7, LEGACY));
		assertNull(tab.tab("hello {No", 9, LEGACY));
		assertNull(tab.tab("/summon Zombie ~ ~ ~ {NoAI:1b} ", 31, LEGACY));
		assertEquals(0, tab.size());
	}
}
