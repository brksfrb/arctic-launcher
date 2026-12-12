package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.QuickMessage;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class CapsLockTest {
	@Test
	void aShortcutNeedsBothABindingAndFocus() {
		assertTrue(Context.SHORTCUTS.suppressToggle(true, true));
		assertFalse(Context.SHORTCUTS.suppressToggle(false, true));
		assertFalse(Context.SHORTCUTS.suppressToggle(true, false));
		assertFalse(Context.SHORTCUTS.suppressToggle(false, false));
	}

	@Test
	void textEntryPreservesTheToggleEvenWhenBound() {
		assertFalse(Context.TEXT.suppressToggle(true, true));
		assertFalse(Context.TEXT.suppressToggle(false, true));
		assertFalse(Context.TEXT.suppressToggle(true, false));
	}

	@Test
	void rebindCapturesCapsLockBeforeItHasABinding() {
		assertTrue(Context.REBIND.suppressToggle(false, true));
		assertTrue(Context.REBIND.suppressToggle(true, true));
		assertFalse(Context.REBIND.suppressToggle(false, false));
		assertFalse(Context.REBIND.suppressToggle(true, false));
	}

	@Test
	void theHookIsOnlyNeededForABindingOrCapture() {
		assertFalse(Context.SHORTCUTS.needsHook(false));
		assertFalse(Context.TEXT.needsHook(false));
		assertTrue(Context.REBIND.needsHook(false));
		assertTrue(Context.SHORTCUTS.needsHook(true));
		assertTrue(Context.TEXT.needsHook(true));
	}

	@Test
	void focusLossDiscardsQueuedPressesEvenAfterRefocus() {
		WindowsCapsLock.Delivery delivery = new WindowsCapsLock.Delivery();
		int before = delivery.generation();
		assertFalse(delivery.press(before, false, 1));
		assertEquals(0, delivery.invalidate());
		assertFalse(delivery.press(before, true, 1));
		assertTrue(delivery.press(delivery.generation(), true, 1));
		assertEquals(1, delivery.release(delivery.generation()));
	}

	@Test
	void altTabReleasesAHeldPressAndItsLateReleaseCannotAffectTheNextPress() {
		WindowsCapsLock.Delivery delivery = new WindowsCapsLock.Delivery();
		int before = delivery.generation();
		assertTrue(delivery.press(before, true, 1));
		assertFalse(delivery.press(before, true, 1));
		assertEquals(1, delivery.invalidate());
		int after = delivery.generation();
		assertTrue(delivery.press(after, true, 2));
		assertEquals(0, delivery.release(before));
		assertEquals(2, delivery.release(after));
		assertEquals(0, delivery.release(after));
	}

	@Test
	void lwjgl2EventsCarryTheirFocusGenerationIndependentlyOfTheWindowsClock() {
		long oldDown = WindowsCapsLock.legacyEventMillis(12, 0) * 1_000_000;
		long oldUp = WindowsCapsLock.legacyEventMillis(12, 1) * 1_000_000;
		long freshDown = WindowsCapsLock.legacyEventMillis(13, 2) * 1_000_000;
		assertEquals(12, WindowsCapsLock.legacyGeneration(oldDown));
		assertEquals(12, WindowsCapsLock.legacyGeneration(oldUp));
		assertEquals(13, WindowsCapsLock.legacyGeneration(freshDown));
		assertEquals(-1, WindowsCapsLock.legacyGeneration(-1_000_000L));
		assertEquals(-1, WindowsCapsLock.legacyGeneration(0xffff_ffffL * 1_000_000));
		assertTrue(oldDown != oldUp);
	}

	@Test
	void pendingCtrlFLeavesCapsLockInTheNativeQueueBehindIt() {
		WindowsCapsLock.InputOrder input = new WindowsCapsLock.InputOrder();
		assertTrue(input.suppress(Context.SHORTCUTS, true, true));
		input.searchKeyQueued();
		assertFalse(input.suppress(Context.SHORTCUTS, true, true));
		input.searchKeyProcessed();
		assertFalse(input.suppress(Context.TEXT, true, true));
		assertTrue(input.suppress(Context.SHORTCUTS, true, true));
	}

	@Test
	void physicalCapsLockAlreadyQueuedBehindAClickNeedsToggleRepairOnlyDuringCapture() {
		WindowsCapsLock.InputOrder input = new WindowsCapsLock.InputOrder();
		assertFalse(input.suppress(Context.SHORTCUTS, false, true));
		assertTrue(WindowsCapsLock.InputOrder.restoreCaptureToggle(Context.REBIND, true, true));
		assertFalse(WindowsCapsLock.InputOrder.restoreCaptureToggle(Context.REBIND, false, true));
		assertFalse(WindowsCapsLock.InputOrder.restoreCaptureToggle(Context.REBIND, true, false));
		assertFalse(WindowsCapsLock.InputOrder.restoreCaptureToggle(Context.TEXT, true, true));
	}

	@Test
	void theWindowsEntryPointDisablesItselfWithoutJna() throws Exception {
		URL core = WindowsCapsLock.class.getProtectionDomain().getCodeSource().getLocation();
		try (URLClassLoader withoutJna = new URLClassLoader(new URL[] { core }, null)) {
			String os = System.getProperty("os.name");
			Class<?> facade;
			try {
				System.setProperty("os.name", "Windows");
				facade = Class.forName(WindowsCapsLock.class.getName(), true, withoutJna);
			} finally {
				System.setProperty("os.name", os);
			}
			assertEquals(true, facade.getMethod("supported").invoke(null));
			Class<?> context = withoutJna.loadClass(Context.class.getName());
			Class<?> legacy = withoutJna.loadClass(WindowsCapsLock.LegacyKey.class.getName());
			facade.getMethod("update", long.class, context, boolean.class, boolean.class, Consumer.class, Runnable.class, legacy)
					.invoke(null, 1L, context.getField("SHORTCUTS").get(null), true, false, null, null, null);
			assertEquals(false, facade.getMethod("supported").invoke(null));
		}
	}

	@Test
	void rebindingsAreReadFromTheCurrentConfig() {
		ClientConfig config = new ClientConfig();
		assertFalse(CapsLock.configured(config));
		config.zoomKey = CapsLock.KEY;
		assertTrue(CapsLock.configured(config));
		config.zoomKey = "key.keyboard.c";
		assertFalse(CapsLock.configured(config));
		config.toggleKeys.put("sprint", CapsLock.KEY);
		assertTrue(CapsLock.configured(config));
		config.toggleKeys.clear();
		QuickMessage message = new QuickMessage();
		message.key = CapsLock.KEY;
		config.quickMessages.add(message);
		assertTrue(CapsLock.configured(config));
		message.key = "key.keyboard.f";
		assertFalse(CapsLock.configured(config));
	}
}
