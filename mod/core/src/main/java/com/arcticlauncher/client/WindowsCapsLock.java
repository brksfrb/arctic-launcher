package com.arcticlauncher.client;

import java.util.Locale;
import java.util.function.Consumer;

/** Optional Windows support. This class can load even when the game cannot load JNA. */
public final class WindowsCapsLock {
	private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
	private static boolean unavailable;
	private static boolean updating;
	private static Backend backend;

	private WindowsCapsLock() {}

	public static boolean supported() {
		return WINDOWS && !unavailable;
	}

	/** Called on the window thread. A nonzero HWND keeps the hook ready for capture. */
	public static void update(long hwnd, boolean suppress, Consumer<Boolean> sdlCapsLock, Runnable discardQueuedPresses) {
		if (!supported() || updating) {
			return;
		}
		updating = true;
		try {
			if (backend == null && hwnd != 0) {
				backend = JnaWindowsCapsLock.create();
			}
			if (backend != null) {
				backend.update(hwnd, suppress, sdlCapsLock, discardQueuedPresses);
			}
		} catch (RuntimeException | LinkageError failure) {
			shutdown();
		} finally {
			updating = false;
		}
	}

	public static boolean windowFocused() {
		return backend == null || backend.windowFocused();
	}

	public static boolean legacyPressCurrent(long eventNanos) {
		return backend == null || backend.legacyPressCurrent(eventNanos);
	}

	public static void shutdown() {
		unavailable = true;
		Backend previous = backend;
		backend = null;
		if (previous != null) {
			try {
				previous.update(0, false, null, null);
			} catch (RuntimeException | LinkageError failure) {
				// The game can keep using ordinary Caps Lock if the native backend fails.
			}
		}
	}

	interface Backend {
		void update(long hwnd, boolean suppress, Consumer<Boolean> sdlCapsLock, Runnable discardQueuedPresses);
		boolean windowFocused();
		boolean legacyPressCurrent(long eventNanos);
	}

	/** WindowsKeyboard converts the 32-bit Win32 message time to nanoseconds. */
	static boolean postedAfterFocusLoss(long eventNanos, long focusLostAt, long now) {
		int eventMillis = (int) (eventNanos / 1_000_000);
		long eventAge = Integer.toUnsignedLong((int) now - eventMillis);
		return eventAge < now - focusLostAt;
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
