package com.arcticlauncher.client.looks;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Tracks a polling outage for one credential. A new credential can be tried immediately. */
public final class AuthBackoff {
	private static final long FIRST_MS = TimeUnit.SECONDS.toMillis(10);
	private static final long MAX_MS = TimeUnit.MINUTES.toMillis(5);
	private String token;
	private long delay;
	private long retryAt;

	public boolean ready(String current, long now) {
		return !Objects.equals(current, token) || now >= retryAt;
	}

	/** Returns true on the first failure with this credential. */
	public boolean failed(String current, long now) {
		if (!Objects.equals(current, token)) {
			reset();
			token = current;
		}
		boolean first = delay == 0;
		delay = first ? FIRST_MS : Math.min(MAX_MS, delay * 2);
		retryAt = now + delay;
		return first;
	}

	public void reset() {
		token = null;
		delay = 0;
		retryAt = 0;
	}
}
