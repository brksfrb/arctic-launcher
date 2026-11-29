package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.looks.Looks;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Who a player list row is for. Normally the row's own profile; custom tab list plugins
 * (TAB's layout, fake slots) fill rows with made-up profiles and put the real player's
 * name in the display name or team prefix, so those rows are matched by their visible text.
 */
public final class TabBadge {
	private static final long REFRESH_MS = 500;
	private static final int MAX_NAMES = 64;

	private static long builtAt;
	private static Object builtFor;
	private static final List<UUID> ids = new ArrayList<UUID>();
	private static final List<String> names = new ArrayList<String>();

	private TabBadge() {}

	/** The row's own player when they are on Arctic (and the settings allow it), else null. */
	public static UUID byProfile(UUID rowId) {
		return rowId != null && Badge.show(true, rowId) ? rowId : null;
	}

	/** Whether {@link #byText} could match anything now: someone on Arctic is known by name. Cheap; check before building the row's text. */
	public static boolean fallbackPossible() {
		Looks looks = ArcticClient.looks();
		if (looks == null || ArcticClient.config() == null) {
			return false;
		}
		refresh(looks);
		return !names.isEmpty();
	}

	/**
	 * For a row whose own profile is not an Arctic player: the Arctic player whose name is a whole word of the
	 * row's visible {@code text} (formatting codes allowed), or null. Rows with no such name, like blank
	 * filler slots, never match.
	 */
	public static UUID byText(String rowName, CharSequence text) {
		if (names.isEmpty() || text == null) {
			return null;
		}
		// A row that shows its own profile's name is a real row: the profile settled it.
		if (rowName != null && validName(rowName) && containsToken(text, rowName)) {
			return null;
		}
		int at = firstToken(text, names);
		if (at < 0) {
			return null;
		}
		UUID id = ids.get(at);
		return Badge.show(true, id) ? id : null;
	}

	/** Everyone on Arctic whose name the game knows (listed or not, and you), rebuilt at most twice a second. */
	private static void refresh(Looks looks) {
		long now = System.currentTimeMillis();
		Platform platform = ArcticClient.platform();
		if (platform == null) {
			ids.clear();
			names.clear();
			return;
		}
		if (builtFor == platform && now - builtAt < REFRESH_MS && now >= builtAt) {
			return;
		}
		builtAt = now;
		builtFor = platform;
		ids.clear();
		names.clear();
		Map<UUID, String> known = platform.knownPlayers();
		for (Map.Entry<UUID, String> e : known.entrySet()) {
			if (ids.size() >= MAX_NAMES) {
				break;
			}
			if (e.getValue() != null && validName(e.getValue()) && looks.isArctic(e.getKey())) {
				ids.add(e.getKey());
				names.add(e.getValue());
			}
		}
	}

	/** Forget the cached set (leaving a world). */
	public static void reset() {
		builtFor = null;
		ids.clear();
		names.clear();
	}

	/** A Minecraft username: 1-16 letters, digits and underscores. */
	static boolean validName(String name) {
		int n = name.length();
		if (n < 1 || n > 16) {
			return false;
		}
		for (int i = 0; i < n; i++) {
			if (!nameChar(name.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	private static boolean nameChar(char c) {
		return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
	}

	/** Index of the first of {@code candidates} that is a whole token of {@code text}, or -1. */
	static int firstToken(CharSequence text, List<String> candidates) {
		for (int i = 0; i < candidates.size(); i++) {
			if (containsToken(text, candidates.get(i))) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * Whether {@code name} appears in {@code text} as a whole token (case-insensitive): not next to
	 * another letter, digit or underscore. Section-sign formatting codes are not text and, between
	 * the name's letters, neither break nor end a token. No allocation.
	 */
	static boolean containsToken(CharSequence text, String name) {
		int n = name.length();
		int len = text.length();
		if (n == 0) {
			return false;
		}
		for (int start = 0; start < len; start++) {
			char c = text.charAt(start);
			if (c == '§') {
				start++;
				continue;
			}
			if (!eq(c, name.charAt(0)) || start > 0 && tokenBefore(text, start)) {
				continue;
			}
			int p = start;
			int k = 0;
			while (k < n && p < len) {
				char t = text.charAt(p);
				if (t == '§') {
					p += 2;
					continue;
				}
				if (!eq(t, name.charAt(k))) {
					break;
				}
				k++;
				p++;
			}
			if (k == n && !tokenAfter(text, p)) {
				return true;
			}
		}
		return false;
	}

	private static boolean eq(char a, char b) {
		return a == b || Character.toLowerCase(a) == Character.toLowerCase(b);
	}

	/** Whether a name character sits right before {@code at} (formatting codes skipped). */
	private static boolean tokenBefore(CharSequence text, int at) {
		int i = at - 1;
		while (i >= 1 && text.charAt(i - 1) == '§') {
			i -= 2;
		}
		return i >= 0 && nameChar(text.charAt(i));
	}

	private static boolean tokenAfter(CharSequence text, int at) {
		int len = text.length();
		while (at + 1 < len && text.charAt(at) == '§') {
			at += 2;
		}
		return at < len && nameChar(text.charAt(at));
	}
}
