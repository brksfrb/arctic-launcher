package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.CapsLock;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class SnaplookTest {
	private static final String MAIN = "key.keyboard.g";
	private static final String BACK = "key.keyboard.h";
	private enum TickOrder { FABRIC, LEGACY }

	private final Set<String> keys = new HashSet<>();
	private final ClientConfig config = new ClientConfig();
	private final Features features;
	private int perspective = 2;
	private int previousPerspective = -1;
	private boolean typing;
	private boolean emotePlaying;

	SnaplookTest() {
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					String name = method.getName();
					if (name.equals("hasFeatures") || name.equals("freelookWorks")) return true;
					if (name.equals("isKeyDown")) return keys.contains(args[0]) && !(typing && CapsLock.KEY.equals(args[0]));
					if (name.equals("physicalKeyDown")) return keys.contains(args[0]);
					if (name.equals("position")) return new double[] {0, 0, 0, 35, -20};
					if (name.equals("cameraPerspective")) return perspective;
					if (name.equals("holdThirdPerson")) {
						if (previousPerspective < 0) {
							previousPerspective = (int) args[0];
						}
						perspective = 1;
					}
					if (name.equals("setThirdPerson")) {
						if ((boolean) args[0]) {
							previousPerspective = perspective;
							perspective = 1;
						} else if (previousPerspective >= 0) {
							perspective = previousPerspective;
							previousPerspective = -1;
						}
					}
					if (method.getReturnType() == boolean.class) return false;
					if (method.getReturnType() == int.class) return 0;
					return null;
				});
		config.snaplookEnabled = true;
		config.snaplookKey = MAIN;
		config.snaplookBackKey = BACK;
		features = new Features(platform, config, () -> emotePlaying);
	}

	@Test
	void holdUsesTheFrontCameraAndBackKeyOverridesUntilReleased() {
		key(MAIN, true);
		assertTrue(features.freelook());
		assertEquals(215f, features.lookYaw());
		assertEquals(20f, features.lookPitch());
		assertFalse(features.turn(10, 10));
		key(BACK, true);
		assertEquals(1, perspective);
		assertFalse(features.freelook());
		key(BACK, false);
		assertTrue(features.freelook());
		key(MAIN, false);
		assertEquals(2, perspective);
		assertFalse(features.freelook());
	}

	@Test
	void toggleSwitchesViewsOnPressAndRestoresOriginalPerspective() {
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		key(MAIN, true);
		tick(false);
		assertTrue(features.freelook());
		key(MAIN, false);
		assertTrue(features.freelook());
		key(BACK, true);
		assertEquals(1, perspective);
		assertFalse(features.freelook());
		key(BACK, false);
		assertEquals(1, perspective);
		key(BACK, true);
		assertEquals(2, perspective);
	}

	@ParameterizedTest
	@CsvSource({"FABRIC, false", "FABRIC, true", "LEGACY, false", "LEGACY, true"})
	void toggleRestoresTheViewFromBeforeVanillaCyclesPerspective(TickOrder order, boolean back) {
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		String toggleKey = back ? BACK : MAIN;
		for (int originalPerspective = 0; originalPerspective < 3; originalPerspective++) {
			perspective = originalPerspective;
			keys.add(toggleKey);
			tickWithVanillaPerspectiveChange(order);
			assertEquals(1, perspective);
			assertEquals(!back, features.freelook());
			key(toggleKey, false);
			tickWithVanillaPerspectiveChange(order);
			assertEquals(1, perspective);
			assertEquals(!back, features.freelook());
			keys.add(toggleKey);
			tickWithVanillaPerspectiveChange(order);
			assertEquals(originalPerspective, perspective);
			assertFalse(features.freelook());
			key(toggleKey, false);
		}
	}

	@ParameterizedTest
	@EnumSource(TickOrder.class)
	void defaultFrontHoldStillLetsVanillaCyclePerspective(TickOrder order) {
		config.snaplookBackKey = "key.keyboard.unknown";
		perspective = 0;
		keys.add(MAIN);
		tickWithVanillaPerspectiveChange(order);
		assertEquals(order == TickOrder.FABRIC ? 2 : 1, perspective);
		assertTrue(features.freelook());
		key(MAIN, false);
		assertEquals(order == TickOrder.FABRIC ? 0 : 1, perspective);
	}

	@ParameterizedTest
	@EnumSource(TickOrder.class)
	void defaultFrontHoldRestoresTheViewChosenDuringAnEmote(TickOrder order) {
		config.snaplookBackKey = "key.keyboard.unknown";
		perspective = 0;
		emotePlaying = true;
		tick(false);
		assertEquals(1, perspective);
		tickWithVanillaPerspectiveChange(order);
		assertEquals(2, perspective);

		key(MAIN, true);
		assertTrue(features.freelook());
		assertEquals(1, perspective);
		key(MAIN, false);
		assertFalse(features.freelook());
		assertEquals(2, perspective);
		tick(false);
		assertEquals(2, perspective);
	}

	@Test
	void defaultFrontHoldWaitsForTheNextGameplayTickToEnd() {
		config.snaplookBackKey = "key.keyboard.unknown";
		key(MAIN, true);
		keys.remove(MAIN);
		features.finishCameraTick(false);
		assertEquals(1, perspective);
		assertTrue(features.freelook());
		tick(false);
		assertEquals(2, perspective);
		assertFalse(features.freelook());
	}

	@Test
	void freelookReappliesRearThirdPersonAfterAnEmotePerspectiveChange() {
		perspective = 0;
		emotePlaying = true;
		tick(false);
		assertEquals(1, perspective);
		perspective = 2; // An emote alone still lets F5 change the view.
		tick(false);
		assertEquals(2, perspective);
		features.simulate(false, true);
		tick(false);
		assertTrue(features.freelook());
		assertEquals(1, perspective);
		features.simulate(false, false);
		tick(false);
		assertFalse(features.freelook());
		assertEquals(1, perspective);
		emotePlaying = false;
		tick(false);
		assertEquals(0, perspective);
	}

	@Test
	void snaplookAndAnEmoteHandOffWithoutLosingTheOriginalView() {
		emotePlaying = true;
		tick(false);
		key(BACK, true);
		emotePlaying = false;
		tick(false);
		assertEquals(1, perspective);
		emotePlaying = true;
		tick(false);
		key(BACK, false);
		assertEquals(1, perspective);
		emotePlaying = false;
		tick(false);
		assertEquals(2, perspective);
	}

	@Test
	void emoteKeepsThirdPersonAfterBackHandsOffToFrontHold() {
		perspective = 0;
		emotePlaying = true;
		tick(false);
		assertEquals(1, perspective);

		keys.add(MAIN);
		key(BACK, true);
		assertFalse(features.freelook());
		assertEquals(1, perspective);
		key(BACK, false);
		assertTrue(features.freelook());
		assertEquals(1, perspective);
		key(MAIN, false);
		assertFalse(features.freelook());
		assertEquals(1, perspective);

		emotePlaying = false;
		tick(false);
		assertEquals(0, perspective);
	}

	@Test
	void freelookRestoresFirstPersonAfterTakingOverFromFrontHold() {
		perspective = 0;
		keys.add(MAIN);
		key(BACK, true);
		key(BACK, false);
		assertTrue(features.freelook());

		features.simulate(false, true);
		key(MAIN, false);
		assertTrue(features.turn(10, 10));
		assertEquals(1, perspective);

		features.simulate(false, false);
		tick(false);
		assertEquals(0, perspective);
	}

	@ParameterizedTest
	@ValueSource(strings = {MAIN, BACK})
	void endingGameplayRestoresSnaplookEvenWithAnEmoteStillPlaying(String key) {
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		emotePlaying = true;
		tick(false);
		key(key, true);
		assertEquals(1, perspective);

		features.finishCameraTick(false); // No gameplay tick on world exit or during playback.
		assertEquals(2, perspective);
		assertFalse(features.freelook());

		emotePlaying = false;
		tick(false);
		assertEquals(2, perspective);
	}

	@Test
	void changingSettingsCancelsTheViewEvenWithTheKeyStillDown() {
		key(MAIN, true);
		config.snaplookView = ClientConfig.SNAPLOOK_BACK;
		tick(false);
		assertEquals(2, perspective);
		tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
		assertFalse(features.freelook());
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void changingViewInSettingsRequiresReleasingTheHoldBeforeItCanReactivate(boolean tickBeforeClosing) {
		key(MAIN, true);
		tick(true);
		assertEquals(2, perspective);
		config.snaplookView = ClientConfig.SNAPLOOK_BACK;
		if (tickBeforeClosing) {
			tick(true);
		}
		tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
		assertFalse(features.freelook());
	}

	@Test
	void holdResumesAfterClosingAnUnchangedScreen() {
		key(MAIN, true);
		tick(true);
		assertEquals(2, perspective);
		tick(false);
		assertEquals(1, perspective);
		assertTrue(features.freelook());
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void capsLockHeldWhileClosingChatDoesNotToggleEitherBind(boolean backShortcut) {
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		if (backShortcut) {
			config.snaplookBackKey = CapsLock.KEY;
		} else {
			config.snaplookKey = CapsLock.KEY;
		}
		typing = true;
		keys.add(CapsLock.KEY);
		tick(true);
		typing = false;
		tick(false);
		assertEquals(2, perspective);
		key(CapsLock.KEY, false);
		key(CapsLock.KEY, true);
		assertEquals(1, perspective);
		assertEquals(!backShortcut, features.freelook());
	}

	@Test
	void interruptionsClearToggleAndRequireAFreshPress() {
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		key(MAIN, true);
		tick(true);
		assertEquals(2, perspective);
		tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		features.simulate(false, true);
		tick(false);
		assertTrue(features.turn(10, 10));
		features.simulate(false, false);
		tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		config.snaplookEnabled = false;
		tick(false);
		assertEquals(2, perspective);
		config.snaplookEnabled = true;
		tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
		features.finishCameraTick(false);
		assertEquals(2, perspective);
		tick(false);
		assertEquals(2, perspective);
	}

	@Test
	void configRoundTripsAndUnknownOptionsFallBackToDefaults(@TempDir Path dir) {
		ClientConfig saved = ClientConfig.load(dir.toFile());
		assertEquals(0, saved.snaplookView);
		assertEquals(0, saved.snaplookMode);
		assertEquals("key.keyboard.unknown", saved.snaplookBackKey);
		saved.snaplookView = ClientConfig.SNAPLOOK_BACK;
		saved.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		saved.snaplookBackKey = BACK;
		assertNull(saved.save());
		ClientConfig loaded = ClientConfig.load(dir.toFile());
		assertEquals(ClientConfig.SNAPLOOK_BACK, loaded.snaplookView);
		assertEquals(ClientConfig.SNAPLOOK_TOGGLE, loaded.snaplookMode);
		assertEquals(BACK, loaded.snaplookBackKey);
		loaded.snaplookView = -1;
		loaded.snaplookMode = 3;
		loaded.snaplookBackKey = null;
		assertNull(loaded.save());
		saved = ClientConfig.load(dir.toFile());
		assertEquals(0, saved.snaplookView);
		assertEquals(0, saved.snaplookMode);
		assertEquals("key.keyboard.unknown", saved.snaplookBackKey);
	}

	private void key(String key, boolean down) {
		if (down) keys.add(key);
		else keys.remove(key);
		tick(false);
	}

	private void tick(boolean screenOpen) {
		features.beginCameraTick();
		features.tick(screenOpen);
		features.finishCameraTick(true);
	}

	private void tickWithVanillaPerspectiveChange(TickOrder order) {
		features.beginCameraTick();
		if (order == TickOrder.FABRIC) {
			features.tick(false);
		}
		perspective = (perspective + 1) % 3;
		if (order == TickOrder.LEGACY) {
			features.tick(false);
		}
		features.finishCameraTick(true);
	}
}
