package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ForeignCallGuardTest {
	@Test void failuresStayInsideAndAreReportedOnce() {
		List<Throwable> reported = new ArrayList<Throwable>();
		ForeignCallGuard guard = new ForeignCallGuard(reported::add);
		assertTrue(guard.test(() -> true));
		assertFalse(guard.test(() -> { throw new IllegalStateException("posing"); }));
		guard.run(() -> { throw new NoClassDefFoundError("SpeakerBadge"); });
		final int[] ran = {0};
		guard.run(() -> ran[0]++);
		assertEquals(1, ran[0]);
		assertEquals(1, reported.size());
		assertEquals("posing", reported.get(0).getMessage());
	}

	@Test void aFailingReporterDoesNotThrowEither() {
		ForeignCallGuard guard = new ForeignCallGuard(e -> { throw new IllegalArgumentException("log"); });
		guard.run(() -> { throw new IllegalStateException("x"); });
		assertFalse(guard.test(() -> { throw new IllegalStateException("y"); }));
	}
}
