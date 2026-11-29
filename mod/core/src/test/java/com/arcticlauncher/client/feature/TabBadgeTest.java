package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class TabBadgeTest {
	@Test
	void wholeTokenOnly() {
		assertTrue(TabBadge.containsToken("brksfrb2", "brksfrb2"));
		assertTrue(TabBadge.containsToken("[Owner] BrksFrb2 §7(AFK)", "brksfrb2"));
		assertTrue(TabBadge.containsToken("§c§lbrk§asfrb2§r", "brksfrb2"));
		assertFalse(TabBadge.containsToken("xbrksfrb2", "brksfrb2"));
		assertFalse(TabBadge.containsToken("brksfrb22", "brksfrb2"));
		assertFalse(TabBadge.containsToken("brksfrb2_", "brksfrb2"));
		assertFalse(TabBadge.containsToken("my_brksfrb2", "brksfrb2"));
		assertTrue(TabBadge.containsToken("Bob-brksfrb2", "brksfrb2"));
	}

	@Test
	void blankAndFillerSlotsNeverMatch() {
		for (String text : new String[] {"", " ", " 01", "!a", "§r 10ms", "§", "§a"}) {
			assertEquals(-1, TabBadge.firstToken(text, Arrays.asList("brksfrb2", "Steve")), text);
		}
	}

	@Test
	void picksTheMatchingCandidate() {
		assertEquals(1, TabBadge.firstToken("§8[§aVIP§8] §fSteve", Arrays.asList("brksfrb2", "Steve")));
	}

	@Test
	void validNames() {
		assertTrue(TabBadge.validName("brksfrb2"));
		assertTrue(TabBadge.validName("_a_"));
		assertFalse(TabBadge.validName("!a"));
		assertFalse(TabBadge.validName(" 01"));
		assertFalse(TabBadge.validName(""));
		assertFalse(TabBadge.validName("seventeen_chars_x"));
	}
}
