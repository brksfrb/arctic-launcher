package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.PlayerAction;
import com.arcticlauncher.client.feature.PlayerActions.Entry;
import com.arcticlauncher.client.feature.PlayerActions.Kind;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The player menu's command templates, its entry list and the list edits behind the settings. */
class PlayerActionsTest {
	@Test
	void playerIsReplacedByTheName() {
		assertEquals("/msg Steve hi", PlayerActions.fill("/msg {player} hi", "Steve"));
		assertEquals("/tpa Steve", PlayerActions.fill("/tpa {player}", "Steve"));
		assertEquals("/party invite Steve", PlayerActions.fill("/party invite {player}", "Steve"));
	}

	@Test
	void everyPlaceholderIsReplacedWhateverItsCase() {
		assertEquals("/duel Alex_1 Alex_1", PlayerActions.fill("/duel {player} {PLAYER}", "Alex_1"));
		assertEquals("hi Alex_1!", PlayerActions.fill("hi {Player}!", "Alex_1"));
	}

	@Test
	void aLineWithoutThePlaceholderIsSentAsItIs() {
		assertEquals("/lobby", PlayerActions.fill("/lobby", "Steve"));
		assertEquals("{x} {players} {player", PlayerActions.fill("{x} {players} {player", "Steve"));
	}

	@Test
	void theNameIsNotExpandedAgain() {
		// A name is put in once; whatever it holds is never treated as a template.
		assertEquals("/msg {player} hi", PlayerActions.fill("/msg {player} hi", "{player}"));
	}

	@Test
	void blankTemplatesSendNothing() {
		assertEquals("", PlayerActions.fill(null, "Steve"));
		assertEquals("", PlayerActions.fill("", "Steve"));
		assertEquals("", PlayerActions.fill("   ", "Steve"));
	}

	@Test
	void theLineIsTrimmedAndStaysOneLine() {
		assertEquals("/msg Steve hi", PlayerActions.fill("  /msg {player} hi  ", "Steve"));
		assertEquals("/msg Steve hi/op Steve", PlayerActions.fill("/msg {player} hi\n/op {player}", "Steve"));
		assertEquals("/msg Steve cred", PlayerActions.fill("/msg {player} \u00a7cred", "Steve"));
	}

	@Test
	void theLineIsCutToTheChatLimit() {
		StringBuilder longText = new StringBuilder("/msg {player} ");
		for (int i = 0; i < 400; i++) {
			longText.append('a');
		}
		String line = PlayerActions.fill(longText.toString(), "Steve");
		assertEquals(PlayerActions.MAX_LENGTH, line.length());
		assertTrue(line.startsWith("/msg Steve aaa"));
	}

	@Test
	void onlyRealPlayerNamesOpenTheMenu() {
		assertTrue(PlayerActions.validName("Steve"));
		assertTrue(PlayerActions.validName("a"));
		assertTrue(PlayerActions.validName("Sixteen_Chars_16"));
		assertTrue(PlayerActions.validName(".BedrockPlayer"));
		assertTrue(PlayerActions.validName("*Bedrock_Player16"));
		assertFalse(PlayerActions.validName(null));
		assertFalse(PlayerActions.validName(""));
		assertFalse(PlayerActions.validName("."));
		assertFalse(PlayerActions.validName("SeventeenChars_17"));
		assertFalse(PlayerActions.validName("Shop Keeper"));
		assertFalse(PlayerActions.validName("\u00a7aNPC"));
		assertFalse(PlayerActions.validName("x /op me"));
		assertFalse(PlayerActions.validName("{player}"));
	}

	@Test
	void anEntryWithoutANameShowsItsCommand() {
		assertEquals("Duel", PlayerActions.label(new PlayerAction(" Duel ", "/duel {player}")));
		assertEquals("/duel", PlayerActions.label(new PlayerAction("", "/duel {player}")));
		assertEquals("/party invite", PlayerActions.label(new PlayerAction(null, "/party invite {player}")));
	}

	@Test
	void theDefaultsAreMsgTpaAndPartyInvite() {
		List<PlayerAction> defaults = PlayerActions.defaults();
		assertEquals(3, defaults.size());
		assertEquals("/msg Steve hi", PlayerActions.fill(defaults.get(0).command, "Steve"));
		assertEquals("/tpa Steve", PlayerActions.fill(defaults.get(1).command, "Steve"));
		assertEquals("/party invite Steve", PlayerActions.fill(defaults.get(2).command, "Steve"));
		// A fresh list each time: deleting from one config's list leaves the next one whole.
		defaults.clear();
		assertEquals(3, PlayerActions.defaults().size());
	}

