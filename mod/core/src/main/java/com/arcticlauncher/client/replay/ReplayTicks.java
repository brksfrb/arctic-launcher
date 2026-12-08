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
	/**
	 * Like the game's own timer: a long frame (a stall, a seek, a dragged window) never runs
	 * more ticks than this at once, playing or frozen; the ticks over it are dropped.
	 */
	static final int MAX_TICKS = 10;

	private long lastGame = -1;
	private long lastReal = -1;
	private double partial;
	private double realPartial;
	private double frameTicks;
	private boolean wasActive;

	/**
	 * One frame. {@code gameMs} is the replay clock's reading, {@code realMs} the real one,
	 * {@code active} whether a replay is open. Returns the ticks to run, or -1 when there is
	 * nothing to measure from: the very first reading, and the first frame after a replay
	 * opens or closes (everything measured before belongs to the other mode and is dropped,
	 * so a replay opened after a long time outside one starts without a burst of ticks).
	 */
	public int advance(long gameMs, long realMs, boolean active, boolean frozen) {
		if (active != wasActive) {
			wasActive = active;
			reset();
		}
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
			return Math.min(n, MAX_TICKS);
		}
		realPartial = 0;
		frameTicks = Math.max(0, gameMs - game) / MS_PER_TICK;
		partial += frameTicks;
		int n = (int) partial;
		partial -= n;
		return Math.min(n, MAX_TICKS);
	}

	/** Forget every earlier reading; the next {@link #advance} measures from scratch. */
	public void reset() {
		lastGame = -1;
		lastReal = -1;
		partial = 0;
		realPartial = 0;
		frameTicks = 0;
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
