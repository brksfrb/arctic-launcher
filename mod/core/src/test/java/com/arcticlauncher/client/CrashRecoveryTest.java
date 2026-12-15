package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class CrashRecoveryTest {
	private static final long NEVER = Long.MIN_VALUE;
	private static final long PLAYING = CrashRecovery.STARTUP_LOOPS;

	@Test void aCrashWhilePlayingIsRecoverable() {
		assertTrue(CrashRecovery.recoverable(new NullPointerException(), PLAYING, 0, NEVER));
		assertTrue(CrashRecovery.recoverable(new RuntimeException(new IllegalStateException()), PLAYING, 0, NEVER));
	}

	@Test void aCrashDuringStartupIsTheGames() {
		assertFalse(CrashRecovery.recoverable(new NullPointerException(), 0, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new NullPointerException(), PLAYING - 1, 0, NEVER));
	}

	@Test void jvmErrorsAreTheGamesEvenWrapped() {
		assertFalse(CrashRecovery.recoverable(new OutOfMemoryError(), PLAYING, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new RuntimeException(new OutOfMemoryError()), PLAYING, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new StackOverflowError(), PLAYING, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new NoClassDefFoundError(), PLAYING, 0, NEVER));
	}

	@Test void aSecondCrashSoonAfterIsTheGames() {
		assertFalse(CrashRecovery.recoverable(new NullPointerException(), PLAYING, 1_000 + CrashRecovery.REPEAT_MS - 1, 1_000));
		assertTrue(CrashRecovery.recoverable(new NullPointerException(), PLAYING, 1_000 + CrashRecovery.REPEAT_MS, 1_000));
	}

	@Test void theSummaryNamesTheInnermostCause() {
		String summary = CrashRecovery.summary(new RuntimeException("outer", new IllegalStateException("inner")));
		assertTrue(summary.startsWith("IllegalStateException: inner\n"), summary);
		assertTrue(summary.contains("CrashRecoveryTest.theSummaryNamesTheInnermostCause"), summary);
		assertEquals("NullPointerException", CrashRecovery.summary(new NullPointerException()).split("\n")[0]);
	}
}
