package com.arcticlauncher.client.looks;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Fingerprints of the server being played on. Two Arctic accounts can use the same in-game name,
 * and on offline-mode servers a player's UUID comes from the name alone, so the Arctic server
 * tells them apart by where each one plays: a check-in carries these, and so does a lookup.
 * Only hashes leave the game (never the address), whatever the "show friends my server" choice;
 * they are kept while the player is in the world and shown to no one.
 *
 * <p>Two marks: one of the address as typed, one of the address it resolves to, so two players
 * who reached the same server through different names for it still match.
 */
final class ServerMarks {
	private static final int DEFAULT_PORT = 25565;

	private ServerMarks() {
	}

	/** Marks for {@code address} (none for no server or singleplayer). Looks the name up: not for the game thread. */
	static List<String> of(String address) {
		String[] hostPort = split(address);
		if (hostPort == null) {
			return Collections.emptyList();
		}
		List<String> marks = new ArrayList<String>();
		marks.add(mark(hostPort[0] + ":" + hostPort[1]));
		String resolved = resolve(hostPort[0]);
		if (resolved != null) {
			String second = mark(resolved + ":" + hostPort[1]);
			if (!marks.contains(second)) {
				marks.add(second);
			}
		}
		return marks;
	}

	/** Lower-case host and port of an address as the game shows it, or null when there is none. */
	static String[] split(String address) {
		if (address == null) {
			return null;
		}
		String a = address.trim().toLowerCase(Locale.ROOT);
		if (a.isEmpty() || "singleplayer".equals(a)) {
			return null;
		}
		String host = a;
		String port = String.valueOf(DEFAULT_PORT);
		if (a.startsWith("[")) {
			// [v6]:port
			int end = a.indexOf(']');
			if (end < 0) {
				return null;
			}
			host = a.substring(1, end);
			if (a.length() > end + 2 && a.charAt(end + 1) == ':') {
				port = a.substring(end + 2);
			}
		} else {
			int colon = a.lastIndexOf(':');
			// One colon: host:port. More: a bare IPv6 address.
			if (colon >= 0 && a.indexOf(':') == colon) {
				host = a.substring(0, colon);
				port = a.substring(colon + 1);
			}
		}
		while (host.endsWith(".")) {
			host = host.substring(0, host.length() - 1);
		}
		if (host.isEmpty() || !port.matches("\\d{1,5}")) {
			return null;
		}
		return new String[] {host, port};
	}

	/** The first (in sorted order, so everyone picks the same) address the host resolves to. */
	private static String resolve(String host) {
		try {
			InetAddress[] all = InetAddress.getAllByName(host);
			String[] texts = new String[all.length];
			for (int i = 0; i < all.length; i++) {
				texts[i] = all[i].getHostAddress().toLowerCase(Locale.ROOT);
			}
			Arrays.sort(texts);
			return texts.length == 0 ? null : texts[0];
		} catch (Exception e) {
			return null;
		}
	}

	/** 64 lower-case hex characters. */
	static String mark(String hostPort) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(("arctic-at|" + hostPort).getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder(64);
			for (byte b : digest) {
				hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
			}
			return hex.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
