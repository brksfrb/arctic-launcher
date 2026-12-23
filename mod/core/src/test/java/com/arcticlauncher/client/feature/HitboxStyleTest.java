package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.HitboxStyle.Kind;
import org.junit.jupiter.api.Test;

class HitboxStyleTest {
	private static final int RED = 0xFF0000;
	private static final int GREEN = 0x00FF00;
	private static final int BLUE = 0x0000FF;
	private static final int YELLOW = 0xFFFF00;
	private static final int WHITE = 0xFFFFFF;

	private static ClientConfig on() {
		ClientConfig c = new ClientConfig();
		c.hitboxes = true;
		return c;
	}

	@Test
	void theDefaultsAreTheGamesOwnLook() {
		ClientConfig c = on();
		assertFalse(HitboxStyle.customized(c));
		assertFalse(HitboxStyle.active(c));
		assertTrue(c.hitboxBox && c.hitboxEyeLine && c.hitboxLookLine);
		assertFalse(c.hitboxTeamColors);
		for (Kind kind : Kind.values()) {
			assertEquals(WHITE, HitboxStyle.color(c, kind, "brksfrb", HitboxStyle.NO_TEAM));
		}
	}

	@Test
	void nothingIsChangedWhileTheModIsOff() {
		ClientConfig c = new ClientConfig();
		c.hitboxColor = RED;
		assertTrue(HitboxStyle.customized(c));
		assertFalse(HitboxStyle.active(c));
		assertFalse(HitboxStyle.active(null));
		HitboxStyle.begin(c, Kind.PLAYER, "brksfrb", HitboxStyle.NO_TEAM);
		assertFalse(HitboxStyle.drawing());
		assertTrue(HitboxStyle.box() && HitboxStyle.eye() && HitboxStyle.look());
	}

	@Test
	void anyOptionAwayFromTheGameCountsAsCustom() {
		ClientConfig c = on();
		c.hitboxLookLine = false;
		assertTrue(HitboxStyle.active(c));
		c = on();
		c.hitboxEyeLine = false;
		assertTrue(HitboxStyle.active(c));
		c = on();
		c.hitboxBox = false;
		assertTrue(HitboxStyle.active(c));
		c = on();
		c.hitboxTeamColors = true;
		assertTrue(HitboxStyle.active(c));
		c = on();
		c.hitboxColorProjectiles = RED;
		assertTrue(HitboxStyle.active(c));
		c = on();
		c.hitboxPlayerColors = "brksfrb=#FF0000";
		assertTrue(HitboxStyle.active(c));
		c = on();
		c.hitboxPlayerColors = "not a list";
		assertFalse(HitboxStyle.active(c));
	}

	@Test
	void aKindWithoutItsOwnColorTakesTheDefaultAndOneWithItKeepsIt() {
		ClientConfig c = on();
		c.hitboxColor = BLUE;
		c.hitboxColorHostile = RED;
		assertEquals(RED, HitboxStyle.color(c, Kind.HOSTILE, null, HitboxStyle.NO_TEAM));
		assertEquals(BLUE, HitboxStyle.color(c, Kind.PASSIVE, null, HitboxStyle.NO_TEAM));
		assertEquals(BLUE, HitboxStyle.color(c, Kind.OTHER, null, HitboxStyle.NO_TEAM));
		HitboxStyle.setKindColor(c, 3, GREEN);
		assertEquals(GREEN, HitboxStyle.color(c, Kind.PROJECTILE, null, HitboxStyle.NO_TEAM));
		HitboxStyle.setKindColor(c, 3, HitboxStyle.DEFAULT);
		assertEquals(BLUE, HitboxStyle.color(c, Kind.PROJECTILE, null, HitboxStyle.NO_TEAM));
	}

