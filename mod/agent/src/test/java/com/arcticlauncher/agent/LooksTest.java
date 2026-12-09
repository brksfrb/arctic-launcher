package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class LooksTest {
	private final TestSupport.ManualClock clock = new TestSupport.ManualClock();
	private final TestSupport.FakeSource source = new TestSupport.FakeSource();
	private final Looks looks = new Looks(source, clock, false);
	private final UUID arctic = UUID.randomUUID();
	private final UUID other = UUID.randomUUID();

	LooksTest() {
		source.looks.put(arctic, new Looks.Look(TestSupport.SKIN, true, TestSupport.CAPE, true));
	}

	@Test
	void unknownPlayersAreAskedForInOneRequest() throws Exception {
		assertNull(looks.peek(arctic));
		assertNull(looks.peek(other));
		looks.runOnce(false);
		assertEquals(1, source.requests.get());
		Looks.Look look = looks.peek(arctic);
		assertEquals(TestSupport.SKIN, look.skin);
		assertTrue(look.slim);
		assertTrue(look.arctic);
		assertSame(Looks.Look.NONE, looks.peek(other));
	}

	@Test
	void answersAreKeptUntilTheyAreOld() throws Exception {
		looks.peek(arctic);
		looks.peek(other);
		looks.runOnce(false);
		looks.peek(arctic);
		looks.peek(other);
		looks.runOnce(false);
		assertEquals(1, source.requests.get(), "fresh answers are not asked again");
		clock.now += Looks.OTHERS_TTL_MS;
		looks.peek(arctic);
		looks.peek(other);
		looks.runOnce(false);
		assertEquals(2, source.requests.get(), "a player without a look is asked again later");
		assertEquals(TestSupport.SKIN, looks.peek(arctic).skin, "Arctic players stay longer");
	}

	@Test
	void aFailedRequestMeansNoWaitingAndNoRequestsForAWhile() throws Exception {
		source.failing = true;
		looks.peek(arctic);
		looks.runOnce(false);
		assertEquals(1, source.requests.get());
		long start = System.nanoTime();
		assertNull(looks.get(arctic, 5000));
		assertTrue(System.nanoTime() - start < 1_000_000_000L, "no waiting while the server fails");
		looks.runOnce(false);
		assertEquals(1, source.requests.get(), "nothing queued during the backoff");
		source.failing = false;
		clock.now += Looks.BACKOFF_MAX_MS;
		looks.peek(arctic);
		looks.runOnce(false);
		assertEquals(TestSupport.SKIN, looks.peek(arctic).skin);
	}

	@Test
	void waitingEndsAfterTheTimeoutWhenNobodyAnswers() {
		long start = System.nanoTime();
		assertNull(looks.get(arctic, 200));
		long ms = (System.nanoTime() - start) / 1_000_000;
		assertTrue(ms >= 150 && ms < 2000, "waited " + ms + " ms");
	}

	@Test
	void waitingEndsAsSoonAsTheAnswerIsIn() throws Exception {
		Looks live = new Looks(source, clock);
		long start = System.nanoTime();
		Looks.Look look = live.get(arctic, 5000);
		assertEquals(TestSupport.CAPE, look.cape);
		assertTrue((System.nanoTime() - start) / 1_000_000 < 2000);
	}

	@Test
	void capesVanillaCantDrawAreLeftOut() throws Exception {
		UUID animated = UUID.randomUUID();
		source.looks.put(animated, new Looks.Look(null, false, TestSupport.ANIMATED, false));
		looks.peek(animated);
		looks.peek(arctic);
		looks.runOnce(false);
		assertNull(looks.peek(animated).cape);
		assertEquals(TestSupport.CAPE, looks.peek(arctic).cape);
		clock.now += Looks.ARCTIC_TTL_MS;
		looks.peek(arctic);
		looks.runOnce(false);
		assertEquals(2, source.capeChecks.get(), "each cape is checked once");
	}

	@Test
	void playerListsAreParsedLikeTheArcticClientDoes() throws Exception {
		String id = "15ca04c0103740f1bb700438e7761362";
		Map<UUID, Looks.Look> found = Looks.parsePlayers("{\"" + id + "\":{\"skin\":\"" + TestSupport.SKIN
				+ "\",\"model\":\"classic\",\"cape\":\"nothex\",\"badge_style\":0,\"cosmetics\":[\"scarf\"],\"arctic\":false},"
				+ "\"bad\":{\"skin\":\"" + TestSupport.SKIN + "\"}}");
		assertEquals(1, found.size());
		Looks.Look look = found.get(Looks.uuid(id));
		assertEquals(TestSupport.SKIN, look.skin);
		assertFalse(look.slim);
		assertNull(look.cape, "not a texture hash");
		assertFalse(look.arctic);
	}

	@Test
	void pngHeadersSayWhetherACapeIsOnePlainFrame() {
		assertTrue(Looks.plainCape(png(64, 32)));
		assertTrue(Looks.plainCape(png(1024, 512)));
		assertFalse(Looks.plainCape(png(64, 64)), "two frames");
		assertFalse(Looks.plainCape(png(22, 11)));
		assertFalse(Looks.plainCape(png(2048, 1024)));
		byte[] bad = png(64, 32);
		bad[1] = 'X';
		assertFalse(Looks.plainCape(bad));
	}

	@Test
	void uuidsAndHashesAreChecked() {
		assertEquals(UUID.fromString("15ca04c0-1037-40f1-bb70-0438e7761362"), Looks.uuid("15ca04c0103740f1bb700438e7761362"));
		assertNull(Looks.uuid("15ca04c0"));
		assertNull(Looks.uuid("zzca04c0103740f1bb700438e7761362"));
		assertNull(Looks.hash("../../etc/passwd"));
		assertEquals(TestSupport.SKIN, Looks.hash(TestSupport.SKIN));
		assertEquals("https://arctic.test/v1/textures/" + TestSupport.SKIN + ".png", Looks.textureUrl("https://arctic.test", TestSupport.SKIN));
	}

	private static byte[] png(int w, int h) {
		byte[] b = new byte[24];
		byte[] sig = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 13, 'I', 'H', 'D', 'R'};
		System.arraycopy(sig, 0, b, 0, sig.length);
		b[16] = (byte) (w >>> 24);
		b[17] = (byte) (w >>> 16);
		b[18] = (byte) (w >>> 8);
		b[19] = (byte) w;
		b[20] = (byte) (h >>> 24);
		b[21] = (byte) (h >>> 16);
		b[22] = (byte) (h >>> 8);
		b[23] = (byte) h;
		return b;
	}
}
