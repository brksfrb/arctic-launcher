package com.arcticlauncher.client.looks;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The community skin and cape galleries the launcher browses ({@code GET /v1/gallery},
 * {@code GET /v1/cape-gallery}, {@code POST /v1/(cape-)gallery/<id>/use}): public, no sign-in.
 * The requests here block; callers run them off the render thread.
 */
public final class Gallery {
	/** Items asked for per request (the server allows 48, as the launcher asks). */
	public static final int PAGE = 48;
	private static final int MAX_NAME = 32;
	private static final int MAX_ITEMS = 2000;
	private static final Gson GSON = new Gson();

	/** One shared skin or cape. */
	public static final class Item {
		public final String id;
		public final String name;
		/** The texture hash on the Arctic server. */
		public final String texture;
		public final boolean slim;
		public final String author;
		public final long downloads;

		public Item(String id, String name, String texture, boolean slim, String author, long downloads) {
			this.id = id;
			this.name = name;
			this.texture = texture;
			this.slim = slim;
			this.author = author;
			this.downloads = downloads;
		}
	}

	/** One answer: its items and how many there are in all. */
	public static final class Page {
		public final List<Item> items;
		public final long total;
		/** How many items the server sent (before bad ones were left out): the next offset moves by this. */
		public final int returned;

		public Page(List<Item> items, long total) {
			this(items, total, items.size());
		}

		public Page(List<Item> items, long total, int returned) {
			this.items = items;
			this.total = total;
			this.returned = returned;
		}
	}

	private Gallery() {}

	/** Only https, or plain http to this PC (a local test server). */
	public static boolean secure(String base) {
		if (base == null) {
			return false;
		}
		try {
			URI u = new URI(base);
			String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
			if ("https".equals(scheme)) {
				return u.getHost() != null;
			}
			String host = u.getHost();
			return "http".equals(scheme) && ("127.0.0.1".equals(host) || "localhost".equals(host) || "[::1]".equals(host));
		} catch (Exception e) {
			return false;
		}
	}

	/** The browse URL, as the launcher builds it. */
	public static String browseUrl(String base, boolean capes, boolean newest, String query, int offset) {
		String sort = newest ? "new" : "popular";
		String q = encode(query);
		if (capes) {
			return base + "/v1/cape-gallery?sort=" + sort + "&q=" + q + "&offset=" + Math.max(0, offset) + "&limit=" + PAGE;
		}
		return base + "/v1/gallery?sort=" + sort + "&q=" + q + "&category=&offset=" + Math.max(0, offset) + "&limit=" + PAGE;
	}

	/** The "use" URL (counts a use, answers the texture hash). */
	public static String useUrl(String base, boolean capes, String id) {
		return base + (capes ? "/v1/cape-gallery/" : "/v1/gallery/") + encode(id) + "/use";
	}

