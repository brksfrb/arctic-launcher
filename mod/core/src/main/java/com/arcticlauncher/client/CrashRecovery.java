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

		/**
		 * End the frame the crash interrupted, so the game can draw again. Where the game holds its
		 * window surface for the length of a frame (26.2 and newer) a frame that never reached its
		 * end keeps it held, and the game then skips every later frame: nothing would ever be shown
		 * again. See {@link #release(Surface)}. Nothing to do on older versions.
		 */
		void finishFrame() throws Exception;

		/**
		 * Leave whatever there is of a world: one that is loaded (with or without a player in it
		 * yet), or only its connection or singleplayer server while it was still being set up.
		 * Nothing to do at the menus.
		 */
		void leaveWorld() throws Exception;

		/** Close the game the normal way. */
		void quit();
	}

	/** The window surface the game draws a frame to and then presents (26.2 and newer). */
	public interface Surface {
		/** The game took the surface for a frame and hasn't presented it. */
		boolean acquired();

		/** Copy the game's picture to the surface. Throws when this frame already did. */
		void blit();

		/** Hand the frame's commands to the GPU. */
		void submit();

		/** Show the surface, which gives it back. Throws when nothing was copied to it. */
		void present();
	}

	/** Game loops that must have finished before a crash counts as "while playing", not startup. */
	static final int STARTUP_LOOPS = 200;
	/** A crash this soon after a recovered one is not recovered from again. */
	static final long REPEAT_MS = 60_000;
	/** Characters of an error's message the page shows: some are whole documents (a JSON, a packet dump). */
	static final int MESSAGE_MAX = 300;

	private static long loops;
	private static long lastRecovery = Long.MIN_VALUE;
	private static boolean recovering;

	private CrashRecovery() {}

	/** One game loop finished without an error. */
	public static void loopDone() {
		loops++;
	}

	/** As at game start (tests). */
	static void reset() {
		loops = 0;
		lastRecovery = Long.MIN_VALUE;
		recovering = false;
	}

	/**
	 * Give back a surface the crashed frame still holds, the way the game ends every frame: copy
	 * the picture (unless the frame got that far itself), submit, present. The game has no other
	 * way to give a surface back. One frame may show a half-drawn picture. Throws when the surface
	 * can't be given back (the crash left a render pass open, the device is gone): the recovery
	 * fails and the crash is the game's.
	 */
	public static void release(Surface surface) {
		if (!surface.acquired()) {
			return;
		}
		try {
			surface.blit();
		} catch (IllegalStateException alreadyCopied) {
			// The frame crashed after its own copy; if it is anything else, present() refuses below.
		}
		surface.submit();
		surface.present();
		if (surface.acquired()) {
			throw new IllegalStateException("the window surface is still acquired");
		}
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
			// Before leaving: leaving draws frames of its own (the saving screen).
			game.finishFrame();
			// Not only "in a world with a player": a crash while a world is being set up leaves a
			// level without a player, or a connection or server without a level, and none of it
			// may stay alive behind the page.
			game.leaveWorld();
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
		String message = shortMessage(root.getMessage());
		String text = root.getClass().getSimpleName() + (message.isEmpty() ? "" : ": " + message);
		StackTraceElement[] stack = root.getStackTrace();
		if (stack != null && stack.length > 0) {
			text += "\n" + stack[0].getClassName() + "." + stack[0].getMethodName();
		}
		return text;
	}

	/** An error's message on one line and no longer than {@link #MESSAGE_MAX}; the report has all of it. */
	static String shortMessage(String message) {
		if (message == null) {
			return "";
		}
		boolean cut = message.length() > MESSAGE_MAX;
		int end = cut ? MESSAGE_MAX : message.length();
		if (cut && Character.isHighSurrogate(message.charAt(end - 1))) {
			end--;
		}
		StringBuilder out = new StringBuilder(end + 3);
		boolean space = false;
		for (int i = 0; i < end; i++) {
			char c = message.charAt(i);
			if (c == '\n' || c == '\r' || c == '\t' || c == ' ') {
				space = out.length() > 0;
				continue;
			}
			if (space) {
				out.append(' ');
				space = false;
			}
			out.append(c);
		}
		return cut ? out.append("...").toString() : out.toString();
	}
}
