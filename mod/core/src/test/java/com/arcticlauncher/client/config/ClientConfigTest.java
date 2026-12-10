package com.arcticlauncher.client.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Shared config defaults, migrations and persistence. */
class ClientConfigTest {
	@TempDir Path dir;

	private ClientConfig load(String json) throws Exception {
		Files.write(dir.resolve("arctic.json"), json.getBytes(StandardCharsets.UTF_8));
		return ClientConfig.load(dir.toFile());
	}

	@Test
	void tileSizeDefaultsToBigAndMigratesTheOldMediumDefaultOnce() throws Exception {
		assertEquals(ClientConfig.TILE_BIG, ClientConfig.load(dir.toFile()).modTileSize);
		assertEquals(ClientConfig.TILE_BIG, load("{}").modTileSize);
		// Saved while Medium was the default: can't tell a pick from the default, so Big once.
		assertEquals(ClientConfig.TILE_BIG, load("{\"modTileSize\":1}").modTileSize);
		// Small could only have been picked: kept.
		assertEquals(0, load("{\"modTileSize\":0}").modTileSize);
		ClientConfig c = load("{\"modTileSize\":1}");
		c.pickTileSize(ClientConfig.TILE_MEDIUM);
		assertEquals(null, c.save());
		ClientConfig again = ClientConfig.load(dir.toFile());
		assertEquals(ClientConfig.TILE_MEDIUM, again.modTileSize);
		assertTrue(again.modTileSizeChosen);
		assertEquals(ClientConfig.TILE_BIG, load("{\"modTileSize\":9}").modTileSize);
	}

	@Test
	void chatCopyDefaultsOnForOldConfigsAndPersistsOff() throws Exception {
		assertTrue(ClientConfig.load(dir.toFile()).chatCopy);
		ClientConfig c = load("{}");
		assertTrue(c.chatCopy);
		c.chatCopy = false;
		assertEquals(null, c.save());
		assertFalse(ClientConfig.load(dir.toFile()).chatCopy);
	}

	@Test
	void offlineFriendsDefaultOnForOldConfigsAndPersistOff() throws Exception {
		assertTrue(new ClientConfig().allowOfflineFriends);
		assertTrue(ClientConfig.load(dir.toFile()).allowOfflineFriends);
		ClientConfig c = load("{}");
		assertTrue(c.allowOfflineFriends);
		c.allowOfflineFriends = false;
		assertEquals(null, c.save());
		assertFalse(ClientConfig.load(dir.toFile()).allowOfflineFriends);
	}

	@Test
	void replayAndReplayVideoStartOffForNewConfigs() throws Exception {
		ClientConfig fresh = new ClientConfig();
		assertFalse(fresh.replayEnabled);
		assertFalse(fresh.replayVideoEnabled);
		ClientConfig loaded = ClientConfig.load(dir.toFile());
		assertFalse(loaded.replayEnabled);
		assertFalse(loaded.replayVideoEnabled);
		ClientConfig missing = load("{}");
		assertFalse(missing.replayEnabled);
		assertFalse(missing.replayVideoEnabled);
	}

	@Test
	void savedReplayChoicesAreKept() throws Exception {
		ClientConfig on = load("{\"replayEnabled\":true,\"replayVideoEnabled\":true}");
		assertTrue(on.replayEnabled);
		assertTrue(on.replayVideoEnabled);
		ClientConfig mixed = load("{\"replayEnabled\":true,\"replayVideoEnabled\":false}");
		assertTrue(mixed.replayEnabled);
		assertFalse(mixed.replayVideoEnabled);
	}

	@Test
	void aNewConfigStartsWithTheTileOff() {
		ClientConfig c = ClientConfig.load(dir.toFile());
		assertFalse(c.combatFeedback);
	}

	@Test
	void anOldFileTurnsTheTileOnWhenAnyPartWasInUse() throws Exception {
		assertTrue(load("{\"hitMarker\":true}").combatFeedback);
		assertTrue(load("{\"hitSound\":2}").combatFeedback);
		assertTrue(load("{\"killSound\":1}").combatFeedback);
		assertTrue(load("{\"lowHealthWarning\":true}").combatFeedback);
	}

