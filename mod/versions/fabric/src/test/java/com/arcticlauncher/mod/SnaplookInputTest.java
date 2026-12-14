package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class SnaplookInputTest {
	@Test
	void unsupportedAndMalformedNamesAreTreatedAsUnbound() {
		// Some versions load LWJGL in InputConstants' static initializer.
		Function<String, InputConstants.Key> lookup = name -> {
			if (name.equals("key.keyboard")) {
				throw new StringIndexOutOfBoundsException(name);
			}
			throw new IllegalArgumentException(name);
		};
		for (String name : new String[] {"key.keyboard.yen", "key.keyboard"}) {
			assertFalse(Compat.keyDown(name, lookup));
			assertEquals(name, Compat.keyLabel(name, lookup));
		}
	}

	@Test
	void aResolvedMiddleButtonStillPollsThroughTheAdapter() {
		int button = InputConstants.MOUSE_BUTTON_MIDDLE;
		InputConstants.Key middle = InputConstants.Type.MOUSE.getOrCreate(button);
		assertEquals("key.mouse.middle", middle.getName());
		try {
			Compat.mouseButton(button, true);
			assertTrue(Compat.keyDown(middle.getName(), name -> middle));
		} finally {
			Compat.mouseButton(button, false);
		}
		assertFalse(Compat.keyDown(middle.getName(), name -> middle));
	}
}
