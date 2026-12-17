package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.Platform;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Where the player's time goes, for the launcher's Stats page: each stretch spent in a server, in a
 * singleplayer world or in the menus is appended to {@code arctic-playtime.jsonl} in the game folder
 * as {@code {"k":"server|world|menu","n":"<address or world>","s":<start>,"e":<end>}} (Unix seconds).
 * The open stretch is written every minute, so a crash loses at most that; the launcher reads and
 * clears the file when the game closes. The file is appended to on a background thread: a write that
 * stalled on a busy disk once froze the game for 19 seconds (crash #880).
 */
public final class PlaytimeLog {
	private static final String FILE = "arctic-playtime.jsonl";
	private static final long FLUSH_MS = 60_000;
	/** A server address or world name longer than this is cut (nothing sensible is longer). */
	private static final int MAX_NAME = 120;
	/** How long the game closing waits for the last lines to be written. */
	private static final long CLOSE_WAIT_MS = 2000;
	private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "arctic-playtime-writer"); // i18n-ignore: a thread name
		t.setDaemon(true);
		return t;
	});

	private String kind = "";
	private String name = "";
	private long since;
	private File file;
	private boolean hooked;

	/** Every client tick: note where the player is now, and write a finished stretch. */
	public synchronized void tick(Platform platform) {
		long now = System.currentTimeMillis();
		if (!hooked) {
			hooked = true;
			file = new File(platform.configDir().getParentFile(), FILE);
			// The game closing writes the stretch that is still open.
			Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
				@Override
				public void run() {
					close();
				}
			}, "arctic-playtime"));
		}
		String nextKind;
		String nextName = "";
		if (!platform.inWorld()) {
			nextKind = "menu";
		} else {
			String server = platform.server();
			if (server == null || "Singleplayer".equals(server)) {
				nextKind = "world";
				String key = platform.worldKey();
				nextName = key == null ? "" : key;
			} else {
				nextKind = "server";
				nextName = server;
			}
		}
		if (nextName.length() > MAX_NAME) {
			nextName = nextName.substring(0, MAX_NAME);
		}
		if (!nextKind.equals(kind) || !nextName.equals(name)) {
			flush(now);
			kind = nextKind;
			name = nextName;
			since = now;
		} else if (now - since >= FLUSH_MS) {
			flush(now);
			since = now;
		}
	}

	/** Write the stretch that is open now (the game is closing). */
	public synchronized void close() {
		Future<?> last = flush(System.currentTimeMillis());
		kind = "";
		try {
			// One thread writes in order, so this line is written after every earlier one.
			(last != null ? last : WRITER.submit(() -> { })).get(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS);
		} catch (Exception e) {
			// A stuck disk must not hold the game's exit up.
		}
	}

	/** Queues the open stretch for writing; null when there is nothing to write. */
	private Future<?> flush(long now) {
		if (kind.isEmpty() || file == null || now - since < 1000) {
			return null;
		}
		JsonObject line = new JsonObject();
		line.addProperty("k", kind);
		line.addProperty("n", name);
		line.addProperty("s", since / 1000);
		line.addProperty("e", now / 1000);
		byte[] bytes = (line.toString() + "\n").getBytes(StandardCharsets.UTF_8);
		File target = file;
		try {
			return WRITER.submit(() -> append(target, bytes));
		} catch (RuntimeException e) {
			return null; // the writer is gone (the JVM is going down)
		}
	}

	private static void append(File target, byte[] bytes) {
		try (FileOutputStream out = new FileOutputStream(target, true)) {
			out.write(bytes);
		} catch (IOException e) {
			// Play time is a nicety: never let it hurt the game.
		}
	}
}
