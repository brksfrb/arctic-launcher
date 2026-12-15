package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Saving a change from the Cosmetics screen against a stand-in Arctic server: what is sent, that it
 * shows at once, that changes made meanwhile follow as one request, and that a refusal puts the look
 * back and says why (without the sign-in in it).
 */
class LooksSaveTest {
	private UUID me = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
	private static final String TOKEN = "secret-session-token-123";
	private static final String SKIN = "1111111111111111111111111111111111111111";
	private static final String CAPE = "2222222222222222222222222222222222222222";

	private final List<String> logged = Collections.synchronizedList(new ArrayList<String>());
	private final List<String> bodies = Collections.synchronizedList(new ArrayList<String>());
	private final List<String> auth = Collections.synchronizedList(new ArrayList<String>());
	private HttpServer server;
	private Looks looks;
	/** What the stand-in server has for the account. */
	private volatile String stored = "{\"skin\":\"" + SKIN + "\",\"model\":\"classic\",\"cape\":\"" + CAPE + "\",\"cosmetics\":[\"halo\"],\"arctic\":true}";
	private volatile int status = 200;
	private volatile CountDownLatch hold;
	private volatile CountDownLatch arrived = new CountDownLatch(1);

	private Platform platform() {
		return (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (p, m, a) -> {
			if (m.getName().equals("playerId")) return me;
			if (m.getName().equals("log")) {
				logged.add(String.valueOf(a[1]));
				return null;
			}
			if (m.getReturnType() == boolean.class) return false;
			if (m.getReturnType() == int.class) return 0;
			return null;
		});
	}

