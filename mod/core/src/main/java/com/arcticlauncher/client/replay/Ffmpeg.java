package com.arcticlauncher.client.replay;

import com.arcticlauncher.client.looks.Http;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds a video encoder for export: FFmpeg on the PATH, else what Arctic
 * Launcher offers: on Windows the launcher itself (Windows' own H.264
 * encoder, nothing to download), elsewhere a copy of FFmpeg it downloads once.
 */
public final class Ffmpeg {
	private static final long POLL_MS = 500;

	private final String bridgeUrl;
	private final String secret;
	private final boolean nativeOnly;
	private final File runner = configured("arctic.video.runner");
	private final File encoder;
	private final File managed = configured("arctic.ffmpeg.managed");
	private volatile boolean asking;
	private File found;
	private volatile String state = "unknown";
	private volatile float progress;
	private volatile String error;
	private volatile long checkedAt;

	public Ffmpeg(int bridgePort, String bridgeSecret) {
		this(bridgePort, bridgeSecret, false);
	}

	public Ffmpeg(int bridgePort, String bridgeSecret, boolean nativeOnly) {
		this.bridgeUrl = bridgePort > 0 && bridgeSecret != null ? "http://127.0.0.1:" + bridgePort : null;
		this.secret = bridgeSecret;
		this.nativeOnly = nativeOnly;
		this.encoder = nativeOnly ? null : configured("arctic.video.encoder");
	}

	/** FFmpeg's path, or null while it's missing or downloading (then see {@link #state}). */
	public synchronized File get() {
		if (found != null && found.isFile()) {
			return found;
		}
		File override = configured("arctic.ffmpeg");
		found = override != null && override.isFile() ? override : onPath();
		if (found == null && encoder != null && encoder.isFile()) found = encoder;
		if (found == null && managed != null && managed.isFile()) found = managed;
		if (found != null) return found;

		long now = System.currentTimeMillis();
		if (!asking && now - checkedAt > POLL_MS) {
			checkedAt = now;
			ask("GET", null);
		}
		return found;
	}

	/** Is {@code exe} the launcher's built-in encoder (which takes different arguments)? */
	public boolean builtin(File exe) {
		return encoder != null && encoder.equals(exe);
	}

	/** "missing", "downloading", "ready", "unavailable" (no launcher) or "unknown". */
	public synchronized String state() {
		return found != null && found.isFile() ? "ready" : bridgeUrl == null ? "unavailable" : state;
	}

	public float progress() {
		return progress;
	}

	public String error() {
		return error;
	}

	/** Ask the launcher to download FFmpeg. */
	public void download() {
		if (asking || "downloading".equals(state)) return;
		state = "downloading";
		progress = 0;
		ask("POST", "{}");
	}

	private void ask(final String method, final String body) {
		if (bridgeUrl == null) {
			return;
		}
		asking = true;
		Thread t = new Thread(() -> {
			try {
				String json = Http.send(method, bridgeUrl + (nativeOnly ? "/v1/ffmpeg/capture" : "/v1/ffmpeg"), secret, body);
				updateStatus(new JsonParser().parse(json).getAsJsonObject());
			} catch (Exception e) {
				error = e.getMessage();
			} finally { asking = false; }
		}, "arctic-ffmpeg");
		t.setDaemon(true);
		t.start();
	}

	void updateStatus(JsonObject reply) {
		// Readiness is determined locally. The bridge only reports download status.
		String status = reply.has("state") ? reply.get("state").getAsString() : "missing";
		state = "ready".equals(status) ? "missing" : status;
		progress = reply.has("progress") ? reply.get("progress").getAsFloat() : 0;
		error = reply.has("error") && !reply.get("error").isJsonNull() ? reply.get("error").getAsString() : null;
	}

	/** All tool work inherits a background process priority when the launcher is available. */
	ProcessBuilder command(List<String> args) {
		List<String> command = new ArrayList<String>();
		if (runner != null && runner.isFile()) {
			command.add(runner.getAbsolutePath()); command.add("--video-tool");
		} else if (!System.getProperty("os.name", "").toLowerCase().contains("win") && new File("/usr/bin/nice").isFile()) {
			command.add("/usr/bin/nice"); command.add("-n"); command.add("10");
		}
		command.addAll(args);
		return new ProcessBuilder(command);
	}

	private static File configured(String property) {
		String path = System.getProperty(property);
		return path == null || path.isEmpty() ? null : new File(path).getAbsoluteFile();
	}

	public static File onPath() {
		String path = System.getenv("PATH");
		if (path == null) {
			return null;
		}
		String exe = System.getProperty("os.name", "").toLowerCase().contains("win") ? "ffmpeg.exe" : "ffmpeg";
		for (String dir : path.split(File.pathSeparator)) {
			File f = new File(dir, exe);
			if (f.isFile()) {
				return f;
			}
		}
		return null;
	}
}
