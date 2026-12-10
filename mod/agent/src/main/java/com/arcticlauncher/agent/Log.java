package com.arcticlauncher.agent;

import java.util.concurrent.atomic.AtomicInteger;

/** Lines in the game's log, all starting with {@code [ArcticAgent]}. Never given tokens or arguments. */
final class Log {
	/** Lines about single players, so a full server doesn't fill the log. */
	private static final int PLAYER_LINES = 40;
	private static final AtomicInteger playerLines = new AtomicInteger();
	/** Unexpected errors: the first few only (a hook runs again for every player, every frame). */
	private static final int PROBLEM_LINES = 20;
	private static final AtomicInteger problemLines = new AtomicInteger();

	/** {@code -Darctic.agent.debug=true}: every hook call, for support. */
	static final boolean DEBUG = Boolean.getBoolean("arctic.agent.debug");

	private Log() {}

	static void debug(String message) {
		if (DEBUG) {
			info("debug [" + Thread.currentThread().getName() + "] " + message);
		}
	}

	static void info(String message) {
		System.out.println("[ArcticAgent] " + message);
	}

	/** Something went wrong in a hook (it gave back what it got); the first {@value #PROBLEM_LINES} only. */
	static void problem(String message) {
		if (problemLines.incrementAndGet() <= PROBLEM_LINES) {
			info(message);
		}
	}

	/** A line about one player; the first {@value #PLAYER_LINES} only. */
	static void player(String message) {
		int n = playerLines.incrementAndGet();
		if (n <= PLAYER_LINES) {
			info(message);
		} else if (n == PLAYER_LINES + 1) {
			info("(further player lines left out)");
		}
	}
}
