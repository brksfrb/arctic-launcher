package com.arcticlauncher.client;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.QuickMessage;

/** Caps Lock is a shortcut in normal input and an ordinary lock key while typing. */
public final class CapsLock {
	public static final String KEY = "key.keyboard.caps.lock";

	public enum Context {
		SHORTCUTS, TEXT, REBIND;

		public boolean needsHook(boolean bound) {
			return bound || this == REBIND;
		}

		public boolean suppressToggle(boolean bound, boolean focused) {
			return focused && this != TEXT && needsHook(bound);
		}
	}

	private CapsLock() {}

	/** The menu key is part of the game's Controls list. These binds are stored in Arctic's config. */
	public static boolean configured(ClientConfig config) {
		if (config == null) {
			return false;
		}
		if (KEY.equals(config.zoomKey) || KEY.equals(config.freelookKey) || KEY.equals(config.snaplookKey)
				|| KEY.equals(config.snaplookBackKey)
				|| KEY.equals(config.fullbrightKey) || KEY.equals(config.emoteKey) || KEY.equals(config.streamerKey)
				|| KEY.equals(config.waypointKey) || KEY.equals(config.stopwatchKey) || KEY.equals(config.voiceKey)
				|| KEY.equals(config.inventorySortKey) || KEY.equals(config.slotLockKey) || KEY.equals(config.shulkerPeekKey)
				|| KEY.equals(config.shulkerPeekFullKey) || KEY.equals(config.lightKey) || KEY.equals(config.distanceTargetKey) || KEY.equals(config.distanceFeetKey) || KEY.equals(config.distanceClearKey) || KEY.equals(config.replayKey) || KEY.equals(config.hiresScreenshotKey)
				|| KEY.equals(config.replayRecordKey) || config.toggleKeys.containsValue(KEY)) {
			return true;
		}
		for (QuickMessage message : config.quickMessages) {
			if (message != null && KEY.equals(message.key)) {
				return true;
			}
		}
		return false;
	}
}
