package com.arcticlauncher.client.replay;

/**
 * The game ticks one frame runs while a replay is open, for versions whose game reads
 * the keyboard, mouse, chat and open screen only inside a tick (1.8.9 to 1.12.2).
 *
 * <p>Playing: ticks follow the replay clock (faster, slower, exact export steps). Frozen
 * ({@link ReplayClock#frozen()}: paused, the end of the recording, or playback stopped):
 * the replay clock gives no ticks at all, which left those versions without any input,
 * so ticks keep coming at real time instead. The version adapter keeps the world still
 * during them, and the partial tick stays where it was so nothing on screen moves.
 */
public final class ReplayTicks {
	static final double MS_PER_TICK = 50;
	/** Like the game's own timer: a long frame never runs more ticks than this at once. */
	static final int MAX_FROZEN_TICKS = 10;

	private long lastGame = -1;
	private long lastReal = -1;
	private double partial;
	private double realPartial;
	private double frameTicks;

	/**
	 * One frame. {@code gameMs} is the replay clock's reading, {@code realMs} the real one.
	 * Returns the ticks to run, or -1 on the very first reading (nothing to measure from).
	 */
	public int advance(long gameMs, long realMs, boolean frozen) {
		long game = lastGame;
		long real = lastReal;
		lastGame = gameMs;
		lastReal = realMs;
		if (game < 0 || real < 0) {
			return -1;
		}
		if (frozen) {
			frameTicks = 0;
			realPartial += Math.max(0, realMs - real) / MS_PER_TICK;
			int n = (int) realPartial;
			realPartial -= n;
			return Math.min(n, MAX_FROZEN_TICKS);
		}
		realPartial = 0;
		frameTicks = Math.max(0, gameMs - game) / MS_PER_TICK;
		partial += frameTicks;
		int n = (int) partial;
		partial -= n;
		return n;
	}

	/** How far between two ticks the frame is drawn (0 to 1); unchanged while frozen. */
	public float partial() {
		return (float) partial;
	}

	/** This frame's length in ticks of game time (0 while frozen). */
	public float frameTicks() {
		return (float) frameTicks;
	}
}
