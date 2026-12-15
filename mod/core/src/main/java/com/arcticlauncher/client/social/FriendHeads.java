package com.arcticlauncher.client.social;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.arcticlauncher.client.looks.Http;
import com.arcticlauncher.client.looks.Looks;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Friends' faces for the Friends page: their skin from Mojang (the same
 * lookup the game makes for any player it shows), registered once as a
 * texture. Only Microsoft accounts have skins; the page draws an initial
 * for everyone else, and while a skin is on its way.
 */
public final class FriendHeads {
	private static final String PROFILE = "https://sessionserver.mojang.com/session/minecraft/profile/";
	/** Skins only ever come from Mojang's texture host. */
	private static final String TEXTURES = "://textures.minecraft.net/";
	private static final int MAX_SKIN = 64 * 1024;
	/** Asked again after a failure no sooner than this. */
	private static final long RETRY_MS = 5 * 60 * 1000L;

	/** A skin ready to draw: its texture key and size. */
	public static final class Head {
		public final String key;
		public final int texW;
		public final int texH;

		Head(String key, int texW, int texH) {
			this.key = key;
			this.texW = texW;
			this.texH = texH;
		}
	}

	private final Looks looks;
	private final Gson gson = new Gson();
	private final Map<String, Head> heads = new ConcurrentHashMap<String, Head>();
	/** Lookups going or failed (uuid → when), so each is asked once. */
	private final Map<String, Long> asked = new ConcurrentHashMap<String, Long>();
	private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "arctic-friend-heads");
		t.setDaemon(true);
		return t;
	});

	FriendHeads(Looks looks) {
		this.looks = looks;
	}

	/** The face to draw for this account (no dashes), or null for now: the lookup starts on the first ask. */
	public Head head(String uuid) {
		if (uuid == null || uuid.length() != 32 || uuid.charAt(12) != '4') {
			return null;
		}
		Head h = heads.get(uuid);
		if (h != null) {
			return looks.isReady(h.key.substring(5)) ? h : null;
		}
		Long at = asked.get(uuid);
		long now = System.currentTimeMillis();
		if (at != null && (at == 0L || now - at < RETRY_MS)) {
			return null;
		}
		asked.put(uuid, 0L);
		worker.execute(() -> load(uuid));
		return null;
	}

	private void load(String uuid) {
		try {
			JsonObject profile = gson.fromJson(Http.getText(PROFILE + uuid, null), JsonObject.class);
			String url = null;
			for (JsonElement e : profile.getAsJsonArray("properties")) {
				JsonObject p = e.getAsJsonObject();
				if (!"textures".equals(p.get("name").getAsString())) {
					continue;
				}
				String json = new String(java.util.Base64.getDecoder().decode(p.get("value").getAsString()), StandardCharsets.UTF_8);
				JsonObject skin = gson.fromJson(json, JsonObject.class).getAsJsonObject("textures").getAsJsonObject("SKIN");
				url = skin == null ? null : skin.get("url").getAsString();
			}
			if (url == null || !url.contains(TEXTURES) || !(url.startsWith("http://") || url.startsWith("https://"))) {
				// No skin of their own: the default one is drawn as an initial instead.
				return;
			}
			byte[] png = Http.getBytes(url.replace("http://", "https://"), null);
			if (png.length > MAX_SKIN) {
				return;
			}
			int[] size = Social.pngSize(png);
			if (size[0] != 64 || (size[1] != 64 && size[1] != 32)) {
				return;
			}
			String hash = "head-" + uuid;
			looks.registerOwn(hash, png);
			heads.put(uuid, new Head("look:" + hash, size[0], size[1])); // i18n-ignore: a texture id
		} catch (Exception e) {
			asked.put(uuid, System.currentTimeMillis());
		}
	}
}