	@Test
	void theWheelListsBuiltInsThenYourOwn() {
		ClientConfig c = new ClientConfig();
		List<Entry> entries = PlayerActions.entries(c, "Steve", true, false);
		assertEquals(Kind.ADD_FRIEND, entries.get(0).kind);
		assertEquals(Kind.COPY_NAME, entries.get(1).kind);
		assertEquals(Kind.MUTE, entries.get(2).kind);
		assertEquals(Kind.COMMAND, entries.get(3).kind);
		assertEquals("/msg", entries.get(3).label);
		assertEquals("/msg Steve hi", entries.get(3).line);
		assertEquals(6, entries.size());
	}

	@Test
	void builtInsFollowWhatIsTrueRightNow() {
		ClientConfig c = new ClientConfig();
		c.playerActions.clear();
		// Not signed in to Arctic: no friend entry at all, rather than one that does nothing.
		List<Entry> signedOut = PlayerActions.entries(c, "Steve", false, false);
		assertEquals(2, signedOut.size());
		assertEquals(Kind.COPY_NAME, signedOut.get(0).kind);
		assertEquals(Kind.REMOVE_FRIEND, PlayerActions.entries(c, "Steve", true, true).get(0).kind);
		c.chatMuted = "Alex, steve";
		assertEquals(Kind.UNMUTE, PlayerActions.entries(c, "Steve", false, false).get(1).kind);
		assertEquals(Kind.MUTE, PlayerActions.entries(c, "Steven", false, false).get(1).kind);
	}

	@Test
	void emptyEntriesAreLeftOffAndTheWheelIsCapped() {
		ClientConfig c = new ClientConfig();
		c.playerActions.clear();
		c.playerActions.add(new PlayerAction("Nothing", "  "));
		c.playerActions.add(null);
		for (int i = 0; i < PlayerActions.MAX + 4; i++) {
			c.playerActions.add(new PlayerAction("A" + i, "/a" + i + " {player}"));
		}
		List<Entry> entries = PlayerActions.entries(c, "Steve", false, false);
		assertEquals(2 + PlayerActions.MAX, entries.size());
		assertEquals("/a0 Steve", entries.get(2).line);
	}

	@Test
	void mutingEditsTheChatMuteList() {
		assertEquals("Steve", PlayerActions.mute("", "Steve"));
		assertEquals("Steve", PlayerActions.mute(null, "Steve"));
		assertEquals("Alex, Steve", PlayerActions.mute("Alex", "Steve"));
		assertEquals("Alex, Steve", PlayerActions.mute("Alex, ", "Steve"));
		assertEquals("Alex, steve", PlayerActions.mute("Alex, steve", "Steve"));
		assertTrue(PlayerActions.muted("Alex,STEVE", "Steve"));
		assertFalse(PlayerActions.muted("Alex, Steven", "Steve"));
		assertEquals("Alex, Sam", PlayerActions.unmute("Alex, steve,Sam", "Steve"));
		assertEquals("", PlayerActions.unmute("Steve", "Steve"));
		assertEquals("", PlayerActions.unmute(null, "Steve"));
		// What the menu writes is what Chat Mute reads.
		ClientConfig c = new ClientConfig();
		c.chatMuted = PlayerActions.mute(c.chatMuted, "Steve");
		assertTrue(ChatMute.hidden("<Steve> hello", c));
		c.chatMuted = PlayerActions.unmute(c.chatMuted, "Steve");
		assertFalse(ChatMute.hidden("<Steve> hello", c));
	}

	@Test
	void entriesMoveUpAndDownButNotPastTheEnds() {
		List<PlayerAction> list = PlayerActions.defaults();
		PlayerAction first = list.get(0);
		PlayerAction last = list.get(2);
		assertFalse(PlayerActions.move(list, 0, -1));
		assertFalse(PlayerActions.move(list, 2, 1));
		assertFalse(PlayerActions.move(list, 7, -1));
		assertTrue(PlayerActions.move(list, 0, 1));
		assertEquals(first, list.get(1));
		assertTrue(PlayerActions.move(list, 2, -1));
		assertEquals(last, list.get(1));
		assertEquals(first, list.get(2));
		assertEquals(3, list.size());
	}

	@Test
	void oneClickSendsOneLine() {
		final List<String> sent = new ArrayList<String>();
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					if (method.getName().equals("sendChat")) {
						sent.add((String) args[0]);
					}
					return null;
				});
		long t = 10_000_000L;
		assertTrue(PlayerActions.send(platform, "/tpa Steve", t));
		// A double click is still one command.
		assertFalse(PlayerActions.send(platform, "/tpa Steve", t + PlayerActions.MIN_GAP_MS - 1));
		assertFalse(PlayerActions.send(platform, "", t + 60_000));
		assertFalse(PlayerActions.send(platform, null, t + 60_000));
		assertTrue(PlayerActions.send(platform, "/msg Steve hi", t + 60_000));
		assertEquals(java.util.Arrays.asList("/tpa Steve", "/msg Steve hi"), sent);
	}
}
