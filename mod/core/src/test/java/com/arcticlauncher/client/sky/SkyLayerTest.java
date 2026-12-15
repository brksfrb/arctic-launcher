package com.arcticlauncher.client.sky;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class SkyLayerTest {
	static SkyLayer layer(String text) throws Exception {
		Properties p = new Properties();
		p.load(new StringReader(text));
		return SkyLayer.parse(p);
	}

	static void invalid(String text, String partOfMessage) {
		SkyLayer.Invalid e = assertThrows(SkyLayer.Invalid.class, () -> layer(text));
		assertTrue(e.getMessage().contains(partOfMessage), e.getMessage());
	}

	@Test
	void anEmptyFileIsAnAlwaysOnAddLayer() throws Exception {
		SkyLayer l = layer("");
		assertTrue(l.always);
		assertEquals(SkyBlend.ADD, l.blend);
		assertNull(l.source);
		assertTrue(l.rotate);
		assertEquals(1f, l.speed);
		assertEquals(1f, l.axisX);
		assertEquals(0f, l.axisY);
		assertEquals(0f, l.axisZ);
		assertTrue(l.weatherClear);
		assertFalse(l.weatherRain);
		assertFalse(l.weatherThunder);
		assertEquals(1f, l.transition);
		assertEquals(8, l.daysLoop);
		assertTrue(l.activeAt(0));
		assertEquals(1f, l.fadeAt(123456));
		assertFalse(l.placed());
	}

	@Test
	void readsATypicalNightLayer() throws Exception {
		SkyLayer l = layer("startFadeIn=18:00\nendFadeIn=19:00\nendFadeOut=6:00\nblend=screen\nrotate=true\nspeed=0.5\naxis=0.0 0.0 1.0\nsource=./stars.png\n");
		assertEquals(12000, l.startFadeIn);
		assertEquals(13000, l.endFadeIn);
		// The fade out is as long as the fade in when it isn't given.
		assertEquals(23000, l.startFadeOut);
		assertEquals(0, l.endFadeOut);
		assertEquals(SkyBlend.SCREEN, l.blend);
		assertEquals("./stars.png", l.source);
		// OptiFine's axis swap: z becomes the sky's x.
		assertEquals(1f, l.axisX);
		assertEquals(0f, l.axisZ, 0f);
		assertFalse(l.activeAt(6000));
		assertTrue(l.activeAt(18000));
		assertEquals(0.5f, l.fadeAt(12500), 1e-6f);
		assertEquals(1f, l.fadeAt(18000));
		assertEquals(0.5f, l.fadeAt(23500), 1e-6f);
		assertEquals(0f, l.fadeAt(6000));
		// The same on a later day.
		assertEquals(0.5f, l.fadeAt(24000L * 37 + 12500), 1e-6f);
	}

	@Test
	void timesAreClockTimesFromSixInTheMorning() {
		assertEquals(0, SkyMath.parseTime("6:00"));
		assertEquals(18000, SkyMath.parseTime("0:00"));
		assertEquals(6500, SkyMath.parseTime("12:30"));
		assertEquals(17983, SkyMath.parseTime(" 23:59 "));
		assertEquals(-1, SkyMath.parseTime("24:00"));
		assertEquals(-1, SkyMath.parseTime("12:60"));
		assertEquals(-1, SkyMath.parseTime("noon"));
		assertEquals(-1, SkyMath.parseTime("12"));
		assertEquals(-1, SkyMath.parseTime("1:2:3"));
		assertEquals(-1, SkyMath.parseTime("-1:00"));
		assertEquals(-1, SkyMath.parseTime(null));
	}

	@Test
	void malformedFilesAreRefusedWithAReason() {
		invalid("blend=sparkle", "unknown blend");
		invalid("startFadeIn=25:00\nendFadeIn=19:00\nendFadeOut=6:00", "startFadeIn");
		invalid("startFadeIn=abc", "not a time");
		invalid("startFadeIn=18:00", "all needed");
		invalid("startFadeIn=18:00\nendFadeIn=19:00", "all needed");
		// A fade out that starts inside the fade in.
		invalid("startFadeIn=18:00\nendFadeIn=20:00\nstartFadeOut=19:00\nendFadeOut=6:00", "out of order");
		invalid("speed=fast", "not a number");
		invalid("speed=NaN", "not a number");
		invalid("speed=-1", "negative");
		invalid("rotate=maybe", "neither true nor false");
		invalid("axis=0 0", "three numbers");
		invalid("axis=a b c", "three numbers");
		invalid("axis=0 0 0", "no direction");
		invalid("days=1-x", "days");
		invalid("days=5-2", "backwards");
		invalid("daysLoop=0", "daysLoop");
		invalid("daysLoop=many", "daysLoop");
		invalid("weather=sunny", "unknown weather");
		invalid("heights=high", "heights");
		invalid("heights=(-64-20", "heights");
		invalid("heights=(-64)20", "heights");
		invalid("heights=()-20", "heights");
		invalid("heights=(--64)-20", "heights");
		invalid("heights=20-(-64)", "backwards");
		invalid("heights=(-1)-(-3)", "backwards");
		invalid("heights=1-2-3", "heights");
		invalid("days=(-1)-3", "days");
		invalid("days=--3", "days");
		invalid("minHeight=10\nmaxHeight=5", "above");
		invalid("minHeight=ten", "whole number");
		invalid("transition=-2", "negative");
		invalid("transition=soon", "not a number");
	}

	@Test
	void blendNamesIgnoreCaseAndDefaultToAdd() {
		assertEquals(SkyBlend.ADD, SkyBlend.parse(null));
		assertEquals(SkyBlend.ADD, SkyBlend.parse("  "));
		assertEquals(SkyBlend.BURN, SkyBlend.parse(" Burn "));
		for (String name : new String[] {"add", "subtract", "multiply", "dodge", "burn", "screen", "replace", "overlay", "alpha"}) {
			assertEquals(name, SkyBlend.parse(name).name().toLowerCase());
		}
		assertNull(SkyBlend.parse("lighten"));
	}

	@Test
	void blendsFadeThroughAlphaOrColour() {
		assertEquals(1f, SkyBlend.ADD.rgb(0.25f));
		assertEquals(0.25f, SkyBlend.ADD.alpha(0.25f));
		assertEquals(0.25f, SkyBlend.SCREEN.rgb(0.25f));
		assertEquals(1f, SkyBlend.SCREEN.alpha(0.25f));
		assertEquals(0.25f, SkyBlend.MULTIPLY.rgb(0.25f));
		assertEquals(0.25f, SkyBlend.MULTIPLY.alpha(0.25f));
		assertFalse(SkyBlend.REPLACE.blend);
		assertTrue(SkyBlend.ALPHA.blend);
		// GL_SRC_ALPHA, GL_ONE.
		assertEquals(0x302, SkyBlend.ADD.src);
		assertEquals(1, SkyBlend.ADD.dst);
	}

	@Test
	void weatherListsPickWhenALayerShows() throws Exception {
		SkyLayer rain = layer("weather=rain thunder");
		assertFalse(rain.weatherClear);
		assertTrue(rain.weatherRain);
		assertTrue(rain.weatherThunder);
		SkyLayer both = layer("weather=clear,rain");
		assertTrue(both.weatherClear);
		assertTrue(both.weatherRain);
		assertEquals(1f, SkyMath.weather(true, false, false, 0f, 0f));
		assertEquals(0.75f, SkyMath.weather(true, false, false, 0.25f, 0f));
		assertEquals(0.25f, SkyMath.weather(false, true, false, 0.25f, 0f));
		// Halfway into a storm: the rain layer gives way to the thunder one.
		assertEquals(0.5f, SkyMath.weather(false, true, false, 1f, 0.5f));
		assertEquals(0.5f, SkyMath.weather(false, false, true, 1f, 0.5f));
		assertEquals(1f, SkyMath.weather(true, true, true, 0.6f, 0.3f), 1e-6f);
		// Nonsense in: still 0-1.
		assertEquals(0f, SkyMath.weather(true, false, false, 7f, 0f));
		assertEquals(1f, SkyMath.weather(true, false, false, Float.NaN, Float.NaN));
		assertEquals(0f, SkyMath.weather(false, false, true, 0.2f, -3f));
	}

	@Test
	void daysRepeatOverTheLoop() throws Exception {
		SkyLayer l = layer("days=0-1 5\ndaysLoop=8");
		assertArrayEquals(new int[] {0, 1, 5, 5}, l.days);
		assertTrue(l.activeAt(0));
		assertTrue(l.activeAt(24000 + 100));
		assertFalse(l.activeAt(2 * 24000 + 100));
		assertTrue(l.activeAt(5 * 24000 + 100));
		assertFalse(l.activeAt(7 * 24000 + 100));
		assertTrue(l.activeAt(8 * 24000 + 100));
		// A night layer's "day" starts when it fades in, so the hours after midnight still belong to it.
		SkyLayer night = layer("startFadeIn=18:00\nendFadeIn=19:00\nendFadeOut=6:00\ndays=0\ndaysLoop=2");
		assertTrue(night.activeAt(13000));
		assertTrue(night.activeAt(20000));
		assertFalse(night.activeAt(24000 + 18000));
		assertTrue(night.activeAt(48000 + 13000));
	}

	@Test
	void biomesAndHeightsPlaceALayer() throws Exception {
		SkyLayer l = layer("biomes=minecraft:plains Snowy_Plains Extreme Hills\nheights=60-80 200-");
		assertTrue(l.placed());
		assertTrue(l.matchesPlace("plains", 64));
		assertTrue(l.matchesPlace(SkyLayer.biomeKey("Snowy Plains"), 80));
		assertTrue(l.matchesPlace(SkyLayer.biomeKey("minecraft:snowy_plains"), 250));
		assertFalse(l.matchesPlace("desert", 64));
		assertFalse(l.matchesPlace("plains", 100));
		// An unknown biome doesn't hide the layer.
		assertTrue(l.matchesPlace(null, 64));
		SkyLayer not = layer("biomes=!desert badlands");
		assertTrue(not.biomesNegated);
		assertFalse(not.matchesPlace("desert", 0));
		assertTrue(not.matchesPlace("plains", 0));
		SkyLayer old = layer("minHeight=-64\nmaxHeight=20");
		assertTrue(old.matchesPlace(null, -64));
		assertTrue(old.matchesPlace(null, 20));
		assertFalse(old.matchesPlace(null, 21));
		SkyLayer below = layer("heights=-64-20 -70");
		assertArrayEquals(new int[] {-64, 20, -70, -70}, below.heights);
	}

	@Test
	void negativeHeightsMayBeWrittenInBrackets() throws Exception {
		// OptiFine's own way of writing them (its documentation's example is "(-3)-(-1)").
		SkyLayer l = layer("heights=(-64)-20 (-3)-(-1) (-70) (5)-(7) 300-");
		assertArrayEquals(new int[] {-64, 20, -3, -1, -70, -70, 5, 7, 300, Integer.MAX_VALUE}, l.heights);
		assertArrayEquals(new int[] {-100, Integer.MAX_VALUE}, layer("heights=(-100)-").heights);
		assertTrue(l.matchesPlace(null, -64));
		assertTrue(l.matchesPlace(null, 0));
		assertTrue(l.matchesPlace(null, 20));
		assertFalse(l.matchesPlace(null, 21));
		assertTrue(l.matchesPlace(null, -70));
		assertFalse(l.matchesPlace(null, -65));
		assertArrayEquals(new int[] {-64, -10}, layer("heights=-64--10").heights);
		assertArrayEquals(new int[] {-64, 320}, layer("heights=(-64)-320").heights);
		// Days are never negative: there a leading dash is "up to".
		SkyLayer days = layer("days=-2 5 7-");
		assertArrayEquals(new int[] {0, 2, 5, 5, 7, Integer.MAX_VALUE}, days.days);
		assertArrayEquals(new int[] {1, 3}, layer("days=(1)-(3)").days);
	}

	@Test
	void aModsBiomeKeepsItsNamespace() throws Exception {
		assertEquals("snowyplains", SkyLayer.biomeKey("minecraft:snowy_plains"));
		assertEquals("snowyplains", SkyLayer.biomeKey("Snowy Plains"));
		assertEquals("terralith:alps", SkyLayer.biomeKey("terralith:alps"));
		assertEquals("biomesoplenty:alpinemeadow", SkyLayer.biomeKey("BiomesOPlenty:Alpine_Meadow"));
		SkyLayer l = layer("biomes=terralith:alps plains");
		assertTrue(l.matchesPlace(SkyLayer.biomeKey("terralith:alps"), 64));
		assertTrue(l.matchesPlace(SkyLayer.biomeKey("minecraft:plains"), 64));
		// Another mod's biome of the same name is another biome, and so is the game's own.
		assertFalse(l.matchesPlace(SkyLayer.biomeKey("biomesoplenty:alps"), 64));
		assertFalse(l.matchesPlace(SkyLayer.biomeKey("minecraft:alps"), 64));
		assertFalse(l.matchesPlace(SkyLayer.biomeKey("othermod:plains"), 64));
	}

	@Test
	void theBoxShrinksToFitAShortFarPlane() {
		// Far enough for the corners (173 away): as it is.
		assertEquals(1f, SkyBox.fit(256f));
		assertEquals(1f, SkyBox.fit(SkyBox.REACH * 1.03f));
		// 1.8.9 at 4 chunks draws the sky no farther than 128: the corners come in to just inside it.
		float at128 = SkyBox.fit(128f);
		assertTrue(at128 < 1f && SkyBox.REACH * at128 < 128f && SkyBox.REACH * at128 > 120f, String.valueOf(at128));
		assertTrue(SkyBox.REACH * SkyBox.fit(64f) < 64f);
		// Not a distance: left alone.
		assertEquals(1f, SkyBox.fit(Float.NaN));
		assertEquals(1f, SkyBox.fit(Float.POSITIVE_INFINITY));
		assertEquals(1f, SkyBox.fit(-5f));
		assertEquals(1f, SkyBox.fit(0.05f));
		// The far plane comes back out of a projection as OpenGL writes it.
		float near = 0.05f;
		float far = 128f;
		float[] projection = new float[16];
		projection[0] = 1f;
		projection[5] = 1.5f;
		projection[10] = -(far + near) / (far - near);
		projection[11] = -1f;
		projection[14] = -2f * far * near / (far - near);
		// (Floats: the far plane sits in the last digits of the matrix.)
		assertEquals(128f, SkyMath.farPlane(projection), 0.5f);
		// With view bobbing multiplied in (1.15 and later do, half a degree here) the plane is still 128 away,
		// where the two numbers a bare perspective keeps it in would say 134.
		float[] bob = new float[16];
		SkyMath.identity(bob);
		SkyMath.rotate(bob, 0.5f, 1f, 0f, 0f, new float[32]);
		bob[12] = 0.02f;
		bob[13] = -0.03f;
		float[] bobbed = new float[16];
		SkyMath.multiply(projection, 0, bob, 0, bobbed, 0);
		assertTrue(bobbed[14] / (bobbed[10] + 1f) > 133f);
		assertEquals(128f, SkyMath.farPlane(bobbed), 0.5f);
		// The game's own far plane and the matrix's: the nearer counts; one that isn't a distance doesn't.
		assertEquals(SkyBox.fit(128f), SkyBox.fit(128f, null));
		assertEquals(SkyBox.fit(128f), SkyBox.fit(128f, new float[16]));
		assertEquals(SkyBox.fit(128f), SkyBox.fit(512f, bobbed), 0.005f);
		assertEquals(SkyBox.fit(64f), SkyBox.fit(64f, bobbed));
		assertEquals(SkyBox.fit(128f), SkyBox.fit(Float.NaN, bobbed), 0.005f);
		assertEquals(1f, SkyBox.fit(Float.NaN, null));
		float[] m = new float[16];
		SkyMath.identity(m);
		m[12] = 7f;
		SkyMath.scale(m, 0.5f);
		assertEquals(0.5f, m[0]);
		assertEquals(0.5f, m[5]);
		assertEquals(0.5f, m[10]);
		assertEquals(7f, m[12]);
		assertEquals(1f, m[15]);
	}

	@Test
	void fadesRunInOnAndOut() {
		// In 1000-2000, on until 5000, out by 6000.
		assertEquals(0f, SkyMath.fade(500, 1000, 2000, 5000, 6000));
		assertEquals(0f, SkyMath.fade(1000, 1000, 2000, 5000, 6000));
		assertEquals(0.25f, SkyMath.fade(1250, 1000, 2000, 5000, 6000));
		assertEquals(1f, SkyMath.fade(2000, 1000, 2000, 5000, 6000));
		assertEquals(1f, SkyMath.fade(4000, 1000, 2000, 5000, 6000));
		assertEquals(0.5f, SkyMath.fade(5500, 1000, 2000, 5000, 6000));
		assertEquals(0f, SkyMath.fade(6000, 1000, 2000, 5000, 6000));
		assertEquals(0f, SkyMath.fade(9000, 1000, 2000, 5000, 6000));
		// Round midnight.
		assertEquals(0.5f, SkyMath.fade(100, 23900, 300, 1000, 2000), 1e-6f);
		// Instant in and out.
		assertEquals(1f, SkyMath.fade(1000, 1000, 1000, 2000, 2000));
		assertEquals(1f, SkyMath.fade(1500, 1000, 1000, 2000, 2000));
		assertEquals(0f, SkyMath.fade(2500, 1000, 1000, 2000, 2000));
		assertEquals(23999, SkyMath.normalizeTime(-1));
		assertEquals(0, SkyMath.normalizeTime(48000));
	}

	@Test
	void turnsFollowTheSunTimesSpeed() {
		assertEquals(90f, SkyMath.angle(0, 0.25f, 1f), 1e-4f);
		assertEquals(180f, SkyMath.angle(0, 0.25f, 2f), 1e-4f);
		// A fractional speed carries on from where the days before left it.
		assertEquals(360f * 0.5f, SkyMath.angle(6000, 0f, 0.5f), 1e-3f);
		assertEquals(0f, SkyMath.angle(6000 + 24000, 0f, 0.5f), 1e-3f);
		assertEquals(0.5f, SkyMath.approach(0f, 1f, 0.5f, 1f));
		assertEquals(1f, SkyMath.approach(0.9f, 1f, 0.5f, 1f));
		assertEquals(0.4f, SkyMath.approach(0.9f, 0f, 0.5f, 1f), 1e-6f);
		assertEquals(1f, SkyMath.approach(0f, 1f, 0.01f, 0f));
	}

	@Test
	void theSunsAngleIsTheGames() {
		assertEquals(0f, SkyMath.celestial(6000, 0f), 1e-6f);
		assertEquals(0.5f, SkyMath.celestial(18000, 0f), 1e-6f);
		// Sunset and sunrise sit a little off the quarters: the sun is slower near noon and midnight.
		assertEquals(0.2155f, SkyMath.celestial(12000, 0f), 1e-4f);
		assertEquals(0.7845f, SkyMath.celestial(0, 0f), 1e-4f);
		assertEquals(SkyMath.celestial(6000, 0f), SkyMath.celestial(24000L * 9 + 6000, 0f), 1e-6f);
		assertTrue(SkyMath.celestial(1000, 0.5f) > SkyMath.celestial(1000, 0f));
	}

	@Test
	void rotationMatchesOpenGl() {
		float[] m = new float[16];
		float[] tmp = new float[32];
		SkyMath.identity(m);
		SkyMath.rotate(m, 90f, 0f, 0f, 1f, tmp);
		// x turns onto y.
		assertEquals(0f, m[0], 1e-6f);
		assertEquals(1f, m[1], 1e-6f);
		assertEquals(-1f, m[4], 1e-6f);
		assertEquals(0f, m[5], 1e-6f);
		// Two quarter turns about different axes compose right to left.
		SkyMath.rotate(m, 90f, 1f, 0f, 0f, tmp);
		// (0,1,0) → by X: (0,0,1) → by Z: (0,0,1)
		assertEquals(0f, m[4], 1e-6f);
		assertEquals(0f, m[5], 1e-6f);
		assertEquals(1f, m[6], 1e-6f);
		float[] same = m.clone();
		SkyMath.rotate(m, 45f, 0f, 0f, 0f, tmp);
		assertArrayEquals(same, m);
	}

	@Test
	void theBoxClosesAroundTheCamera() {
		// Six faces, one per direction, each 100 away and using its own tile of the 3x2 picture.
		boolean[] seen = new boolean[6];
		boolean[] tiles = new boolean[6];
		for (int f = 0; f < 6; f++) {
			float cx = 0, cy = 0, cz = 0, u = 0, v = 0;
			for (int i = 0; i < 4; i++) {
				int at = f * 4 + i;
				cx += SkyBox.POSITIONS[at * 3] / 4f;
				cy += SkyBox.POSITIONS[at * 3 + 1] / 4f;
				cz += SkyBox.POSITIONS[at * 3 + 2] / 4f;
				u += SkyBox.UVS[at * 2] / 4f;
				v += SkyBox.UVS[at * 2 + 1] / 4f;
				assertEquals(100f, Math.abs(SkyBox.POSITIONS[at * 3]));
				assertEquals(100f, Math.abs(SkyBox.POSITIONS[at * 3 + 1]));
				assertEquals(100f, Math.abs(SkyBox.POSITIONS[at * 3 + 2]));
			}
			int direction = cx > 50 ? 0 : cx < -50 ? 1 : cy > 50 ? 2 : cy < -50 ? 3 : cz > 50 ? 4 : 5;
			assertFalse(seen[direction], "two faces on one side");
			seen[direction] = true;
			int tile = (int) (u * 3) + 3 * (int) (v * 2);
			assertFalse(tiles[tile], "a tile used twice");
			tiles[tile] = true;
			// The first tile is the floor, the second the ceiling.
			if (tile == 0) {
				assertEquals(3, direction);
			}
			if (tile == 1) {
				assertEquals(2, direction);
			}
		}
		assertEquals(36 * 5, SkyBox.TRIANGLES.length);
	}
}
