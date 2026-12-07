package com.arcticlauncher.client.replay;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

/**
 * 1.8.9 to 1.12.2 read keys, mouse, chat and screens only inside a game tick: a paused or
 * finished replay must keep ticking at real time, or the game stops answering (Esc, chat,
 * the replay's own controls) while it still draws frames.
 */
class ReplayTicksTest {
	private static final long FRAME_MS = 16;

	@Test void firstReadingHasNothingToMeasureFrom() {
		assertEquals(-1, new ReplayTicks().advance(1000, 1000, false));
	}

	@Test void playingFollowsTheReplayClock() {
		ReplayTicks t = new ReplayTicks();
		t.advance(0, 0, false);
		int ticks = 0;
		long game = 0;
		for (long real = FRAME_MS; real <= 1000; real += FRAME_MS) {
			game += FRAME_MS * 2; // 2x speed
			ticks += t.advance(game, real, false);
		}
		assertEquals(game / 50, ticks, "twice as many ticks at double speed");
	}

	@Test void aFrozenReplayStillTicksAtRealTimeWithoutMovingTheFrame() {
		ReplayTicks t = new ReplayTicks();
		t.advance(5000, 0, false);
		t.advance(5030, 30, false);
		float partial = t.partial();
		int ticks = 0;
		for (long real = 30 + FRAME_MS; real <= 30 + 2000; real += FRAME_MS) {
			// Paused: the replay clock stands still, real time goes on.
			int n = t.advance(5030, real, true);
			assertTrue(n >= 0);
			ticks += n;
			assertEquals(partial, t.partial(), "nothing on screen moves while paused");
			assertEquals(0f, t.frameTicks());
		}
		assertTrue(ticks >= 39 && ticks <= 40, "about 20 ticks a second while paused, got " + ticks);
	}

	@Test void aLongFrozenFrameNeverRushesThroughTicks() {
		ReplayTicks t = new ReplayTicks();
		t.advance(0, 0, true);
		assertEquals(ReplayTicks.MAX_FROZEN_TICKS, t.advance(0, 60_000, true));
		assertEquals(0, t.advance(0, 60_001, true));
	}

	@Test void resumingDoesNotReplayThePausedRealTime() {
		ReplayTicks t = new ReplayTicks();
		t.advance(1000, 0, false);
		for (long real = FRAME_MS; real < 3000; real += FRAME_MS) t.advance(1000, real, true);
		// Unpaused: only the replay clock's own step counts.
		assertEquals(1, t.advance(1050, 3000, false));
	}

	@Test void theClockIsFrozenOnlyWhenStandingStillWithoutAnExport() {
		try {
			assertFalse(ReplayClock.frozen(), "no replay open");
			ReplayClock.start();
			assertFalse(ReplayClock.frozen());
			ReplayClock.scale(0);
			assertTrue(ReplayClock.frozen(), "paused or at the end");
			ReplayClock.step(1000.0 / 30);
			assertFalse(ReplayClock.frozen(), "an export steps the clock itself");
			ReplayClock.step(0);
			ReplayClock.scale(0.25);
			assertFalse(ReplayClock.frozen());
		} finally {
			ReplayClock.stop();
		}
		assertFalse(ReplayClock.frozen());
	}
}
