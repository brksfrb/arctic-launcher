package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Freelook's invert settings reverse only the freelook camera, per axis. */
class FreelookInvertTest {
	@TempDir Path dir;
	private final ClientConfig config = new ClientConfig();
	private final Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
			new Class<?>[] {Platform.class}, (proxy, method, args) -> {
		String name = method.getName();
		if (name.equals("configDir")) return dir.resolve("config").toFile();
		if (name.equals("inWorld") || name.equals("hasFeatures") || name.equals("freelookWorks")) return true;
		if (name.equals("freelookPosition")) return new double[] {0, 0, 0, 0, 0};
		if (method.getReturnType() == boolean.class) return false;
		if (method.getReturnType() == int.class) return 0;
		if (method.getReturnType() == long.class) return 0L;
		if (method.getReturnType() == float.class) return 0f;
		if (method.getReturnType() == double.class) return 0d;
		return null;
	});
	private final Features features = new Features(platform, config);

	private void freelook() {
		features.simulate(false, true);
		features.tick(false);
		assertTrue(features.freelook());
	}

	@Test
	void offByDefaultAndNormalLookIsUntouched() {
		assertFalse(config.freelookInvertVertical);
		assertFalse(config.freelookInvertHorizontal);
		config.freelookInvertVertical = true;
		config.freelookInvertHorizontal = true;
		assertFalse(features.turn(10, 10), "not freelooking: the game turns the player as usual");
	}

	@Test
	void eachAxisReversesOnItsOwn() {
		freelook();
		float yaw = features.lookYaw();
		float pitch = features.lookPitch();
		features.turn(100, 50);
		float dyaw = features.lookYaw() - yaw;
		float dpitch = features.lookPitch() - pitch;
		assertTrue(dyaw > 0 && dpitch > 0);

		config.freelookInvertHorizontal = true;
		yaw = features.lookYaw();
		pitch = features.lookPitch();
		features.turn(100, 50);
		assertEquals(-dyaw, features.lookYaw() - yaw, 1e-4);
		assertEquals(dpitch, features.lookPitch() - pitch, 1e-4);

		config.freelookInvertHorizontal = false;
		config.freelookInvertVertical = true;
		yaw = features.lookYaw();
		pitch = features.lookPitch();
		features.turn(100, 50);
		assertEquals(dyaw, features.lookYaw() - yaw, 1e-4);
		assertEquals(-dpitch, features.lookPitch() - pitch, 1e-4);
	}

	@Test
	void settingsPersist() throws Exception {
		ClientConfig c = ClientConfig.load(dir.toFile());
		assertFalse(c.freelookInvertVertical);
		c.freelookInvertVertical = true;
		c.freelookInvertHorizontal = true;
		assertEquals(null, c.save());
		ClientConfig back = ClientConfig.load(dir.toFile());
		assertTrue(back.freelookInvertVertical);
		assertTrue(back.freelookInvertHorizontal);
		Files.delete(dir.resolve("arctic.json"));
	}
}
