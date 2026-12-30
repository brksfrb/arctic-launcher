package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.Badge;
import com.arcticlauncher.client.gfx.BrandMark;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NametagStyleTest {
	private static final UUID PLAYER_A = UUID.fromString("11111111-1111-4111-8111-111111111111");

	private static Platform stubPlatform() {
		return (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (p, m, a) -> {
			if (m.getName().equals("playerId") || m.getName().equals("worldPlayerId")) return PLAYER_A;
			if (m.getName().equals("playerName")) return "Steve";
			if (m.getName().equals("inWorld")) return true;
			if (m.getReturnType() == boolean.class) return false;
			if (m.getReturnType() == int.class) return 0;
			return null;
		});
	}

	private static void close(Looks looks) throws Exception {
		for (String name : new String[] {"worker", "lookupWorker"}) {
			java.lang.reflect.Field field = Looks.class.getDeclaredField(name);
			field.setAccessible(true);
			((ScheduledExecutorService) field.get(looks)).shutdownNow();
		}
	}

	@Test
	void parsesPartialNormalizesBoundsAndOmitsBadgeColorOnSerialize() {
		NametagStyle partial = NametagStyle.parse(new JsonParser().parse(
				"{\"name_mode\":\"rainbow\",\"name_color\":-1,\"name_color2\":16777216,\"speed\":9,\"badge_anim\":\"bad\",\"badge_color\":16711680}"));
		assertEquals(NametagStyle.NAME_RAINBOW, partial.nameMode);
		assertNull(partial.nameColor);
		assertNull(partial.nameColor2);
		assertEquals(NametagStyle.SPEED_NORMAL, partial.speed);
		assertEquals(NametagStyle.BADGE_NONE, partial.badgeAnim);
		// badge_color is parsed safely for wire compatibility, never serialized back by the UI.
		assertEquals(Integer.valueOf(0xFF0000), partial.badgeColor);
		assertFalse(partial.toJson().has("badge_color"));
		assertFalse(partial.toJson().has("name_color"));
		assertEquals(NametagStyle.DEFAULT, NametagStyle.parse(new JsonParser().parse("{}")));
		assertEquals(NametagStyle.DEFAULT, NametagStyle.parse(JsonNull.INSTANCE));
	}

	@Test
	void timeBucketQuantizesToRoughlyTwelveHzAndStaticStylesNeverTick() {
		assertEquals(0L, NametagStyle.DEFAULT.timeBucket(123456L));
		NametagStyle solid = NametagStyle.of(NametagStyle.BADGE_NONE, NametagStyle.NAME_SOLID, 0xFF5555, null, NametagStyle.ANIM_NONE, 1);
		assertEquals(0L, solid.timeBucket(99999L));

		NametagStyle shine = NametagStyle.of(NametagStyle.BADGE_SHINE, NametagStyle.NAME_SOLID, 0x2EB1EC, null, NametagStyle.ANIM_SHINE, 1);
		assertEquals(shine.timeBucket(850L), shine.timeBucket(890L));
		assertNotEquals(shine.timeBucket(850L), shine.timeBucket(940L));
	}

	@Test
	void teamColorPreservationDoesNotOverrideTeamBaseHue() {
		NametagStyle gradient = NametagStyle.of(NametagStyle.BADGE_NONE, NametagStyle.NAME_GRADIENT, 0x2EB1EC, 0xB07CFF, NametagStyle.ANIM_NONE, 1);
		// Overriding applies gradient across letters.
		assertEquals(0x2EB1EC, gradient.sampleNameRgb(0xFF5555, 0, 5, 0L, true));
		assertEquals(0xB07CFF, gradient.sampleNameRgb(0xFF5555, 4, 5, 0L, true));
		// With overrideColor=false (team color preserved), fallback team red stays intact.
		assertEquals(0xFF5555, gradient.sampleNameRgb(0xFF5555, 0, 5, 0L, false));
		assertEquals(0xFF5555, gradient.sampleNameRgb(0xFF5555, 4, 5, 0L, false));
	}

	@Test
	void shineOverlayMasksToStyleShapeAndLegacyMarkStripsBothTokens() {
		for (int s = 0; s < Badge.STYLES.size(); s++) {
			int[] master = BrandMark.badgeRasterBox(BrandMark.SHINE_SIZE, s, 0);
			for (int f = 0; f < BrandMark.SHINE_FRAMES; f++) {
				int[] shine = BrandMark.badgeShineMaster(s, f);
				assertEquals(BrandMark.SHINE_SIZE * BrandMark.SHINE_SIZE, shine.length);
				for (int i = 0; i < shine.length; i++) {
					if ((master[i] >>> 24) == 0) {
						assertEquals(0, shine[i], "shine leaked outside badge alpha for style " + s + " frame " + f);
					}
				}
			}
		}
		String marked = Badge.mark(false, 1, "mod", 7) + "Steve";
		assertTrue(Badge.marked(marked));
		assertEquals(1, Badge.markedStyle(marked));
		assertEquals("mod", Badge.markedRole(marked));
		assertEquals(7, Badge.markedShineFrame(marked));
		assertEquals("Steve", Badge.unmark(marked));
	}

	@Test
	void putLookTriStateOmitsNametagOnBadgeChangeAndHandles403ValidationErrors() throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		AtomicReference<JsonObject> lastPut = new AtomicReference<>();
		AtomicReference<JsonObject> serverNametag = new AtomicReference<>();
		AtomicBoolean forbidRainbow = new AtomicBoolean(false);
		server.createContext("/v1/players", ex -> {
			JsonObject player = new JsonObject();
			player.addProperty("arctic", true);
			player.addProperty("badge_style", 0);
			if (serverNametag.get() != null) {
				player.add("nametag", serverNametag.get());
			}
			JsonObject map = new JsonObject();
			map.add(Looks.compact(PLAYER_A), player);
			byte[] b = map.toString().getBytes(StandardCharsets.UTF_8);
			ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
		});
		server.createContext("/v1/look", ex -> {
			if ("PUT".equals(ex.getRequestMethod())) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buf = new byte[1024]; int n;
				while ((n = ex.getRequestBody().read(buf)) != -1) out.write(buf, 0, n);
				JsonObject body = new JsonParser().parse(new String(out.toByteArray(), StandardCharsets.UTF_8)).getAsJsonObject();
				lastPut.set(body);
				if (forbidRainbow.get()) {
					byte[] err = "{\"error\":\"rainbow requires supporter\"}".getBytes(StandardCharsets.UTF_8);
					ex.sendResponseHeaders(403, err.length); ex.getResponseBody().write(err); ex.close();
					return;
				}
				if (body.has("nametag")) {
					serverNametag.set(body.get("nametag").isJsonNull() ? null : body.getAsJsonObject("nametag"));
				}
			}
			JsonObject resp = new JsonObject();
			resp.addProperty("badge_style", 0);
			if (serverNametag.get() != null) {
				resp.add("nametag", serverNametag.get());
			}
			byte[] b = resp.toString().getBytes(StandardCharsets.UTF_8);
			ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
		});
		server.start();
		Looks looks = new Looks(stubPlatform(), new ClientConfig(), "http://127.0.0.1:" + server.getAddress().getPort(), "tok");
		try {
			NametagStyle savedStyle = NametagStyle.of(
					NametagStyle.BADGE_SHINE, NametagStyle.NAME_GRADIENT, 0x2EB1EC, 0xFFFFFF, NametagStyle.ANIM_SHINE, 1);
			looks.wearNametag(savedStyle);
			waitIdle(looks);
			JsonObject put1 = lastPut.get();
			assertNotNull(put1);
			assertTrue(put1.has("nametag") && put1.get("nametag").isJsonObject());
			assertFalse(put1.getAsJsonObject("nametag").has("badge_color"));
			assertEquals(savedStyle, looks.nametag(PLAYER_A));

			// Unrelated badge style save omits "nametag" so server copy stays untouched.
			looks.wearBadgeStyle(0);
			waitIdle(looks);
			assertFalse(lastPut.get().has("nametag"));

			// 403 server validation/entitlement error surfaces cleanly and rolls back without crashing.
			forbidRainbow.set(true);
			looks.wearNametag(NametagStyle.of(NametagStyle.BADGE_NONE, NametagStyle.NAME_RAINBOW, null, null, NametagStyle.ANIM_RAINBOW, 2));
			waitIdle(looks);
			assertNotNull(looks.failure());
			assertTrue(looks.failure().message.contains("rainbow requires supporter"));
			assertEquals(savedStyle, looks.nametag(PLAYER_A));

			// Reset clears via explicit `"nametag": null`.
			forbidRainbow.set(false);
			looks.wearNametag(NametagStyle.DEFAULT);
			waitIdle(looks);
			assertTrue(lastPut.get().has("nametag") && lastPut.get().get("nametag").isJsonNull());
			assertEquals(NametagStyle.DEFAULT, looks.nametag(PLAYER_A));
		} finally {
			close(looks);
			server.stop(0);
		}
	}

	private static void waitIdle(Looks looks) throws InterruptedException {
		long until = System.nanoTime() + 5_000_000_000L;
		while (looks.busy() && System.nanoTime() < until) {
			Thread.sleep(10);
		}
	}
}
