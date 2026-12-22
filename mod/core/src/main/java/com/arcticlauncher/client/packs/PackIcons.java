package com.arcticlauncher.client.packs;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.looks.Http;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * Pack icons as textures: Modrinth's (converted to PNG by the launcher; many
 * are WebP) and your packs' own pack.png. Loaded in the background; until
 * then {@link #key} returns null and the list shows a placeholder.
 */
public final class PackIcons {
	private static final int MAX_ICON_BYTES = 512 * 1024;
	private static final int GALLERY_SIZE = 1024;
	/** Pictures up to this side are drawn bigger than they are: nearest keeps them crisp; bigger ones are filtered linearly. */
	static final int CRISP_SIDE = 512;
	private static final int GALLERY_SLOTS = 12;
	private static final int MAX_SIDE = 1024;
	private static final String PACK_PNG = "pack.png";

	private final Platform platform;
	private final String bridgeUrl;
	private final String secret;
	private final Gson gson = new Gson();
	/** Texture key → {width, height} (read from the PNG, for pictures drawn to fit). */
	private final Map<String, int[]> sizes = new ConcurrentHashMap<String, int[]>();
	private final ExecutorService galleryWorker = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "arctic-gallery");
		t.setDaemon(true);
		return t;
	});
	/** Source → texture name ("" = failed, don't retry). */
	private final Map<String, String> names = new ConcurrentHashMap<String, String>();
	/**
	 * Gallery sources, least recently used first. The platform has no way to
	 * release a texture, so gallery pictures share a few fixed texture names:
	 * a new picture takes over the oldest one's name and overwrites its texture.
	 */
	private final java.util.LinkedHashMap<String, Integer> gallerySlots = new java.util.LinkedHashMap<String, Integer>(16, 0.75f, true);
	private final ExecutorService worker = Executors.newFixedThreadPool(2, r -> {
		Thread t = new Thread(r, "arctic-icons");
		t.setDaemon(true);
		return t;
	});

	public PackIcons(Platform platform, int bridgePort, String bridgeSecret) {
		this.platform = platform;
		this.bridgeUrl = bridgePort > 0 && bridgeSecret != null ? "http://127.0.0.1:" + bridgePort : null;
		this.secret = bridgeSecret;
	}

	/** A Modrinth icon's texture key once loaded, else null (starts loading). */
	public String remote(final String url) {
		if (url == null || url.isEmpty() || bridgeUrl == null) {
			return null;
		}
		return lookup(url, () -> {
			JsonObject body = new JsonObject();
			body.addProperty("url", url);
			JsonObject reply = gson.fromJson(Http.send("POST", bridgeUrl + "/v1/icon", secret, body.toString()), JsonObject.class);
			return java.util.Base64.getDecoder().decode(reply.get("png").getAsString());
		});
	}

	/** Whether a picture of this size is drawn smoothed (a big one shrunk) rather than nearest (a small one magnified). */
	static boolean smooth(int w, int h) {
		return Math.max(w, h) > CRISP_SIDE;
	}

	/**
	 * A gallery picture: texture and size once loaded, else null (starts loading, one at a time).
	 * {@code url} is the original, {@code thumb} the fallback when the original can't be fetched or read.
	 */
	public Image gallery(final String url, final String thumb) {
		if (!ModrinthUrls.allowed(url) || bridgeUrl == null) {
			return null;
		}
		String source = "gallery:" + url;
		String key = lookup(source, galleryTexture(source), galleryWorker, () -> {
			try {
				return galleryPng(url);
			} catch (Exception e) {
				if (thumb == null || thumb.equals(url) || !ModrinthUrls.allowed(thumb)) {
					throw e;
				}
				return galleryPng(thumb);
			}
		});
		int[] size = key == null ? null : sizes.get(key);
		return size == null ? null : new Image(key, size[0], size[1]);
	}

	/** A gallery picture as a PNG from the launcher: shrunk to fit {@link #GALLERY_SIZE}, never enlarged. */
	private byte[] galleryPng(String url) throws Exception {
		JsonObject body = new JsonObject();
		body.addProperty("url", url);
		body.addProperty("size", GALLERY_SIZE);
		body.addProperty("shrink_only", true);
		JsonObject reply = gson.fromJson(Http.send("POST", bridgeUrl + "/v1/icon", secret, body.toString()), JsonObject.class);
		return java.util.Base64.getDecoder().decode(reply.get("png").getAsString());
	}

	/** A loaded picture. */
	public static final class Image {
		public final String key;
		public final int w;
		public final int h;

		Image(String key, int w, int h) {
			this.key = key;
			this.w = w;
			this.h = h;
		}
	}

	/** Width and height from a PNG's header, or null when it isn't a sane PNG. */
	static int[] pngSize(byte[] png) {
		if (png == null || png.length < 24 || (png[0] & 0xFF) != 0x89 || png[1] != 'P' || png[2] != 'N' || png[3] != 'G') {
			return null;
		}
		int w = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16) | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
		int h = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16) | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
		return w < 1 || h < 1 || w > MAX_SIDE || h > MAX_SIDE ? null : new int[] {w, h};
	}

	/** A pack's own pack.png (zip or folder) once loaded, else null. */
	public String local(final File pack) {
		if (pack == null || !pack.exists()) {
			return null;
		}
		return lookup(pack.getAbsolutePath() + "@" + pack.lastModified(), () -> readPackPng(pack));
	}

	private interface Source {
		byte[] load() throws Exception;
	}

	/** The texture name for a gallery picture; null when it is already known. Evicts the oldest picture when full. */
	private String galleryTexture(String source) {
		synchronized (gallerySlots) {
			if (gallerySlots.get(source) != null || names.containsKey(source)) {
				return null;
			}
			int slot;
			if (gallerySlots.size() < GALLERY_SLOTS) {
				slot = gallerySlots.size();
			} else {
				String oldest = gallerySlots.keySet().iterator().next();
				slot = gallerySlots.remove(oldest);
				String old = names.remove(oldest);
				if (old != null) {
					sizes.remove("look:" + old);
				}
			}
			gallerySlots.put(source, slot);
			return "icon-gallery-" + slot;
		}
	}

	private String lookup(final String source, final Source load) {
		return lookup(source, "icon-" + sha1(source), worker, load);
	}

	private String lookup(final String source, String newTexture, ExecutorService pool, final Source load) {
		String name = names.get(source);
		if (name != null) {
			if (!source.startsWith("gallery:")) {
				return name.isEmpty() || !ArcticClient.looks().isReady(name) ? null : "look:" + name;
			}
			synchronized (gallerySlots) {
				gallerySlots.get(source);
			}
			return name.isEmpty() || !ArcticClient.looks().isReady(name) ? null : "look:" + name;
		}
		if (newTexture == null) {
			return null;
		}
		final String texture = newTexture;
		names.put(source, texture);
		pool.execute(() -> {
			try {
				byte[] png = load.load();
				if (png == null || png.length == 0) {
					names.put(source, "");
					return;
				}
				int[] size = pngSize(png);
				if (size == null) {
					names.put(source, "");
					return;
				}
				sizes.put("look:" + texture, size);
				if (source.startsWith("gallery:")) {
					platform.registerPicture(texture, png, smooth(size[0], size[1]));
				} else {
					platform.registerTexture(texture, png, false);
				}
			} catch (Exception e) {
				names.put(source, "");
			}
		});
		return null;
	}

	private static byte[] readPackPng(File pack) throws IOException {
		if (pack.isDirectory()) {
			File png = new File(pack, PACK_PNG);
			return png.isFile() && png.length() <= MAX_ICON_BYTES ? Files.readAllBytes(png.toPath()) : null;
		}
		try (ZipFile zip = new ZipFile(pack)) {
			ZipEntry entry = zip.getEntry(PACK_PNG);
			if (entry == null || entry.getSize() > MAX_ICON_BYTES) {
				return null;
			}
			try (InputStream in = zip.getInputStream(entry)) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) > 0 && out.size() <= MAX_ICON_BYTES) {
					out.write(buf, 0, n);
				}
				return out.toByteArray();
			}
		}
	}

	private static String sha1(String s) {
		try {
			byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
			StringBuilder out = new StringBuilder();
			for (int i = 0; i < 10; i++) {
				out.append(String.format("%02x", d[i]));
			}
			return out.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			return Integer.toHexString(s.hashCode());
		}
	}
}
