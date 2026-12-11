package com.arcticlauncher.client;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Optional Windows support. This class can load even when the game cannot load JNA. */
public final class WindowsCapsLock {
	// Reserve a range outside Win32's 32-bit event clock. Each edge also needs its own
	// value because the legacy key handler uses event nanos to identify a consumed event.
	private static final long LEGACY_EVENT_BASE = -(1L << 43);
	private static final int LEGACY_SEQUENCE_BITS = 22;
	private static final int LEGACY_GENERATION_MASK = (1 << 20) - 1;
	private static final long NANOS_PER_MILLI = 1_000_000;
	private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
	private static boolean unavailable;
	private static boolean updating;
	private static Backend backend;

	private WindowsCapsLock() {}

	public static boolean supported() {
		return WINDOWS && !unavailable;
	}

	/** Called on the window thread. */
	public static void update(long hwnd, CapsLock.Context context, boolean bound, boolean searchCanOpen, Consumer<Boolean> sdlCapsLock,
			Runnable discardQueuedEvents, LegacyKey legacyKey) {
		if (!supported() || updating) {
			return;
		}
		updating = true;
		try {
			if (backend == null && hwnd != 0) {
				backend = JnaWindowsCapsLock.create();
			}
			if (backend != null) {
				backend.update(hwnd, context, bound, searchCanOpen, sdlCapsLock, discardQueuedEvents, legacyKey);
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

	public static int focusGeneration() {
		return backend == null ? 0 : backend.focusGeneration();
	}

	public static void searchKeyProcessed() {
		if (backend != null) {
			backend.searchKeyProcessed();
		}
	}

	public static void pressProcessed(CapsLock.Context context) {
		if (backend != null) {
			backend.pressProcessed(context);
		}
	}

	/** WindowsKeyboard multiplies its supplied millis by a million when it serializes an event. */
	static long legacyEventMillis(int generation, int sequence) {
		return LEGACY_EVENT_BASE + ((long) (generation & LEGACY_GENERATION_MASK) << LEGACY_SEQUENCE_BITS)
				+ (sequence & ((1 << LEGACY_SEQUENCE_BITS) - 1));
	}

	public static boolean legacyEventCurrent(long eventNanos) {
		int generation = legacyGeneration(eventNanos);
		return generation < 0 || backend != null && backend.windowFocused()
				&& generation == (backend.focusGeneration() & LEGACY_GENERATION_MASK);
	}

	static int legacyGeneration(long eventNanos) {
		long tag = eventNanos / NANOS_PER_MILLI - LEGACY_EVENT_BASE;
		long generation = tag >>> LEGACY_SEQUENCE_BITS;
		return generation > LEGACY_GENERATION_MASK ? -1 : (int) generation;
	}

	public static void shutdown() {
		unavailable = true;
		Backend previous = backend;
		backend = null;
		if (previous != null) {
			try {
				previous.update(0, CapsLock.Context.SHORTCUTS, false, false, null, null, null);
			} catch (RuntimeException | LinkageError failure) {
				// The game can keep using ordinary Caps Lock if the native backend fails.
			}
		}
	}

	interface Backend {
		void update(long hwnd, CapsLock.Context context, boolean bound, boolean searchCanOpen, Consumer<Boolean> sdlCapsLock,
				Runnable discardQueuedEvents, LegacyKey legacyKey);
		boolean windowFocused();
		int focusGeneration();
		void searchKeyProcessed();
		void pressProcessed(CapsLock.Context context);
	}

	@FunctionalInterface
	public interface LegacyKey {
		void send(boolean down, long eventMillis);
	}

	/** The low-level keyboard hook sees Ctrl+F before the window or game has dispatched it. */
	static final class InputOrder {
		private final AtomicInteger pendingSearchKeys = new AtomicInteger();

		void searchKeyQueued() {
			pendingSearchKeys.incrementAndGet();
		}

		void searchKeyProcessed() {
			pendingSearchKeys.getAndUpdate(pending -> Math.max(0, pending - 1));
		}

		void clear() {
			pendingSearchKeys.set(0);
		}

		boolean suppress(CapsLock.Context context, boolean bound, boolean focused) {
			return context.suppressToggle(bound, focused)
					&& (context == CapsLock.Context.REBIND || pendingSearchKeys.get() == 0);
		}

		/** A physical press may already be queued when a preceding click starts capture. */
		static boolean restoreCaptureToggle(CapsLock.Context context, boolean physical, boolean focused) {
			return context == CapsLock.Context.REBIND && physical && focused;
		}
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