	/** Percent-encodes the UTF-8 bytes of everything but ASCII letters and digits (trimmed first). */
	static String encode(String s) {
		StringBuilder out = new StringBuilder();
		for (byte b : (s == null ? "" : s.trim()).getBytes(StandardCharsets.UTF_8)) {
			int c = b & 0xFF;
			if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9') {
				out.append((char) c);
			} else {
				out.append('%').append(String.format("%02X", c));
			}
		}
		return out.toString();
	}

	/** Reads a browse answer; items without an id or a proper texture hash are left out. */
	public static Page parse(String json, boolean capes) {
		JsonElement root;
		try {
			root = GSON.fromJson(json, JsonElement.class);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("not a gallery answer");
		}
		if (root == null || !root.isJsonObject() || !root.getAsJsonObject().has("items") || !root.getAsJsonObject().get("items").isJsonArray()) {
			throw new IllegalArgumentException("not a gallery answer");
		}
		JsonObject o = root.getAsJsonObject();
		List<Item> items = new ArrayList<Item>();
		for (JsonElement e : o.getAsJsonArray("items")) {
			if (!e.isJsonObject() || items.size() >= PAGE) {
				continue;
			}
			JsonObject i = e.getAsJsonObject();
			String id = Looks.stringField(i, "id");
			String texture = Looks.stringField(i, "texture");
			if (id == null || id.isEmpty() || id.length() > 64 || !Looks.isHash(texture)) {
				continue;
			}
			String name = clip(Looks.stringField(i, "name"));
			String author = clip(Looks.stringField(i, "author"));
			boolean slim = !capes && "slim".equals(Looks.stringField(i, "model"));
			items.add(new Item(id, name == null ? "" : name, texture, slim, author == null ? "" : author, number(i, "downloads")));
		}
		long total = Math.max(items.size(), number(o, "total"));
		return new Page(Collections.unmodifiableList(items), total, Math.min(PAGE, o.getAsJsonArray("items").size()));
	}

	/** Reads a "use" answer: the texture hash. */
	public static String parseUse(String json) {
		try {
			JsonElement root = GSON.fromJson(json, JsonElement.class);
			String hash = root != null && root.isJsonObject() ? Looks.stringField(root.getAsJsonObject(), "texture") : null;
			if (Looks.isHash(hash)) {
				return hash;
			}
		} catch (RuntimeException e) {
			// Below.
		}
		throw new IllegalArgumentException("no texture in the answer");
	}

	/** The next page joined on (an item the server moved up meanwhile shows once). */
	public static List<Item> append(List<Item> shown, List<Item> more) {
		List<Item> out = new ArrayList<Item>(shown);
		java.util.Set<String> seen = new java.util.HashSet<String>();
		for (Item i : shown) {
			seen.add(i.id);
		}
		for (Item i : more) {
			if (out.size() < MAX_ITEMS && seen.add(i.id)) {
				out.add(i);
			}
		}
		return Collections.unmodifiableList(out);
	}

	/** A file name for a downloaded skin or cape: letters, digits, '-' and '_' only. */
	public static String fileName(String name, String fallback) {
		StringBuilder out = new StringBuilder();
		String s = name == null ? "" : name.trim();
		for (int i = 0; i < s.length() && out.length() < MAX_NAME; i++) {
			char c = s.charAt(i);
			if (Character.isLetterOrDigit(c) || c == '-' || c == '_') {
				out.append(c);
			} else if ((c == ' ' || c == '.') && out.length() > 0 && out.charAt(out.length() - 1) != '_') {
				out.append('_');
			}
		}
		while (out.length() > 0 && out.charAt(out.length() - 1) == '_') {
			out.setLength(out.length() - 1);
		}
		return (out.length() == 0 ? fallback : out.toString()) + ".png";
	}

	// ---- Requests (blocking) -------------------------------------------------------------------

	/** One page of the gallery. */
	public static Page browse(String base, boolean capes, boolean newest, String query, int offset) throws IOException {
		check(base);
		try {
			return parse(Http.getText(browseUrl(base, capes, newest, query, offset), null), capes);
		} catch (Http.Failed e) {
			if (capes && e.status == 404) {
				// An older server without a cape gallery (the launcher shows it empty too).
				return new Page(Collections.<Item>emptyList(), 0);
			}
			throw e;
		}
	}

	/** Counts a use of an item (as the launcher does on taking one) and returns its texture hash. */
	public static String use(String base, boolean capes, String id) throws IOException {
		check(base);
		return parseUse(Http.send("POST", useUrl(base, capes, id), null, "{}"));
	}

	/** The PNG of a texture (from the asset cache when there). */
	public static byte[] png(String base, final String hash) throws IOException {
		check(base);
		if (!Looks.isHash(hash)) {
			throw new IOException("bad texture");
		}
		final String url = base + "/v1/textures/" + hash + ".png";
		return AssetCache.get(hash, () -> Http.get(url, null));
	}

	private static void check(String base) throws IOException {
		if (!secure(base)) {
			throw new IOException("the Arctic server address is not https");
		}
	}

	private static String clip(String s) {
		return s != null && s.length() > MAX_NAME ? s.substring(0, MAX_NAME) : s;
	}

	private static long number(JsonObject o, String key) {
		JsonElement e = o.get(key);
		try {
			return e != null && e.isJsonPrimitive() ? Math.max(0, e.getAsLong()) : 0;
		} catch (RuntimeException bad) {
			return 0;
		}
	}
}
