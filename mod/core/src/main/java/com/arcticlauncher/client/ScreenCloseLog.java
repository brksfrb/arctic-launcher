// i18n-ignore-file: debug log text only, never shown in the game.
package com.arcticlauncher.client;

/**
 * DEBUG ONLY (fix/263-screen-autoclose): finds out what closes screens right after they open.
 *
 * <p>Reported on 26.3: chat, inventories and the pause menu sometimes close as soon as they open, for a
 * while, then it stops. Arctic has no code that does this on its own, and vanilla closes whatever screen is
 * open when the server sends a container-close packet (and replaces it when the server opens a container,
 * sign or book), so the cause is not certain. The adapter tells this class each screen change; when a screen
 * goes away within {@link #RECENT_MS} of opening, or while a server packet that opens or closes screens is
 * being handled, it hands back a line to log (with a stack trace). Rate-limited so a server or a stuck key
 * that does it in a loop can't flood the log. It only watches: nothing here changes what the game does.
 */
public final class ScreenCloseLog {
	/** A screen closed sooner than this after it opened is worth a line. */
	static final long RECENT_MS = 1000;
	/** Lines that may come at once. */
	static final int BURST = 5;
	/** One more line is allowed this often after a burst. */
	static final long REFILL_MS = 2000;
	/** The most lines in one game session. */
	static final int SESSION_CAP = 100;
	/** A packet handler that never reached its end (it threw) stops counting after this long. */
	static final long PACKET_STALE_MS = 1000;

	public static final ScreenCloseLog INSTANCE = new ScreenCloseLog();

	private Object current;
	private String currentClass;
	private long openedAt;
	private String packet;
	private long packetAt;
	private double tokens = BURST;
	private long refilledAt = Long.MIN_VALUE;
	private int logged;
	private int suppressed;

	ScreenCloseLog() {}

	/** After every screen change: the screen now shown (null: none). */
	public synchronized void shown(Object screen, String className, long now) {
		if (screen == current) {
			return;
		}
		current = screen;
		currentClass = screen == null ? null : className;
		openedAt = now;
	}

	/** A server packet that can open or close screens is being handled (the game thread only). */
	public synchronized void packetStart(String description, long now) {
		packet = description;
		packetAt = now;
	}

	public synchronized void packetEnd() {
		packet = null;
	}

	/**
	 * The screen {@code from} (the one {@link #shown} last) is about to be replaced by {@code toClass}
	 * (null: closed). Returns the line to log, or null when this change isn't suspicious or the limit is reached.
	 */
	public synchronized String changing(Object from, String toClass, long now) {
		if (from == null) {
			return null;
		}
		String during = packet != null && now - packetAt <= PACKET_STALE_MS ? packet : null;
		boolean known = from == current;
		long age = known ? now - openedAt : -1;
		boolean quickClose = toClass == null && known && age <= RECENT_MS;
		if (during == null && !quickClose) {
			return null;
		}
		if (!take(now)) {
			suppressed++;
			return null;
		}
		StringBuilder line = new StringBuilder("Arctic screen-close debug: ");
		line.append(known ? currentClass : from.getClass().getName());
		line.append(toClass == null ? " closed" : " replaced by " + toClass);
		line.append(age >= 0 ? " " + age + " ms after it opened" : " (opened before tracking)");
		if (during != null) {
			line.append("; while handling server packet ").append(during);
		}
		if (suppressed > 0) {
			line.append("; ").append(suppressed).append(" earlier suppressed by the rate limit");
			suppressed = 0;
		}
		logged++;
		if (logged == SESSION_CAP) {
			line.append("; limit reached, no more of these lines this session");
		}
		return line.toString();
	}

	private boolean take(long now) {
		if (logged >= SESSION_CAP) {
			return false;
		}
		if (refilledAt == Long.MIN_VALUE) {
			refilledAt = now;
		}
		tokens = Math.min(BURST, tokens + (double) (now - refilledAt) / REFILL_MS);
		refilledAt = now;
		if (tokens < 1) {
			return false;
		}
		tokens -= 1;
		return true;
	}
}
