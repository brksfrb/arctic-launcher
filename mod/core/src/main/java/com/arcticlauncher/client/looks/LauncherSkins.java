package com.arcticlauncher.client.looks;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import com.arcticlauncher.client.Lang;
/**
 * Your skin library in Arctic Launcher, for picking a skin in the game. The
 * launcher wears it (the same as clicking it there), so it saves and shows
 * the same way.
 */
public final class LauncherSkins {
	/** A skin in the library; {@link #texture} is registered for drawing. */
	public static final class Skin {
		public final String id;
		public final String name;
		public final boolean slim;
		public final String texture;

		Skin(String id, String name, boolean slim, String texture) {
			this.id = id;
			this.name = name;
			this.slim = slim;
			this.texture = texture;
		}
	}

	private static final Gson GSON = new Gson();
	private static final int MAX_SKINS = 60;
	private static final int MAX_NAME = 32;
	/** After wearing one, your look is asked for again this soon (and once more later). */
	private static final long[] RECHECK_MS = {2000, 6000};

	private final Platform platform;
	private final String bridgeUrl;
	private final String secret;
	private volatile List<Skin> skins = Collections.emptyList();
	private volatile List<String> capes = Collections.emptyList();
	private volatile boolean loading;
	private volatile boolean loaded;
	private volatile String problem;

	public LauncherSkins(Platform platform, int port, String secret) {
		this.platform = platform;
		this.bridgeUrl = port > 0 && secret != null ? "http://127.0.0.1:" + port : null;
		this.secret = secret;
	}

	public boolean available() {
		return bridgeUrl != null;
	}

	public List<Skin> skins() {
		return skins;
	}

	/** Your uploaded capes from the launcher (texture hashes, newest first). */
	public List<String> capes() {
		return capes;
	}

	public boolean loaded() {
		return loaded;
	}

	public String problem() {
		return problem;
	}

	/** Ask the launcher for the library (in the background). */
	public void refresh() {
		if (!available() || loading) {
			return;
		}
		loading = true;
		Thread t = new Thread(() -> {
			try {
				skins = parse(GSON.fromJson(Http.getText(bridgeUrl + "/v1/skins", secret), JsonElement.class));
				refreshCapes();
				problem = null;
			} catch (Exception e) {
				problem = Lang.t("looks.couldnt_reach_arctic_launcher");
				platform.log(false, "launcher skins: " + e);
			} finally {
				loaded = true;
				loading = false;
			}
		}, "arctic-skins");
		t.setDaemon(true);
		t.start();
	}

	/** Wear a library skin ({@code null}: your Minecraft skin). */
	public void wear(final String id) {
		if (!available()) {
			return;
		}
		Thread t = new Thread(() -> {
			try {
				JsonObject body = new JsonObject();
				body.addProperty("id", id);
				Http.send("POST", bridgeUrl + "/v1/skins/wear", secret, body.toString());
				for (long wait : RECHECK_MS) {
					Thread.sleep(wait);
					ArcticClient.looks().refreshOwn();
				}
			} catch (Exception e) {
				problem = Lang.t("looks.couldnt_change_your_skin");
				platform.log(false, "wear skin: " + e);
				ArcticClient.looks().failed(Lang.t("looks.couldnt_reach_arctic_launcher"));
			}
		}, "arctic-skins");
		t.setDaemon(true);
		t.start();
	}

	/** What became of {@link #add}. */
	public interface Added {
		/** {@code inLibrary}: the launcher took it (it is in the library and worn); false: there is no launcher that can, wear it directly. */
		void done(boolean inLibrary);

		/** The launcher refused it (the name, the file): {@code why} in its own words. */
		void refused(String why);
	}

