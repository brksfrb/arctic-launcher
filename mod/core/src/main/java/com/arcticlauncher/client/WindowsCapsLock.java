package com.arcticlauncher.client;

import java.util.Locale;
import java.util.function.Consumer;

/** Optional Windows support. This class can load even when the game cannot load JNA. */
public final class WindowsCapsLock {
	private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
	private static boolean unavailable;
	private static Backend backend;

	private WindowsCapsLock() {}

	public static boolean supported() {
		return WINDOWS && !unavailable;
	}

	/** Called on the window thread. SDL supplies a function to synchronize its Caps Lock modifier. */
	public static void update(long hwnd, boolean bound, CapsLock.Context context, Consumer<Boolean> sdlCapsLock) {
		if (!supported()) {
			return;
		}
		boolean needed = hwnd != 0 && context.needsHook(bound);
		try {
			if (backend == null && needed) {
				backend = JnaWindowsCapsLock.create();
			}
			if (backend != null) {
				backend.update(needed ? hwnd : 0, context.suppressToggle(bound, true), sdlCapsLock);
			}
		} catch (RuntimeException | LinkageError failure) {
			shutdown();
		}
	}

	public static void shutdown() {
		unavailable = true;
		Backend previous = backend;
		backend = null;
		if (previous != null) {
			try {
				previous.update(0, false, null);
			} catch (RuntimeException | LinkageError failure) {
				// The game can keep using ordinary Caps Lock if the native backend fails.
			}
		}
	}

	interface Backend {
		void update(long hwnd, boolean suppress, Consumer<Boolean> sdlCapsLock);
	}

	/** Only the window thread accepts queued input and owns the delivered press. */
	static final class Delivery {
		private int generation = 1;
		private int downFlags;

		int generation() {
			return generation;
		}

		boolean press(int queuedGeneration, boolean focused, int flags) {
			if (!focused || queuedGeneration != generation || downFlags != 0) {
				return false;
			}
			downFlags = flags;
			return true;
		}

		int release(int queuedGeneration) {
			if (queuedGeneration != generation) {
				return 0;
			}
			int flags = downFlags;
			downFlags = 0;
			return flags;
		}

		int invalidate() {
			int flags = release(generation);
			generation++;
			return flags;
		}
	}
}
