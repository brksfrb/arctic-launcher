package com.arcticlauncher.client.feature;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.PlayerAction;

/**
 * The player menu's actions: what the wheel lists for a player, and what one of your own entries
 * sends. A click sends its line once, exactly as if you had typed it; nothing is ever sent on its own.
 */
public final class PlayerActions {
	/** Replaced by the name of the player you clicked. */
	public static final String PLACEHOLDER = "{player}";
	/** Your own entries at most: with the built-in ones they still fit one wheel. */
	public static final int MAX = 8;
	public static final int MAX_LABEL = 20;
	public static final int MAX_COMMAND = 200;
	/** Chat lines are cut to this (the game's limit). */
	static final int MAX_LENGTH = 256;
	/** Two clicks closer together than this send one line (a double click is not two commands). */
	static final long MIN_GAP_MS = 500;
	private static final int MAX_NAME = 16;

	/** What a wheel entry does. */
	public enum Kind {
		ADD_FRIEND, REMOVE_FRIEND, COPY_NAME, MUTE, UNMUTE, COMMAND
	}

	/** One entry on the wheel. */
	public static final class Entry {
		public final Kind kind;
		/** For {@link Kind#COMMAND}: its name on the wheel. Built-in entries are named by the menu. */
		public final String label;
		/** For {@link Kind#COMMAND}: the line that a click sends, with the name filled in. */
		public final String line;

		Entry(Kind kind, String label, String line) {
			this.kind = kind;
			this.label = label;
			this.line = line;
		}
	}

	private static long sentAt;

	private PlayerActions() {}

	/** The entries a new config starts with; each can be changed or deleted. */
	public static List<PlayerAction> defaults() {
		List<PlayerAction> out = new ArrayList<PlayerAction>();
		out.add(new PlayerAction("/msg", "/msg {player} hi")); // i18n-ignore
		out.add(new PlayerAction("/tpa", "/tpa {player}")); // i18n-ignore
		out.add(new PlayerAction("/party invite", "/party invite {player}")); // i18n-ignore
		return out;
	}

	/**
	 * A name the menu opens for: a Minecraft name (letters, digits, underscore, 16 at most), or one
	 * with the "." or "*" a Bedrock bridge puts in front. Anything else (a server's NPC with colors or
	 * spaces in its name) is no player to act on, and never reaches a command.
	 */
	public static boolean validName(String name) {
		if (name == null || name.isEmpty()) {
			return false;
		}
		int from = name.charAt(0) == '.' || name.charAt(0) == '*' ? 1 : 0;
		if (name.length() == from || name.length() - from > MAX_NAME) {
			return false;
		}
		for (int i = from; i < name.length(); i++) {
			char ch = name.charAt(i);
			boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_';
			if (!ok) {
				return false;
			}
		}
		return true;
	}

	/**
	 * The line {@code template} sends for {@code player}: every {player} (any case) replaced by the
	 * name, characters chat can't carry dropped, trimmed, and cut to the game's limit. "" when there
	 * is nothing to send.
	 */
	public static String fill(String template, String player) {
		if (template == null) {
			return "";
		}
		String name = player == null ? "" : player;
		StringBuilder out = new StringBuilder(template.length() + name.length());
		String lower = template.toLowerCase(Locale.ROOT);
		int at = 0;
		while (at < template.length()) {
			int next = lower.indexOf(PLACEHOLDER, at);
			if (next < 0) {
				out.append(template, at, template.length());
				break;
			}
			out.append(template, at, next).append(name);
			at = next + PLACEHOLDER.length();
		}
		StringBuilder clean = new StringBuilder(out.length());
		for (int i = 0; i < out.length(); i++) {
			char ch = out.charAt(i);
			// Control characters and the section sign get a player kicked ("Illegal characters in chat").
			if (ch >= ' ' && ch != 127 && ch != '\u00a7') {
				clean.append(ch);
			}
		}
		String line = clean.toString().trim();
		return line.length() > MAX_LENGTH ? line.substring(0, MAX_LENGTH) : line;
	}

	/** An entry's name on the wheel: its label, or its command when it has none. */
	public static String label(PlayerAction a) {
		String label = a.label == null ? "" : a.label.trim();
		if (!label.isEmpty()) {
			return label;
		}
		return a.command == null ? "" : a.command.replace(PLACEHOLDER, "").trim();
	}

	/**
	 * What the wheel lists for {@code player}: the built-in entries that can work right now, then your
	 * own. {@code canFriend}: signed in to Arctic friends; {@code isFriend}: already your friend.
	 */
	public static List<Entry> entries(ClientConfig c, String player, boolean canFriend, boolean isFriend) {
		List<Entry> out = new ArrayList<Entry>();
		if (canFriend) {
			out.add(new Entry(isFriend ? Kind.REMOVE_FRIEND : Kind.ADD_FRIEND, null, null));
		}
		out.add(new Entry(Kind.COPY_NAME, null, null));
		out.add(new Entry(muted(c.chatMuted, player) ? Kind.UNMUTE : Kind.MUTE, null, null));
		int own = 0;
		if (c.playerActions != null) {
			for (PlayerAction a : c.playerActions) {
				String line = a == null ? "" : fill(a.command, player);
				if (!line.isEmpty() && own < MAX) {
					out.add(new Entry(Kind.COMMAND, label(a), line));
					own++;
				}
			}
		}
		return out;
	}

	/** Send an entry's line, once. False when it was empty or came too soon after the last one. */
	public static boolean send(Platform platform, String line) {
		return send(platform, line, System.currentTimeMillis());
	}

	static synchronized boolean send(Platform platform, String line, long now) {
		if (line == null || line.isEmpty() || (sentAt != 0 && Math.abs(now - sentAt) < MIN_GAP_MS)) {
			return false;
		}
		sentAt = now;
		platform.sendChat(line);
		return true;
	}

	// ---- Chat Mute's list (comma-separated names) ------------------------------------------

	/** Is {@code name} on the muted list {@code csv}? */
	public static boolean muted(String csv, String name) {
		if (csv == null || name == null) {
			return false;
		}
		for (String part : csv.split(",")) {
			if (part.trim().equalsIgnoreCase(name)) {
				return true;
			}
		}
		return false;
	}

	/** The muted list with {@code name} added (once). */
	public static String mute(String csv, String name) {
		if (muted(csv, name)) {
			return csv;
		}
		String list = csv == null ? "" : csv.trim();
		while (list.endsWith(",")) {
			list = list.substring(0, list.length() - 1).trim();
		}
		return list.isEmpty() ? name : list + ", " + name;
	}

	/** The muted list without {@code name}. */
	public static String unmute(String csv, String name) {
		if (csv == null) {
			return "";
		}
		StringBuilder out = new StringBuilder();
		for (String part : csv.split(",")) {
			String p = part.trim();
			if (p.isEmpty() || p.equalsIgnoreCase(name)) {
				continue;
			}
			if (out.length() > 0) {
				out.append(", ");
			}
			out.append(p);
		}
		return out.toString();
	}

	// ---- Editing your own entries -----------------------------------------------------------

	/** Move the entry at {@code index} up ({@code by} -1) or down (+1); false at either end. */
	public static boolean move(List<PlayerAction> list, int index, int by) {
		int to = index + by;
		if (index < 0 || index >= list.size() || to < 0 || to >= list.size()) {
			return false;
		}
		java.util.Collections.swap(list, index, to);
		return true;
	}
}
