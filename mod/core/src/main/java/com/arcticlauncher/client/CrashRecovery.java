package com.arcticlauncher.client;

import com.arcticlauncher.client.ui.CrashPage;

/**
 * A crash in the game loop while playing doesn't have to close the game: the crash report is
 * written as usual, the world is left, and a page says what happened ({@link CrashPage}).
 *
 * <p>Deliberately cautious. Anything it isn't sure about goes to the game's own crash handling:
 * a crash before the game has been running for a moment (startup), running out of memory or
 * another JVM error, a second crash soon after one it recovered from, and any failure while
 * recovering. Game thread only.
 */
public final class CrashRecovery {
	/** What the game version does for a recovery. */
	public interface Game {
		/** Write the game's normal crash report for {@code error} into crash-reports; the file's name. */
		String writeReport(Throwable error) throws Exception;

		/** Close the game the normal way. */
		void quit();
	}

	/** Game loops that must have finished before a crash counts as "while playing", not startup. */
	static final int STARTUP_LOOPS = 200;
	/** A crash this soon after a recovered one is not recovered from again. */
	static final long REPEAT_MS = 60_000;

	private static long loops;
	private static long lastRecovery = Long.MIN_VALUE;
	private static boolean recovering;

	private CrashRecovery() {}

	/** One game loop finished without an error. */
	public static void loopDone() {
		loops++;
	}

	/**
	 * The game loop threw {@code error}. True: it is dealt with and the game goes on (on the crash
	 * page). False: nothing was swallowed, the caller throws it again for the game's own handling.
	 */
	public static boolean recover(Throwable error, Game game) {
		long now = System.nanoTime() / 1_000_000;
		if (recovering || !recoverable(error, loops, now, lastRecovery)) {
			return false;
		}
		recovering = true;
		try {
			Platform platform = ArcticClient.platform();
			if (platform == null) {
				return false;
			}
			// Before leaving: a crash that also breaks leaving the world still has its report.
			String report = game.writeReport(error);
			if (platform.inWorld()) {
				platform.leaveWorld();
			}
			platform.openPage(new CrashPage(summary(error), report, game));
			lastRecovery = now;
			return true;
		} catch (Throwable failed) {
			// Recovery itself broke: the original crash goes to the game.
			return false;
		} finally {
			recovering = false;
		}
	}

	static boolean recoverable(Throwable error, long loops, long now, long lastRecovery) {
		if (loops < STARTUP_LOOPS) {
			return false;
		}
		if (lastRecovery != Long.MIN_VALUE && now - lastRecovery < REPEAT_MS) {
			return false;
		}
		int depth = 0;
		for (Throwable t = error; t != null && depth < 32; t = t.getCause(), depth++) {
			// Out of memory, a broken class, a stack that ran out: not ours to judge.
			if (t instanceof VirtualMachineError || t instanceof LinkageError) {
				return false;
			}
		}
		return true;
	}

	/** "NullPointerException: message" of the innermost cause (the game wraps the real one), and where. */
	static String summary(Throwable error) {
		Throwable root = error;
		for (int depth = 0; root.getCause() != null && root.getCause() != root && depth < 32; depth++) {
			root = root.getCause();
		}
		String message = root.getMessage();
		String text = root.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
		StackTraceElement[] stack = root.getStackTrace();
		if (stack != null && stack.length > 0) {
			text += "\n" + stack[0].getClassName() + "." + stack[0].getMethodName();
		}
		return text;
	}
}
