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
		assertEquals(-1, new ReplayTicks().advance(1000, 1000, true, false));
	}

	@Test void playingFollowsTheReplayClock() {
		ReplayTicks t = new ReplayTicks();
		t.advance(0, 0, true, false);
		int ticks = 0;
		long game = 0;
		for (long real = FRAME_MS; real <= 1000; real += FRAME_MS) {
			game += FRAME_MS * 2; // 2x speed
			ticks += t.advance(game, real, true, false);
		}
		assertEquals(game / 50, ticks, "twice as many ticks at double speed");
	}

	@Test void aFrozenReplayStillTicksAtRealTimeWithoutMovingTheFrame() {
		ReplayTicks t = new ReplayTicks();
		t.advance(5000, 0, true, false);
		t.advance(5030, 30, true, false);
		float partial = t.partial();
		int ticks = 0;
		for (long real = 30 + FRAME_MS; real <= 30 + 2000; real += FRAME_MS) {
			// Paused: the replay clock stands still, real time goes on.
			int n = t.advance(5030, real, true, true);
			assertTrue(n >= 0);
			ticks += n;
			assertEquals(partial, t.partial(), "nothing on screen moves while paused");
			assertEquals(0f, t.frameTicks());
		}
		assertTrue(ticks >= 39 && ticks <= 40, "about 20 ticks a second while paused, got " + ticks);
	}

	@Test void aLongFrozenFrameNeverRushesThroughTicks() {
		ReplayTicks t = new ReplayTicks();
		t.advance(0, 0, true, true);
		assertEquals(ReplayTicks.MAX_TICKS, t.advance(0, 60_000, true, true));
		assertEquals(0, t.advance(0, 60_001, true, true));
	}

	@Test void resumingDoesNotReplayThePausedRealTime() {
		ReplayTicks t = new ReplayTicks();
		t.advance(1000, 0, true, false);
		for (long real = FRAME_MS; real < 3000; real += FRAME_MS) t.advance(1000, real, true, true);
		// Unpaused: only the replay clock's own step counts.
		assertEquals(1, t.advance(1050, 3000, true, false));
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

	@Test void playingFrozenPlayingWithASeekInBetween() {
		ReplayTicks t = new ReplayTicks();
		t.advance(0, 0, true, false);
		assertEquals(1, t.advance(75, 75, true, false));
		assertEquals(0.5f, t.partial(), 1e-6);
		// Paused, then a seek: the world is rebuilt in one frame that takes 4 s of real time.
		assertEquals(0, t.advance(75, 91, true, true));
		assertEquals(ReplayTicks.MAX_TICKS, t.advance(75, 4091, true, true), "the seek's long frame is capped");
		assertEquals(0.5f, t.partial(), 1e-6, "the drawn frame did not move while paused");
		// Still paused after the seek, then resumed: the clock goes on from where it stood,
		// so the first playing frame is one ordinary frame, not the paused 4 s.
		assertEquals(0, t.advance(75, 4107, true, true));
		assertEquals(0, t.advance(91, 4123, true, false));
		assertEquals(0.82f, t.partial(), 1e-6);
		assertEquals(16 / 50f, t.frameTicks(), 1e-6);
		// A stall right after resuming (the first chunks building): capped like the frozen path.
		assertEquals(ReplayTicks.MAX_TICKS, t.advance(91 + 5000, 4123 + 5000, true, false));
		assertEquals(0.82f, t.partial(), 1e-6, "the fraction survives the cap, like the game's own timer");
	}

	@Test void theRealTimeFractionDoesNotCarryIntoPlayingOrTheNextPause() {
		ReplayTicks t = new ReplayTicks();
		t.advance(1000, 0, true, false);
		// Frozen for 30 ms: 0.6 of a real tick saved up.
		assertEquals(0, t.advance(1000, 30, true, true));
		// Playing: only the replay clock counts; lastGame is the paused reading, so no jump.
		assertEquals(0, t.advance(1020, 50, true, false));
		assertEquals(0.4f, t.partial(), 1e-6);
		// Frozen again: the 0.6 from the first pause is gone, 40 ms (0.8) is not a tick yet.
		assertEquals(0, t.advance(1020, 90, true, true));
		assertEquals(1, t.advance(1020, 100, true, true), "0.8 + 0.2: one tick of this pause only");
		assertEquals(0.4f, t.partial(), 1e-6);
	}

	@Test void openingOrClosingAReplayStartsMeasuringOver() {
		ReplayTicks t = new ReplayTicks();
		t.advance(0, 0, false, false);
		t.advance(30, 30, false, false);
		// A replay opens an hour later: nothing measured outside it may turn into ticks.
		assertEquals(-1, t.advance(5000, 3_600_000, true, false));
		assertEquals(0f, t.partial());
		assertEquals(0, t.advance(5016, 3_600_016, true, false));
		// Closed, then opened again after idling: again a fresh start, never a burst.
		assertEquals(-1, t.advance(9000, 3_700_000, false, false));
		assertEquals(-1, t.advance(9000, 3_800_000, true, true));
		assertEquals(0, t.advance(9000, 3_800_016, true, true));
	}
}
