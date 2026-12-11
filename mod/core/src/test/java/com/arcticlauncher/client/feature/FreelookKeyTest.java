package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Exercise the named-key path through Platform.isKeyDown, rather than Features.simulate. */
class FreelookKeyTest {
	private final ClientConfig config = new ClientConfig();
	private final Set<String> held = new HashSet<>();
	private boolean thirdPerson;
	private String server = "Singleplayer";
	private final Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
			new Class<?>[]{Platform.class}, (proxy, method, args) -> {
		switch (method.getName()) {
			case "hasFeatures": case "freelookWorks": return true;
			case "isKeyDown": return held.contains(args[0]);
			case "position": return new double[]{0, 64, 0, 35, 12};
			case "server": return server;
			case "setThirdPerson": thirdPerson = (Boolean) args[0]; return null;
		}
		if (method.getReturnType() == boolean.class) return false;
		if (method.getReturnType() == int.class) return 0;
		if (method.getReturnType() == long.class) return 0L;
		if (method.getReturnType() == float.class) return 0f;
		if (method.getReturnType() == double.class) return 0d;
		return null;
	});
	private final Features features = new Features(platform, config);

	@Test void defaultAltStartsOnFirstTickAndReleaseRestoresView() {
		assertEquals("key.keyboard.left.alt", config.freelookKey);
		assertEquals(config.freelookKey, config.slotLockKey);
		assertEquals(config.freelookKey, config.shulkerPeekFullKey);
		held.add(config.freelookKey);
		features.tick(false);
		assertTrue(features.freelook());
		assertTrue(thirdPerson);
		assertEquals(35f, features.lookYaw());
		assertEquals(12f, features.lookPitch());
		assertTrue(features.turn(10, 5));
		held.clear();
		features.tick(false);
		assertFalse(features.freelook());
		assertFalse(thirdPerson);
		assertFalse(features.turn(10, 5));
	}

	@Test void openScreenBlocksAltAndClosingScreenWhileHeldStartsLook() {
		held.add(config.freelookKey);
		features.tick(true);
		assertFalse(features.freelook());
		features.tick(false);
		assertTrue(features.freelook());
		features.tick(true);
		assertFalse(features.freelook());
	}

	@Test void reboundKeyAndZoomCanBeHeldTogether() {
		config.zoomAnimation = 0;
		config.freelookKey = "key.keyboard.right.alt";
		held.add("key.keyboard.left.alt");
		features.tick(false);
		assertFalse(features.freelook());
		held.add(config.freelookKey);
		held.add(config.zoomKey);
		features.tick(false);
		assertTrue(features.freelook());
		features.fovMultiplier();
		assertTrue(features.sensitivityMultiplier() < 1);
	}

	@Test void serverRuleStillBlocksFreelook() {
		server = "mc.hypixel.net:25565";
		held.add(config.freelookKey);
		features.tick(false);
		assertFalse(features.freelook());
		assertFalse(thirdPerson);
	}

	@Test void disabledSettingBlocksAltUntilEnabled() {
		held.add(config.freelookKey);
		config.freelookEnabled = false;
		features.tick(false);
		assertFalse(features.freelook());
		config.freelookEnabled = true;
		features.tick(false);
		assertTrue(features.freelook());
	}

	@Test void freelookTakesPriorityOverSnaplookOnTheSameKey() {
		config.snaplookEnabled = true;
		config.snaplookKey = config.freelookKey;
		held.add(config.freelookKey);
		features.tick(false);
		assertTrue(features.turn(10, 5));
		assertTrue(thirdPerson);
	}

	@Test void snaplookStillWorksWithItsOwnKey() {
		config.snaplookEnabled = true;
		config.snaplookKey = "key.keyboard.v";
		held.add(config.snaplookKey);
		features.tick(false);
		assertTrue(features.freelook());
		assertTrue(thirdPerson);
		assertEquals(215f, features.lookYaw());
		assertFalse(features.turn(10, 5));
		held.clear();
		features.tick(false);
		assertFalse(features.freelook());
		assertFalse(thirdPerson);
	}
}
