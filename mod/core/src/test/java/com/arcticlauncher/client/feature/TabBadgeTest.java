package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.UUID;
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

	private static final UUID A = new UUID(0, 1);
	private static final UUID B = new UUID(0, 2);

	private static void known() {
		TabBadge.setKnown(Arrays.asList(A, B), Arrays.asList("Alice", "Bob_2"));
	}

	@Test
	void ownNameRowIsSkipped() {
		known();
		// A real row showing its own name settles it, even beside an Arctic name.
		assertNull(TabBadge.byText("Steve", "[VIP] Steve Alice", id -> true));
		assertEquals(A, TabBadge.byText("Steve", "[VIP] Alice", id -> true));
	}

	@Test
	void twoDistinctNamesGiveNull() {
		known();
		assertNull(TabBadge.byText("Slot_1", "Alice vs Bob_2", id -> true));
		assertNull(TabBadge.byText("Slot_1", "bob_2 / ALICE", id -> true));
	}

	@Test
	void sameNameTwiceStillMatches() {
		known();
		assertEquals(A, TabBadge.byText("Slot_1", "Alice (aka alice)", id -> true));
	}

	@Test
	void settingsGateDecides() {
		known();
		assertNull(TabBadge.byText("Slot_1", "Alice", id -> false));
		assertEquals(B, TabBadge.byText("Slot_1", "Bob_2", id -> id.equals(B)));
		assertNull(TabBadge.byText("Slot_1", "Alice", id -> id.equals(B)));
	}

	@Test
	void blankSlotAndNothingKnown() {
		known();
		for (String text : new String[] {"", " ", " 01", "§r 10ms"}) {
			assertNull(TabBadge.byText("Slot_1", text, id -> true), text);
		}
		assertNull(TabBadge.byText("Slot_1", null, id -> true));
		TabBadge.setKnown(Arrays.<UUID>asList(), Arrays.<String>asList());
		assertNull(TabBadge.byText("Slot_1", "Alice", id -> true));
	}

	@Test
	void rowAnswerIsKeptForTheWindowThenResetClearsIt() {
		known();
		UUID row = new UUID(1, 1);
		assertSame(TabBadge.UNKNOWN, TabBadge.cachedByText(row));
		// Gate goes through the real settings (no client here): nobody is badged, and that answer is cached.
		assertNull(TabBadge.byText(row, "Slot_1", "Alice"));
		assertNull(TabBadge.cachedByText(row));
		TabBadge.reset();
		assertSame(TabBadge.UNKNOWN, TabBadge.cachedByText(row));
	}

	private static final UUID J = new UUID(0, 3);

	private static void java() {
		TabBadge.setKnown(Arrays.asList(J, B), Arrays.asList("Akivxy", "brksfrb2"));
	}

	@Test
	void dotBeforeNameIsNotABoundary() {
		assertFalse(TabBadge.containsToken(".Akivxy", "Akivxy"));
		assertFalse(TabBadge.containsToken("[VIP] .Akivxy", "Akivxy"));
		assertFalse(TabBadge.containsToken("..Akivxy", "Akivxy"));
		assertFalse(TabBadge.containsToken("§7.§cAkivxy", "Akivxy"));
		assertFalse(TabBadge.containsToken("§c.Akivxy", "Akivxy"));
		assertFalse(TabBadge.containsToken(".§cAkivxy", "Akivxy"));
		assertTrue(TabBadge.containsToken(".Akivxy", ".Akivxy"));
	}

	@Test
	void javaFormattingStillMatches() {
		for (String t : new String[] {"Akivxy", "[VIP] Akivxy", "Akivxy.", "Akivxy [AFK]", "Akivxy:", "[V.I.P] Akivxy",
				"[VIP.] Akivxy", "§c[VIP] §fAkivxy", "Akivxy...", "Akivxy.Akivxy_x"}) {
			assertTrue(TabBadge.containsToken(t, "Akivxy"), t);
		}
		assertFalse(TabBadge.containsToken("Akivxy_x", "Akivxy"));
	}

	@Test
	void bedrockRowIsNotTheJavaPlayer() {
		java();
		for (String t : new String[] {".Akivxy", "[VIP] .Akivxy", "..Akivxy", "§a.Akivxy §7(AFK)"}) {
			assertNull(TabBadge.byText(".Akivxy", t, id -> true), "guard " + t);
			// Even a fake-profile row (plugin tab list) showing the dotted text is not the Java player.
			assertNull(TabBadge.byText("Slot_1", t, id -> true), "text " + t);
		}
	}

	@Test
	void javaRowsStillBadged() {
		java();
		for (String t : new String[] {"Akivxy", "[VIP] Akivxy", "Akivxy.", "Akivxy [AFK]", "Akivxy:"}) {
			assertEquals(J, TabBadge.byText("Slot_1", t, id -> true), t);
		}
	}

	@Test
	void bedrockAndJavaSideBySide() {
		java();
		// Both on the list: the dotted row is Bedrock, the plain one is Java.
		assertNull(TabBadge.byText(".Akivxy", ".Akivxy", id -> true));
		assertNull(TabBadge.byText("Akivxy", "[VIP] Akivxy", id -> true)); // real Java row: the profile settles it
		assertNull(TabBadge.byText("Akivxy", "Akivxy", id -> true));
	}

	@Test
	void bedrockRowWithPrefixStrippedDisplay() {
		java();
		// A plugin that hides the prefix still shows a Bedrock row, which the profile name settles.
		assertNull(TabBadge.byText(".Akivxy", "[VIP] Akivxy", id -> true));
		// Custom Floodgate prefix.
		assertNull(TabBadge.byText("*Akivxy", "*Akivxy", id -> true));
		assertNull(TabBadge.byText("*Akivxy", "Akivxy", id -> true));
	}

	@Test
	void bedrockPrefixes() {
		assertEquals(1, TabBadge.bedrockPrefix(".Akivxy"));
		assertEquals(1, TabBadge.bedrockPrefix("*Akivxy"));
		assertEquals(2, TabBadge.bedrockPrefix("..Akivxy"));
		assertEquals(1, TabBadge.bedrockPrefix(".Akivxy_12345678"));
		assertEquals(0, TabBadge.bedrockPrefix(".Akivxy_123456789")); // over 16
		assertEquals(0, TabBadge.bedrockPrefix("."));
		assertEquals(0, TabBadge.bedrockPrefix(".a"));
		assertEquals(0, TabBadge.bedrockPrefix("!a"));
		assertEquals(0, TabBadge.bedrockPrefix("Akivxy"));
		assertEquals(0, TabBadge.bedrockPrefix("Akivxy."));
		assertEquals(0, TabBadge.bedrockPrefix("...Akivxy"));
		assertEquals(0, TabBadge.bedrockPrefix(". Akivxy"));
		assertEquals(0, TabBadge.bedrockPrefix(".Aki.vxy"));
		assertEquals(0, TabBadge.bedrockPrefix(""));
		assertFalse(TabBadge.validName(".Akivxy"));
	}

	@Test
	void dotEdgeCases() {
		java();
		assertNull(TabBadge.byText("Slot_1", ".", id -> true));
		assertNull(TabBadge.byText("Slot_1", ". .", id -> true));
		assertNull(TabBadge.byText("Slot_1", "Name. ...", id -> true));
		// Java name shown twice, once dotted: still the Java player through the plain mention.
		assertEquals(J, TabBadge.byText("Slot_1", "Akivxy (.Akivxy)", id -> true));
		// Two Arctic names, one dotted: only the plain one counts.
		assertEquals(J, TabBadge.byText("Slot_1", "Akivxy .brksfrb2", id -> true));
		// A suffix of a longer Java name never matches.
		assertNull(TabBadge.byText("Slot_1", "xAkivxy", id -> true));
		// Duplicate known entries do not make a row ambiguous.
		TabBadge.setKnown(Arrays.asList(J, J), Arrays.asList("Akivxy", "akivxy"));
		assertEquals(J, TabBadge.byText("Slot_1", "[VIP] Akivxy", id -> true));
		assertNull(TabBadge.byText("Slot_1", "[VIP] .Akivxy", id -> true));
	}
}
