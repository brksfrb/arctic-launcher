package com.arcticlauncher.legacy;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import net.minecraft.client.option.KeyBinding;
import org.lwjgl.input.Keyboard;

/**
 * Old-version bugs the game itself fixed later, fixed here the same way (written from the later game code):
 * the crosshair target lagging behind the mouse (fixed in 1.11), and on 1.8.9 a server's resource pack address
 * reaching other files, and held keys staying released after a screen closes (both fixed in 1.9).
 * Polarium's 1.8.9 build carries the same three; with one that does, these stay off.
 */
public final class LegacyVanillaFixes {
	private static final String LEVEL = "level://";
	private static final String WORLD_PACK = "/resources.zip";
	private static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
	private static final boolean ON = !polariumHasThem();

	private LegacyVanillaFixes() {
	}

	public static boolean on() {
		return ON;
	}

	private static boolean polariumHasThem() {
		try {
			Class.forName("com.arcticlauncher.polarium.legacy.ServerPackUrls", false, LegacyVanillaFixes.class.getClassLoader());
			return true;
		} catch (ClassNotFoundException | LinkageError e) {
			return false;
		}
	}

	/** A server resource pack address: http, https, or a world's own level://&lt;world&gt;/resources.zip inside saves. */
	public static boolean packUrlAllowed(String url, File saves) {
		if (url == null) {
			return false;
		}
		String lower = url.toLowerCase(Locale.ROOT);
		if (lower.startsWith("http://") || lower.startsWith("https://")) {
			return true;
		}
		if (!url.startsWith(LEVEL)) {
			return false;
		}
		String path = url.substring(LEVEL.length());
		if (!path.endsWith(WORLD_PACK) || path.startsWith("/") || path.indexOf('\\') >= 0
				|| path.indexOf(':') >= 0 || path.indexOf('\0') >= 0) {
			return false;
		}
		String world = path.substring(0, path.length() - WORLD_PACK.length());
		if (world.isEmpty() || world.indexOf('/') >= 0 || world.equals(".") || world.equals("..")) {
			return false;
		}
		try {
			File root = saves.getCanonicalFile();
			File parent = new File(saves, path).getCanonicalFile().getParentFile();
			return parent != null && root.equals(parent.getParentFile());
		} catch (IOException e) {
			return false;
		}
	}

	/** Keyboard keys still held count as pressed again (not on macOS, where LWJGL 2 misreports held keys). */
	public static void pressHeldKeys(KeyBinding[] bindings) {
		if (MAC || bindings == null) {
			return;
		}
		for (KeyBinding binding : bindings) {
			int code = binding.getCode();
			// Mouse buttons are negative codes: a click that closed a screen must not start an attack.
			if (code > 0 && code < Keyboard.KEYBOARD_SIZE && Keyboard.isKeyDown(code)) {
				KeyBinding.setKeyPressed(code, true);
			}
		}
	}
}
