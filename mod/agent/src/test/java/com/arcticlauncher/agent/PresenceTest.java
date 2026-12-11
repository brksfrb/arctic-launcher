package com.arcticlauncher.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The agent's check-in at Arctic: the reason a vanilla game's own player (and others) get the badge. */
class PresenceTest {
	private static final UUID PREMIUM = UUID.fromString("15ca04c0-1037-40f1-bb70-0438e7761362");
	private static final UUID OFFLINE = UUID.nameUUIDFromBytes("OfflinePlayer:Brksfrb".getBytes(StandardCharsets.UTF_8));
	private static final String TOKEN = "abc.def-0123456789";

	@TempDir
	File dir;

	private final TestSupport.ManualClock clock = new TestSupport.ManualClock();
	private final TestSupport.FakeSource source = new TestSupport.FakeSource();
	private final List<String> sent = new ArrayList<String>();
	private final List<String> tokens = new ArrayList<String>();
	private IOException failWith;

	private Hooks hooks() {
		return new Hooks(new Looks(source, clock, false), TestSupport.SERVER, null, PREMIUM, "Brksfrb");
	}

	private Presence presence(Hooks hooks) {
		return new Presence(hooks, dir, TestSupport.SERVER, new Presence.Sender() {
			@Override
			public void send(String json, String token) throws IOException {
				if (failWith != null) {
					throw failWith;
				}
				sent.add(json);
				tokens.add(token);
			}
		}, clock);
	}

	private void session(String url, String token) throws IOException {
		Files.write(new File(dir, Presence.FILE).toPath(),
				("{\"url\":\"" + url + "\",\"token\":\"" + token + "\"}").getBytes(StandardCharsets.UTF_8));
	}

	@Test
	void noTokenNoCheckIn() {
		Hooks hooks = hooks();
		hooks.lookupId(OFFLINE, "Brksfrb");
		Presence p = presence(hooks);
		p.tick();
		assertTrue(sent.isEmpty());
		assertNull(hooks.names.get("Brksfrb"));
	}

	@Test
	void checksInAsTheUuidTheWorldGivesTheAccountOnceInAWorld() throws IOException {
		session(TestSupport.SERVER, TOKEN);
		Hooks hooks = hooks();
		Presence p = presence(hooks);
		p.tick();
		assertTrue(sent.isEmpty(), "not in a world yet");
		assertFalse(new File(dir, Presence.FILE).exists(), "the file is gone once read");
		// An offline-mode server gives the account another UUID; that is the one checked in as.
		assertEquals(PREMIUM, hooks.lookupId(OFFLINE, "Brksfrb"));
		p.tick();
		assertEquals(1, sent.size());
		assertEquals("{\"as\":\"" + Looks.compact(OFFLINE) + "\"}", sent.get(0));
		assertEquals(TOKEN, tokens.get(0));
		// From now on the account is asked about by that UUID (the server says "on Arctic" only for it).
		assertEquals(OFFLINE, hooks.lookupId(OFFLINE, "Brksfrb"));
		assertEquals(OFFLINE, hooks.lookupId(OFFLINE, null), "textures without a name too");
		assertEquals(OFFLINE, hooks.names.get("Brksfrb"), "the name drawn in the tab list or on a tag finds it");
		assertEquals(id("Steve"), hooks.lookupId(id("Steve"), "Steve"));
	}

	@Test
	void anOnlineModeServerChecksInAsTheAccountsOwnUuid() throws IOException {
		session(TestSupport.SERVER, TOKEN);
		Hooks hooks = hooks();
		Presence p = presence(hooks);
		hooks.lookupId(PREMIUM, "Brksfrb");
		p.tick();
		assertEquals("{\"as\":\"" + Looks.compact(PREMIUM) + "\"}", sent.get(0));
		assertEquals(PREMIUM, hooks.lookupId(PREMIUM, "Brksfrb"));
	}

	@Test
	void theOwnLookIsAskedAgainRightAfterTheCheckIn() throws Exception {
		source.looks.put(OFFLINE, new Looks.Look(TestSupport.SKIN, false, null, true, 0));
		session(TestSupport.SERVER, TOKEN);
		Looks looks = new Looks(source, clock, false);
		Hooks hooks = new Hooks(looks, TestSupport.SERVER, null, PREMIUM, "Brksfrb");
		hooks.lookupId(OFFLINE, "Brksfrb");
		// Before the check-in the account's look came by its own UUID: not on Arctic.
		source.looks.put(PREMIUM, new Looks.Look(TestSupport.SKIN, false, null, false, 0));
		looks.peek(PREMIUM);
		looks.runOnce(false);
		assertFalse(looks.peek(PREMIUM).arctic);
		presence(hooks).tick();
		looks.runOnce(false);
		assertNotNull(looks.peek(OFFLINE));
		assertTrue(looks.peek(OFFLINE).arctic, "the badge shows for the player's own name");
	}

	@Test
	void checksInEveryMinuteAndAtOnceInAnotherWorld() throws IOException {
		session(TestSupport.SERVER, TOKEN);
		Hooks hooks = hooks();
		Presence p = presence(hooks);
		hooks.lookupId(OFFLINE, "Brksfrb");
		p.tick();
		clock.now += Presence.POLL_MS;
		p.tick();
		assertEquals(1, sent.size(), "not again within the minute");
		clock.now += Presence.EVERY_MS;
		p.tick();
		assertEquals(2, sent.size());
		UUID other = UUID.nameUUIDFromBytes("OfflinePlayer:Other".getBytes(StandardCharsets.UTF_8));
		hooks.lookupId(other, "Brksfrb");
		p.tick();
		assertEquals(3, sent.size(), "another world, another UUID: right away");
		assertEquals("{\"as\":\"" + Looks.compact(other) + "\"}", sent.get(2));
	}

