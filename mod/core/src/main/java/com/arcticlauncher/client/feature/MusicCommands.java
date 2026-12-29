package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.notice.Notices;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Client-side `/music` chat commands (play, pause, skip, prev, queue, clear, np).
 * Intercepted locally before reaching the server so they work on every server and version.
 */
public final class MusicCommands {
	private static final int MAX_QUEUE = 30;
	private static final String TITLE = "Arctic Music";
	private static final List<String> QUEUE = new ArrayList<String>();
	static Consumer<String> urlOpener = MusicCommands::openUrlSystem;

	private MusicCommands() {}

	/** Returns true when `typed` was a `/music` command and was handled locally. */
	public static boolean intercept(String typed, ClientConfig config, Platform platform) {
		if (typed == null || platform == null) {
			return false;
		}
		String trimmed = typed.trim();
		String lower = trimmed.toLowerCase(Locale.ROOT);
		if (!lower.equals("/music") && !lower.startsWith("/music ")) {
			return false;
		}
		String rest = trimmed.length() > 6 ? trimmed.substring(6).trim() : "";
		if (rest.isEmpty() || "help".equalsIgnoreCase(rest)) {
			Notices.post(TITLE, "/music play [song|url] | pause | skip | prev | queue [song|url] | clear | np");
			return true;
		}
		int sp = rest.indexOf(' ');
		String sub = (sp < 0 ? rest : rest.substring(0, sp)).toLowerCase(Locale.ROOT);
		String arg = sp < 0 ? "" : rest.substring(sp + 1).trim();

		switch (sub) {
			case "play":
				if (!arg.isEmpty()) {
					urlOpener.accept(resolveUrl(arg, config));
					Notices.post(TITLE, "Playing: " + arg);
				} else {
					NowPlaying.State st = NowPlaying.current(config);
					if (!st.active && !QUEUE.isEmpty()) {
						String next = QUEUE.remove(0);
						urlOpener.accept(resolveUrl(next, config));
						Notices.post(TITLE, "Playing queued: " + next);
					} else if (!st.playing) {
						NowPlaying.control("play_pause", config);
						Notices.post(TITLE, "Resumed playback");
					} else {
						Notices.post(TITLE, "Already playing: " + st.title);
					}
				}
				return true;
			case "pause":
			case "toggle":
				NowPlaying.control("play_pause", config);
				Notices.post(TITLE, "Toggled play/pause");
				return true;
			case "skip":
			case "next":
				if (!QUEUE.isEmpty()) {
					String next = QUEUE.remove(0);
					urlOpener.accept(resolveUrl(next, config));
					Notices.post(TITLE, "Skipped to: " + next + " (" + QUEUE.size() + " left)");
				} else {
					NowPlaying.control("next", config);
					Notices.post(TITLE, "Skipped to next track");
				}
				return true;
			case "prev":
			case "back":
			case "previous":
				NowPlaying.control("prev", config);
				Notices.post(TITLE, "Previous track");
				return true;
			case "queue":
			case "q":
				if (arg.isEmpty()) {
					if (QUEUE.isEmpty()) {
						Notices.post(TITLE, "Queue empty — use /music queue <song or url>");
					} else {
						StringBuilder sb = new StringBuilder();
						for (int i = 0; i < Math.min(QUEUE.size(), 3); i++) {
							if (i > 0) sb.append(", ");
							sb.append(i + 1).append(". ").append(QUEUE.get(i));
						}
						if (QUEUE.size() > 3) sb.append(" (+").append(QUEUE.size() - 3).append(")");
						Notices.post(TITLE + " (" + QUEUE.size() + ")", sb.toString());
					}
				} else if (QUEUE.size() >= MAX_QUEUE) {
					Notices.post(TITLE, "Queue is full (" + MAX_QUEUE + ")");
				} else {
					QUEUE.add(arg);
					Notices.post(TITLE, "Queued (#" + QUEUE.size() + "): " + arg);
				}
				return true;
			case "clear":
				QUEUE.clear();
				Notices.post(TITLE, "Cleared queue");
				return true;
			case "np":
			case "now":
				NowPlaying.State st = NowPlaying.current(config);
				if (!st.active) {
					Notices.post(TITLE, "Nothing is playing right now");
				} else {
					String artist = st.artist == null || st.artist.isEmpty() ? "" : " - " + st.artist;
					String time = st.durationMs > 0
							? " [" + NowPlaying.formatTime(st.livePositionMs()) + "/" + NowPlaying.formatTime(st.durationMs) + "]"
							: "";
					Notices.post(TITLE, (st.playing ? "\u25b6 " : "\u23f8 ") + st.title + artist + time);
				}
				return true;
			default:
				Notices.post(TITLE, "Unknown subcommand — try /music help");
				return true;
		}
	}

	static String resolveUrl(String queryOrUrl, ClientConfig config) {
		String q = queryOrUrl.trim();
		if (q.startsWith("https://") || q.startsWith("http://") || q.startsWith("spotify:")) {
			return q;
		}
		try {
			String enc = URLEncoder.encode(q, StandardCharsets.UTF_8.name()).replace("+", "%20");
			if (config != null && config.musicSpotifyOnly) {
				return "https://open.spotify.com/search/" + enc;
			}
			return "https://music.youtube.com/search?q=" + enc;
		} catch (Exception e) {
			return "https://music.youtube.com/search?q=" + q.replace(" ", "%20");
		}
	}

	private static void openUrlSystem(String url) {
		if (url == null || url.isEmpty()) return;
		if (!url.startsWith("https://") && !url.startsWith("http://") && !url.startsWith("spotify:")) return;
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		try {
			String[] cmd;
			if (os.contains("win")) {
				cmd = new String[] {"rundll32", "url.dll,FileProtocolHandler", url};
			} else if (os.contains("mac")) {
				cmd = new String[] {"open", url};
			} else {
				cmd = new String[] {"xdg-open", url};
			}
			new ProcessBuilder(cmd).redirectErrorStream(true).start();
		} catch (IOException ignored) {
		}
	}

	static void clearForTest() {
		QUEUE.clear();
	}

	static int queueSizeForTest() {
		return QUEUE.size();
	}
}
