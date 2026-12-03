package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ScreenCloseLogTest {
	private static final Object CHAT = new Object();
	private static final Object PAUSE = new Object();

	@Test void aScreenClosedRightAfterOpeningIsLogged() {
		ScreenCloseLog log = new ScreenCloseLog();
		log.shown(CHAT, "ChatScreen", 1000);
		String line = log.changing(CHAT, null, 1200);
		assertNotNull(line);
		assertTrue(line.contains("ChatScreen closed 200 ms after it opened"), line);
	}

	@Test void aScreenClosedLaterOrReplacedByThePlayerIsNotLogged() {
		ScreenCloseLog log = new ScreenCloseLog();
		log.shown(CHAT, "ChatScreen", 1000);
		assertNull(log.changing(CHAT, null, 1000 + ScreenCloseLog.RECENT_MS + 1));
		log.shown(PAUSE, "PauseScreen", 5000);
		assertNull(log.changing(PAUSE, "OptionsScreen", 5100));
		assertNull(log.changing(null, null, 5200));
	}

	@Test void aServerPacketClosingOrReplacingAnOldScreenIsLogged() {
		ScreenCloseLog log = new ScreenCloseLog();
		log.shown(CHAT, "ChatScreen", 1000);
		log.packetStart("ContainerClose id=7", 9000);
		String closed = log.changing(CHAT, null, 9000);
		assertNotNull(closed);
		assertTrue(closed.contains("8000 ms after it opened"), closed);
		assertTrue(closed.contains("while handling server packet ContainerClose id=7"), closed);
		log.packetEnd();
		log.shown(PAUSE, "PauseScreen", 9500);
		log.packetStart("OpenSignEditor", 12000);
		assertTrue(log.changing(PAUSE, "SignEditScreen", 12000).contains("PauseScreen replaced by SignEditScreen"));
		log.packetEnd();
		assertNull(log.changing(PAUSE, "OptionsScreen", 12001));
	}

	@Test void aHandlerThatNeverEndedStopsCounting() {
		ScreenCloseLog log = new ScreenCloseLog();
		log.shown(CHAT, "ChatScreen", 0);
		log.packetStart("OpenScreen", 10000);
		assertNull(log.changing(CHAT, "OptionsScreen", 10000 + ScreenCloseLog.PACKET_STALE_MS + 1));
	}

	@Test void aLoopIsRateLimitedAndCounted() {
		ScreenCloseLog log = new ScreenCloseLog();
		int lines = 0;
		long now = 0;
		// A screen closed every tick for one second.
		for (int i = 0; i < 20; i++, now += 50) {
			Object screen = new Object();
			log.shown(screen, "ChatScreen", now);
			if (log.changing(screen, null, now + 10) != null) lines++;
		}
		assertTrue(lines <= ScreenCloseLog.BURST + 1, "lines: " + lines);
		now += ScreenCloseLog.REFILL_MS;
		log.shown(CHAT, "ChatScreen", now);
		String next = log.changing(CHAT, null, now);
		assertNotNull(next);
		assertTrue(next.contains("earlier suppressed by the rate limit"), next);
	}

	@Test void theSessionCapHolds() {
		ScreenCloseLog log = new ScreenCloseLog();
		int lines = 0;
		long now = 0;
		for (int i = 0; i < 1000; i++, now += ScreenCloseLog.REFILL_MS) {
			Object screen = new Object();
			log.shown(screen, "ChatScreen", now);
			if (log.changing(screen, null, now) != null) lines++;
		}
		assertEquals(ScreenCloseLog.SESSION_CAP, lines);
	}
}