	@Test
	void anOldFileWithNothingOnLeavesTheTileOff() throws Exception {
		assertFalse(load("{}").combatFeedback);
	}

	@Test
	void aSavedOffTileStaysOffEvenIfASubOptionIsOn() throws Exception {
		ClientConfig c = load("{\"combatFeedback\":false,\"hitMarker\":true,\"hitSound\":3,\"lowHealthWarning\":true}");
		assertFalse(c.combatFeedback);
		assertTrue(c.hitMarker);
	}

	@Test
	void migrationIsWrittenSoTheNextLoadKeepsAnExplicitOff() throws Exception {
		ClientConfig c = load("{\"hitSound\":1}");
		assertTrue(c.combatFeedback);
		c.combatFeedback = false;
		assertEquals(null, c.save());
		ClientConfig again = ClientConfig.load(dir.toFile());
		assertFalse(again.combatFeedback);
		assertEquals(1, again.hitSound);
	}
	@Test
	void controllerDefaultsOffWithoutAFile() {
		assertFalse(new ClientConfig().controller.enabled);
		assertFalse(ClientConfig.load(dir.toFile()).controller.enabled);
	}

	@Test
	void oldControllerDefaultMigratesOnceAndMenuChoicesPersist() throws Exception {
		ClientConfig c = load("{\"controller\":{\"enabled\":true,\"lookSpeed\":5,\"cursorSpeed\":5,\"invertY\":false}}");
		assertFalse(c.controller.enabled);
		assertTrue(c.controller.enabledConfigured);
		c.controller.migrateDefaults();
		assertFalse(c.controller.enabled);
		assertEquals(null, c.save());
		c = ClientConfig.load(dir.toFile());
		assertFalse(c.controller.enabled);
		c.controller.setEnabled(true);
		assertEquals(null, c.save());
		c = ClientConfig.load(dir.toFile());
		assertTrue(c.controller.enabled);
		c.controller.migrateDefaults();
		assertTrue(c.controller.enabled);
		c.controller.setEnabled(false);
		assertEquals(null, c.save());
		assertFalse(ClientConfig.load(dir.toFile()).controller.enabled);
	}

	@Test
	void oldDisabledControllerStaysOffEvenWithCustomSpeeds() throws Exception {
		for (String extra : new String[] {"", ",\"lookSpeed\":8"}) {
			ClientConfig c = load("{\"controller\":{\"enabled\":false" + extra + "}}");
			assertFalse(c.controller.enabled);
			assertEquals(null, c.save());
			assertFalse(ClientConfig.load(dir.toFile()).controller.enabled);
		}
	}

	@Test
	void eachOldControllerCustomizationPreservesEnabledAcrossRestarts() throws Exception {
		for (String custom : new String[] {"\"lookSpeed\":6", "\"cursorSpeed\":4", "\"invertY\":true"}) {
			ClientConfig c = load("{\"controller\":{\"enabled\":true," + custom + "}}");
			assertTrue(c.controller.enabled);
			assertTrue(c.controller.enabledConfigured);
			assertEquals(null, c.save());
			c = ClientConfig.load(dir.toFile());
			assertTrue(c.controller.enabled);
			// A migrated user may later restore factory speeds without losing their choice.
			c.controller.lookSpeed = 5;
			c.controller.cursorSpeed = 5;
			c.controller.invertY = false;
			assertEquals(null, c.save());
			assertTrue(ClientConfig.load(dir.toFile()).controller.enabled);
		}
	}


	@Test
	void toggleKeysLoadEmptyFromAnOldFileAndPersist() throws Exception {
		assertTrue(load("{}").toggleKeys.isEmpty());
		assertTrue(load("{\"toggleKeys\":null}").toggleKeys.isEmpty());
		ClientConfig c = load("{}");
		c.toggleKeys.put("connected-glass", "key.keyboard.j");
		assertEquals(null, c.save());
		assertEquals("key.keyboard.j", ClientConfig.load(dir.toFile()).toggleKeys.get("connected-glass"));
	}

