package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.QuickMessage;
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
