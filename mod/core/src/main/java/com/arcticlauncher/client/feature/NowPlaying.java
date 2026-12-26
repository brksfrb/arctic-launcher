package com.arcticlauncher.client.feature;

import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.RenderWork;
import com.arcticlauncher.client.looks.Http;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * Polls the launcher's local media bridge ({@code /v1/media}, {@code /v1/media/art}) for the
 * currently playing track (Windows SMTC / Linux MPRIS) when the Now Playing HUD widget is active.
 */
public final class NowPlaying {
	private static final Gson GSON = new Gson();
	private static final long POLL_MS = 1500L;

	private static volatile Platform platform;
	private static volatile String bridgeUrl;
	private static volatile String bridgeSecret;
	private static volatile State state = State.INACTIVE;
	private static volatile long lastPollMs;
	private static volatile String uploadedArtHash = "";
	private static volatile String uploadedTexKey;
	private static final AtomicBoolean POLLING = new AtomicBoolean(false);

	private NowPlaying() {}

	public static final class State {
		public static final State INACTIVE = new State(false, false, "", "", 0, 0, "", 0);
		public final boolean active;
		public final boolean playing;
		public final String title;
		public final String artist;
		public final long positionMs;
		public final long rawPositionMs;
		public final long durationMs;
		public final String artHash;
		public final long fetchedAtMs;

		public State(boolean active, boolean playing, String title, String artist,
				long positionMs, long durationMs, String artHash, long fetchedAtMs) {
			this(active, playing, title, artist, positionMs, positionMs, durationMs, artHash, fetchedAtMs);
		}

		public State(boolean active, boolean playing, String title, String artist,
				long positionMs, long rawPositionMs, long durationMs, String artHash, long fetchedAtMs) {
			this.active = active;
			this.playing = playing;
			this.title = title == null ? "" : title;
			this.artist = artist == null ? "" : artist;
			this.positionMs = Math.max(0, positionMs);
			this.rawPositionMs = Math.max(0, rawPositionMs);
			this.durationMs = Math.max(0, durationMs);
			this.artHash = artHash == null ? "" : artHash;
			this.fetchedAtMs = fetchedAtMs;
		}

		public long livePositionMs() {
			if (!playing) {
				return positionMs;
			}
			long elapsed = Math.max(0, System.currentTimeMillis() - fetchedAtMs);
			long cur = positionMs + elapsed;
			return durationMs > 0 ? Math.min(durationMs, cur) : cur;
		}

		public float progress() {
			if (durationMs <= 0) {
				return 0f;
			}
			return Math.max(0f, Math.min(1f, (float) livePositionMs() / (float) durationMs));
		}
	}

	public static void bridge(Platform p, int port, String secret) {
		platform = p;
		bridgeUrl = (port > 0 && secret != null && !secret.isEmpty()) ? "http://127.0.0.1:" + port : null;
		bridgeSecret = secret;
	}

	public static State current(ClientConfig c) {
		String url = bridgeUrl;
		if (url != null) {
			long now = System.currentTimeMillis();
			if (now - lastPollMs >= POLL_MS && POLLING.compareAndSet(false, true)) {
				lastPollMs = now;
				final boolean spotifyOnly = c != null && c.musicSpotifyOnly;
				final boolean wantArt = c == null || c.musicArt;
				Thread t = new Thread(() -> {
					try {
						poll(url, bridgeSecret, spotifyOnly, wantArt);
					} finally {
						POLLING.set(false);
					}
				}, "Arctic NowPlaying"); // i18n-ignore
				t.setDaemon(true);
				t.start();
			}
		}
		return state;
	}

	public static String artTextureKey(State s) {
		if (s == null || s.artHash.isEmpty()) {
			return null;
		}
		return s.artHash.equals(uploadedArtHash) ? uploadedTexKey : null;
	}