	@Test
	void aPlayersOwnColorBeatsTheTeamBeatsTheKindBeatsTheDefault() {
		ClientConfig c = on();
		c.hitboxColor = WHITE;
		c.hitboxColorPlayers = BLUE;
		c.hitboxTeamColors = true;
		c.hitboxPlayerColors = "brksfrb=#FF0000";
		assertEquals(RED, HitboxStyle.color(c, Kind.PLAYER, "brksfrb", GREEN));
		assertEquals(GREEN, HitboxStyle.color(c, Kind.PLAYER, "brksfrb2", GREEN));
		assertEquals(BLUE, HitboxStyle.color(c, Kind.PLAYER, "brksfrb2", HitboxStyle.NO_TEAM));
		c.hitboxColorPlayers = HitboxStyle.DEFAULT;
		c.hitboxColor = YELLOW;
		assertEquals(YELLOW, HitboxStyle.color(c, Kind.PLAYER, "brksfrb2", HitboxStyle.NO_TEAM));
	}

	@Test
	void teamColorsOnlyApplyWhenSwitchedOnAndToPlayers() {
		ClientConfig c = on();
		c.hitboxColor = BLUE;
		assertEquals(BLUE, HitboxStyle.color(c, Kind.PLAYER, "brksfrb", GREEN));
		c.hitboxTeamColors = true;
		assertEquals(GREEN, HitboxStyle.color(c, Kind.PLAYER, "brksfrb", GREEN));
		assertEquals(BLUE, HitboxStyle.color(c, Kind.HOSTILE, "zombie", GREEN));
	}

	@Test
	void playerNamesMatchWithoutRegardToCase() {
		ClientConfig c = on();
		c.hitboxPlayerColors = "BrkSfrb = 00ff00";
		assertEquals(GREEN, HitboxStyle.color(c, Kind.PLAYER, "brksfrb", HitboxStyle.NO_TEAM));
		assertEquals(GREEN, HitboxStyle.color(c, Kind.PLAYER, "BRKSFRB", HitboxStyle.NO_TEAM));
		// Only players have their own color.
		assertEquals(WHITE, HitboxStyle.color(c, Kind.HOSTILE, "brksfrb", HitboxStyle.NO_TEAM));
	}

	@Test
	void theListTakesSeveralFormsAndSkipsWhatItCannotRead() {
		java.util.Map<String, Integer> map = HitboxStyle.playerColors(
				"a=#FF0000, b=0x00FF00;c = 0000ff\nbad name=#FFFFFF, d=#GG0000, e=#FFF, f, =#FFFFFF, "
						+ "waytoolongplayername1=#FFFFFF, g=#000000");
		assertEquals(4, map.size());
		assertEquals(RED, map.get("a"));
		assertEquals(GREEN, map.get("b"));
		assertEquals(BLUE, map.get("c"));
		assertEquals(0, map.get("g"));
		assertTrue(HitboxStyle.playerColors(null).isEmpty());
		assertTrue(HitboxStyle.playerColors("").isEmpty());
	}

	@Test
	void theListIsLimited() {
		StringBuilder text = new StringBuilder();
		for (int i = 0; i < HitboxStyle.MAX_PLAYERS + 20; i++) {
			text.append("p").append(i).append("=#FF0000,");
		}
		assertEquals(HitboxStyle.MAX_PLAYERS, HitboxStyle.playerColors(text.toString()).size());
	}

	@Test
	void loadedValuesAreKeptInRange() {
		ClientConfig c = new ClientConfig();
		c.hitboxColor = -5;
		c.hitboxColorPlayers = 0x12FF0000;
		c.hitboxColorHostile = -7;
		c.hitboxColorPassive = Integer.MIN_VALUE;
		c.hitboxColorProjectiles = Integer.MAX_VALUE;
		c.hitboxPlayerColors = null;
		HitboxStyle.sanitize(c);
		assertEquals(0xFFFFFB, c.hitboxColor);
		assertEquals(RED, c.hitboxColorPlayers);
		assertEquals(HitboxStyle.DEFAULT, c.hitboxColorHostile);
		assertEquals(HitboxStyle.DEFAULT, c.hitboxColorPassive);
		assertEquals(0xFFFFFF, c.hitboxColorProjectiles);
		assertEquals("", c.hitboxPlayerColors);
		c.hitboxPlayerColors = new String(new char[5000]).replace('\0', 'x');
		HitboxStyle.sanitize(c);
		assertEquals(2000, c.hitboxPlayerColors.length());
	}

