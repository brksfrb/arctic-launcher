package com.arcticlauncher.client;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * For Arctic code another mod calls in the middle of its own work (Polarium's posing and light-state
 * hooks): a failure here must never break the caller's frame, so it is caught, reported once, and the
 * call does nothing. Thread-safe; Java 8 compatible.
 */
public final class ForeignCallGuard {
	private final Consumer<Throwable> firstFailure;
	private volatile boolean reported;

	public ForeignCallGuard(Consumer<Throwable> firstFailure) {
		this.firstFailure = firstFailure;
	}

	/** {@code body}'s answer, or {@code false} if it failed. */
	public boolean test(BooleanSupplier body) {
		try {
			return body.getAsBoolean();
		} catch (RuntimeException | LinkageError e) {
			report(e);
			return false;
		}
	}

	public void run(Runnable body) {
		try {
			body.run();
		} catch (RuntimeException | LinkageError e) {
			report(e);
		}
	}

	private void report(Throwable e) {
		if (reported) {
			return;
		}
		reported = true;
		try {
			firstFailure.accept(e);
		} catch (RuntimeException ignored) {
			// Reporting must not throw either.
		}
	}
}
