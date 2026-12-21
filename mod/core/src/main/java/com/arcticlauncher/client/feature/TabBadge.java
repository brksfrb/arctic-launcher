package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.looks.Looks;
import java.util.ArrayList;
import java.util.HashMap;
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
	private static final Map<UUID, String> known = new HashMap<UUID, String>();
	private static final Map<UUID, Row> rows = new HashMap<UUID, Row>();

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

	/** Decides whether an Arctic player may be badged (the settings gate), from the cache only. */
	interface Gate {
		boolean show(UUID id);
	}

	private static final Gate GATE = new Gate() {
		@Override
		public boolean show(UUID id) {
			return Badge.showCached(true, id);
		}
	};

	/** Returned by {@link #cachedByText} when the row has no fresh answer. */
	public static final UUID UNKNOWN = new UUID(0, 0);

	private static final class Row {
		long at;
		UUID wearer;
	}

	/** The last {@link #byText} answer for this row if it is under half a second old, else {@link #UNKNOWN}. Allocation free. */
	public static UUID cachedByText(UUID rowId) {
		Row row = rowId == null ? null : rows.get(rowId);
		long now = System.currentTimeMillis();
		return row != null && now >= row.at && now - row.at < REFRESH_MS ? row.wearer : UNKNOWN;
	}

	/**
	 * For a row whose own profile is not an Arctic player: the Arctic player whose name is a whole word of the
	 * row's visible {@code text} (formatting codes allowed), or null. Rows with no profile id are never matched. Rows with no such name, like blank filler
	 * slots, never match, and neither do rows that name two different Arctic players (which one is not knowable).
	 * The answer is kept for the row for half a second ({@link #cachedByText}). Known gap: a real player whose
	 * nickname is another Arctic player's name, shown through a plugin that hides the profile's own name, is badged.
	 */
	public static UUID byText(UUID rowId, String rowName, CharSequence text) {
		if (rowId == null) {
			return null;
		}
		UUID wearer = byText(rowName, text, GATE);
		if (rows.size() >= 1024) {
			rows.clear();
		}
		Row row = rows.get(rowId);
		if (row == null) {
			row = new Row();
			rows.put(rowId, row);
		}
		row.at = System.currentTimeMillis();
		row.wearer = wearer;
		return wearer;
	}

	static UUID byText(String rowName, CharSequence text, Gate gate) {
		if (names.isEmpty() || text == null) {
			return null;
		}
		// A row that shows its own profile's name is a real row: the profile settled it.
		if (rowName != null && validName(rowName) && containsToken(text, rowName)) {
			return null;
		}
		// Bedrock (Geyser/Floodgate) rows are real rows too: ".Akivxy" is its own player, never the Java "Akivxy".
		// Some setups show the name without its prefix, so the bare name settles it as well.
		if (rowName != null && bedrockPrefix(rowName) > 0
				&& (containsToken(text, rowName) || containsToken(text, rowName.substring(bedrockPrefix(rowName))))) {
			return null;
		}
		int at = firstToken(text, names);
		if (at < 0) {
			return null;
		}
		String first = names.get(at);
		for (int i = at + 1; i < names.size(); i++) {
			if (!names.get(i).equalsIgnoreCase(first) && containsToken(text, names.get(i))) {
				return null;
			}
		}
		UUID id = ids.get(at);
		return gate.show(id) ? id : null;
	}

	/** Test hook: the Arctic players known by name. */
	static void setKnown(List<UUID> knownIds, List<String> knownNames) {
		ids.clear();
		names.clear();
		ids.addAll(knownIds);
		names.addAll(knownNames);
		builtFor = null;
	}

	/** Everyone on Arctic whose name the game knows (listed or not, and you), by the cache alone, rebuilt at most twice a second. */
	private static void refresh(Looks looks) {
		long now = System.currentTimeMillis();
		Platform platform = ArcticClient.platform();
		if (platform == null) {
			reset();
			return;
		}
		if (builtFor == platform && now - builtAt < REFRESH_MS && now >= builtAt) {
			return;
		}
		builtAt = now;
		builtFor = platform;
		ids.clear();
		names.clear();
		platform.knownPlayers(known);
		for (Map.Entry<UUID, String> e : known.entrySet()) {
			if (ids.size() >= MAX_NAMES) {
				break;
			}
			if (e.getValue() != null && validName(e.getValue()) && looks.peekArctic(e.getKey())) {
				ids.add(e.getKey());
				names.add(e.getValue());
			}
		}
	}

	/** Forget the cached set (leaving a world). */
	public static void reset() {
		builtFor = null;
		if (!ids.isEmpty() || !names.isEmpty() || !rows.isEmpty() || !known.isEmpty()) {
			ids.clear();
			names.clear();
			rows.clear();
			known.clear();
		}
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

	/**
	 * Length of the Floodgate-style prefix of a Bedrock player's name (default ".", configurable, so any 1-2 ASCII
	 * punctuation characters) when the rest is a valid Java-style name of at least 3 characters and the whole fits
	 * in 16; else 0. The length floor keeps short filler profile names like "!a" from counting.
	 */
	static int bedrockPrefix(String name) {
		int n = name.length();
		if (n < 4 || n > 16) {
			return 0;
		}
		int p = 0;
		while (p < 2 && p < n && punct(name.charAt(p))) {
			p++;
		}
		if (p == 0 || n - p < 3) {
			return 0;
		}
		for (int i = p; i < n; i++) {
			if (!nameChar(name.charAt(i))) {
				return 0;
			}
		}
		return p;
	}

	private static boolean punct(char c) {
		return c > 32 && c < 127 && !nameChar(c);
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
	 * another letter, digit or underscore, and not right after a dot (a Bedrock player's ".Name"). Section-sign formatting codes are not text and, between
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
		// A dot right before the name marks a Bedrock/Floodgate player (".Akivxy"), not a word boundary.
		return i >= 0 && (nameChar(text.charAt(i)) || text.charAt(i) == '.');
	}

	private static boolean tokenAfter(CharSequence text, int at) {
		int len = text.length();
		while (at + 1 < len && text.charAt(at) == '§') {
			at += 2;
		}
		return at < len && nameChar(text.charAt(at));
	}
}
