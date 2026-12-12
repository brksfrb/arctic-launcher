package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ServerMarksTest {
	@Test
	void addressesAreReadTheWayPlayersTypeThem() {
		assertArrayEquals(new String[] {"mc.example.net", "25565"}, ServerMarks.split(" MC.Example.net. "));
		assertArrayEquals(new String[] {"mc.example.net", "25570"}, ServerMarks.split("mc.example.net:25570"));
		assertArrayEquals(new String[] {"::1", "25565"}, ServerMarks.split("::1"));
		assertArrayEquals(new String[] {"::1", "7777"}, ServerMarks.split("[::1]:7777"));
		assertNull(ServerMarks.split(null));
		assertNull(ServerMarks.split("Singleplayer"));
		assertNull(ServerMarks.split("host:port"));
	}

	@Test
	void theSameServerGivesTheSameMarkHoweverItIsWritten() {
		List<String> plain = ServerMarks.of("127.0.0.1");
		List<String> withPort = ServerMarks.of("127.0.0.1:25565");
		assertEquals(plain, withPort);
		assertEquals(1, plain.size(), "an address that resolves to itself needs one mark");
		assertTrue(plain.get(0).matches("[0-9a-f]{64}"));
		// Another name for the same machine shares the resolved mark.
		List<String> named = ServerMarks.of("localhost");
		assertTrue(named.contains(plain.get(0)) || named.contains(ServerMarks.mark("0:0:0:0:0:0:0:1:25565")), named.toString());
		assertTrue(ServerMarks.of("127.0.0.1:25566").stream().noneMatch(plain::contains));
		assertTrue(ServerMarks.of("Singleplayer").isEmpty());
	}
}
