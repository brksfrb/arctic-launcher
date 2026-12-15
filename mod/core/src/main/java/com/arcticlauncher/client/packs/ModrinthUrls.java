package com.arcticlauncher.client.packs;

import java.net.URI;

/** Which addresses the pack pages may download from. */
public final class ModrinthUrls {
	private static final String CDN = "cdn.modrinth.com";

	private ModrinthUrls() {}

	/** https on Modrinth's CDN (no login part, no odd port) and nothing else. */
	public static boolean allowed(String url) {
		if (url == null || url.length() > 2048) {
			return false;
		}
		try {
			URI u = new URI(url);
			return "https".equalsIgnoreCase(u.getScheme()) && CDN.equalsIgnoreCase(u.getHost()) && u.getUserInfo() == null
					&& (u.getPort() == -1 || u.getPort() == 443);
		} catch (java.net.URISyntaxException e) {
			return false;
		}
	}
}
