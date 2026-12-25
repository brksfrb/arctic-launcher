package com.arcticlauncher.client.loading;

/**
 * When the loading screen is see-through, and when it is over. Times are milliseconds since the fade in or
 * out began; negative means it has not. While {@link #screenBelow} is false the loading screen is opaque.
 */
public final class LoadingClock {
	/** The whole fade out: as long as Arctic's shortened version of the game's own fade. */
	public static final long FADE_OUT_MS = 300;
	static final long FADE_IN_MS = 280;
	/** A reload shows the loading screen for at least this long (as in the game). */
	static final long MIN_RELOAD_MS = 1000;
	/** Testing: keep the loading screen up for at least this many milliseconds. */
	public static final String HOLD_PROPERTY = "arctic.loadingHoldMs";

	private LoadingClock() {}

	/** How opaque the loading screen is, 0 to 1. */
	public static float alpha(boolean fadeIn, long sinceIn, long sinceOut) {
		if (sinceOut >= 0) {
			float left = 1f - Math.min(1f, sinceOut / (float) FADE_OUT_MS);
			return left * left * (3f - 2f * left);
		}
		if (!fadeIn) {
			return 1f;
		}
		float t = Math.max(0f, Math.min(1f, sinceIn / (float) FADE_IN_MS));
		return t * t * (3f - 2f * t);
	}

	/** What is behind the loading screen shows through, so it has to be drawn first. */
	public static boolean screenBelow(boolean fadeIn, long sinceIn, long sinceOut) {
		return alpha(fadeIn, sinceIn, sinceOut) < 1f;
	}

	/** The fade out is finished: the overlay can go. */
	public static boolean over(long sinceOut) {
		return sinceOut >= FADE_OUT_MS;
	}

	/** Everything is loaded; may the fade out start? */
	public static boolean mayLeave(boolean fadeIn, long sinceIn, long shown, long hold) {
		return shown >= hold && (!fadeIn || sinceIn >= MIN_RELOAD_MS);
	}

	/** The testing hold in milliseconds; 0 (none) when unset or not a number. */
	public static long hold() {
		String value = System.getProperty(HOLD_PROPERTY);
		if (value == null) {
			return 0;
		}
		try {
			return Math.max(0, Long.parseLong(value.trim()));
		} catch (NumberFormatException e) {
			return 0;
		}
	}
}