	private static void poll(String url, String secret, boolean spotifyOnly, boolean wantArt) {
		try {
			String endpoint = url + (spotifyOnly ? "/v1/media?spotify=1" : "/v1/media");
			String raw = Http.getText(endpoint, secret);
			if (raw == null || raw.isEmpty()) {
				state = State.INACTIVE;
				return;
			}
			JsonObject obj = GSON.fromJson(raw, JsonObject.class);
			if (obj == null || !obj.has("active") || !obj.get("active").getAsBoolean()) {
				state = State.INACTIVE;
				return;
			}
			boolean playing = obj.has("playing") && obj.get("playing").getAsBoolean();
			String title = obj.has("title") ? obj.get("title").getAsString() : "";
			String artist = obj.has("artist") ? obj.get("artist").getAsString() : "";
			long pos = obj.has("position_ms") ? obj.get("position_ms").getAsLong() : 0;
			long dur = obj.has("duration_ms") ? obj.get("duration_ms").getAsLong() : 0;
			String artHash = obj.has("art_hash") ? obj.get("art_hash").getAsString() : "";
			long now = System.currentTimeMillis();
			State prev = state;
			long anchorPos = pos;
			long anchorAt = now;
			if (prev != null && prev.active && prev.playing && playing
					&& prev.title.equals(title) && prev.artist.equals(artist) && prev.durationMs == dur) {
				long predicted = prev.livePositionMs();
				boolean minorJitter = Math.abs(pos - predicted) < 1500L;
				boolean staleCheckpoint = pos == prev.rawPositionMs && predicted < dur;
				if (minorJitter || staleCheckpoint) {
					anchorPos = prev.positionMs;
					anchorAt = prev.fetchedAtMs;
				}
			}
			state = new State(true, playing, title, artist, anchorPos, pos, dur, artHash, anchorAt);

			if (wantArt && !artHash.isEmpty() && !artHash.equals(uploadedArtHash)) {
				String artRaw = Http.getText(url + "/v1/media/art", secret);
				if (artRaw != null && !artRaw.isEmpty()) {
					JsonObject artObj = GSON.fromJson(artRaw, JsonObject.class);
					if (artObj != null && artObj.has("png")) {
						final byte[] png = Base64.getDecoder().decode(artObj.get("png").getAsString());
						final String key = "np_" + artHash; // i18n-ignore
						final String hash = artHash;
						final Platform p = platform;
						if (p != null && png.length > 0) {
							RenderWork.post(() -> {
								p.registerTexture(key, png, false);
								uploadedTexKey = "look:" + key;
								uploadedArtHash = hash;
							});
						}
					}
				}
			}
		} catch (Exception ignored) {
			// Bridge unavailable or no media session: stay quiet.
		}
	}

	public static volatile boolean chatHoverActive;
	public static volatile double chatMouseX = -1;
	public static volatile double chatMouseY = -1;
	private static boolean prevPlayPauseDown;
	private static boolean prevNextDown;
	private static boolean prevPrevDown;

	public static void setChatMouse(boolean chatOpen, double x, double y) {
		chatHoverActive = chatOpen;
		chatMouseX = x;
		chatMouseY = y;
	}

	public static void tick(Platform p, ClientConfig c, boolean screenOpen) {
		if (p == null || c == null) {
			return;
		}
		boolean pp = !screenOpen && p.isKeyDown(c.musicPlayPauseKey);
		boolean nx = !screenOpen && p.isKeyDown(c.musicNextKey);
		boolean pr = !screenOpen && p.isKeyDown(c.musicPrevKey);
		if (pp && !prevPlayPauseDown) {
			control("play_pause", c); // i18n-ignore
		}
		if (nx && !prevNextDown) {
			control("next", c); // i18n-ignore
		}
		if (pr && !prevPrevDown) {
			control("prev", c); // i18n-ignore
		}
		prevPlayPauseDown = pp;
		prevNextDown = nx;
		prevPrevDown = pr;
	}

	public static void control(String action, ClientConfig c) {
		final String url = bridgeUrl;
		final String secret = bridgeSecret;
		if (url == null || action == null || action.isEmpty()) {
			return;
		}
		final boolean spotifyOnly = c != null && c.musicSpotifyOnly;
		if ("play_pause".equals(action)) { // i18n-ignore
			State cur = state;
			if (cur != null && cur.active) {
				long live = cur.livePositionMs();
				state = new State(true, !cur.playing, cur.title, cur.artist, live, live, cur.durationMs, cur.artHash, System.currentTimeMillis());
			}
		}
		Thread t = new Thread(() -> {
			try {
				String body = "{\"action\":\"" + action + "\",\"spotify_only\":" + spotifyOnly + "}"; // i18n-ignore
				Http.send("POST", url + "/v1/media/control", secret, body); // i18n-ignore
				Thread.sleep(160L);
				lastPollMs = 0L;
			} catch (Exception ignored) {
			}
		}, "Arctic NowPlaying Control"); // i18n-ignore
		t.setDaemon(true);
		t.start();
	}

	public static String formatTime(long ms) {
		long totalSec = Math.max(0, ms / 1000L);
		long min = totalSec / 60L;
		long sec = totalSec % 60L;
		return min + ":" + (sec < 10 ? "0" : "") + sec; // i18n-ignore
	}
}
