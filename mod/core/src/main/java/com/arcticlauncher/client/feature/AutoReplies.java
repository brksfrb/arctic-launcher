package com.arcticlauncher.client.feature;

import java.util.List;
import java.util.Locale;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.AutoReply;

/**
 * Auto Text: when a chat line contains your trigger text, send the answer
 * (a message or a command) a moment later. Placeholders work as in Quick Messages.
 */
public final class AutoReplies {
	public static final int MAX = 8;
	private static final long DELAY_MS = 700;
	/** One rule fires at most this often (servers kick for spam, and two rules can answer each other). */
	private static final long RULE_GAP_MS = 5_000;

	private String pending;
	private long sendAt;
	private String lastSaid = "";
	private final java.util.Map<AutoReply, Long> firedAt = new java.util.IdentityHashMap<AutoReply, Long>();

	/** A chat line arrived (any thread). */
	public synchronized void onChat(String line, boolean enabled, List<AutoReply> rules) {
		if (!enabled || line == null || pending != null) {
			return;
		}
		String text = line.toLowerCase(Locale.ROOT);
		if (!lastSaid.isEmpty() && text.contains(lastSaid)) {
			// The server echoing what we just sent must not trigger again.
			return;
		}
		long now = System.currentTimeMillis();
		for (AutoReply r : rules) {
			if (r == null || r.when == null || r.say == null || r.when.trim().isEmpty() || r.say.trim().isEmpty()) {
				continue;
			}
			Long last = firedAt.get(r);
			if (last != null && now - last < RULE_GAP_MS) {
				continue;
			}
			if (r.when.trim().startsWith("/")) {
				// A typed command alias, not a chat trigger.
				continue;
			}
			if (text.contains(r.when.trim().toLowerCase(Locale.ROOT))) {
				firedAt.put(r, now);
				pending = r.say.trim();
				sendAt = now + DELAY_MS;
				return;
			}
		}
	}

	/** Each tick: send when due. */
	public synchronized void tick(Platform platform) {
		if (pending != null && System.currentTimeMillis() >= sendAt) {
			String say = QuickMessages.fill(pending, platform);
			lastSaid = say.toLowerCase(Locale.ROOT);
			pending = null;
			platform.sendChat(say);
		}
	}

	/**
	 * The answer for a typed command ("/wami a b") when a rule's trigger starting with "/" matches its
	 * first word (case-insensitive, whole word), with {1} {2} ... and {args} replaced by the words typed
	 * after it; null when no alias matches. Position placeholders are filled when it is sent.
	 */
	public static String alias(String typed, List<AutoReply> rules) {
		if (typed == null || rules == null) {
			return null;
		}
		String[] words = typed.trim().split("\\s+");
		if (words.length == 0 || !words[0].startsWith("/")) {
			return null;
		}
		for (AutoReply r : rules) {
			if (r == null || r.when == null || r.say == null) {
				continue;
			}
			String when = r.when.trim();
			if (when.length() < 2 || !when.startsWith("/") || !when.equalsIgnoreCase(words[0])) {
				continue;
			}
			String out = r.say.trim();
			StringBuilder all = new StringBuilder();
			for (int i = 1; i < words.length; i++) {
				all.append(i > 1 ? " " : "").append(words[i]);
			}
			out = out.replace("{args}", all.toString());
			for (int i = 9; i >= 1; i--) {
				out = out.replace("{" + i + "}", i < words.length ? words[i] : "");
			}
			return out;
		}
		return null;
	}

	private static boolean expanding;

	/**
	 * A command or chat line you typed, with its leading "/" for commands. True when it was a command alias:
	 * it is not sent, its answer is sent instead (once: an answer that is itself an alias goes out as typed).
	 */
	public static boolean intercept(String typed, boolean enabled, List<AutoReply> rules, Platform platform) {
		if (!enabled || expanding || platform == null) {
			return false;
		}
		String answer = alias(typed, rules);
		if (answer == null) {
			return false;
		}
		if (!answer.trim().isEmpty()) {
			expanding = true;
			try {
				platform.sendChat(QuickMessages.fill(answer.trim(), platform));
			} finally {
				expanding = false;
			}
		}
		return true;
	}
}