	/**
	 * Add a skin file to the launcher's library under {@code name} and wear it (the same as "Add skin…"
	 * there). An older launcher doesn't know how, and a closed one can't: {@code then} hears false and the
	 * game uploads it itself.
	 */
	public void add(final String name, final byte[] png, final boolean slim, final Added then) {
		if (!available()) {
			then.done(false);
			return;
		}
		Thread t = new Thread(() -> {
			try {
				Http.send("POST", bridgeUrl + "/v1/skins/add", secret, addBody(name, png, slim));
			} catch (Http.Failed e) {
				platform.log(false, "add skin: " + e);
				if (e.status == 400) {
					then.refused(e.getMessage());
				} else {
					// 404 or 501: a launcher from before this could be asked.
					then.done(false);
				}
				return;
			} catch (Exception e) {
				platform.log(false, "add skin: " + e);
				then.done(false);
				return;
			}
			then.done(true);
			refreshNow();
			try {
				for (long wait : RECHECK_MS) {
					Thread.sleep(wait);
					ArcticClient.looks().refreshOwn();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}, "arctic-skins");
		t.setDaemon(true);
		t.start();
	}

	/** The body of {@code POST /v1/skins/add}. */
	static String addBody(String name, byte[] png, boolean slim) {
		JsonObject body = new JsonObject();
		body.addProperty("name", name.trim());
		body.addProperty("slim", slim);
		body.addProperty("png", Base64.getEncoder().encodeToString(png));
		return body.toString();
	}

	/** Read the library again, here and now (on a background thread already). */
	private void refreshNow() {
		try {
			skins = parse(GSON.fromJson(Http.getText(bridgeUrl + "/v1/skins", secret), JsonElement.class));
			problem = null;
			loaded = true;
		} catch (Exception e) {
			platform.log(false, "launcher skins: " + e);
		}
	}

	private List<Skin> parse(JsonElement reply) throws Exception {
		List<Skin> out = new ArrayList<Skin>();
		if (reply == null || !reply.isJsonArray()) {
			return out;
		}
		for (JsonElement e : reply.getAsJsonArray()) {
			if (!e.isJsonObject() || out.size() >= MAX_SKINS) {
				continue;
			}
			JsonObject o = e.getAsJsonObject();
			String id = Looks.stringField(o, "id");
			String png = Looks.stringField(o, "png");
			if (id == null || png == null) {
				continue;
			}
			byte[] bytes;
			try {
				bytes = Base64.getDecoder().decode(png);
			} catch (IllegalArgumentException bad) {
				continue;
			}
			String texture = sha1(bytes);
			ArcticClient.looks().registerOwn(texture, bytes);
			ArcticClient.looks().studio().remember(texture, bytes);
			String name = Looks.stringField(o, "name");
			if (name == null || name.isEmpty()) {
				name = Lang.t("looks.skin");
			} else if (name.length() > MAX_NAME) {
				name = name.substring(0, MAX_NAME);
			}
			JsonElement slim = o.get("slim");
			out.add(new Skin(id, name, slim != null && slim.isJsonPrimitive() && slim.getAsBoolean(), texture));
		}
		return Collections.unmodifiableList(out);
	}

	private void refreshCapes() {
		try {
			JsonElement reply = GSON.fromJson(Http.getText(bridgeUrl + "/v1/capes", secret), JsonElement.class);
			capes = parseCapes(reply);
		} catch (Exception ignored) {
			// Older launchers without /v1/capes simply keep the empty list.
		}
	}

	private List<String> parseCapes(JsonElement reply) {
		List<String> out = new ArrayList<String>();
		if (reply == null || !reply.isJsonArray()) {
			return out;
		}
		for (JsonElement e : reply.getAsJsonArray()) {
			if (!e.isJsonObject() || out.size() >= 32) {
				continue;
			}
			JsonObject o = e.getAsJsonObject();
			String hash = Looks.stringField(o, "hash");
			String png = Looks.stringField(o, "png");
			if (hash == null || hash.length() != 40 || png == null) {
				continue;
			}
			byte[] bytes;
			try {
				bytes = Base64.getDecoder().decode(png);
			} catch (IllegalArgumentException bad) {
				continue;
			}
			ArcticClient.looks().registerOwnCape(hash, bytes);
			out.add(hash);
		}
		return Collections.unmodifiableList(out);
	}

	private static String sha1(byte[] bytes) throws Exception {
		StringBuilder hex = new StringBuilder();
		for (byte b : MessageDigest.getInstance("SHA-1").digest(bytes)) {
			hex.append(String.format("%02x", b));
		}
		return hex.toString();
	}
}