	@Test
	void lightReadoutUsersGetTheGroundOverlayOnceAndF7() throws Exception {
		// Had the Light readout on: the ground overlay comes on, and the unbound key becomes F7.
		ClientConfig c = load("{\"hudVersion\": 2, \"hud\": {\"light\": {\"enabled\": true}}, \"lightKey\": \"key.keyboard.unknown\"}");
		assertTrue(c.lightOverlay);
		assertEquals("key.keyboard.f7", c.lightKey);
		assertTrue(c.lightMigrated);
		// Turned off afterwards: stays off.
		c.lightOverlay = false;
		assertEquals(null, c.save());
		assertFalse(ClientConfig.load(dir.toFile()).lightOverlay);
		// Readout off (or never used): the overlay stays off; a key of their own is kept.
		ClientConfig other = load("{\"hudVersion\": 2, \"hud\": {\"light\": {\"enabled\": false}}, \"lightKey\": \"key.keyboard.l\"}");
		assertFalse(other.lightOverlay);
		assertEquals("key.keyboard.l", other.lightKey);
		ClientConfig fresh = load("{}");
		assertFalse(fresh.lightOverlay);
		assertEquals("key.keyboard.f7", fresh.lightKey);
		assertEquals(16, fresh.lightRange);
		assertEquals(12, fresh.lightVertical);
		assertEquals(40, fresh.lightCarpetAlpha);
		// Ranges from the old 4 - 32 slider land on the nearest offered one; unknown styles and opacities are clamped.
		ClientConfig odd = load("{\"lightRange\": 4, \"lightVertical\": 100, \"lightStyle\": 9, \"lightCarpetAlpha\": 0}");
		assertEquals(8, odd.lightRange);
		assertEquals(32, odd.lightVertical);
		assertEquals(4, odd.lightStyle);
		assertEquals(10, odd.lightCarpetAlpha);
		assertEquals(32, load("{\"lightRange\": 30}").lightRange);
	}

	@Test
	void zoomOptionsDefaultForOldConfigsAndAreClamped() throws Exception {
		ClientConfig old = load("{}");
		assertEquals(4f, old.zoomLevel);
		assertEquals(20, old.zoomScrollPercent);
		ClientConfig wild = load("{\"zoomLevel\":500,\"zoomScrollPercent\":-4}");
		assertEquals(30f, wild.zoomLevel);
		assertEquals(ClientConfig.ZOOM_SCROLL_MIN, wild.zoomScrollPercent);
		ClientConfig low = load("{\"zoomLevel\":0,\"zoomScrollPercent\":900}");
		assertEquals(2f, low.zoomLevel);
		assertEquals(ClientConfig.ZOOM_SCROLL_MAX, low.zoomScrollPercent);
	}

	@Test
	void oldDiamondOnlySwitchBecomesTheDiamondAndNetheriteTiers() throws Exception {
		ClientConfig c = load("{\"durabilityDiamondOnly\":true}");
		assertFalse(c.durabilityDiamondOnly);
		assertEquals(java.util.Arrays.asList("diamond", "netherite"), c.durabilityTiers);
		assertTrue(c.durabilityTypes.isEmpty());
		assertEquals(null, c.save());
		ClientConfig again = ClientConfig.load(dir.toFile());
		assertEquals(java.util.Arrays.asList("diamond", "netherite"), again.durabilityTiers);
		assertFalse(again.durabilityDiamondOnly);
		ClientConfig off = load("{\"durabilityDiamondOnly\":false,\"durabilityTiers\":null,\"durabilityMode\":7}");
		assertTrue(off.durabilityTiers.isEmpty(), "a null list from a hand-edited file is empty");
		assertEquals(0, off.durabilityMode);
	}

	@Test
	void removedKeysInOldConfigsAreIgnoredAndTheFileIsKept() throws Exception {
		ClientConfig c = load("{\"ignoreMojangServerBlocklist\":false,\"modTileSize\":0}");
		assertEquals(0, c.modTileSize);
		assertTrue(Files.exists(dir.resolve("arctic.json")), "the old config file is kept");
		try (java.util.stream.Stream<Path> files = Files.list(dir)) {
			assertFalse(files.anyMatch(f -> f.getFileName().toString().contains("corrupt")));
		}
	}