	private static String read(InputStream in) throws java.io.IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buffer = new byte[4096];
		for (int n; (n = in.read(buffer)) > 0; ) {
			out.write(buffer, 0, n);
		}
		return new String(out.toByteArray(), StandardCharsets.UTF_8);
	}

	private void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/look", ex -> {
			if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
				ex.sendResponseHeaders(401, -1);
				ex.close();
				return;
			}
			String body = read(ex.getRequestBody());
			if ("PUT".equals(ex.getRequestMethod())) {
				bodies.add(body);
				auth.add(ex.getRequestHeaders().getFirst("Authorization"));
				arrived.countDown();
				CountDownLatch wait = hold;
				if (wait != null) {
					try {
						wait.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				if (status == 200) {
					// Like the server: the look is what was sent; parts left out are taken off.
					JsonObject sent = new JsonParser().parse(body).getAsJsonObject();
					JsonObject now = new JsonObject();
					JsonObject old = new JsonParser().parse(stored).getAsJsonObject();
					if (sent.has("skin")) {
						JsonObject skin = sent.getAsJsonObject("skin");
						now.addProperty("skin", skin.has("hash") ? skin.get("hash").getAsString() : "9999999999999999999999999999999999999999");
						now.addProperty("model", skin.get("model").getAsString());
					}
					if (sent.has("cape")) {
						JsonObject cape = sent.getAsJsonObject("cape");
						now.addProperty("cape", cape.has("hash") ? cape.get("hash").getAsString() : "7777777777777777777777777777777777777777");
					}
					now.add("cosmetics", sent.has("cosmetics") ? sent.get("cosmetics") : old.get("cosmetics"));
					now.addProperty("arctic", true);
					stored = now.toString();
				}
			}
			byte[] reply = (status == 200 ? stored : "{\"error\":\"cosmetic not in the catalog\"}").getBytes(StandardCharsets.UTF_8);
			ex.sendResponseHeaders(status, reply.length);
			ex.getResponseBody().write(reply);
			ex.close();
		});
		server.createContext("/v1/players", ex -> {
			// Without a heartbeat the server has no wearer for a name-derived UUID.
			String found = me.version() == 3 ? "{}" : "{\"" + Looks.compact(me) + "\":" + stored + "}";
			byte[] reply = found.getBytes(StandardCharsets.UTF_8);
			ex.sendResponseHeaders(200, reply.length);
			ex.getResponseBody().write(reply);
			ex.close();
		});
		server.start();
		looks = new Looks(platform(), new ClientConfig(), "http://127.0.0.1:" + server.getAddress().getPort(), TOKEN);
		// Your look as the game knows it before the screen opens.
		looks.refreshOwn();
		awaitOwnLook();
		Http.resetBackoff();
	}

	private void awaitOwnLook() throws Exception {
		java.lang.reflect.Method flush = Looks.class.getDeclaredMethod("flushLookups");
		flush.setAccessible(true);
		for (int i = 0; i < 100 && looks.myLook() == null; i++) {
			flush.invoke(looks);
			Thread.sleep(20);
		}
		assertNotNull(looks.myLook());
	}

	@AfterEach
	void stop() throws Exception {
		if (server != null) {
			server.stop(0);
		}
		if (looks != null) {
			for (String name : new String[] {"worker", "lookupWorker", "textureWorker"}) {
				java.lang.reflect.Field field = Looks.class.getDeclaredField(name);
				field.setAccessible(true);
				((ExecutorService) field.get(looks)).shutdownNow();
			}
		}
		Http.resetBackoff();
	}

	private void settle() throws Exception {
		for (int i = 0; i < 300 && looks.busy(); i++) {
			Thread.sleep(10);
		}
		assertFalse(looks.busy(), "the save finished");
	}

	@Test
	void offlineAccountKeepsItsSkinAndCapeWhenEditingOutsideAWorld() throws Exception {
		me = UUID.fromString("00000000-0000-3000-0000-0000000000aa");
		start();
		assertEquals(SKIN, looks.myLook().skin);
		assertEquals(CAPE, looks.myLook().cape);
		looks.expect(Collections.emptyList());
		looks.leftWorld();
		assertEquals(SKIN, looks.myLook().skin);
		looks.apply(LookEdit.cosmetics(Collections.singletonList("wings")));
		settle();
		assertNull(looks.failure());
		JsonObject sent = new JsonParser().parse(bodies.get(0)).getAsJsonObject();
		assertEquals(SKIN, sent.getAsJsonObject("skin").get("hash").getAsString());
		assertEquals(CAPE, sent.getAsJsonObject("cape").get("hash").getAsString());
	}

	@Test
	void offlineAccountWaitsForSignInInsteadOfCachingAnEmptyLook() throws Exception {
		me = UUID.fromString("00000000-0000-3000-0000-0000000000aa");
		start();
		looks.useSession(null);
		java.lang.reflect.Method flush = Looks.class.getDeclaredMethod("flushLookups");
		flush.setAccessible(true);
		flush.invoke(looks);
		assertNull(looks.myLook(), "an unknown look must stay unknown");
		looks.useSession(TOKEN);
		awaitOwnLook();
		assertEquals(SKIN, looks.myLook().skin);
		assertEquals(CAPE, looks.myLook().cape);
	}

	@Test
	void aChangeShowsAtOnceAndIsSentLikeTheLaunchers() throws Exception {
		start();
		hold = new CountDownLatch(1);
		looks.apply(LookEdit.cosmetics(Arrays.asList("halo", "wings")));
		// Before the server has answered.
		assertEquals(Arrays.asList("halo", "wings"), looks.myLook().cosmetics);
		assertTrue(looks.busy());
		assertTrue(arrived.await(3, TimeUnit.SECONDS));
		hold.countDown();
		settle();
		assertEquals(1, bodies.size());
		assertEquals("{\"skin\":{\"hash\":\"" + SKIN + "\",\"model\":\"classic\"},\"cape\":{\"hash\":\"" + CAPE + "\"},\"cosmetics\":[\"halo\",\"wings\"]}",
				bodies.get(0));
		assertEquals("Bearer " + TOKEN, auth.get(0));
		assertEquals(Arrays.asList("halo", "wings"), looks.myLook().cosmetics);
		assertNull(looks.failure());
	}

	@Test
	void changesMadeWhileSavingGoOutTogetherAfterwards() throws Exception {
		start();
		hold = new CountDownLatch(1);
		looks.apply(LookEdit.cosmetics(Arrays.asList("crown")));
		assertTrue(arrived.await(3, TimeUnit.SECONDS));
		// Three more clicks while the first save is on its way.
		looks.apply(LookEdit.cosmetics(Arrays.asList("crown", "wings")));
		looks.apply(LookEdit.noCape());
		looks.apply(LookEdit.skin(SKIN, true));
		// All of it shows already.
		Look shown = looks.myLook();
		assertEquals(Arrays.asList("crown", "wings"), shown.cosmetics);
		assertNull(shown.cape);
		assertTrue(shown.slim);
		hold.countDown();
		hold = null;
		settle();
		assertEquals(2, bodies.size(), "one request for the first click, one for the rest");
		assertEquals("{\"skin\":{\"hash\":\"" + SKIN + "\",\"model\":\"slim\"},\"cosmetics\":[\"crown\",\"wings\"]}", bodies.get(1));
		Look saved = looks.myLook();
		assertEquals(Arrays.asList("crown", "wings"), saved.cosmetics);
		assertNull(saved.cape);
		assertTrue(saved.slim);
	}

	@Test
	void anOlderAnswerDoesNotUndoWhatWasJustPicked() throws Exception {
		start();
		hold = new CountDownLatch(1);
		looks.apply(LookEdit.cosmetics(Arrays.asList("halo", "wings")));
		assertTrue(arrived.await(3, TimeUnit.SECONDS));
		// While the save is on its way, a lookup comes back with what the server still has (just "halo").
		java.lang.reflect.Method flush = Looks.class.getDeclaredMethod("flushLookups");
		flush.setAccessible(true);
		looks.refreshOwn();
		flush.invoke(looks);
		Thread.sleep(100);
		assertEquals(Arrays.asList("halo", "wings"), looks.myLook().cosmetics, "the pick is still on you");
		// So a second click builds on it: wings stay when a crown replaces the halo.
		looks.apply(LookEdit.cosmetics(Arrays.asList("wings", "crown")));
		hold.countDown();
		hold = null;
		settle();
		assertEquals("[\"wings\",\"crown\"]", new JsonParser().parse(bodies.get(bodies.size() - 1)).getAsJsonObject().get("cosmetics").toString());
		assertEquals(Arrays.asList("wings", "crown"), looks.myLook().cosmetics);
		// Afterwards lookups count again.
		stored = stored.replace("\"crown\"", "\"tiara\"");
		looks.refreshOwn();
		for (int i = 0; i < 100 && !looks.myLook().cosmetics.contains("tiara"); i++) {
			flush.invoke(looks);
			Thread.sleep(20);
		}
		assertEquals(Arrays.asList("wings", "tiara"), looks.myLook().cosmetics);
	}

	@Test
	void aChangeMadeBeforeYourLookArrivedKeepsYourSkinAndCape() throws Exception {
		start();
		// The screen was only just opened: the game doesn't know your look yet.
		looks.useSession(TOKEN);
		java.lang.reflect.Field players = Looks.class.getDeclaredField("players");
		players.setAccessible(true);
		((java.util.Map<?, ?>) players.get(looks)).clear();
		java.lang.reflect.Field pending = Looks.class.getDeclaredField("pending");
		pending.setAccessible(true);
		((java.util.Set<?>) pending.get(looks)).clear();
		assertNull(looks.myLook());
		looks.apply(LookEdit.cosmetics(Arrays.asList("wings")));
		settle();
		assertNull(looks.failure());
		JsonObject sent = new JsonParser().parse(bodies.get(0)).getAsJsonObject();
		assertEquals(SKIN, sent.getAsJsonObject("skin").get("hash").getAsString(), "the skin is sent as it is, not taken off");
		assertEquals(CAPE, sent.getAsJsonObject("cape").get("hash").getAsString());
		assertEquals("[\"wings\"]", sent.get("cosmetics").toString());
		assertEquals(SKIN, looks.myLook().skin);
		assertEquals(CAPE, looks.myLook().cape);
	}

	@Test
	void aChangeWhileTheLauncherSavesASkinIsBuiltOnWhatTheServerHas() throws Exception {
		start();
		String fromLibrary = "5555555555555555555555555555555555555555";
		// The launcher is uploading a library skin; it shows on you meanwhile.
		looks.showMeanwhile(LookEdit.skin(fromLibrary, true));
		assertEquals(fromLibrary, looks.myLook().skin);
		looks.apply(LookEdit.cosmetics(Arrays.asList("wings")));
		settle();
		assertNull(looks.failure());
		JsonObject sent = new JsonParser().parse(bodies.get(0)).getAsJsonObject();
		assertEquals(SKIN, sent.getAsJsonObject("skin").get("hash").getAsString(), "never a skin the server may not have yet");
		// What shows keeps both: the skin being saved by the launcher and the cosmetics just saved.
		assertEquals(fromLibrary, looks.myLook().skin);
		assertEquals(Arrays.asList("wings"), looks.myLook().cosmetics);
		// When the launcher can't be reached after all, it says so and the truth shows again.
		looks.failed("no launcher");
		assertEquals("no launcher", looks.failure().message);
	}

	@Test
	void aRefusedSavePutsTheLookBackAndSaysWhy() throws Exception {
		start();
		status = 400;
		looks.apply(LookEdit.cosmetics(Arrays.asList("not_a_thing")));
		assertEquals(Arrays.asList("not_a_thing"), looks.myLook().cosmetics, "shown at once");
		settle();
		assertEquals(Arrays.asList("halo"), looks.myLook().cosmetics, "what the server has again");
		assertEquals(CAPE, looks.myLook().cape);
		Looks.Failure failure = looks.failure();
		assertNotNull(failure);
		assertTrue(failure.message.contains("cosmetic not in the catalog"), failure.message);
		int first = failure.serial;
		// Each failure is its own (the screen shows a toast when the number moves).
		looks.apply(LookEdit.noCape());
		settle();
		assertTrue(looks.failure().serial > first);
		assertEquals(CAPE, looks.myLook().cape);
		// The sign-in is in neither the message nor the log.
		assertFalse(looks.failure().message.contains(TOKEN));
		for (String line : logged) {
			assertFalse(line.contains(TOKEN), line);
		}
		// And the next change, once the server is well again, saves.
		status = 200;
		looks.apply(LookEdit.noCape());
		settle();
		assertNull(looks.myLook().cape);
	}

	@Test
	void anUnreachableServerIsAFailureToo() throws Exception {
		start();
		server.stop(0);
		looks.apply(LookEdit.cosmetics(Arrays.asList("wings")));
		settle();
		assertEquals(Arrays.asList("halo"), looks.myLook().cosmetics);
		assertNotNull(looks.failure());
		assertFalse(looks.failure().message.contains(TOKEN));
	}

	@Test
	void tooManyChangesAndALostSignInHaveTheirOwnWords() {
		assertEquals(Looks.problem(new Http.Failed(429, "HTTP 429")), Looks.problem(new Http.Failed(429, "slow down")));
		assertEquals(Looks.problem(new Http.Failed(401, "HTTP 401")), Looks.problem(new Http.Failed(403, "nope")));
		assertFalse(Looks.problem(new Http.Failed(429, "x")).equals(Looks.problem(new Http.Failed(500, "HTTP 500"))));
		assertFalse(Looks.problem(new Http.Failed(400, "bad§ctext\nhere")).contains("§"));
	}

	@Test
	void withoutASignInNothingIsSentAndTheScreenIsTold() throws Exception {
		start();
		looks.useSession(null);
		looks.apply(LookEdit.cosmetics(Arrays.asList("wings")));
		assertNotNull(looks.failure());
		assertEquals(0, bodies.size());
	}

	@Test
	void wearingAPresetCapeIsOneOfThese() throws Exception {
		start();
		// No such preset loaded: "none".
		looks.wearCape(null);
		settle();
		assertEquals(1, bodies.size());
		assertFalse(new JsonParser().parse(bodies.get(0)).getAsJsonObject().has("cape"));
		looks.wearCosmetics(Arrays.asList("crown"));
		settle();
		assertEquals(Arrays.asList("crown"), looks.myLook().cosmetics);
	}
}
