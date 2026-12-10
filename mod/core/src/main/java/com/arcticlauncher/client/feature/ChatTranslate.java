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
 * are wrapped, pass the message's styled pieces through {@link #rewrite}. When a translation lands or
 * is toggled, {@link #generation()} moves on and they wrap the chat again.
 */
public final class ChatTranslate {
	/** "Show original" behaviour: the translation replaces the message (click for the original) … */
	public static final int MODE_REPLACE = 0;
	/** … or sits on a line under it. */
	public static final int MODE_BELOW = 1;

	/** Targets offered in the settings ("" = the game's language). Google's codes. */
	public static final String[] TARGETS = {"", "en", "tr", "de", "fr", "es", "pt", "it", "nl", "pl", "ru", "uk",
			"zh-CN", "zh-TW", "ja", "ko", "ar", "cs", "sv", "id", "vi", "hi"};
	/** Each target's name in its own language. */
	private static final String[] NAMES = {"", "English", "Türkçe", "Deutsch", "Français", "Español", "Português", // i18n-ignore
			"Italiano", "Nederlands", "Polski", "Русский", "Українська", "简体中文", "繁體中文", "日本語", "한국어", // i18n-ignore
			"العربية", "Čeština", "Svenska", "Bahasa Indonesia", "Tiếng Việt", "हिन्दी"}; // i18n-ignore

	public enum State { PENDING, DONE, SAME, FAILED }

	/** One message's translation (all lines with the same text share it). */
	public static final class Entry {
		public volatile State state = State.PENDING;
		public volatile String text = "";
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

		public Hover(String text, int endX, int top, int bottom, int chatRight) {
			this.text = text;
			this.endX = endX;
			this.top = top;
			this.bottom = bottom;
			this.chatRight = chatRight;
		}
	}

	/** A styled piece of a message: its text (may hold § codes) and the version's own style object. */
	public static final class Run<S> {
		public final String text;
		public final S style;

		public Run(String text, S style) {
			this.text = text;
			this.style = style;
		}

		@Override
		public String toString() { return text; }
	}

	private static final int CACHE = 400;
	private static final int MAX_ENTRIES = 300;
	private static final Pattern CODE = Pattern.compile("§[0-9A-FK-ORa-fk-or]");

	/** Message text -> state, for the current target. */
	private static final Map<String, Entry> ENTRIES = lru(MAX_ENTRIES);
	/** target + NUL + text -> result: the same line again (or the same text elsewhere) asks nobody. */
	private static final Map<String, TranslationService.Result> CACHED = lru(CACHE);

	private static final ExecutorService POOL = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
			new LinkedBlockingQueue<Runnable>(64), r -> {
				Thread t = new Thread(r, "arctic-translate");
				t.setDaemon(true);
				return t;
			}, new ThreadPoolExecutor.DiscardOldestPolicy());

	private static volatile int generation;
	private static volatile TranslationService override;

	/** The button drawn last frame (for clicks), in GUI pixels; null when none. */
	private static int[] button;
	private static String buttonText;

	private ChatTranslate() {}

	private static <V> Map<String, V> lru(final int max) {
		return java.util.Collections.synchronizedMap(new LinkedHashMap<String, V>(16, 0.75f, true) {
			private static final long serialVersionUID = 1L;

			@Override
			protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
				return size() > max;
			}
		});
	}

	public static boolean enabled() {
		ClientConfig c = ArcticClient.config();
		return c != null && c.chatTranslate && !c.chatOff;
	}

	/** Cheap check before {@link #rewrite}: false while no message has been translated (wrapping then skips this). */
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

	private static final Pattern[] PREFIXES = {
			// <Steve> hi
			Pattern.compile("^(?:\\[[^\\]]{1,32}\\]\\s?)*<[^<>]{1,40}>\\s*"),
			// [Guild] [MVP+] Steve: hi · Steve » hi · VIP Steve > hi · [Steve -> me] hi
			Pattern.compile("^(?:\\[[^\\]]{1,32}\\]\\s?)*(?:[^\\s:»>\\[\\]]{1,24}\\s)?[A-Za-z0-9_*~.]{2,24}\\s?(?::|»|>|->|➤|\\|)\\s*"),
			Pattern.compile("^\\[[^\\]]{1,40}(?:->|→|➜)[^\\]]{1,40}\\]\\s*"),
			// From Steve: hi · Steve whispers to you: hi
			Pattern.compile("^(?:From|To)\\s[A-Za-z0-9_]{2,16}:\\s*"), // i18n-ignore
			Pattern.compile("^[A-Za-z0-9_]{2,16} whispers(?: to you)?:\\s*"), // i18n-ignore
	};

	/** How many characters at the start are the sender (kept as is, not translated); 0 when none. */
	public static int prefixLength(String text) {
		if (text == null) return 0;
		for (Pattern p : PREFIXES) {
			Matcher m = p.matcher(text);
			if (m.find() && m.end() > 0) {
				String rest = text.substring(m.end());
				if (hasLetter(rest)) return m.end();
			}
		}
		return 0;
	}

	private static boolean hasLetter(String s) {
		for (int i = 0; i < s.length(); i++) {
			if (Character.isLetter(s.charAt(i))) return true;
		}
		return false;
	}

	/** What is sent: the message without its sender, formatting or edges. */
	public static String body(String text) {
		String plain = CODE.matcher(text == null ? "" : text).replaceAll("");
		String body = plain.substring(prefixLength(plain)).trim();
		return body.length() > TranslationService.MAX_CHARS ? body.substring(0, TranslationService.MAX_CHARS) : body;
	}

	// ---- State ----------------------------------------------------------------------------------

	public static Entry entry(String text) {
		if (text == null) return null;
		Entry e = ENTRIES.get(text);
		ClientConfig c = ArcticClient.config();
		if (e != null && c != null && !e.target.equals(target(c))) {
			// The target changed since: start over.
			ENTRIES.remove(text);
			return null;
		}
		return e;
	}

	/** The button was clicked on the message with this text. */
	public static void toggle(String text) {
		Entry e = entry(text);
		if (e == null || e.state == State.FAILED) {
			request(text);
		} else if (e.state == State.DONE) {
			e.original = !e.original;
			generation++;
		}
	}

	/** Start translating (no-op when it's already going). */
	public static void request(final String text) {
		final ClientConfig c = ArcticClient.config();
		final String target = target(c);
		final String body = body(text);
		final Entry e = new Entry(target);
		ENTRIES.put(text, e);
		if (!hasLetter(body)) {
			e.state = State.SAME;
			return;
		}
		final String key = target + '\0' + body;
		TranslationService.Result hit = CACHED.get(key);
		if (hit != null) {
			finish(e, body, target, hit);
			return;
		}
		final TranslationService service = service(c);
		try {
			POOL.execute(() -> {
				try {
					TranslationService.Result r = service.translate(body, target);
					CACHED.put(key, r);
					finish(e, body, target, r);
				} catch (Exception ex) {
					fail(e, ex);
				}
			});
		} catch (RuntimeException ex) {
			fail(e, ex);
		}
	}

	private static void finish(Entry e, String body, String target, TranslationService.Result r) {
		String out = r.text.trim();
		e.source = r.source;
		e.text = out;
		boolean same = out.equalsIgnoreCase(body) || !r.source.isEmpty() && sameLanguage(r.source, target);
		e.state = same ? State.SAME : State.DONE;
		generation++;
	}

	static boolean sameLanguage(String a, String b) {
		String x = a.toLowerCase(Locale.ROOT), y = b.toLowerCase(Locale.ROOT);
		if (x.equals(y)) return true;
		// "zh-CN" and "zh-TW" are different scripts: only a bare match counts for those.
		return !x.startsWith("zh") && !y.startsWith("zh") && x.split("-")[0].equals(y.split("-")[0]);
	}

	private static void fail(Entry e, Exception ex) {
		String why = ex instanceof java.net.SocketTimeoutException ? Lang.t("mods.chat_translate_timed_out")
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
		CACHED.clear();
		generation++;
	}

	// ---- What a wrapped message shows -----------------------------------------------------------

	/**
	 * The message's pieces with the translation in: the sender, the timestamp and the rest kept as they
	 * were. {@code text} is the message's text (as {@link ChatCopy.Data} has it). Null when nothing
	 * changes (no translation, the original showing, or the text can't be found in the pieces).
	 */
	public static <S> List<Run<S>> rewrite(List<Run<S>> runs, String text) {
		if (text == null || runs == null || runs.isEmpty()) return null;
		Entry e = ENTRIES.get(text);
		if (e == null || e.state != State.DONE || e.original) return null;
		ClientConfig c = ArcticClient.config();
		if (c == null || !c.chatTranslate || !e.target.equals(target(c))) return null;
		return rewrite(runs, text, e.text, c.chatTranslateMode);
	}

	static <S> List<Run<S>> rewrite(List<Run<S>> runs, String text, String translated, int mode) {
		StringBuilder visible = new StringBuilder();
		for (Run<S> r : runs) visible.append(strip(r.text));
		String plain = strip(text);
		int at = visible.indexOf(plain);
		if (at < 0 || plain.isEmpty()) return null;
		int prefix = prefixLength(plain);
		// Leading spaces of the body stay where they were.
		while (prefix < plain.length() && Character.isWhitespace(plain.charAt(prefix))) prefix++;
		int start = at + prefix;
		int end = at + plain.length();
		while (end > start && Character.isWhitespace(visible.charAt(end - 1))) end--;
		if (start >= end) return null;
		S style = styleAt(runs, start);
		List<Run<S>> out = new ArrayList<Run<S>>();
		if (mode == MODE_BELOW) {
			out.addAll(runs);
			out.add(new Run<S>("\n§8» §7" + translated, style)); // i18n-ignore
			return out;
		}
		out.addAll(slice(runs, 0, start));
		out.add(new Run<S>(codesAt(runs, start) + translated, style));
		out.addAll(slice(runs, end, Integer.MAX_VALUE));
		return out;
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
	public static void render(Gfx g, Hover h, int mx, int my, int screenW) {
		button = null;
		buttonText = null;
		if (h == null || !enabled() || !holds(h, mx, my)) return;
		int s = size(h);
		int x = Math.min(h.endX + 2, screenW - s - 1);
		int y = h.top + (h.bottom - h.top - s) / 2;
		boolean over = mx >= x && mx < x + s && my >= y && my < y + s;
		Entry e = entry(h.text);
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
		buttonText = h.text;
		if (over) tooltip(g, tip(e), mx, my, screenW);
	}

	private static String tip(Entry e) {
		if (e == null) return Lang.t("mods.chat_translate_button");
		switch (e.state) {
			case PENDING: return Lang.t("mods.chat_translate_working");
			case FAILED: return Lang.t("mods.chat_translate_retry", e.error);
			case SAME: return Lang.t("mods.chat_translate_same");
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
		String text = buttonText;
		if (b == null || text == null || mouseButton != 0 || !enabled()) return false;
		if (mx < b[0] || mx >= b[0] + b[2] || my < b[1] || my >= b[1] + b[3]) return false;
		toggle(text);
		return true;
	}

	/** The button drawn last frame as {x, y, w, h} (GUI pixels), or null (self-tests). */
	public static int[] button() {
		int[] b = button;
		return b == null ? null : b.clone();
	}

	/** The text of the message the button drawn last frame belongs to (self-tests). */
	public static String buttonMessage() {
		return buttonText;
	}

	/** The chat screen closed. */
	public static void closed() {
		button = null;
		buttonText = null;
	}
}
