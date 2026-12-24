package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatHeadMatcherTest {
	private static final List<String> ONLINE = Arrays.asList("brksfrb2", "ZETA_Follen", "Steve");

	@Test
	void matchesVanillaAndRankedChatFormats() {
		assertEquals("brksfrb2", ChatHeadMatcher.findSender("<brksfrb2> hello", ONLINE));
		assertEquals("ZETA_Follen", ChatHeadMatcher.findSender("§b[Mod] §fZETA_Follen: ye", ONLINE));
		assertEquals("brksfrb2", ChatHeadMatcher.findSender("[Owner] brksfrb2 » hi there", ONLINE));
		assertEquals("Steve", ChatHeadMatcher.findSender("[18:05:13] [VIP] Steve: gg", ONLINE));
	}

	@Test
	void ignoresSystemLinesWithoutOnlineSender() {
		assertNull(ChatHeadMatcher.findSender("Saved screenshot as 2026-12-24.png", ONLINE));
		assertNull(ChatHeadMatcher.findSender("[Server: Gave 1 [Arctic Guide] to brksfrb2]", ONLINE));
		assertNull(ChatHeadMatcher.findSender("Welcome to Creative!", ONLINE));
	}
}
