package com.arcticlauncher.client.looks;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * The account's own Minecraft skin, for the Cosmetics screen's player when no Arctic skin is worn
 * (which is what everyone then sees). Asked from Mojang's session server by UUID, as the game does
 * for every player it draws; the game's own default skin stands in for an offline account or when
 * Mojang can't be reached.
 */
final class MojangSkin {
	private static final Gson GSON = new Gson();
	private static final String PROFILE = "https://sessionserver.mojang.com/session/minecraft/profile/";
	private static final String MOJANG_SKINS_API = "https://api.minecraftservices.com/minecraft/profile/skins";
	/** Skins are only ever fetched from Mojang's texture host. */
	private static final String TEXTURES = "textures.minecraft.net/texture/";
	private static final long RETRY_MS = 60_000;
	/** Where the game keeps its default skin (1.19.3 moved it). */
	private static final String[] DEFAULTS = {
			"assets/minecraft/textures/entity/player/wide/steve.png", "assets/minecraft/textures/entity/steve.png"};

	/** Mojang accepts only 64x64 and 64x32 PNGs (HD skins stay on Arctic). */
	static boolean isMojangSize(byte[] png) {
		Pixels p = png == null ? null : Pixels.decode(png);
		return p != null && p.width == 64 && (p.height == 64 || p.height == 32);
	}

	/** Upload a 64x64 / 64x32 skin directly to the active Microsoft account's Mojang profile. */
	static void upload(String mcToken, byte[] png, boolean slim) throws java.io.IOException {
		if (mcToken == null || mcToken.isEmpty()) {
			throw new java.io.IOException("missing session token");
		}
		if (!isMojangSize(png)) {
			throw new java.io.IOException("Mojang only supports 64x64 or 64x32 skins"); // i18n-ignore
		}
		String boundary = "----arctic" + UUID.randomUUID().toString().replace("-", "");
		String variant = slim ? "slim" : "classic";
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		String head = "--" + boundary + "\r\n"
				+ "Content-Disposition: form-data; name=\"variant\"\r\n\r\n"
				+ variant + "\r\n"
				+ "--" + boundary + "\r\n"
				+ "Content-Disposition: form-data; name=\"file\"; filename=\"skin.png\"\r\n"
				+ "Content-Type: image/png\r\n\r\n"; // i18n-ignore: multipart header
		out.write(head.getBytes(StandardCharsets.UTF_8));
		out.write(png);
		out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
		Http.sendBytes("POST", MOJANG_SKINS_API, mcToken, out.toByteArray(), "multipart/form-data; boundary=" + boundary);
	}

	/** A skin's address and arm model, from a session-server profile. */
	static final class Found {
		final String url;
		final boolean slim;

		Found(String url, boolean slim) {
			this.url = url;
			this.slim = slim;
		}
	}

	private volatile Pixels pixels;
	private volatile boolean slim;
	private volatile boolean loading;
	private volatile long triedAt;
	private volatile Pixels fallback;

	/** The skin, once it is here (null until then; {@link #load} fetches it). */
	Pixels pixels() {
		return pixels;
	}

	boolean slim() {
		return slim;
	}

	/** Whether a fetch should start now (none running, none failed a moment ago); the caller then runs {@link #load}. */
	synchronized boolean claim(long now) {
		if (pixels != null || loading || now - triedAt <= RETRY_MS) {
			return false;
		}
		loading = true;
		triedAt = now;
		return true;
	}

	/** The answer is in: the skin is here, or a fetch has ended without one (the default skin stands in). */
	boolean settled() {
		return pixels != null || (triedAt != 0 && !loading);
	}

	/** Fetch the skin of {@code player}. Blocking; call off the render thread. */
	void load(UUID player) {
		try {
			Found found = parse(Http.getText(PROFILE + Looks.compact(player), null));
			if (found != null) {
				byte[] png = Http.get(found.url, null);
				Pixels decoded = Looks.fitsTexture(png, false) ? Pixels.decode(SkinFormat.modern(png)) : null;
				if (decoded != null) {
					slim = found.slim;
					pixels = decoded;
				}
			}
		} catch (Exception | StackOverflowError e) {
			// An offline account has no profile; the default skin stands in.
		} finally {
			loading = false;
		}
	}

	/** The skin in a session-server profile reply, or null when it has none (or isn't on Mojang's texture host). */
	static Found parse(String reply) {
		try {
			JsonObject profile = GSON.fromJson(reply, JsonObject.class);
			if (profile == null || !profile.has("properties") || !profile.get("properties").isJsonArray()) {
				return null;
			}
			for (JsonElement e : profile.getAsJsonArray("properties")) {
				if (!e.isJsonObject() || !"textures".equals(Looks.stringField(e.getAsJsonObject(), "name"))) {
					continue;
				}
				String value = Looks.stringField(e.getAsJsonObject(), "value");
				if (value == null) {
					continue;
				}
				JsonObject decoded = GSON.fromJson(new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8), JsonObject.class);
				JsonElement textures = decoded == null ? null : decoded.get("textures");
				JsonElement skin = textures != null && textures.isJsonObject() ? textures.getAsJsonObject().get("SKIN") : null;
				if (skin == null || !skin.isJsonObject()) {
					continue;
				}
				String url = Looks.stringField(skin.getAsJsonObject(), "url");
				String rest = url == null ? null : url.startsWith("http://") ? url.substring(7) : url.startsWith("https://") ? url.substring(8) : null;
				if (rest == null || !rest.startsWith(TEXTURES) || !Looks.isHashLike(rest.substring(TEXTURES.length()))) {
					return null;
				}
				JsonElement metadata = skin.getAsJsonObject().get("metadata");
				boolean slimArms = metadata != null && metadata.isJsonObject() && "slim".equals(Looks.stringField(metadata.getAsJsonObject(), "model"));
				return new Found("https://" + rest, slimArms);
			}
		} catch (RuntimeException e) {
			// Not a profile.
		}
		return null;
	}

	/** The game's default skin (from the game's own files), or a plain figure when it can't be read. */
	Pixels fallback() {
		Pixels known = fallback;
		if (known != null) {
			return known;
		}
		Pixels found = null;
		for (String path : DEFAULTS) {
			found = resource(MojangSkin.class.getClassLoader(), path);
			if (found == null) {
				found = resource(Thread.currentThread().getContextClassLoader(), path);
			}
			if (found != null) {
				break;
			}
		}
		fallback = found != null ? found : Pixels.solid(0xFFB8C4D6);
		return fallback;
	}

	private static Pixels resource(ClassLoader loader, String path) {
		if (loader == null) {
			return null;
		}
		try (InputStream in = loader.getResourceAsStream(path)) {
			if (in == null) {
				return null;
			}
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[4096];
			for (int n; (n = in.read(buffer)) > 0 && out.size() < 64 * 1024; ) {
				out.write(buffer, 0, n);
			}
			byte[] png = out.toByteArray();
			return Looks.fitsTexture(png, false) ? Pixels.decode(SkinFormat.modern(png)) : null;
		} catch (Exception e) {
			return null;
		}
	}
}
