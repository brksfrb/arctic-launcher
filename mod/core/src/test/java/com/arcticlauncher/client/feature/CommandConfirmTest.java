package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CommandConfirmTest {
	private static ClientConfig config(boolean skip) {
		ClientConfig config = new ClientConfig();
		config.chatSkipCommandConfirm = skip;
		return config;
	}

	@AfterEach
	void reset() {
		CommandConfirm.chatClickEnd();
	}

	@Test
	void chatClickSkipsWhenTheSettingIsOn() {
		CommandConfirm.chatClickStart();
		assertTrue(CommandConfirm.skip(config(true), true));
	}

	@Test
	void settingOffKeepsTheConfirmation() {
		CommandConfirm.chatClickStart();
		assertFalse(CommandConfirm.skip(config(false), true));
		assertFalse(CommandConfirm.skip(null, true));
	}

	/** A book or dialog command is not sent from inside a chat click: it keeps its confirmation. */
	@Test
	void commandsFromOutsideAChatClickKeepTheConfirmation() {
		assertFalse(CommandConfirm.skip(config(true), false));
		// A dialog opened from chat returns to the chat screen, but its buttons are not chat clicks.
		assertFalse(CommandConfirm.skip(config(true), true));
	}

	@Test
	void aFinishedChatClickNoLongerSkips() {
		CommandConfirm.chatClickStart();
		CommandConfirm.chatClickEnd();
		assertFalse(CommandConfirm.skip(config(true), true));
	}

	/** A command sent during a chat click that does not return to chat did not come from the chat line. */
	@Test
	void chatClickThatDoesNotReturnToChatKeepsTheConfirmation() {
		CommandConfirm.chatClickStart();
		assertFalse(CommandConfirm.skip(config(true), false));
	}
}
