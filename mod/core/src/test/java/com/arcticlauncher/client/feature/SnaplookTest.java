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
import org.junit.jupiter.params.provider.ValueSource;

class SnaplookTest {
	private static final String MAIN = "key.keyboard.g";
	private static final String BACK = "key.keyboard.h";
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
					if (name.equals("setThirdPerson")) {
						if ((boolean) args[0]) {
							if (previousPerspective < 0) {
								previousPerspective = perspective;
							}
							perspective = 1;
						} else {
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
		features.tick(false);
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

	@Test
	void backToggleCorrectsVanillaPerspectiveChangesAndRestoresTheOriginalView() {
		perspective = 0;
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		key(BACK, true);
		key(BACK, false);
		assertEquals(1, perspective);
		perspective = 2; // F5 from rear third person
		features.tick(false);
		assertEquals(1, perspective);
		assertFalse(features.freelook());
		key(BACK, true);
		assertEquals(0, perspective);
	}

	@Test
	void freelookReappliesRearThirdPersonAfterAnEmotePerspectiveChange() {
		perspective = 0;
		emotePlaying = true;
		features.tick(false);
		assertEquals(1, perspective);
		perspective = 2; // An emote alone still lets F5 change the view.
		features.tick(false);
		assertEquals(2, perspective);
		features.simulate(false, true);
		features.tick(false);
		assertTrue(features.freelook());
		assertEquals(1, perspective);
		features.simulate(false, false);
		features.tick(false);
		assertFalse(features.freelook());
		assertEquals(1, perspective);
		emotePlaying = false;
		features.tick(false);
		assertEquals(0, perspective);
	}

	@Test
	void snaplookAndAnEmoteHandOffWithoutLosingTheOriginalView() {
		emotePlaying = true;
		features.tick(false);
		key(BACK, true);
		emotePlaying = false;
		features.tick(false);
		assertEquals(1, perspective);
		emotePlaying = true;
		features.tick(false);
		key(BACK, false);
		assertEquals(1, perspective);
		emotePlaying = false;
		features.tick(false);
		assertEquals(2, perspective);
	}

	@Test
	void changingSettingsCancelsTheViewEvenWithTheKeyStillDown() {
		key(MAIN, true);
		config.snaplookView = ClientConfig.SNAPLOOK_BACK;
		features.tick(false);
		assertEquals(2, perspective);
		features.tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
		assertFalse(features.freelook());
		config.snaplookMode = ClientConfig.SNAPLOOK_TOGGLE;
		features.tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void changingViewInSettingsRequiresReleasingTheHoldBeforeItCanReactivate(boolean tickBeforeClosing) {
		key(MAIN, true);
		features.tick(true);
		assertEquals(2, perspective);
		config.snaplookView = ClientConfig.SNAPLOOK_BACK;
		if (tickBeforeClosing) {
			features.tick(true);
		}
		features.tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
		assertFalse(features.freelook());
	}

	@Test
	void holdResumesAfterClosingAnUnchangedScreen() {
		key(MAIN, true);
		features.tick(true);
		assertEquals(2, perspective);
		features.tick(false);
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
		features.tick(true);
		typing = false;
		features.tick(false);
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
		features.tick(true);
		assertEquals(2, perspective);
		features.tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		features.simulate(false, true);
		features.tick(false);
		assertTrue(features.turn(10, 10));
		features.simulate(false, false);
		features.tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		config.snaplookEnabled = false;
		features.tick(false);
		assertEquals(2, perspective);
		config.snaplookEnabled = true;
		features.tick(false);
		assertEquals(2, perspective);
		key(MAIN, false);
		key(MAIN, true);
		assertEquals(1, perspective);
		features.stopSnaplook();
		assertEquals(2, perspective);
		features.tick(false);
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
		features.tick(false);
	}
}
