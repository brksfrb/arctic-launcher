package com.arcticlauncher.legacy;

import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.DisplayMode;

/**
 * "Start the game maximized" on Windows (LWJGL 2): a borderless window exactly over the screen,
 * taskbar included, instead of the launcher maximizing a window with a title bar. Windows only
 * composes a titled OpenGL window through GDI ("Composed: Copy with GPU GDI": dropped frames,
 * uneven pacing); a borderless window covering the monitor can be flipped like F11's.
 * Not {@code Display.setFullscreen}: F11 still switches to exclusive fullscreen and back to this.
 * LWJGL 2 opens its windows and F11's fullscreen on the primary monitor, so that is the one covered.
 */
public final class LegacyBorderless {
	/** Read by LWJGL 2 every time it creates the window (at the start and after leaving F11). */
	static final String UNDECORATED = "org.lwjgl.opengl.Window.undecorated";

	private static final boolean ACTIVE = wanted(Boolean.getBoolean("arctic.maximized"), System.getProperty("os.name", ""));

	private LegacyBorderless() {
	}

	/** Windows only: Linux maximizes through the window manager (the launcher), macOS in WindowSizeMixin. */
	static boolean wanted(boolean maximized, String os) {
		return maximized && os.startsWith("Windows");
	}

	public static boolean active() {
		return ACTIVE;
	}

	/** LWJGL 2 gives a resizable window a sizing frame (WS_THICKFRAME), undecorated or not. */
	static boolean resizable(boolean requested, boolean borderless) {
		return requested && !borderless;
	}

	public static boolean resizable(boolean requested) {
		return resizable(requested, ACTIVE);
	}

	/** The windowed size: the whole screen when borderless, else the one the game had. */
	static int[] windowedSize(boolean borderless, int width, int height, int screenWidth, int screenHeight) {
		return borderless && screenWidth > 0 && screenHeight > 0
				? new int[] {screenWidth, screenHeight}
				: new int[] {width, height};
	}

	/**
	 * Before the window is created, or before F11 goes back to a window: make the next windowed
	 * window borderless at the screen's corner. Returns its size (the given one when not active).
	 */
	public static int[] prepare(int width, int height) {
		if (!ACTIVE) {
			return new int[] {width, height};
		}
		System.setProperty(UNDECORATED, "true");
		Display.setLocation(0, 0);
		DisplayMode screen = Display.getDesktopDisplayMode();
		return windowedSize(true, width, height, screen.getWidth(), screen.getHeight());
	}
}
