package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DistanceCounterTest {
	private static final double EPS = 1e-9;

	// ---- the math ----

	@Test
	void blocksAreTheFlooredPositionAlsoBelowZero() {
		assertArrayEquals(new int[] {4, 64, 2}, DistanceCounter.blockAt(4.99, 64.0, 2.01));
		// Negative coordinates round down too (-0.5 is in block -1), like the game's block position.
		assertArrayEquals(new int[] {-1, -60, -3}, DistanceCounter.blockAt(-0.5, -59.2, -2.0001));
		assertArrayEquals(new int[] {-2, 0, 0}, DistanceCounter.blockAt(-2.0, 0.0, 0.3));
	}

	@Test
	void sameBlockIsZeroEverywhere() {
		int[] d = DistanceCounter.delta(new int[] {10, 64, -7}, new int[] {10, 64, -7});
		assertArrayEquals(new int[] {0, 0, 0}, d);
		assertEquals(0, DistanceCounter.distance(d[0], d[1], d[2]), EPS);
		assertEquals(0, DistanceCounter.horizontal(d[0], d[2]), EPS);
		assertEquals("0", DistanceCounter.format(0, 0));
		assertEquals("0.0", DistanceCounter.format(0, 1));
	}

	@Test
	void deltasArePointMinusPlayerWithSigns() {
		// The point is 8 blocks toward +X, level, and 4 toward -Z of you.
		int[] d = DistanceCounter.delta(new int[] {108, 70, 46}, new int[] {100, 70, 50});
		assertArrayEquals(new int[] {8, 0, -4}, d);
		assertEquals("+8", DistanceCounter.signed(8));
		assertEquals("0", DistanceCounter.signed(0));
		assertEquals("-4", DistanceCounter.signed(-4));
	}

	@Test
	void deltasAcrossNegativeCoordinates() {
		// From block -3 to block 2 is five blocks, not four: no off-by-one at zero.
		int[] d = DistanceCounter.delta(new int[] {2, -10, -20}, new int[] {-3, 5, -12});
		assertArrayEquals(new int[] {5, -15, -8}, d);
		assertEquals(Math.sqrt(25 + 225 + 64), DistanceCounter.distance(5, -15, -8), EPS);
		assertEquals(Math.sqrt(25 + 64), DistanceCounter.horizontal(5, -8), EPS);
	}

	@Test
	void totalAndHorizontalDistance() {
		assertEquals(13, DistanceCounter.distance(3, 4, 12), EPS);
		assertEquals(5, DistanceCounter.horizontal(3, 4), EPS);
		// Height is left out of the horizontal distance only.
		assertEquals(5, DistanceCounter.horizontal(3, -4), EPS);
		assertEquals(Math.sqrt(9 + 10000 + 16), DistanceCounter.distance(3, 100, -4), EPS);
		// Far apart: no int overflow in the squares.
		assertEquals(Math.sqrt(3.0) * 30_000_000, DistanceCounter.distance(30_000_000, 30_000_000, 30_000_000), 1e-3);
	}

	@Test
	void formatRoundsToWholeBlocksOrOneDecimal() {
		assertEquals("9", DistanceCounter.format(Math.sqrt(80), 0)); // 8.94
		assertEquals("8.9", DistanceCounter.format(Math.sqrt(80), 1));
		assertEquals("2", DistanceCounter.format(1.5, 0));
		assertEquals("1", DistanceCounter.format(Math.sqrt(2), 0));
		assertEquals("1.4", DistanceCounter.format(Math.sqrt(2), 1));
		// Out of range decimals are clamped (0 or 1).
		assertEquals("1.4", DistanceCounter.format(Math.sqrt(2), 5));
		assertEquals("1", DistanceCounter.format(Math.sqrt(2), -2));
		// A decimal point, whatever the language.
		java.util.Locale before = java.util.Locale.getDefault();
		try {
			java.util.Locale.setDefault(java.util.Locale.GERMANY);
			assertEquals("8.9", DistanceCounter.format(Math.sqrt(80), 1));
		} finally {
			java.util.Locale.setDefault(before);
		}
	}

	@Test
	void readoutLinesFollowTheSettings() {
		ClientConfig c = new ClientConfig();
		String total = Lang.t("hud.distance_total");
		String xz = Lang.t("hud.distance_xz");
		String axes = Lang.t("hud.x_2") + "+8" + Lang.t("hud.y") + "0" + Lang.t("hud.z") + "-4";
		assertArrayEquals(new String[] {total + "9", xz + "9", axes}, DistanceCounter.lines(8, 0, -4, c));
		c.distanceShowHorizontal = false;
		assertArrayEquals(new String[] {total + "9", axes}, DistanceCounter.lines(8, 0, -4, c));
		c.distanceShowAxes = false;
		assertArrayEquals(new String[] {total + "9"}, DistanceCounter.lines(8, 0, -4, c));
		c.distanceShowHorizontal = true;
		c.distanceDecimals = 1;
		assertArrayEquals(new String[] {total + "8.9", xz + "8.9"}, DistanceCounter.lines(8, 0, -4, c));
	}

	@Test
	void sampleIsTheEditorsPreview() {
		ClientConfig c = new ClientConfig();
		String[] sample = DistanceCounter.sample(c);
		assertEquals(3, sample.length);
		assertTrue(sample[2].contains("+8") && sample[2].contains("-4"), sample[2]);
	}

	// ---- where a Set key puts the point ----

	@Test
	void targetedBlockOrFeet() {
		double[] standing = {10.7, 64.0, -3.2, 90, 0};
		assertArrayEquals(new int[] {12, 63, -5}, DistanceCounter.pick(new int[] {12, 63, -5}, standing));
		// Looking at air, a creature or past your reach: the block at your feet.
		assertArrayEquals(new int[] {10, 64, -4}, DistanceCounter.pick(null, standing));
		assertNull(DistanceCounter.pick(null, null));
	}

	// ---- keys ----

	@Test
	void keysFireOnPressNotWhileHeldAndNeverWithAScreenOpen() {
		DistanceCounter d = new DistanceCounter();
		assertEquals(DistanceCounter.SET_TARGET, d.keys(true, false, false, false));
		assertEquals(DistanceCounter.NONE, d.keys(true, false, false, false));
		assertEquals(DistanceCounter.NONE, d.keys(false, false, false, false));
		// A screen is open: nothing, and the key held when it closes doesn't count as a new press.
		assertEquals(DistanceCounter.NONE, d.keys(false, true, false, true));
		assertEquals(DistanceCounter.NONE, d.keys(false, true, false, false));
		assertEquals(DistanceCounter.NONE, d.keys(false, false, false, false));
		assertEquals(DistanceCounter.SET_FEET, d.keys(false, true, false, false));
		assertEquals(DistanceCounter.NONE, d.keys(false, false, false, false));
		// Clear wins over a Set key pressed on the same tick.
		assertEquals(DistanceCounter.CLEAR, d.keys(true, false, true, false));
	}

	@Test
	void unboundKeysAreNeverDown() {
		assertFalse(DistanceCounter.bound(null));
		assertFalse(DistanceCounter.bound(DistanceCounter.NO_KEY));
		assertTrue(DistanceCounter.bound("key.keyboard.p"));
		FakeGame game = new FakeGame();
		ClientConfig c = game.config();
		c.distanceTargetKey = DistanceCounter.NO_KEY;
		game.down.add(DistanceCounter.NO_KEY);
		game.tick();
		assertFalse(game.counter.active());
	}

	// ---- through tick, with a game ----

	@Test
	void setTargetMovesThePointAndNotes() {
		FakeGame game = new FakeGame();
		game.targeted = new int[] {5, 70, -9};
		game.press("key.keyboard.t");
		assertArrayEquals(new int[] {5, 70, -9}, game.counter.point());
		assertEquals(Lang.t("mods.distance_point_set", 5, 70, -9), game.notes.get(0));
		// Pressing it again moves the point.
		game.targeted = new int[] {-1, 12, 3};
		game.press("key.keyboard.t");
		assertArrayEquals(new int[] {-1, 12, 3}, game.counter.point());
		assertEquals(2, game.notes.size());
	}

	@Test
	void setTargetFallsBackToFeetWhenNothingIsTargeted() {
		FakeGame game = new FakeGame();
		game.targeted = null;
		game.position = new double[] {-0.5, 64.2, 7.9, 0, 0};
		game.press("key.keyboard.t");
		assertArrayEquals(new int[] {-1, 64, 7}, game.counter.point());
	}

	@Test
	void setFeetIgnoresTheTargetedBlock() {
		FakeGame game = new FakeGame();
		game.targeted = new int[] {50, 50, 50};
		game.position = new double[] {3.2, 65, 4.8, 0, 0};
		game.press("key.keyboard.f");
		assertArrayEquals(new int[] {3, 65, 4}, game.counter.point());
	}

	@Test
	void clearKeyClearsAndNotes() {
		FakeGame game = new FakeGame();
		game.press("key.keyboard.f");
		assertTrue(game.counter.active());
		assertNotNull(game.counter.mesh());
		game.press("key.keyboard.c");
		assertFalse(game.counter.active());
		assertNull(game.counter.mesh());
		assertEquals(Lang.t("mods.distance_point_cleared"), game.notes.get(game.notes.size() - 1));
	}

	@Test
	void keysDoNothingWithAScreenOpen() {
		FakeGame game = new FakeGame();
		game.screenOpen = true;
		game.press("key.keyboard.f");
		assertFalse(game.counter.active());
		assertTrue(game.notes.isEmpty());
	}

	@Test
	void readoutIsLiveAndNullWithoutAPoint() {
		FakeGame game = new FakeGame();
		assertNull(game.counter.readout(game.platform, game.config()));
		game.position = new double[] {0.5, 64, 0.5, 0, 0};
		game.press("key.keyboard.f");
		game.position = new double[] {-7.5, 64, 4.5, 0, 0};
		String[] lines = game.counter.readout(game.platform, game.config());
		// The point (0, 64, 0) from block (-8, 64, 4): X +8, Y 0, Z -4.
		assertArrayEquals(DistanceCounter.lines(8, 0, -4, game.config()), lines);
	}

	@Test
	void keyHeldWhileTheModIsOffIsNotAPress() {
		FakeGame game = new FakeGame();
		game.works = false;
		game.down.add("key.keyboard.f");
		game.tick();
		game.works = true;
		game.tick();
		assertFalse(game.counter.active());
		// Released and pressed again, it is a press.
		game.down.remove("key.keyboard.f");
		game.tick();
		game.press("key.keyboard.f");
		assertTrue(game.counter.active());
	}

	@Test
	void respawnInTheSameDimensionKeepsThePoint() {
		FakeGame game = new FakeGame();
		game.press("key.keyboard.f");
		// A respawn keeps the level, the connection and the dimension: the point stays.
		game.position = new double[] {100.5, 70, 100.5, 0, 0};
		game.tick();
		assertTrue(game.counter.active());
	}

	@Test
	void changingDimensionClearsThePoint() {
		FakeGame game = new FakeGame();
		game.press("key.keyboard.f");
		game.dimension = "the_nether";
		game.tick();
		assertFalse(game.counter.active());
		// Back in the overworld it doesn't come back.
		game.dimension = "overworld";
		game.tick();
		assertFalse(game.counter.active());
	}

	@Test
	void newWorldOrServerClearsThePoint() {
		FakeGame game = new FakeGame();
		game.press("key.keyboard.f");
		game.level = new Object();
		game.tick();
		assertFalse(game.counter.active());

		game.press("key.keyboard.f");
		game.connection = new Object();
		game.tick();
		assertFalse(game.counter.active());
	}

	@Test
	void disconnectClearsThePoint() {
		FakeGame game = new FakeGame();
		game.press("key.keyboard.f");
		game.inWorld = false;
		game.level = null;
		game.connection = null;
		game.tick();
		assertFalse(game.counter.active());
		assertNull(game.counter.mesh());
		// Rejoining the same server later: still nothing.
		game.inWorld = true;
		game.level = new Object();
		game.connection = new Object();
		game.tick();
		assertFalse(game.counter.active());
	}

	@Test
	void sameWorldKeepsThePointThroughTicks() {
		FakeGame game = new FakeGame();
		game.press("key.keyboard.f");
		for (int i = 0; i < 20; i++) {
			game.position = new double[] {i, 64, -i, 0, 0};
			game.tick();
		}
		assertTrue(game.counter.active());
	}

	@Test
	void switchingTheModOffClearsThePointAndIgnoresKeys() {
		FakeGame game = new FakeGame();
		game.press("key.keyboard.f");
		game.config().distanceCounter = false;
		game.tick();
		assertFalse(game.counter.active());
		assertNull(game.counter.mesh());
		assertNull(game.counter.readout(game.platform, game.config()));
		game.press("key.keyboard.f");
		assertFalse(game.counter.active());
		game.config().distanceCounter = true;
		game.tick();
		assertFalse(game.counter.active());
	}

	@Test
	void versionsWithoutItDoNothing() {
		FakeGame game = new FakeGame();
		game.works = false;
		game.press("key.keyboard.f");
		assertFalse(game.counter.active());
	}

	// ---- the marker ----

	@Test
	void markerBoxFollowsStyleAndSettings() {
		FakeGame game = new FakeGame();
		ClientConfig c = game.config();
		game.position = new double[] {2.5, 70, -3.5, 0, 0};
		game.press("key.keyboard.f");
		DistanceCounter.Mesh both = game.counter.mesh();
		assertNotNull(both);
		assertEquals(2, both.originX);
		assertEquals(70, both.originY);
		assertEquals(-4, both.originZ);
		// Six faces: a fill and four outline strips each.
		assertEquals(6 * 5 * 4, both.vertices);
		c.distanceMarkerStyle = DistanceCounter.FILL;
		game.tick();
		assertEquals(6 * 4, game.counter.mesh().vertices);
		assertTrue(game.counter.mesh().version != both.version);
		c.distanceMarkerStyle = DistanceCounter.OUTLINE;
		game.tick();
		assertEquals(6 * 4 * 4, game.counter.mesh().vertices);
		// Unchanged settings: the same mesh, not rebuilt.
		DistanceCounter.Mesh same = game.counter.mesh();
		game.tick();
		assertTrue(same == game.counter.mesh());
		c.distanceMarker = false;
		game.tick();
		assertNull(game.counter.mesh());
		assertTrue(game.counter.active());
		c.distanceMarker = true;
		c.distanceMarkerOpacity = 0;
		game.tick();
		assertNull(game.counter.mesh(), "fully transparent: nothing to draw");
	}

	@Test
	void markerColorsAndBounds() {
		int fill = DistanceCounter.argb(0xFF22D3EE, 40);
		assertEquals(0x6622D3EE, fill);
		DistanceCounter.Mesh m = DistanceCounter.build(0, 0, 0, DistanceCounter.BOTH, fill, 1);
		boolean sawFill = false;
		boolean sawLine = false;
		for (int v = 0; v < m.vertices; v++) {
			sawFill |= m.color[v] == fill;
			sawLine |= m.color[v] == DistanceCounter.outlineColor(fill, DistanceCounter.BOTH);
			for (int a = 0; a < 3; a++) {
				float p = m.pos[v * 3 + a];
				assertTrue(p >= -DistanceCounter.GROW - 1e-6f && p <= 1 + DistanceCounter.GROW + 1e-6f, "inside the grown block: " + p);
			}
		}
		assertTrue(sawFill && sawLine);
		// Outlined over a fill, the edges are more opaque than the fill; alone, the color as set.
		assertTrue((DistanceCounter.outlineColor(fill, DistanceCounter.BOTH) >>> 24) > (fill >>> 24));
		assertEquals(fill, DistanceCounter.outlineColor(fill, DistanceCounter.OUTLINE));
	}

	// ---- settings ----

	@Test
	void settingsAreClamped() {
		assertEquals(DistanceCounter.BOTH, DistanceCounter.clampStyle(-1));
		assertEquals(DistanceCounter.BOTH, DistanceCounter.clampStyle(7));
		assertEquals(DistanceCounter.OUTLINE, DistanceCounter.clampStyle(1));
		assertEquals(0, DistanceCounter.clampOpacity(-5));
		assertEquals(100, DistanceCounter.clampOpacity(250));
		assertEquals(0, DistanceCounter.clampDecimals(-1));
		assertEquals(1, DistanceCounter.clampDecimals(3));
	}

	@Test
	void defaults() {
		ClientConfig c = new ClientConfig();
		assertFalse(c.distanceCounter, "off by default");
		assertEquals(DistanceCounter.NO_KEY, c.distanceTargetKey);
		assertEquals(DistanceCounter.NO_KEY, c.distanceFeetKey);
		assertEquals(DistanceCounter.NO_KEY, c.distanceClearKey);
		assertTrue(c.distanceMarker);
		assertEquals(DistanceCounter.BOTH, c.distanceMarkerStyle);
		assertEquals(0, c.distanceDecimals);
		assertTrue(c.distanceShowHorizontal);
		assertTrue(c.distanceShowAxes);
		assertFalse(c.distanceShowIdle);
	}

	@TempDir Path dir;

	@Test
	void settingsPersistAndBadValuesAreRepaired() throws Exception {
		ClientConfig c = ClientConfig.load(dir.toFile());
		assertFalse(c.distanceCounter);
		c.distanceCounter = true;
		c.distanceTargetKey = "key.keyboard.g";
		c.distanceFeetKey = "key.keyboard.h";
		c.distanceClearKey = "key.keyboard.j";
		c.distanceMarker = false;
		c.distanceMarkerStyle = DistanceCounter.OUTLINE;
		c.distanceMarkerColor = 0xFFF87171;
		c.distanceMarkerOpacity = 65;
		c.distanceDecimals = 1;
		c.distanceShowHorizontal = false;
		c.distanceShowAxes = false;
		c.distanceShowIdle = true;
		assertNull(c.save());
		ClientConfig again = ClientConfig.load(dir.toFile());
		assertTrue(again.distanceCounter);
		assertEquals("key.keyboard.g", again.distanceTargetKey);
		assertEquals("key.keyboard.h", again.distanceFeetKey);
		assertEquals("key.keyboard.j", again.distanceClearKey);
		assertFalse(again.distanceMarker);
		assertEquals(DistanceCounter.OUTLINE, again.distanceMarkerStyle);
		assertEquals(0xFFF87171, again.distanceMarkerColor);
		assertEquals(65, again.distanceMarkerOpacity);
		assertEquals(1, again.distanceDecimals);
		assertFalse(again.distanceShowHorizontal);
		assertFalse(again.distanceShowAxes);
		assertTrue(again.distanceShowIdle);

		Files.write(dir.resolve("arctic.json"), ("{\"distanceTargetKey\":null,\"distanceFeetKey\":null,\"distanceClearKey\":null,"
				+ "\"distanceMarkerStyle\":9,\"distanceMarkerOpacity\":400,\"distanceDecimals\":4}").getBytes(StandardCharsets.UTF_8));
		ClientConfig bad = ClientConfig.load(dir.toFile());
		assertEquals(DistanceCounter.NO_KEY, bad.distanceTargetKey);
		assertEquals(DistanceCounter.NO_KEY, bad.distanceFeetKey);
		assertEquals(DistanceCounter.NO_KEY, bad.distanceClearKey);
		assertEquals(DistanceCounter.BOTH, bad.distanceMarkerStyle);
		assertEquals(100, bad.distanceMarkerOpacity);
		assertEquals(1, bad.distanceDecimals);
		// Missing fields keep their defaults.
		assertTrue(bad.distanceMarker);
		assertTrue(bad.distanceShowAxes);
	}

	/** A game the counter ticks against: keys, crosshair, position and the world's identity. */
	private static final class FakeGame {
		final DistanceCounter counter = new DistanceCounter();
		final Set<String> down = new HashSet<String>();
		final List<String> notes = new ArrayList<String>();
		private final ClientConfig config = new ClientConfig();
		boolean works = true;
		boolean inWorld = true;
		boolean screenOpen;
		int[] targeted;
		double[] position = {0.5, 64, 0.5, 0, 0};
		Object level = new Object();
		Object connection = new Object();
		String dimension = "overworld";
		final Platform platform = platform();

		FakeGame() {
			config.distanceCounter = true;
			config.distanceTargetKey = "key.keyboard.t";
			config.distanceFeetKey = "key.keyboard.f";
			config.distanceClearKey = "key.keyboard.c";
		}

		ClientConfig config() {
			return config;
		}

		void tick() {
			counter.tick(platform, config, screenOpen);
		}

		/** Press and release a key over two ticks. */
		void press(String key) {
			down.add(key);
			tick();
			down.remove(key);
			tick();
		}

		private Platform platform() {
			return (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (proxy, method, args) -> {
				switch (method.getName()) {
					case "isKeyDown":
						return down.contains(args[0]);
					case "distanceCounterWorks":
						return works;
					case "inWorld":
						return inWorld;
					case "position":
						return inWorld ? position : null;
					case "targetedBlock":
						return targeted;
					case "levelKey":
						return level;
					case "connectionKey":
						return connection;
					case "dimension":
						return dimension;
					case "actionBar":
						notes.add((String) args[0]);
						return null;
					case "hashCode":
						return System.identityHashCode(proxy);
					case "equals":
						return proxy == args[0];
					default:
						Class<?> r = method.getReturnType();
						if (r == boolean.class) {
							return false;
						}
						if (r == int.class || r == long.class || r == float.class || r == double.class || r == short.class || r == byte.class) {
							return r == int.class ? (Object) 0 : r == long.class ? (Object) 0L : r == float.class ? (Object) 0f
									: r == double.class ? (Object) 0d : r == short.class ? (Object) (short) 0 : (Object) (byte) 0;
						}
						return null;
				}
			});
		}
	}
}
