package com.arcticlauncher.client.feature;

import java.util.Collection;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the sending player's name in a chat line so Chat Heads can render their skin face.
 */
public final class ChatHeadMatcher {
	private static final Pattern FORMATTING = Pattern.compile("§[0-9a-fk-orA-FK-OR]");
	private static final Pattern ANGLE_NAME = Pattern.compile("^\\s*<([A-Za-z0-9_]{2,16})>");
	private static final Pattern WORD = Pattern.compile("[A-Za-z0-9_]{2,16}");

	private ChatHeadMatcher() {}

	/**
	 * Returns the matching online player name (preserving the entry from {@code onlineNames}),
	 * or {@code null} if this chat line does not appear to be sent by an online player.
	 */
	public static String findSender(String rawMessage, Collection<String> onlineNames) {
		if (rawMessage == null || rawMessage.isEmpty() || onlineNames == null || onlineNames.isEmpty()) {
			return null;
		}
		String clean = FORMATTING.matcher(rawMessage).replaceAll("");
		// 1. Standard vanilla "<Name> msg"
		Matcher angle = ANGLE_NAME.matcher(clean);
		if (angle.find()) {
			String hit = matchOnline(angle.group(1), onlineNames);
			if (hit != null) {
				return hit;
			}
		}
		// 2. Prefix/rank formats like "[Owner] brksfrb2: hello" or "Steve » hi"
		int sep = firstSeparator(clean);
		if (sep <= 0) {
			return null;
		}
		String prefix = clean.substring(0, sep);
		Matcher w = WORD.matcher(prefix);
		String best = null;
		while (w.find()) {
			String hit = matchOnline(w.group(), onlineNames);
			if (hit != null) {
				best = hit;
			}
		}
		return best;
	}

	private static int firstSeparator(String s) {
		int best = -1;
		for (int i = 0; i < s.length(); i++) {
			char ch = s.charAt(i);
			if (ch == ':' || ch == '»' || ch == '>' || ch == '›') {
				// Skip timestamps like [18:05:13]
				if (ch == ':' && i > 0 && Character.isDigit(s.charAt(i - 1))
						&& i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) {
					continue;
				}
				best = i;
				break;
			}
		}
		return best;
	}

	private static String matchOnline(String candidate, Collection<String> onlineNames) {
		String lower = candidate.toLowerCase(Locale.ROOT);
		String ci = null;
		for (String name : onlineNames) {
			if (name == null) {
				continue;
			}
			if (name.equals(candidate)) {
				return name;
			}
			if (ci == null && name.toLowerCase(Locale.ROOT).equals(lower)) {
				ci = name;
			}
		}
		return ci;
	}
}