	@Test
	void aFailedCheckInIsTriedAgainLaterAndAnExpiredSignInIsReadAgain() throws IOException {
		session(TestSupport.SERVER, TOKEN);
		Hooks hooks = hooks();
		Presence p = presence(hooks);
		hooks.lookupId(OFFLINE, "Brksfrb");
		failWith = new IOException("offline");
		p.tick();
		assertTrue(sent.isEmpty());
		assertEquals(PREMIUM, hooks.lookupId(OFFLINE, "Brksfrb"), "not on Arctic: the account's look as before");
		failWith = null;
		clock.now += Presence.POLL_MS;
		p.tick();
		assertTrue(sent.isEmpty(), "waits before trying again");
		clock.now += Presence.RETRY_MS;
		p.tick();
		assertEquals(1, sent.size());
		// 401: the token ran out; a newer one in the file is picked up.
		failWith = new Looks.HttpStatusException(401);
		clock.now += Presence.EVERY_MS;
		p.tick();
		session(TestSupport.SERVER, "second.token-0123456");
		failWith = null;
		clock.now += Presence.RETRY_MS;
		p.tick();
		assertEquals("second.token-0123456", tokens.get(tokens.size() - 1));
	}

	@Test
	void theTokenOnlyGoesToTheServerTheAgentWasStartedWith() throws IOException {
		session("https://evil.example", TOKEN);
		Hooks hooks = hooks();
		hooks.lookupId(OFFLINE, "Brksfrb");
		presence(hooks).tick();
		assertTrue(sent.isEmpty());
		assertNull(Presence.readToken(new File(dir, "missing.json"), TestSupport.SERVER));
		session(TestSupport.SERVER + "/", TOKEN);
		assertEquals(TOKEN, Presence.readToken(new File(dir, Presence.FILE), TestSupport.SERVER), "a trailing slash is the same server");
	}

	@Test
	void malformedSessionFilesGiveNoToken() throws IOException {
		File f = new File(dir, Presence.FILE);
		for (String text : new String[] {"", "not json", "[]", "{\"url\":\"" + TestSupport.SERVER + "\"}",
				"{\"url\":\"" + TestSupport.SERVER + "\",\"token\":5}", "{\"url\":\"" + TestSupport.SERVER + "\",\"token\":\"short\"}",
				"{\"url\":\"" + TestSupport.SERVER + "\",\"token\":\"has space in the token\"}",
				"{\"url\":\"" + TestSupport.SERVER + "\",\"token\":null}"}) {
			Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
			assertNull(Presence.readToken(f, TestSupport.SERVER), text);
		}
		assertFalse(Presence.isToken("a\"b-0123456789"));
		assertTrue(Presence.isToken(TOKEN));
	}

	@Test
	void signOffSaysSoOnlyAfterACheckIn() throws IOException {
		session(TestSupport.SERVER, TOKEN);
		Hooks hooks = hooks();
		Presence p = presence(hooks);
		p.signOff();
		assertTrue(sent.isEmpty());
		hooks.lookupId(OFFLINE, "Brksfrb");
		p.tick();
		p.signOff();
		assertEquals("{\"as\":null}", sent.get(sent.size() - 1));
	}

	@Test
	void postsWithTheBearerTokenAndSurfacesTheStatus() throws Exception {
		final AtomicReference<String> auth = new AtomicReference<String>();
		final AtomicReference<String> body = new AtomicReference<String>();
		final AtomicReference<String> path = new AtomicReference<String>();
		final int[] status = {204};
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
			path.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
			java.io.ByteArrayOutputStream in = new java.io.ByteArrayOutputStream();
			byte[] buf = new byte[256];
			int r;
			while ((r = exchange.getRequestBody().read(buf)) >= 0) {
				in.write(buf, 0, r);
			}
			body.set(new String(in.toByteArray(), StandardCharsets.UTF_8));
			exchange.sendResponseHeaders(status[0], -1);
			exchange.close();
		});
		server.start();
		try {
			Presence.Sender sender = Presence.http("http://127.0.0.1:" + server.getAddress().getPort());
			sender.send("{\"as\":null}", TOKEN);
			assertEquals("Bearer " + TOKEN, auth.get());
			assertEquals("POST /v1/online", path.get());
			assertEquals("{\"as\":null}", body.get());
			status[0] = 401;
			Looks.HttpStatusException e = assertThrows(Looks.HttpStatusException.class, () -> sender.send("{\"as\":null}", TOKEN));
			assertEquals(401, e.status);
		} finally {
			server.stop(0);
		}
	}

	@Test
	void noCheckInOnceTheAgentHasStopped() throws IOException {
		session(TestSupport.SERVER, TOKEN);
		Hooks hooks = hooks();
		hooks.lookupId(OFFLINE, "Brksfrb");
		Agent.stop("test: the Arctic Client is loaded");
		try {
			presence(hooks).tick();
			assertTrue(sent.isEmpty());
		} finally {
			Agent.reset();
		}
	}

	@Test
	void withoutAnAccountThereIsNoPresence() {
		assertFalse(Presence.start(presence(hooks()), false));
	}

	private static UUID id(String name) {
		return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
	}
}
