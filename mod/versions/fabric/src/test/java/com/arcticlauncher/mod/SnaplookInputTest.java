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

	@Test
	void beforeTheWindowExistsKeysGetThePlainNameWithoutAskingTheGame() {
		Function<String, InputConstants.Key> lookup = name -> {
			throw new AssertionError("GLFW is not up: nothing may be looked up for " + name);
		};
		assertEquals("RIGHT.SHIFT", Compat.keyLabel("key.keyboard.right.shift", lookup, false));
		assertEquals("F9", Compat.keyLabel("key.keyboard.f9", lookup, false));
		assertEquals("MIDDLE", Compat.keyLabel("key.mouse.middle", lookup, false));
		assertEquals("SOMETHING", Compat.keyLabel("something", lookup, false));
		assertEquals("", Compat.keyLabel(null, lookup, false));
	}

	@Test
	void onceTheWindowExistsKeysAreLookedUpAsBefore() {
		int[] asked = {0};
		Function<String, InputConstants.Key> lookup = name -> {
			asked[0]++;
			throw new IllegalArgumentException(name);
		};
		// An unknown name still comes back as it was, and the game was asked.
		assertEquals("key.keyboard.yen", Compat.keyLabel("key.keyboard.yen", lookup, true));
		assertEquals(1, asked[0]);
		assertEquals("key.keyboard.yen", Compat.keyLabel("key.keyboard.yen", lookup));
		assertEquals(2, asked[0]);
	}

	@Test
	void noWindowIsReadyInTheseTests() {
		assertFalse(Compat.windowReady());
	}
}
