//#if MC >= 1.14
// i18n-ignore-file: debug log text only, never shown in the game.
package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.ScreenCloseLog;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/**
 * DEBUG ONLY (fix/263-screen-autoclose): logs, with a stack trace, a screen closed within a second of
 * opening or closed/replaced while the server's open/close-screen packets are handled. See
 * {@link ScreenCloseLog}. Only reads state: never changes the screen, the packets or what is sent.
 */
public final class ScreenCloseDebug {
	private ScreenCloseDebug() {}

	/** Gui/Minecraft.setScreen is about to run with {@code next}. */
	public static void before(Screen next) {
		try {
			Screen from = Compat.screen();
			if (from == next) {
				return;
			}
			String line = ScreenCloseLog.INSTANCE.changing(from, next == null ? null : next.getClass().getName(),
					System.currentTimeMillis());
			if (line != null) {
				ArcticMod.LOG.warn(line + "; " + state(), new Throwable("screen-close stack")); // i18n-ignore
			}
		} catch (Throwable t) {
			// Debug logging must never break opening or closing a screen.
		}
	}

	/** Gui/Minecraft.setScreen has run. */
	public static void after() {
		try {
			Screen now = Compat.screen();
			ScreenCloseLog.INSTANCE.shown(now, now == null ? null : now.getClass().getName(), System.currentTimeMillis());
		} catch (Throwable t) {
			// As above.
		}
	}

	public static void packetStart(String description) {
		try {
			if (Minecraft.getInstance().isSameThread()) {
				ScreenCloseLog.INSTANCE.packetStart(description, System.currentTimeMillis());
			}
		} catch (Throwable t) {
			// As above.
		}
	}

	public static void packetEnd() {
		try {
			if (Minecraft.getInstance().isSameThread()) {
				ScreenCloseLog.INSTANCE.packetEnd();
			}
		} catch (Throwable t) {
			// As above.
		}
	}

	/** The open container's id, to compare with a close packet's (-1: no player). */
	public static int openContainerId() {
		Minecraft mc = Minecraft.getInstance();
		return mc.player == null || mc.player.containerMenu == null ? -1 : mc.player.containerMenu.containerId;
	}

	/** Keys that could close a screen if stuck, the window's focus, and the controller. */
	private static String state() {
		Minecraft mc = Minecraft.getInstance();
		StringBuilder s = new StringBuilder("keys down:");
		key(s, "escape", "key.keyboard.escape");
		key(s, "arcticMenu", MenuKeyMapping.key());
		key(s, "chat", mc.options.keyChat.saveString());
		key(s, "inventory", mc.options.keyInventory.saveString());
		s.append(" chatMapping=").append(mc.options.keyChat.isDown());
		s.append(" inventoryMapping=").append(mc.options.keyInventory.isDown());
		com.arcticlauncher.client.config.ClientConfig c = ArcticClient.config();
		if (c != null) {
			key(s, "emote", c.emoteKey);
			s.append("; controller=").append(c.controller == null || !c.controller.enabled ? "off"
					: ArcticClient.controller().connected() ? "on+connected" : "on");
			s.append(" portalScreens=").append(c.portalScreens);
		}
		s.append("; focused=").append(mc.isWindowActive());
		s.append(" mouseGrabbed=").append(mc.mouseHandler.isMouseGrabbed());
		s.append(" openContainerId=").append(openContainerId());
		s.append(" inWorld=").append(mc.level != null);
		return s.toString();
	}

	private static void key(StringBuilder s, String label, String name) {
		boolean down;
		try {
			down = name != null && Compat.keyDown(name);
		} catch (Throwable t) {
			s.append(' ').append(label).append("=?");
			return;
		}
		s.append(' ').append(label).append('=').append(down);
	}
}
//#endif