	@Test
	void anOldConfigFileLoadsWithTheGamesLook(@org.junit.jupiter.api.io.TempDir java.io.File dir) throws Exception {
		java.nio.file.Files.write(new java.io.File(dir, "arctic.json").toPath(),
				"{\"hitboxes\":true,\"hitboxColorHostile\":16711680,\"hitboxPlayerColors\":null}".getBytes("UTF-8"));
		ClientConfig c = ClientConfig.load(dir);
		assertTrue(c.hitboxes);
		assertEquals(RED, c.hitboxColorHostile);
		assertEquals("", c.hitboxPlayerColors);
		assertEquals(WHITE, c.hitboxColor);
		assertEquals(HitboxStyle.DEFAULT, c.hitboxColorPlayers);
		assertTrue(c.hitboxBox && c.hitboxEyeLine && c.hitboxLookLine);
		java.nio.file.Files.write(new java.io.File(dir, "arctic.json").toPath(), "{\"hitboxes\":true}".getBytes("UTF-8"));
		assertFalse(HitboxStyle.customized(ClientConfig.load(dir)));
	}

	@Test
	void teamColorsComeFromChatColorsOrAPrefix() {
		assertEquals(RED, HitboxStyle.chatColor(12) & 0xFF0000);
		assertEquals(0xFF5555, HitboxStyle.chatColor(12));
		assertEquals(0xFFFFFF, HitboxStyle.chatColor(15));
		assertEquals(HitboxStyle.NO_TEAM, HitboxStyle.chatColor(-1));
		assertEquals(HitboxStyle.NO_TEAM, HitboxStyle.chatColor(21));
		assertEquals(0x55FF55, HitboxStyle.prefixColor("\u00a7a"));
		assertEquals(0x55FFFF, HitboxStyle.prefixColor("\u00a7l[x]\u00a7b"));
		assertEquals(HitboxStyle.NO_TEAM, HitboxStyle.prefixColor("\u00a7lBold"));
		assertEquals(HitboxStyle.NO_TEAM, HitboxStyle.prefixColor(""));
		assertEquals(HitboxStyle.NO_TEAM, HitboxStyle.prefixColor(null));
		assertEquals(HitboxStyle.NO_TEAM, HitboxStyle.prefixColor("\u00a7"));
	}

	@Test
	void theHooksReadTheEntityBeingDrawn() {
		ClientConfig c = on();
		c.hitboxColorHostile = RED;
		c.hitboxLookLine = false;
		HitboxStyle.begin(c, Kind.HOSTILE, "zombie", HitboxStyle.NO_TEAM);
		assertTrue(HitboxStyle.drawing());
		assertEquals(RED, HitboxStyle.rgb());
		assertEquals(1f, HitboxStyle.red());
		assertEquals(0f, HitboxStyle.green());
		assertEquals(0f, HitboxStyle.blue());
		assertTrue(HitboxStyle.box() && HitboxStyle.eye());
		assertFalse(HitboxStyle.look());
		HitboxStyle.end();
		assertFalse(HitboxStyle.drawing());
		assertTrue(HitboxStyle.look());
		assertTrue(HitboxStyle.isWhite(1f, 1f, 1f));
		assertFalse(HitboxStyle.isWhite(1f, 0f, 1f));
		assertTrue(HitboxStyle.isRed(1f, 0f, 0f));
		assertFalse(HitboxStyle.isRed(1f, 0.25f, 1f));
	}
}
