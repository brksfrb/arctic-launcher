package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Gfx;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chat translator: a small button at the end of the chat message under the mouse (chat open). A click
 * translates the message (off the game's threads) into the player's language; the translation then
 * takes the message's place, with the player-name prefix kept as it was, or sits on a line under it
 * (the "show original" setting). Clicking again shows the original.
 *
 * <p>The version layers do three things: find the message under the mouse and where its last line ends
 * ({@link Hover}), call {@link #render}/{@link #click} from the chat screen, and when the chat lines
 * are wrapped, pass the message's styled pieces through {@link #apply}. When a translation lands or
 * is toggled, {@link #generation()} moves on and they wrap the chat again.
 */
public final class ChatTranslate {
	/** "Show original" behaviour: the translation replaces the message (click for the original) … */
	public static final int MODE_REPLACE = 0;
	/** … or sits on a line under it. */
	public static final int MODE_BELOW = 1;

	/** Targets offered in the settings ("" = the game's language). Google's codes. */
	public static final String[] TARGETS = {"", "en", "tr", "de", "fr", "es", "pt", "it", "nl", "pl", "ru", "uk",
			"zh-CN", "zh-TW", "ja", "ko", "ar", "cs", "sv", "id", "vi", "hi", "tl"};
	/** Each target's name in its own language. */
	private static final String[] NAMES = {"", "English", "Türkçe", "Deutsch", "Français", "Español", "Português", // i18n-ignore
			"Italiano", "Nederlands", "Polski", "Русский", "Українська", "简体中文", "繁體中文", "日本語", "한국어", // i18n-ignore
			"العربية", "Čeština", "Svenska", "Bahasa Indonesia", "Tiếng Việt", "हिन्दी", "Filipino"}; // i18n-ignore

	public enum State { PENDING, DONE, SAME, EMPTY, FAILED }

	/** One message's translation, shared by all its wrapped rows. */
	public static final class Entry {
		public volatile State state = State.PENDING;
		public volatile String text = "";
		/** The translation of each translatable piece of the message (one when it isn't split). */
		public volatile String[] parts = new String[0];
		public volatile String source = "";
		public volatile String error = "";
		/** Clicked back to the original. */
		public volatile boolean original;
		final String target;

		Entry(String target) {
			this.target = target;
		}
	}

	/** The message under the mouse, in GUI pixels: its text (as copied) and the end of its last line. */
	public static final class Hover {
		public final String text;
		/** Right after the last character of the message's last line. */
		public final int endX;
		public final int top;
		public final int bottom;
		/** The chat box's right edge: the mouse is still "on" the message up to here (or the button). */
		public final int chatRight;

		final ChatCopy.Data data;

		public Hover(ChatCopy.Data data, int endX, int top, int bottom, int chatRight) {
			this.data = data;
			this.text = data.text;
			this.endX = endX;
			this.top = top;
			this.bottom = bottom;
			this.chatRight = chatRight;
		}
	}

	/** A styled piece of a message: its text (may hold § codes) and the version's own style object. */
	public static final class Run<S> {
		public final String text;
		/** Null on generated notices. Adapters tag a fresh literal for retry without server events. */
		public final S style;
		/** Keep interactive items embedded within prose. A whole interactive body can still translate. */
		public final boolean keep;
		/** The style's own colour as RGB, or -1 for none (inline § codes add to it). */
		public final int color;

		public Run(String text, S style) {
			this(text, style, false, -1);
		}

		public Run(String text, S style, boolean keep, int color) {
			this.text = text;
			this.style = style;
			this.keep = keep;
			this.color = color;
		}

		@Override
		public String toString() { return text; }
	}

	private static final int CACHE = 400;
	private static final int MAX_ENTRIES = 300;
	private static final Pattern CODE = Pattern.compile("§[0-9A-FK-ORa-fk-or]");

	/** Per-message display state. Only completed service results are shared across messages. */
	private static final Map<ChatCopy.Data, Entry> ENTRIES = lru(MAX_ENTRIES);
	/** target + NUL + text -> result: the same line again (or the same text elsewhere) asks nobody. */
	private static final Map<String, TranslationService.Result> CACHED = lru(CACHE);

	private static final ExecutorService POOL = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
			new LinkedBlockingQueue<Runnable>(64), r -> {
				Thread t = new Thread(r, "arctic-translate");
				t.setDaemon(true);
				return t;
			}, new ThreadPoolExecutor.DiscardOldestPolicy());

	/** No request goes out before this time (ms): set by a rate-limit answer, grows while it keeps coming. */
	private static volatile long blockedUntil;
	private static int limitStreak;
	private static final int BACKOFF_MIN_SEC = 5, BACKOFF_MAX_SEC = 120;

	private static volatile int generation;
	private static volatile TranslationService override;

	/** The button drawn last frame (for clicks), in GUI pixels; null when none. */
	private static int[] button;
	private static ChatCopy.Data buttonData;

	private ChatTranslate() {}

	private static <K, V> Map<K, V> lru(final int max) {
		return java.util.Collections.synchronizedMap(new LinkedHashMap<K, V>(16, 0.75f, true) {
			private static final long serialVersionUID = 1L;

			@Override
			protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
				return size() > max;
			}
		});
	}

	public static boolean enabled() {
		ClientConfig c = ArcticClient.config();
		return c != null && c.chatTranslate && !c.chatOff;
	}

	/** Cheap check before {@link #apply}: false while no message has been translated (wrapping then skips this). */
	public static boolean active() {
		ClientConfig c = ArcticClient.config();
		return c != null && c.chatTranslate && !ENTRIES.isEmpty();
	}

	/** Moves on whenever what a translated line shows changes: the version layer wraps the chat again. */
	public static int generation() {
		return generation;
	}

	/** Tests (and the self-test) answer without the network. */
	public static void useService(TranslationService service) {
		override = service;
	}

	static TranslationService service(ClientConfig c) {
		TranslationService s = override;
		if (s != null) return s;
		String endpoint = System.getProperty("arctic.translateEndpoint");
		if (endpoint == null && c != null) endpoint = c.chatTranslateEndpoint;
		return TranslationService.forEndpoint(endpoint);
	}

	/** The language lines go into: the setting, else the game's language, as a Google code. */
	public static String target(ClientConfig c) {
		String pick = c == null || c.chatTranslateTarget == null ? "" : c.chatTranslateTarget.trim();
		if (!pick.isEmpty()) return pick;
		String game = null;
		try {
			game = ArcticClient.platform() == null ? null : ArcticClient.platform().gameLanguage();
		} catch (RuntimeException e) {
			// Not ready yet: English.
		}
		return gameTarget(game);
	}

	/** {@code en_us} → {@code en}; the two Chinese scripts and a few others keep their region. */
	public static String gameTarget(String game) {
		if (game == null || game.trim().isEmpty()) return "en";
		String g = game.trim().toLowerCase(Locale.ROOT).replace('-', '_');
		if (g.equals("zh_cn") || g.equals("zh_sg")) return "zh-CN";
		if (g.equals("zh_tw") || g.equals("zh_hk")) return "zh-TW";
		if (g.equals("lzh")) return "zh-TW";
		int cut = g.indexOf('_');
		String lang = cut < 0 ? g : g.substring(0, cut);
		if (lang.equals("nb") || lang.equals("nn") || lang.equals("no")) return "no";
		if (lang.equals("fil")) return "tl";
		if (lang.equals("he")) return "iw";
		return lang.isEmpty() ? "en" : lang;
	}

	/** The settings' target names: "Game language (xx)" first. */
	public static String[] targetNames() {
		String[] out = NAMES.clone();
		out[0] = Lang.t("mods.chat_translate_game_language", gameTarget(gameLanguage()));
		return out;
	}

	public static int targetIndex(String code) {
		String c = code == null ? "" : code.trim();
		for (int i = 0; i < TARGETS.length; i++) {
			if (TARGETS[i].equalsIgnoreCase(c)) return i;
		}
		return 0;
	}

	private static String gameLanguage() {
		try {
			return ArcticClient.platform() == null ? null : ArcticClient.platform().gameLanguage();
		} catch (RuntimeException e) {
			return null;
		}
	}

	// ---- The name in front -------------------------------------------------------------------

	/** Sender and body offsets in the original visible text, independent of later HUD decorations. */
	public static final class Source {
		static final Source OUTGOING = new Source("", -1, -1);
		final String sender;
		final int start, end;

		Source(String sender, int start, int end) {
			this.sender = strip(sender);
			this.start = start;
			this.end = end;
		}
	}

	private static ChatFormats formats;
	private static String locale;

	/** The client thread resolves the game's templates once per language, including for old archives. */
	public static ChatFormats formats(java.util.function.BiFunction<String, Object[], String> render) {
		String language = gameLanguage();
		if (formats == null || !java.util.Objects.equals(locale, language)) {
			formats = new ChatFormats(render);
			locale = language;
		}
		return formats;
	}

	private static final Pattern OUTGOING = Pattern.compile("(?i)^(?:To\\s+[A-Za-z0-9_]{1,16}:|You whisper to\\s|" // i18n-ignore
			+ "\\[(?:me|you)\\s*(?:->|→|➜))");
	private static final Pattern DIRECT = Pattern.compile("^\\[([^\\]]{1,40}?)(?:->|→|➜)[^\\]]{1,40}\\]\\s*");

	private static final Pattern[] PREFIXES = {
			// A direct message can itself start with a quoted sender.
			DIRECT,
			// <Steve> hi
			Pattern.compile("^(?:\\[[^\\]]{1,32}\\]\\s?)*<[^<>]{1,40}>\\s*"),
			// [Guild] [MVP+] Steve: hi · Steve » hi · VIP Steve > hi
			Pattern.compile("^(?:\\[[^\\]]{1,32}\\]\\s?)*(?:[^\\s:»>\\[\\]]{1,24}\\s)?[A-Za-z0-9_*~.]{2,24}\\s?(?::|：|»|>|->|➤|\\|)\\s*"),
			// From Steve: hi · Steve whispers to you: hi
			Pattern.compile("(?i)^From\\s[A-Za-z0-9_]{2,16}:\\s*"), // i18n-ignore
			Pattern.compile("^[A-Za-z0-9_]{2,16} whispers(?: to you)?:\\s*"), // i18n-ignore
	};

	/** How many characters at the start are the sender (kept as is, not translated); 0 when none. */
	public static int prefixLength(String text) {
		if (text == null) return 0;
		for (Pattern p : PREFIXES) {
			Matcher m = p.matcher(text);
			if (m.find() && m.end() > 0) {
				if (m.end() < text.length()) return m.end();
			}
		}
		return 0;
	}

	private static boolean hasLetter(String s) {
		for (int i = 0; i < s.length(); i++) {
			if (Character.isLetter(s.codePointAt(i))) return true;
		}
		return false;
	}

	/** Even without styled runs, the plain-text fallback excludes recognized emotes. */
	public static String body(String text) {
		if (text == null) return "";
		return payload(plainPieces(text, null));
	}

	private static String[] plainPieces(String text, Source source) {
		Layout<Object> plain = layout(java.util.Collections.singletonList(new Run<Object>(text, null)), text, source);
		return plain == null ? new String[0] : pieces(plain);
	}

	// ---- State ----------------------------------------------------------------------------------

	static Entry entry(ChatCopy.Data data) {
		Entry e = ENTRIES.get(data);
		ClientConfig c = ArcticClient.config();
		if (e != null && c != null && !e.target.equals(target(c))) {
			// The target changed since: start over.
			ENTRIES.remove(data);
			return null;
		}
		return e;
	}

	static void toggle(ChatCopy.Data data) {
		Entry e = entry(data);
		if (e == null || e.state == State.FAILED) {
			request(data);
		} else if (e.state == State.DONE) {
			e.original = !e.original;
			generation++;
		}
	}

	/** Start translating (no-op when it's already going). */
	private static void request(ChatCopy.Data data) {
		final String text = data.text;
		final ClientConfig c = ArcticClient.config();
		final String target = target(c);
		// An indexed empty layout (e.g. only emotes) must never fall back to sending the raw text.
		final String[] pieces = data.translationPieces == null ? plainPieces(text, data.source) : data.translationPieces;
		final String body = payload(pieces);
		final Entry e = new Entry(target);
		ENTRIES.put(data, e);
		if (!hasLetter(body)) {
			e.state = State.EMPTY;
			return;
		}
		final String key = target + '\0' + body;
		TranslationService.Result hit = CACHED.get(key);
		if (hit != null) {
			finish(e, body, pieces, hit);
			return;
		}
		long wait = blockedUntil - System.currentTimeMillis();
		if (wait > 0) {
			// Still backing off from a rate limit: say so without asking again.
			fail(e, new TranslationService.RateLimited("HTTP 429", (int) ((wait + 999) / 1000))); // i18n-ignore: internal, the user sees chat_translate_busy
			return;
		}
		final TranslationService service = service(c);
		try {
			POOL.execute(() -> {
				try {
					// A previous click may have received a 429 while this one was queued.
					if (blockedUntil > System.currentTimeMillis()) {
						fail(e, new TranslationService.RateLimited("", 0));
						return;
					}
					TranslationService.Result r = service.translate(body, target);
					limitStreak = 0;
					CACHED.put(key, r);
					finish(e, body, pieces, r);
				} catch (TranslationService.RateLimited ex) {
					backOff(ex.retryAfterSec);
					fail(e, ex);
				} catch (Exception ex) {
					fail(e, ex);
				}
			});
		} catch (RuntimeException ex) {
			fail(e, ex);
		}
	}

	/** Pause every request: the server's Retry-After, else 5 s doubling to 2 min while it keeps refusing. */
	static synchronized int backOff(int retryAfterSec) {
		int own = Math.min(BACKOFF_MAX_SEC, BACKOFF_MIN_SEC << Math.min(limitStreak, 5));
		limitStreak++;
		int sec = Math.max(retryAfterSec, own);
		blockedUntil = System.currentTimeMillis() + sec * 1000L;
		return sec;
	}

	/** The pieces as one request: one per line. */
	static String payload(String[] pieces) {
		StringBuilder b = new StringBuilder();
		for (String p : pieces) {
			if (b.length() > 0) b.append('\n');
			b.append(p.replace('\n', ' '));
		}
		return b.length() > TranslationService.MAX_CHARS ? b.substring(0, TranslationService.MAX_CHARS) : b.toString();
	}

	private static void finish(Entry e, String body, String[] pieces, TranslationService.Result r) {
		String out = r.text.trim();
		e.source = r.source;
		e.text = out;
		String[] split = out.split("\\s*\\n\\s*", -1);
		e.parts = pieces != null && pieces.length > 1 && split.length == pieces.length ? split : new String[] {out.replace('\n', ' ')};
		// Source is optional metadata. A provider may omit it or report the wrong language.
		e.state = out.equalsIgnoreCase(body) ? State.SAME : State.DONE;
		generation++;
	}

	private static void fail(Entry e, Exception ex) {
		String why = ex instanceof TranslationService.RateLimited ? Lang.t("mods.chat_translate_busy")
				: ex instanceof java.net.SocketTimeoutException ? Lang.t("mods.chat_translate_timed_out")
				: ex instanceof java.net.UnknownHostException || ex instanceof java.net.ConnectException
						? Lang.t("mods.chat_translate_offline")
						: ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
		e.error = why;
		e.state = State.FAILED;
		generation++;
		com.arcticlauncher.client.notice.Notices.post(Lang.t("mods.chat_translate_failed"), why);
	}

	/** A setting changed (on/off, mode, target): the chat is wrapped again. */
	public static void changed() {
		generation++;
	}

	/** Forget every translation (the chat was cleared, or tests). */
	public static void reset() {
		ENTRIES.clear();
		closed();
		CACHED.clear();
		blockedUntil = 0;
		limitStreak = 0;
		generation++;
	}

	// ---- What a wrapped message shows -----------------------------------------------------------

	/**
	 * The message's pieces with the translation in: the sender, the timestamp, names, ranks and embedded
	 * items kept as they were, and the message replaced in its original styles (including events).
	 * Returns null when the original message should be displayed unchanged.
	 */
	public static <S> List<Run<S>> apply(List<Run<S>> runs, ChatCopy.Data data) {
		if (data == null || runs == null || runs.isEmpty()) return null;
		index(runs, data);
		String text = data.text;
		Entry e = ENTRIES.get(data);
		if (e == null || e.state == State.PENDING || e.state == State.SAME || e.state == State.EMPTY) return null;
		if (!fromOther(text, data.source, playerName())) return null;
		ClientConfig c = ArcticClient.config();
		if (c == null || !c.chatTranslate || !e.target.equals(target(c))) return null;
		if (e.state == State.FAILED) return note(runs, text, data.source, e.error);
		if (e.original) return null;
		return rewrite(runs, text, data.source, e.parts, c.chatTranslateMode);
	}

	/** The message with a short grey-red note under it (a failed translation); null when it can't be placed. */
	static <S> List<Run<S>> note(List<Run<S>> runs, String text, Source source, String note) {
		Layout<S> l = layout(runs, text, source);
		if (l == null || l.ranges.isEmpty() || note == null || note.isEmpty()) return null;
		List<Run<S>> out = new ArrayList<Run<S>>(runs);
		out.add(new Run<S>("\n§8» §c" + note, null)); // i18n-ignore
		return out;
	}

	static <S> List<Run<S>> rewrite(List<Run<S>> runs, String text, String translated, int mode) {
		return rewrite(runs, text, new String[] {translated}, mode);
	}

	static <S> List<Run<S>> rewrite(List<Run<S>> runs, String text, String[] translated, int mode) {
		return rewrite(runs, text, null, translated, mode);
	}

	static <S> List<Run<S>> rewrite(List<Run<S>> runs, String text, Source source, String[] translated, int mode) {
		Layout<S> l = layout(runs, text, source);
		if (l == null || l.ranges.isEmpty() || translated == null || translated.length == 0) return null;
		List<Run<S>> out = new ArrayList<Run<S>>();
		boolean below = mode == MODE_BELOW;
		int first = l.ranges.get(0)[0];
		if (below) {
			out.addAll(runs);
			out.add(new Run<S>("\n§8» ", l.styleAt(first))); // i18n-ignore
		}
		int at = below ? first : 0;
		if (translated.length != l.ranges.size()) {
			// Some providers merge lines. Keep the full answer and spread it over the original styles.
			translated = redistribute(String.join(" ", translated), l.ranges);
		}
		for (int i = 0; i < l.ranges.size(); i++) {
			int[] r = l.ranges.get(i);
			out.addAll(slice(runs, at, r[0]));
			if (!translated[i].isEmpty()) out.add(new Run<S>(codesAt(runs, r[0]) + translated[i], l.styleAt(r[0])));
			at = r[1];
		}
		if (!below) out.addAll(slice(runs, at, Integer.MAX_VALUE));
		return out;
	}

	private static String[] redistribute(String text, List<int[]> ranges) {
		int total = 0;
		for (int[] r : ranges) total += r[1] - r[0];
		int used = 0, start = 0;
		String[] parts = new String[ranges.size()];
		for (int i = 0; i < parts.length; i++) {
			int[] r = ranges.get(i);
			used += r[1] - r[0];
			int end = Math.max(start, (int) Math.round((double) text.length() * used / total));
			if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end++;
			// Prefer a nearby word boundary when the original spans were separated by a space.
			if (i + 1 < parts.length && r[1] < ranges.get(i + 1)[0]) {
				int left = text.lastIndexOf(' ', end), right = text.indexOf(' ', end);
				if (left > start && (right < 0 || end - left <= right - end)) end = left;
				else if (right >= 0) end = right;
			}
			parts[i] = text.substring(start, end).trim();
			start = end;
		}
		return parts;
	}

	/** What a wrapped message holds: where its language is, in visible (code-free) positions. */
	private static final class Layout<S> {
		final List<Run<S>> runs;
		final List<int[]> ranges = new ArrayList<int[]>();
		final String visible;

		Layout(List<Run<S>> runs, String visible) {
			this.runs = runs;
			this.visible = visible;
		}

		S styleAt(int index) {
			return ChatTranslate.styleAt(runs, index);
		}
	}

	private static final int[] LEGACY_RGB = {0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA, 0xFFAA00, 0xAAAAAA,
			0x555555, 0x5555FF, 0x55FF55, 0x55FFFF, 0xFF5555, 0xFF55FF, 0xFFFF55, 0xFFFFFF};
	/** How far a coloured name or rank may reach before the plain text starts. */
	private static final int HEADER_MAX = 32;

	/** RGB of a pre-1.16 style colour (a formatting whose text form is {@code §c}), or -1 (none, or not a colour). */
	public static int legacyColor(Object formatting) {
		String f = formatting == null ? "" : String.valueOf(formatting);
		if (f.length() != 2 || f.charAt(0) != '§') return -1;
		int digit = Character.digit(f.charAt(1), 16);
		return digit < 0 ? -1 : LEGACY_RGB[digit];
	}

	/** Plain text colours: white and the greys (the usual chat text). */
	private static boolean neutral(int rgb) {
		return rgb < 0 || rgb == 0xFFFFFF || rgb == 0xAAAAAA || rgb == 0x555555;
	}

	private static <S> Layout<S> layout(List<Run<S>> runs, String text, Source source) {
		if (text == null || runs == null || runs.isEmpty()) return null;
		StringBuilder vis = new StringBuilder();
		for (Run<S> r : runs) vis.append(strip(r.text));
		String plain = strip(text);
		int at = vis.indexOf(plain);
		if (at < 0 || plain.isEmpty()) return null;
		int n = vis.length();
		// The colour and "kept" flag of every visible character.
		int[] color = new int[n];
		boolean[] interactive = new boolean[n];
		boolean[] keep = new boolean[n];
		boolean[] boundary = new boolean[n + 1];
		int k = 0;
		for (Run<S> r : runs) {
			// Each component and each inline format change begins a separately styled span.
			boundary[k] = true;
			int cur = r.color;
			for (int i = 0; i < r.text.length(); i++) {
				if (isCode(r.text, i)) {
					boundary[k] = true;
					char code = Character.toLowerCase(r.text.charAt(i + 1));
					int digit = Character.digit(code, 16);
					if (digit >= 0) cur = LEGACY_RGB[digit];
					else if (code == 'r') cur = r.color;
					i++;
					continue;
				}
				color[k] = cur;
				interactive[k] = r.keep;
				k++;
			}
		}
		int prefix = source == null ? prefixLength(plain) : source.start;
		if (prefix < 0 || source != null && (source.end < prefix || source.end > plain.length())) return null;
		int start = at + prefix;
		int end = at + (source == null ? plain.length() : source.end);
		while (start < end && Character.isWhitespace(vis.charAt(start))) start++;
		while (end > start && Character.isWhitespace(vis.charAt(end - 1))) end--;
		Layout<S> l = new Layout<S>(runs, vis.toString());
		// Match before the header heuristic can mistake the inside of a shortcode for prose.
		for (int i = start; i < end; i++) {
			if (l.visible.charAt(i) != ':') continue;
			int close = l.visible.indexOf(':', i + 1);
			if (close < 0 || close >= end) break;
			if (close == i + 1 || close - i - 1 > EmoteAtlas.MAX_CODE) continue;
			String name = l.visible.substring(i + 1, close).toLowerCase(Locale.ROOT);
			if (EmoteAtlas.named(name) == null && !Emoji.codes().containsKey(name)) continue;
			java.util.Arrays.fill(keep, i, close + 1, true);
			i = close;
		}
		// Keep individual links, items and names when surrounded by ordinary prose. Some servers
		// put a single click/hover action on the entire message. Its original style carries that
		// action through replacement, and only its visible text goes to the service.
		for (int i = start; i < end; i++) {
			if (!keep[i] && !interactive[i] && Character.isLetter(l.visible.codePointAt(i))) {
				for (int j = start; j < end; j++) keep[j] |= interactive[j];
				break;
			}
		}
		// A coloured name or rank the sender pattern didn't know: skip it when plain text follows soon.
		boolean unknownHeader = source == null && (prefix == 0 || plain.substring(0, prefix).trim().endsWith("|")
				&& start < end && color[start] == color[at]);
		int spaces = 0;
		for (int i = start; unknownHeader && i < end && i - start <= HEADER_MAX && spaces <= 2; i++) {
			char ch = vis.charAt(i);
			if (!keep[i] && neutral(color[i]) && Character.isLetter(ch)) {
				start = i;
				break;
			}
			if (Character.isWhitespace(ch)) spaces++;
		}
		int from = -1;
		for (int i = start; i <= end; i++) {
			boolean in = i < end && !keep[i];
			if (from >= 0 && (!in || boundary[i])) {
				int a = from, b = i;
				while (a < b && Character.isWhitespace(vis.charAt(a))) a++;
				while (b > a && Character.isWhitespace(vis.charAt(b - 1))) b--;
				if (hasLetter(vis.substring(a, b))) l.ranges.add(new int[] {a, b});
				from = -1;
			}
			if (in && from < 0) from = i;
		}
		return l;
	}

	/** Remember what is language in a message (called when its lines are wrapped), so a request sends just that. */
	static <S> void index(List<Run<S>> runs, ChatCopy.Data data) {
		if (data.translationPieces != null) return;
		Layout<S> l = layout(runs, data.text, data.source);
		data.translationPieces = l == null ? new String[0] : pieces(l);
	}

	private static String[] pieces(Layout<?> l) {
		String[] pieces = new String[l.ranges.size()];
		for (int i = 0; i < pieces.length; i++) {
			int[] r = l.ranges.get(i);
			pieces[i] = l.visible.substring(r[0], r[1]);
		}
		return pieces;
	}

	/** Text without § codes (the ones the game reads; a lone § stays). */
	static String strip(String s) {
		return CODE.matcher(s).replaceAll("");
	}

	private static boolean isCode(String s, int i) {
		return s.charAt(i) == '§' && i + 1 < s.length() && "0123456789abcdefklmnorABCDEFKLMNOR".indexOf(s.charAt(i + 1)) >= 0;
	}

	private static <S> S styleAt(List<Run<S>> runs, int visibleIndex) {
		int seen = 0;
		for (Run<S> r : runs) {
			int len = strip(r.text).length();
			if (visibleIndex < seen + len) return r.style;
			seen += len;
		}
		return runs.get(runs.size() - 1).style;
	}

	/** The colour and formats a run's own § codes have switched on at a visible position. */
	private static <S> String codesAt(List<Run<S>> runs, int visibleIndex) {
		int seen = 0;
		for (Run<S> r : runs) {
			int len = strip(r.text).length();
			if (visibleIndex < seen + len) return codesBefore(r.text, visibleIndex - seen);
			seen += len;
		}
		return "";
	}

	static String codesBefore(String raw, int visible) {
		String color = "";
		StringBuilder formats = new StringBuilder();
		int seen = 0;
		for (int i = 0; i < raw.length(); i++) {
			if (isCode(raw, i)) {
				char k = Character.toLowerCase(raw.charAt(i + 1));
				if ("0123456789abcdef".indexOf(k) >= 0 || k == 'r') {
					color = k == 'r' ? "§r" : "§" + k;
					formats.setLength(0);
				} else {
					formats.append('§').append(k);
				}
				i++;
				continue;
			}
			if (seen == visible) break;
			seen++;
		}
		return color + formats;
	}

	/** The pieces between two visible positions, cut inside a run where needed (its § codes kept). */
	private static <S> List<Run<S>> slice(List<Run<S>> runs, int from, int to) {
		List<Run<S>> out = new ArrayList<Run<S>>();
		int seen = 0;
		for (Run<S> r : runs) {
			int len = strip(r.text).length();
			int a = Math.max(from, seen), b = Math.min(to, seen + len);
			if (a < b || len == 0 && seen >= from && seen < to) {
				if (a == seen && b == seen + len) {
					out.add(r);
				} else {
					String cut = cut(r.text, a - seen, b - seen);
					String lead = a > seen ? codesBefore(r.text, a - seen) : "";
					out.add(new Run<S>(lead + cut, r.style));
				}
			}
			seen += len;
		}
		return out;
	}

	static String cut(String raw, int from, int to) {
		StringBuilder out = new StringBuilder();
		int seen = 0;
		for (int i = 0; i < raw.length(); i++) {
			if (isCode(raw, i)) {
				if (seen >= from && seen < to) out.append(raw, i, i + 2);
				i++;
				continue;
			}
			if (seen >= from && seen < to) out.append(raw.charAt(i));
			seen++;
		}
		return out.toString();
	}

	// ---- The button ----------------------------------------------------------------------------

	private static String playerName() {
		try {
			return ArcticClient.platform() == null ? null : ArcticClient.platform().playerName();
		} catch (RuntimeException e) {
			return null;
		}
	}

	static boolean fromOther(String text) {
		return fromOther(text, null, playerName());
	}

	/** Whether the "server and system messages" setting is on (default on). */
	private static boolean serverMessages() {
		ClientConfig c = ArcticClient.config();
		return c == null || c.chatTranslateServerMessages;
	}

	static boolean fromOther(String text, Source source, String me) {
		return eligible(text, source, me, serverMessages());
	}

	/**
	 * Whether a message gets the button. Lines with no letters and the player's own lines never do. Other
	 * lines do when {@code serverMessages} is on; when it is off, only lines with another player's name in
	 * front. Prefer vanilla sender metadata: only flattened server and archived lines need prefix matching.
	 */
	static boolean eligible(String text, Source source, String me, boolean serverMessages) {
		String plain = strip(text == null ? "" : text);
		if (!hasLetter(plain)) return false;
		String sender;
		if (source != null) {
			if (source == Source.OUTGOING) return false;
			// No player sender in the metadata: a server or system line, like one without a prefix.
			if (source.sender == null || source.sender.trim().isEmpty()) return serverMessages;
			sender = source.sender;
		} else {
			if (OUTGOING.matcher(plain).find()) return false;
			int n = prefixLength(plain);
			if (n == 0) return serverMessages && !(me != null && !me.isEmpty() && clearlyOwn(plain, null, me));
			Matcher direct = DIRECT.matcher(plain);
			sender = direct.find() ? direct.group(1) : plain.substring(0, n);
			if (serverMessages) {
				// The prefix may be server text ("Welcome Alex: ..."): only the name as the sender token counts as own.
				if (me == null || me.isEmpty()) return true;
				return !clearlyOwn(plain, direct.find(0) ? direct.group(1) : null, me);
			}
		}
		if (me == null || me.isEmpty()) return true;
		return !Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(me) + "(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE)
				.matcher(sender).find();
	}

	/** Whether the line starts with the player's own name as the sender token (not just somewhere in the prefix). */
	private static boolean clearlyOwn(String plain, String directSender, String me) {
		if (directSender != null) return strip(directSender).trim().equalsIgnoreCase(me);
		String q = Pattern.quote(me);
		String rank = "(?:[\\[［【][^\\]］】]{1,32}[\\]］】]\\s?)*";
		String notWord = "(?<![A-Za-z0-9_])";
		return Pattern.compile("(?i)^" + rank + "(?:<[^<>]{0,40}?" + notWord + q + ">|" + q
				+ "\\s?(?::|：|»|❯|>|->|➤|\\|)|From\\s+" + q + ":|" + q + " whispers(?: to you)?:)").matcher(plain).find();
	}

	/** The button's size for a line this tall (GUI pixels). */
	static int size(Hover h) {
		return Math.max(8, Math.min(12, h.bottom - h.top));
	}

	/**
	 * Whether the mouse still counts as on the message: the version layer found its row (any row of it), and
	 * across it reaches the chat's edge, or the button when that sticks out past it.
	 */
	public static boolean holds(Hover h, int mx, int my) {
		int s = size(h);
		int right = Math.max(h.chatRight, h.endX + 2 + s + 1);
		return mx >= 0 && mx <= right;
	}

	/** Draw the button for the message under the mouse (null: none). Call from the chat screen's render. */
	public static void render(Gfx g, Hover h, int mx, int my, int screenW, int screenH) {
		button = null;
		buttonData = null;
		if (h == null || !enabled() || !holds(h, mx, my)) return;
		if (!fromOther(h.text, h.data.source, playerName())) return;
		int s = size(h);
		int x = Math.min(h.endX + 2, screenW - s - 1);
		int y = h.top + (h.bottom - h.top - s) / 2;
		if (EmojiPicker.captures(ArcticClient.config(), mx, my, screenW, screenH)
				|| EmojiPicker.captures(ArcticClient.config(), x + s - 1, y + s - 1, screenW, screenH)) return;
		boolean over = mx >= x && mx < x + s && my >= y && my < y + s;
		Entry e = entry(h.data);
		State st = e == null ? null : e.state;
		int bg;
		if (st == State.FAILED) bg = over ? 0xC0E05050 : 0x90A03030;
		else if (st == State.DONE && !e.original) bg = over ? 0xD05CE1E6 : 0xA05CE1E6;
		else if (over) bg = 0xB05CE1E6;
		else bg = 0x80000000;
		if (st == State.PENDING) {
			// A soft pulse while the answer is on its way.
			double t = (System.currentTimeMillis() % 900) / 900.0;
			int a = 0x60 + (int) (0x60 * (0.5 + 0.5 * Math.sin(t * Math.PI * 2)));
			bg = a << 24 | 0x5CE1E6;
		}
		g.newLayer();
		if (!g.roundedFill(x, y, x + s, y + s, 2, bg)) g.fill(x, y, x + s, y + s, bg);
		int icon = s - 2;
		g.texture("asset:icons/translate", x + 1, y + 1, icon, icon, 0, 0, 64, 64, 64, 64);
		button = new int[] {x, y, s, s};
		buttonData = h.data;
		if (over) tooltip(g, tip(e), mx, my, screenW);
	}

	private static String tip(Entry e) {
		if (e == null) return Lang.t("mods.chat_translate_button");
		switch (e.state) {
			case PENDING: return Lang.t("mods.chat_translate_working");
			case FAILED: return Lang.t("mods.chat_translate_retry", e.error);
			case SAME: return Lang.t("mods.chat_translate_same");
			case EMPTY: return Lang.t("mods.chat_translate_empty");
			default:
				String from = e.source.isEmpty() ? "" : " (" + e.source + ")";
				return e.original ? Lang.t("mods.chat_translate_show_translation") + from
						: Lang.t("mods.chat_translate_show_original") + from;
		}
	}

	private static void tooltip(Gfx g, String tip, int mx, int my, int screenW) {
		int w = g.textWidth(tip);
		int tx = Math.max(2, Math.min(mx + 6, screenW - w - 4));
		int ty = Math.max(2, my - 14);
		g.newLayer();
		g.fill(tx - 2, ty - 2, tx + w + 2, ty + 10, 0xF0101820);
		g.fill(tx - 2, ty + 10, tx + w + 2, ty + 11, 0xFF5CE1E6);
		g.text(tip, tx, ty, 0xFFFFFFFF, false);
	}

	/** A click in the chat screen: true when it was on the button (and is used up). */
	public static boolean click(int mx, int my, int mouseButton) {
		int[] b = button;
		ChatCopy.Data data = buttonData;
		if (b == null || data == null || mouseButton != 0 || !enabled()) return false;
		if (mx < b[0] || mx >= b[0] + b[2] || my < b[1] || my >= b[1] + b[3]) return false;
		toggle(data);
		return true;
	}

	/** The button drawn last frame as {x, y, w, h} (GUI pixels), or null (self-tests). */
	public static int[] button() {
		int[] b = button;
		return b == null ? null : b.clone();
	}

	/** The text of the message the button drawn last frame belongs to (self-tests). */
	public static String buttonMessage() {
		return buttonData == null ? null : buttonData.text;
	}

	/** The chat screen closed. */
	public static void closed() {
		button = null;
		buttonData = null;
	}
}
