package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.Features;
import com.mojang.blaze3d.platform.InputConstants;
import org.junit.jupiter.api.Test;

class SnaplookInputTest {
	@Test
	void unsupportedBindingsAreSafeWithoutAGameWindow() {
		FabricPlatform platform = new FabricPlatform();
		ClientConfig config = new ClientConfig();
		config.snaplookKey = "key.keyboard.yen";
		config.snaplookBackKey = "key.keyboard.arctic.invalid";
		new Features(platform, config).stopSnaplook();
		assertFalse(platform.isKeyDown(config.snaplookKey));
		assertFalse(platform.isKeyDown(config.snaplookBackKey));
		assertEquals(config.snaplookKey, platform.keyLabel(config.snaplookKey));
	}

	@Test
	void aConfiguredMiddleButtonStillPollsThroughTheAdapter() {
		FabricPlatform platform = new FabricPlatform();
		try {
			Compat.mouseButton(InputConstants.MOUSE_BUTTON_MIDDLE, true);
			assertTrue(platform.isKeyDown("key.mouse.middle"));
		} finally {
			Compat.mouseButton(InputConstants.MOUSE_BUTTON_MIDDLE, false);
		}
		assertFalse(platform.isKeyDown("key.mouse.middle"));
	}
}