	@Test
	void playerMenuStartsOnWithMiddleClickAndTheExampleActions() throws Exception {
		for (ClientConfig c : new ClientConfig[] {new ClientConfig(), ClientConfig.load(dir.toFile()), load("{}"), load("{\"chatCopy\":false}")}) {
			assertTrue(c.playerMenu);
			assertEquals("key.mouse.middle", c.playerMenuKey);
			assertEquals(3, c.playerActions.size());
			assertEquals("/msg {player} hi", c.playerActions.get(0).command);
			assertEquals("/tpa {player}", c.playerActions.get(1).command);
			assertEquals("/party invite {player}", c.playerActions.get(2).command);
		}
	}

	@Test
	void playerActionsAreSavedInOrderAndLoadedBack() throws Exception {
		ClientConfig c = load("{}");
		c.playerMenu = false;
		c.playerMenuKey = "key.keyboard.g";
		c.playerActions.remove(0);
		c.playerActions.add(0, new PlayerAction("Duel", "/duel {player}"));
		c.playerActions.add(new PlayerAction("", "/trade {player}"));
		java.util.Collections.swap(c.playerActions, 1, 2);
		assertEquals(null, c.save());
		ClientConfig back = ClientConfig.load(dir.toFile());
		assertFalse(back.playerMenu);
		assertEquals("key.keyboard.g", back.playerMenuKey);
		assertEquals(4, back.playerActions.size());
		assertEquals("Duel", back.playerActions.get(0).label);
		assertEquals("/duel {player}", back.playerActions.get(0).command);
		assertEquals("/party invite {player}", back.playerActions.get(1).command);
		assertEquals("/tpa {player}", back.playerActions.get(2).command);
		assertEquals("", back.playerActions.get(3).label);
		assertEquals("/trade {player}", back.playerActions.get(3).command);
	}

	@Test
	void deletedPlayerActionsStayDeleted() throws Exception {
		ClientConfig c = load("{}");
		c.playerActions.clear();
		assertEquals(null, c.save());
		assertTrue(new String(Files.readAllBytes(dir.resolve("arctic.json")), StandardCharsets.UTF_8).contains("\"playerActions\": []"));
		assertTrue(ClientConfig.load(dir.toFile()).playerActions.isEmpty());
		// The emptied list survives another save and load too.
		ClientConfig again = ClientConfig.load(dir.toFile());
		assertEquals(null, again.save());
		assertTrue(ClientConfig.load(dir.toFile()).playerActions.isEmpty());
	}

	@Test
	void damagedPlayerMenuSettingsAreRepairedOnLoad() throws Exception {
		ClientConfig c = load("{\"playerMenuKey\":null,\"playerActions\":[null,{\"label\":null,\"command\":\"/tpa {player}\"},{\"label\":\"Empty\"}]}");
		assertEquals("key.mouse.middle", c.playerMenuKey);
		assertEquals(2, c.playerActions.size());
		assertEquals("", c.playerActions.get(0).label);
		assertEquals("/tpa {player}", c.playerActions.get(0).command);
		assertEquals("Empty", c.playerActions.get(1).label);
		assertEquals("", c.playerActions.get(1).command);
		ClientConfig gone = load("{\"playerActions\":null}");
		assertEquals(3, gone.playerActions.size());
	}

	@Test
	void cheapWinsSettingsDefaultAndSurviveAnOldFile() throws Exception {
		ClientConfig old = load("{\"clearChatKey\":null}");
		assertEquals("key.keyboard.unknown", old.clearChatKey);
		assertFalse(old.menuBlur);
		assertTrue(old.pickupEnchants);
		old.clearChatKey = "key.keyboard.k";
		old.menuBlur = true;
		old.menuBlurStrength = 8;
		old.pickupEnchants = false;
		assertEquals(null, old.save());
		ClientConfig back = ClientConfig.load(dir.toFile());
		assertEquals("key.keyboard.k", back.clearChatKey);
		assertTrue(back.menuBlur);
		assertEquals(8, back.menuBlurStrength);
		assertFalse(back.pickupEnchants);
	}
}
