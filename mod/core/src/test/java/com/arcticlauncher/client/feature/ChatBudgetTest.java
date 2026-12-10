package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatBudgetTest {
	@Test void searchEvictsOldLinesBySizeAndBoundsIndividualLines() {
		char[] chars = new char[ChatLog.MAX_LINE + 1];
		Arrays.fill(chars, 'A');
		chars[ChatLog.MAX_LINE - 1] = '\uD83C';
		chars[ChatLog.MAX_LINE] = '\uDF28';
		String text = new String(chars);
		ChatLog log = new ChatLog();
		log.add("old", "example");
		for (int i = 0; i < 600; i++) log.add(text, "example");
		List<ChatLog.Line> lines = log.search("", 600);
		assertTrue(lines.size() < 600);
		assertEquals(ChatLog.MAX_LINE - 1, lines.get(0).text.length());
		assertTrue(log.search("old", 1).isEmpty());

		log.clear();
		log.add("new", "example");
		assertEquals("new", log.search("", 1).get(0).text);
	}

	@Test void hudBudgetBoundsBothListsAndRetainsNewestEntries() {
		ChatHudBudget budget = new ChatHudBudget();
		int shortLimit = budget.limit();
		String longLine = String.join("", Collections.nCopies(ChatLog.MAX_LINE, "x"));
		assertFalse(budget.record(longLine, () -> longLine));
		assertTrue(budget.record(longLine, () -> longLine + "metadata"));
		int limit = budget.limit();
		assertTrue(limit < shortLimit);
		List<String> messages = new ArrayList<String>(Collections.nCopies(limit + 1, longLine));
		List<String> wrapped = new ArrayList<String>(messages);
		messages.set(0, "newest");
		budget.trim(messages, wrapped);
		assertEquals(limit, messages.size());
		assertEquals(limit, wrapped.size());
		assertEquals("newest", messages.get(0));
		budget.clear();
		assertEquals(shortLimit, budget.limit());
	}
}
