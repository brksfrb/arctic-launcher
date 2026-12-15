package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.config.ClientConfig;

/**
 * Chat > Skip command confirmation (Minecraft 1.21.6+): which clicked commands may run without the
 * "Confirm Command Execution" screen. Only a command clicked in chat: Minecraft sends commands from books,
 * dialogs and anything else through the same check, and those keep their confirmation.
 */
public final class CommandConfirm {
	/** A click on a chat line is being handled right now (client thread only). */
	private static boolean chatClick;

	private CommandConfirm() {
	}

	/** The chat screen starts handling a click on a chat line. */
	public static void chatClickStart() {
		chatClick = true;
	}

	/** The chat screen is done with the click, whatever it did. */
	public static void chatClickEnd() {
		chatClick = false;
	}

	/**
	 * Whether the confirmation Minecraft is about to open can be skipped.
	 *
	 * @param returnsToChat the command returns to the chat screen afterwards, as every command clicked in chat does
	 */
	public static boolean skip(ClientConfig config, boolean returnsToChat) {
		return config != null && config.chatSkipCommandConfirm && chatClick && returnsToChat;
	}
}
