package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.CapsLock;
import com.arcticlauncher.client.config.ClientConfig;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class FreelookTest extends CameraTest {
	private void look(boolean down) {
		key(config.freelookKey, down);
	}

	private void assertRestored(int original) {
		assertFalse(features.freelook());
		assertFalse(features.turn(10, 10));
		assertEquals(original, perspective);
		assertEquals(-1, previousPerspective);
	}

	@Test
	void oldConfigDefaultsToHoldAndToggleRoundTrips(@TempDir Path dir) throws Exception {
		Files.write(dir.resolve("arctic.json"), "{\"freelookKey\":\"key.keyboard.k\"}".getBytes(StandardCharsets.UTF_8));
		ClientConfig saved = ClientConfig.load(dir.toFile());
		assertEquals("key.keyboard.k", saved.freelookKey);
		assertEquals(0, saved.freelookMode);
		for (int mode : new int[] {ClientConfig.FREELOOK_TOGGLE, -1, 2}) {
			saved.freelookMode = mode;
			assertNull(saved.save());
			saved = ClientConfig.load(dir.toFile());
			assertEquals(mode == ClientConfig.FREELOOK_TOGGLE ? mode : 0, saved.freelookMode);
		}
	}

	@ParameterizedTest
	@ValueSource(ints = {0, ClientConfig.FREELOOK_TOGGLE})
	void missingCameraHooksDisableFreelookAndSnaplook(int mode) {
		freelookWorks = false;
		config.freelookMode = mode;
		look(true);
		assertRestored(2);
		look(false);
		key(MAIN, true);
		assertRestored(2);
		key(BACK, true);
		assertRestored(2);
	}

	@Test
	void holdStillResumesAfterAScreenAndEndsOnRelease() {
		assertEquals("key.keyboard.left.alt", config.freelookKey);
		look(true);
		assertTrue(features.turn(10, 10));
		tick(true);
		assertRestored(2);
		features.screenClosed();
		tick(false);
		assertTrue(features.turn(10, 10));
		look(false);
		assertRestored(2);
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1, 2})
	void toggleUsesOnePressPerHoldAndKeepsCameraAngles(int original) {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		perspective = original;
		look(true);
		assertEquals(1, perspective);
		assertTrue(features.turn(100, 100));
		look(true);
		look(false);
		assertTrue(features.freelook());
		assertEquals(50f, features.lookYaw());
		assertEquals(-5f, features.lookPitch());
		look(true);
		look(true);
		look(false);
		assertRestored(original);
		look(true);
		assertEquals(35f, features.lookYaw());
		assertEquals(-20f, features.lookPitch());
	}

	@ParameterizedTest
	@EnumSource(TickOrder.class)
	void perspectiveChangeExitsToggleAndRequiresANewPress(TickOrder order) {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		for (int original = 0; original < 3; original++) {
			perspective = original;
			look(true);
			assertTrue(features.freelook());
			tickWithVanillaPerspectiveChange(order);
			assertRestored(original);
			look(true);
			assertRestored(original);
			look(false);
		}
	}

	@Test
	void openingAScreenAfterInputAlsoEndsTheToggle() {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		look(true);
		features.beginCameraTick();
		features.tick(false);
		screenOpen = true;
		features.finishCameraTick(true);
		assertRestored(2);
		tick(false);
		assertRestored(2);
	}

	@ParameterizedTest
	@ValueSource(strings = {"key.keyboard.left.alt", "key.mouse.4", CapsLock.KEY})
	void guiCancelsAndDoesNotQueueAPress(String bind) {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		config.freelookKey = bind;
		look(true);
		look(false);
		tick(true);
		assertRestored(2);
		typing = true;
		keys.add(bind);
		tick(true);
		typing = false;
		tick(false);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.freelook());
	}

	@Test
	void keyThatClosesChatBetweenPollsCannotToggleFreelook() {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		config.freelookKey = "key.keyboard.enter";
		tick(true);
		keys.add(config.freelookKey);
		screenOpen = false;
		features.screenClosed();
		tick(false);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.turn(10, 10));
	}

	@Test
	void disabledAndModeChangesCancelEvenWhileHeld() {
		look(true);
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		look(true);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.freelook());
		config.freelookEnabled = false;
		tick(false);
		assertRestored(2);
		config.freelookEnabled = true;
		tick(false);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.freelook());
		config.freelookMode = 0;
		look(true);
		look(true);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.freelook());
	}

	@Test
	void switchingToHoldInSettingsWaitsForKeyRelease() {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		look(true);
		tick(true);
		config.freelookMode = 0;
		tick(true);
		tick(false);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.turn(10, 10));
	}

	@Test
	void perspectiveChangeBetweenTicksAlsoExitsToggle() {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		look(true);
		look(false);
		perspective = 0;
		tick(false);
		assertRestored(2);
	}

	@Test
	void deathRespawnAndWorldReplacementCancelEvenWithoutAMenu() {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		look(true);
		dead = true;
		tick(false);
		assertRestored(2);
		look(false);
		look(true);
		dead = false;
		tick(false);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.freelook());
		player = new Object(); // Immediate respawn, same UUID.
		tick(false);
		assertRestored(2);
		look(false);
		look(true);
		assertTrue(features.freelook());
		world = new Object(); // Dimension change on the same connection.
		tick(false);
		assertRestored(2);
	}

	@Test
	void skippedGameplayClearsToggleAndTracksKeysUntilRejoin() {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		look(true);
		look(false);
		features.finishCameraTick(false);
		assertRestored(2);
		keys.add(config.freelookKey);
		features.finishCameraTick(false);
		tick(false);
		assertRestored(2);
	}

	@ParameterizedTest
	@ValueSource(strings = {MAIN, BACK})
	void takesOverFromSnaplookToggleWithoutRearmingIt(String snapKey) {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		key(snapKey, true);
		key(snapKey, false);
		assertEquals(1, perspective);
		look(true);
		look(false);
		assertTrue(features.turn(10, 10));
		key(snapKey, true);
		look(true);
		assertRestored(2);
	}

	@Test
	void handsBackToHeldSnaplookAndPlayingEmoteBeforeRestoring() {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		emotePlaying = true;
		tick(false);
		key(BACK, true);
		look(true);
		look(false);
		assertTrue(features.turn(10, 10));
		look(true);
		assertFalse(features.turn(10, 10));
		assertEquals(1, perspective);
		key(BACK, false);
		assertEquals(1, perspective);
		emotePlaying = false;
		tick(false);
		assertRestored(2);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void defaultFrontHoldAndEmoteShareTheViewAfterToggle(boolean releaseSnapFirst) {
		config.freelookMode = ClientConfig.FREELOOK_TOGGLE;
		config.snaplookBackKey = "key.keyboard.unknown";
		perspective = 0;
		emotePlaying = true;
		tick(false);
		look(true);
		look(false);
		key(MAIN, true);
		assertTrue(features.turn(10, 10));
		look(true);
		assertTrue(features.freelook());
		assertFalse(features.turn(10, 10));
		assertEquals(1, perspective);

		if (releaseSnapFirst) {
			key(MAIN, false);
		} else {
			emotePlaying = false;
			tick(false);
		}
		assertEquals(!releaseSnapFirst, features.freelook());
		assertEquals(1, perspective);
		emotePlaying = false;
		key(MAIN, false);
		assertRestored(0);
	}
}
