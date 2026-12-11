package com.arcticlauncher.agent;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;

/**
 * Tells the Arctic server this player is on Arctic right now, as the Arctic Client does while it is in a
 * world: {@code POST /v1/online {"as": <the UUID the player has in this world>}} every minute. Without
 * it the server never marks the player "on Arctic", and nobody (the player's own game included) shows
 * the badge: the server answers {@code "arctic": true} only for a UUID somebody checked in as moments ago.
 *
 * <p>The sign-in token comes from the launcher in {@code config/arctic-agent-session.json} (never on the
 * command line): the agent reads it once and deletes the file. The token goes only to the server the agent
 * was started with. No token (offline launcher, failed sign-in, started by hand) means no check-in and no
 * badge, nothing else.
 */
final class Presence {
	static final String FILE = "arctic-agent-session.json";
	/** A check-in counts for 150 s on the server. */
	static final long EVERY_MS = 60_000;
	static final long POLL_MS = 5_000;
	static final long RETRY_MS = 30_000;
	/** How often the session file is looked for while there is no token. */
	static final long FILE_MS = 5_000;
	private static final int TIMEOUT_MS = 5_000;

	/** Where check-ins go: the server, or a fake in tests. */
	interface Sender {
		void send(String json, String token) throws IOException;
	}

	private final Hooks hooks;
	private final File configDir;
	private final String server;
	private final Sender sender;
	private final Looks.Clock clock;
	private volatile String token;
	private long nextFile;
	private long nextSend;
	private UUID sent;
	private boolean saidFailure;
	/** The last check-in failed: the next waits for {@link #RETRY_MS} whichever UUID it is for. */
	private boolean retrying;

	Presence(Hooks hooks, File configDir, String server, Sender sender, Looks.Clock clock) {
		this.hooks = hooks;
		this.configDir = configDir;
		this.server = server;
		this.sender = sender;
		this.clock = clock;
	}

	/** Starts the background thread (and the sign-off at exit) for a launcher-told account; false when there is no account. */
	static boolean start(final Presence p, boolean hasAccount) {
		if (!hasAccount) {
			return false;
		}
		Thread t = new Thread("ArcticAgent presence") {
			@Override
			public void run() {
				while (true) {
					try {
						p.tick();
						Thread.sleep(POLL_MS);
					} catch (InterruptedException e) {
						return;
					} catch (Throwable e) {
						Log.problem("presence: " + e);
					}
				}
			}
		};
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY + 1);
		t.start();
		Runtime.getRuntime().addShutdownHook(new Thread("ArcticAgent sign-off") {
			@Override
			public void run() {
				p.signOff();
			}
		});
		return true;
	}

	/** One round: finds the token, and checks in when the player is in a world and it is time. */
	void tick() {
		if (!Agent.active()) {
			// Something that does its own skins turned up (the Arctic Client checks in itself).
			return;
		}
		long now = clock.now();
		if (token == null) {
			if (now < nextFile) {
				return;
			}
			nextFile = now + FILE_MS;
			token = readToken(new File(configDir, FILE), server);
			if (token == null) {
				return;
			}
		}
		UUID world = hooks.worldSelf();
		if (world == null || now < nextSend && (retrying || world.equals(sent))) {
			return;
		}
		try {
			sender.send("{\"as\":\"" + Looks.compact(world) + "\"}", token);
			nextSend = now + EVERY_MS;
			sent = world;
			saidFailure = false;
			retrying = false;
			Log.info("on Arctic: checked in as " + world);
			hooks.checkedIn(world);
		} catch (Throwable e) {
			nextSend = now + RETRY_MS;
			retrying = true;
			if (e instanceof Looks.HttpStatusException && ((Looks.HttpStatusException) e).status == 401) {
				// The sign-in ran out (a long session): the launcher is not there to give another.
				token = null;
				nextFile = now + FILE_MS;
			}
			if (!saidFailure) {
				saidFailure = true;
				Log.info("on Arctic: check-in failed (" + e + "); trying again");
			}
		}
	}

	/** At exit: the server stops counting the player as on Arctic right away. */
	void signOff() {
		final String t = token;
		if (t == null || sent == null) {
			return;
		}
		Thread off = new Thread("ArcticAgent sign-off send") {
			@Override
			public void run() {
				try {
					sender.send("{\"as\":null}", t);
				} catch (Throwable e) {
					// The check-in runs out on its own.
				}
			}
		};
		off.setDaemon(true);
		off.start();
		try {
			off.join(1500);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * The token in the launcher's session file for this server (the file is deleted once read), or null:
	 * no file, a malformed one, or one written for another server.
	 */
	static String readToken(File file, String server) {
		if (!file.isFile() || file.length() > 16 * 1024) {
			return null;
		}
		try {
			String text = new String(Files.readAllBytes(file.toPath()), Charset.forName("UTF-8"));
			if (!file.delete()) {
				file.deleteOnExit();
			}
			Object parsed = Json.parse(text);
			if (!(parsed instanceof Map)) {
				return null;
			}
			Map<?, ?> o = (Map<?, ?>) parsed;
			Object url = o.get("url");
			Object token = o.get("token");
			if (!(url instanceof String) || !(token instanceof String)) {
				return null;
			}
			String u = (String) url;
			if (u.endsWith("/")) {
				u = u.substring(0, u.length() - 1);
			}
			if (!u.equals(server) || !isToken((String) token)) {
				return null;
			}
			return (String) token;
		} catch (Throwable e) {
			return null;
		}
	}

	/** A session token as the server issues them: printable, no spaces, not long. */
	static boolean isToken(String s) {
		if (s.length() < 8 || s.length() > 512) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c <= ' ' || c >= 127 || c == '"' || c == '\\') {
				return false;
			}
		}
		return true;
	}

	/** The real sender: HTTPS (or the test server's HTTP) POST with the bearer token. */
	static Sender http(final String server) {
		return new Sender() {
			@Override
			public void send(String json, String token) throws IOException {
				HttpURLConnection c = (HttpURLConnection) new URL(server + "/v1/online").openConnection();
				try {
					c.setRequestMethod("POST");
					c.setConnectTimeout(TIMEOUT_MS);
					c.setReadTimeout(TIMEOUT_MS);
					c.setUseCaches(false);
					c.setInstanceFollowRedirects(false);
					c.setDoOutput(true);
					c.setRequestProperty("User-Agent", "arctic-agent/1");
					c.setRequestProperty("Authorization", "Bearer " + token);
					c.setRequestProperty("Content-Type", "application/json");
					byte[] body = json.getBytes(Charset.forName("UTF-8"));
					OutputStream out = c.getOutputStream();
					try {
						out.write(body);
					} finally {
						out.close();
					}
					int status = c.getResponseCode();
					if (status / 100 != 2) {
						throw new Looks.HttpStatusException(status);
					}
				} finally {
					c.disconnect();
				}
			}
		};
	}
}
