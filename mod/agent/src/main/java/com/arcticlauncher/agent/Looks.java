package com.arcticlauncher.agent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Players' Arctic looks (skin, model, plain cape, whether they're on Arctic), asked from the Arctic
 * server the way the Arctic Client does ({@code GET /v1/players?uuids=…}) and kept in memory.
 *
 * <p>One background thread asks for up to {@value #BATCH} players at a time (one connection kept
 * open, a failed request tried once more). Callers never wait unless they ask to, and then at most
 * the time they give. Players without a look are remembered too, and after a failed request
 * nobody waits until the server answers again (a few seconds at first).
 */
final class Looks {
	static final int BATCH = 100;
	/** Requests gather this long, so a whole tab list goes in one. */
	static final long GATHER_MS = 30;
	static final long ARCTIC_TTL_MS = TimeUnit.MINUTES.toMillis(10);
	/** Players not on Arctic right now: asked again sooner, they may start. */
	static final long OTHERS_TTL_MS = TimeUnit.MINUTES.toMillis(2);
	static final long BACKOFF_MS = TimeUnit.SECONDS.toMillis(2);
	static final long BACKOFF_MAX_MS = TimeUnit.SECONDS.toMillis(30);
	/** A failed request is tried again once after this long before backing off. */
	static final long RETRY_MS = 300;
	/** At most this many players remembered (a long session on a big server). */
	static final int MAX_PLAYERS = 5000;

	interface Clock {
		long now();
	}

	static final Clock SYSTEM_CLOCK = new Clock() {
		@Override
		public long now() {
			return System.currentTimeMillis();
		}
	};

	/** Where looks come from: the Arctic server, or a fake in tests. */
	interface Source {
		/** Looks of these players (missing: no look). Throws when the server can't be asked. */
		Map<UUID, Look> fetch(Collection<UUID> players) throws IOException;

		/** Whether the cape texture with this hash is one plain frame (vanilla draws nothing else right). */
		boolean plainCape(String hash) throws IOException;
	}

	/** One player's look; immutable. */
	static final class Look {
		static final Look NONE = new Look(null, false, null, false);

		final String skin;
		final boolean slim;
		final String cape;
		final boolean arctic;
		/** The badge picture ({@link BadgeArt#variant} of {@code badge_style} and {@code badge_role}). */
		final int badge;

		Look(String skin, boolean slim, String cape, boolean arctic) {
			this(skin, slim, cape, arctic, 0);
		}

		Look(String skin, boolean slim, String cape, boolean arctic, int badge) {
			this.skin = skin;
			this.slim = slim;
			this.cape = cape;
			this.arctic = arctic;
			this.badge = badge >= 0 && badge < BadgeArt.variants() ? badge : 0;
		}

		boolean hasTextures() {
			return skin != null || cape != null;
		}

		Look withoutCape() {
			return new Look(skin, slim, null, arctic, badge);
		}
	}

	private static final class Slot {
		volatile Look look;
		volatile long expires;
		/** Counted down when the request in flight for this player is done. */
		volatile CountDownLatch pending;
	}

	private final Source source;
	private final Clock clock;
	private final ConcurrentHashMap<UUID, Slot> slots = new ConcurrentHashMap<UUID, Slot>();
	private final ConcurrentHashMap<String, Boolean> plainCapes = new ConcurrentHashMap<String, Boolean>();
	private final LinkedBlockingQueue<UUID> queue = new LinkedBlockingQueue<UUID>();
	private volatile long backoffUntil;
	private int failures;
	/** Said once: the players looked up have offline-mode UUIDs. */
	private boolean offlineNoted;
	private Thread worker;
	/** Off in tests, which run {@link #runOnce} themselves. */
	private final boolean startWorkers;

	Looks(Source source, Clock clock) {
		this(source, clock, true);
	}

	Looks(Source source, Clock clock, boolean startWorkers) {
		this.source = source;
		this.clock = clock;
		this.startWorkers = startWorkers;
	}

	/** What is known about a player right now (null: nothing yet); asks the server when it's missing or old. */
	Look peek(UUID player) {
		if (player == null) {
			return null;
		}
		Slot slot = slot(player);
		if (clock.now() >= slot.expires) {
			request(player, slot);
		}
		return slot.look;
	}

	/**
	 * Like {@link #peek}, but waits up to {@code waitMs} for an answer that's on its way. Never waits
	 * while the server is failing.
	 */
	Look get(UUID player, long waitMs) {
		if (player == null) {
			return null;
		}
		Slot slot = slot(player);
		if (clock.now() < slot.expires) {
			return slot.look;
		}
		CountDownLatch latch = request(player, slot);
		if (waitMs > 0 && latch != null && clock.now() >= backoffUntil) {
			try {
				latch.await(waitMs, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		return slot.look;
	}

	/** Asks the server about a player again now (its answer is old news: the player has checked in since). */
	void refresh(UUID player) {
		if (player == null) {
			return;
		}
		Slot slot = slot(player);
		slot.expires = 0;
		request(player, slot);
	}

	/** Whether requests are paused after the Arctic server failed. */
	boolean backingOff() {
		return clock.now() < backoffUntil;
	}

	private Slot slot(UUID player) {
		Slot slot = slots.get(player);
		if (slot == null) {
			if (slots.size() >= MAX_PLAYERS) {
				slots.clear();
			}
			Slot fresh = new Slot();
			slot = slots.putIfAbsent(player, fresh);
			if (slot == null) {
				slot = fresh;
			}
		}
		return slot;
	}

	/** Queues the player unless already queued; the latch of the request. */
	private CountDownLatch request(UUID player, Slot slot) {
		CountDownLatch latch;
		synchronized (slot) {
			latch = slot.pending;
			if (latch != null) {
				return latch;
			}
			if (clock.now() < backoffUntil) {
				return null;
			}
			latch = new CountDownLatch(1);
			slot.pending = latch;
			queue.add(player);
		}
		if (startWorkers) {
			startWorker();
		}
		return latch;
	}

	private synchronized void startWorker() {
		if (worker != null) {
			return;
		}
		worker = new Thread(new Runnable() {
			@Override
			public void run() {
				while (true) {
					try {
						runOnce(true);
					} catch (InterruptedException e) {
						return;
					} catch (Throwable t) {
						Log.info("lookup: " + t);
					}
				}
			}
		}, "ArcticAgent lookups");
		worker.setDaemon(true);
		worker.setPriority(Thread.MIN_PRIORITY + 1);
		worker.start();
	}

	/** One request: blocks for the next player when {@code block}, else returns at once if none is queued. */
	void runOnce(boolean block) throws InterruptedException {
		UUID first = block ? queue.take() : queue.poll();
		if (first == null) {
			return;
		}
		if (block) {
			Thread.sleep(GATHER_MS);
		}
		List<UUID> batch = new ArrayList<UUID>();
		batch.add(first);
		queue.drainTo(batch, BATCH - 1);
		long now = clock.now();
		Map<UUID, Look> found;
		try {
			found = fetchWithRetry(batch, block);
			failures = 0;
		} catch (Throwable e) {
			int n = Math.min(failures++, 4);
			long wait = Math.min(BACKOFF_MAX_MS, BACKOFF_MS << n);
			backoffUntil = now + wait;
			Log.info("Arctic server not reached (" + e + "); trying again in " + wait / 1000 + " s, normal skins meanwhile");
			for (UUID player : batch) {
				Slot slot = slot(player);
				slot.expires = backoffUntil;
				finish(slot);
			}
			return;
		}
		int withLook = 0;
		int offline = 0;
		for (UUID player : batch) {
			if (player.version() == 3) {
				offline++;
			}
			Look look = found.get(player);
			if (look == null) {
				look = Look.NONE;
			}
			if (look.cape != null && !plainCape(look.cape)) {
				look = look.withoutCape();
			}
			Slot slot = slot(player);
			Look old = slot.look;
			slot.look = look;
			slot.expires = now + (look.arctic ? ARCTIC_TTL_MS : OTHERS_TTL_MS);
			if (look.hasTextures() || look.arctic) {
				withLook++;
				if (old == null) {
					Log.player("Arctic look of " + player + ": skin " + (look.skin != null ? (look.slim ? "slim" : "classic") : "none")
							+ ", cape " + (look.cape != null ? "yes" : "none") + ", on Arctic " + (look.arctic ? "yes" : "no"));
				}
			}
			finish(slot);
		}
		Log.player("looked up " + batch.size() + " player(s) on the Arctic server (HTTP 200, " + found.size() + " in the reply), "
				+ withLook + " with an Arctic look" + (offline > 0 ? "; " + offline + " with an offline-mode UUID" : ""));
		if (offline > 0 && withLook < batch.size() && !offlineNoted) {
			offlineNoted = true;
			Log.info("this server gives players offline-mode UUIDs: Arctic knows those only for players on the Arctic Client "
					+ "right now and for offline accounts, so most players there show their normal skins");
		}
	}

	/** One request, tried once more after a short pause when it fails (a lost connection, a slow reply). */
	private Map<UUID, Look> fetchWithRetry(List<UUID> batch, boolean pause) throws IOException, InterruptedException {
		try {
			return source.fetch(batch);
		} catch (IOException first) {
			if (first instanceof HttpStatusException && ((HttpStatusException) first).status < 500) {
				throw first;
			}
			if (pause) {
				Thread.sleep(RETRY_MS);
			}
			return source.fetch(batch);
		}
	}

	/** The Arctic server answered, but not with 200. */
	static final class HttpStatusException extends IOException {
		private static final long serialVersionUID = 1L;
		final int status;

		HttpStatusException(int status) {
			super("HTTP " + status);
			this.status = status;
		}
	}

	private static void finish(Slot slot) {
		CountDownLatch latch;
		synchronized (slot) {
			latch = slot.pending;
			slot.pending = null;
		}
		if (latch != null) {
			latch.countDown();
		}
	}

	private boolean plainCape(String hash) {
		Boolean known = plainCapes.get(hash);
		if (known != null) {
			return known;
		}
		try {
			boolean plain = source.plainCape(hash);
			plainCapes.put(hash, plain);
			if (!plain) {
				Log.info("cape " + hash + " has several frames or an odd size; vanilla can't draw it, so it is left out");
			}
			return plain;
		} catch (Throwable e) {
			// Asked again with the player's next lookup.
			return false;
		}
	}

	/**
	 * The Arctic server over HTTPS. Generous timeouts: lookups run in the background, and a slow
	 * answer that comes is better than none (callers wait only as long as they chose to).
	 */
	static final class HttpSource implements Source {
		static final int CONNECT_TIMEOUT_MS = 5000;
		static final int READ_TIMEOUT_MS = 10000;
		private static final int MAX_REPLY = 1 << 20;
		private final String server;

		HttpSource(String server) {
			this.server = server;
		}

		@Override
		public Map<UUID, Look> fetch(Collection<UUID> players) throws IOException {
			StringBuilder ids = new StringBuilder();
			for (UUID id : players) {
				ids.append(ids.length() == 0 ? "" : ",").append(compact(id));
			}
			HttpURLConnection c = open(server + "/v1/players?uuids=" + ids);
			boolean reuse = false;
			try {
				int status = c.getResponseCode();
				if (status != 200) {
					throw new HttpStatusException(status);
				}
				String body = new String(read(c.getInputStream(), MAX_REPLY), "UTF-8");
				// Read to the end and closed: the connection is kept for the next lookup (no new TLS handshake).
				reuse = true;
				return parsePlayers(body);
			} finally {
				if (!reuse) {
					c.disconnect();
				}
			}
		}

		@Override
		public boolean plainCape(String hash) throws IOException {
			HttpURLConnection c = open(textureUrl(server, hash));
			try {
				if (c.getResponseCode() != 200) {
					throw new HttpStatusException(c.getResponseCode());
				}
				// Only the PNG header is read: signature, IHDR length and type, width, height.
				InputStream in = c.getInputStream();
				byte[] head = new byte[24];
				int n = 0;
				while (n < head.length) {
					int r = in.read(head, n, head.length - n);
					if (r < 0) {
						break;
					}
					n += r;
				}
				return n == head.length && Looks.plainCape(head);
			} finally {
				c.disconnect();
			}
		}

		private static HttpURLConnection open(String url) throws IOException {
			HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
			c.setConnectTimeout(CONNECT_TIMEOUT_MS);
			c.setReadTimeout(READ_TIMEOUT_MS);
			c.setUseCaches(false);
			c.setInstanceFollowRedirects(false);
			c.setRequestProperty("User-Agent", "arctic-agent/1");
			return c;
		}

		private static byte[] read(InputStream in, int max) throws IOException {
			try {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buf = new byte[8192];
				int r;
				while ((r = in.read(buf)) >= 0) {
					out.write(buf, 0, r);
					if (out.size() > max) {
						throw new IOException("reply too big");
					}
				}
				return out.toByteArray();
			} finally {
				in.close();
			}
		}
	}

	/** Whether a PNG header says one plain cape frame: twice as wide as tall, 64 to 1024 wide. */
	static boolean plainCape(byte[] head) {
		if (head.length < 24 || (head[0] & 0xff) != 0x89 || head[1] != 'P' || head[2] != 'N' || head[3] != 'G'
				|| head[12] != 'I' || head[13] != 'H' || head[14] != 'D' || head[15] != 'R') {
			return false;
		}
		long w = int32(head, 16);
		long h = int32(head, 20);
		return w >= 64 && w <= 1024 && w == h * 2;
	}

	private static long int32(byte[] b, int at) {
		return ((b[at] & 0xffL) << 24) | ((b[at + 1] & 0xffL) << 16) | ((b[at + 2] & 0xffL) << 8) | (b[at + 3] & 0xffL);
	}

	/** The answer of {@code /v1/players}: compact UUID → {skin, model, cape, arctic, badge_style, badge_role, …}. Anything malformed is no look. */
	static Map<UUID, Look> parsePlayers(String json) throws IOException {
		Object root;
		try {
			root = Json.parse(json);
		} catch (IOException e) {
			throw new IOException("reply is not JSON (" + json.length() + " chars): " + e.getMessage());
		}
		if (!(root instanceof Map)) {
			throw new IOException("reply is not a player list (" + json.length() + " chars)");
		}
		Map<UUID, Look> out = new HashMap<UUID, Look>();
		for (Map.Entry<?, ?> e : ((Map<?, ?>) root).entrySet()) {
			UUID id = uuid(String.valueOf(e.getKey()));
			if (id == null || !(e.getValue() instanceof Map)) {
				continue;
			}
			Map<?, ?> o = (Map<?, ?>) e.getValue();
			String skin = hash(o.get("skin"));
			String cape = hash(o.get("cape"));
			boolean slim = "slim".equals(o.get("model"));
			boolean arctic = Boolean.TRUE.equals(o.get("arctic"));
			int badge = BadgeArt.variant(BadgeArt.style(o.get("badge_style")), BadgeArt.role(o.get("badge_role")));
			out.put(id, new Look(skin, slim, cape, arctic, badge));
		}
		return out;
	}

	/** A texture hash: 40 lowercase hex digits (it becomes part of a URL and a file name). */
	static String hash(Object value) {
		if (!(value instanceof String)) {
			return null;
		}
		String s = (String) value;
		if (s.length() != 40) {
			return null;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
				return null;
			}
		}
		return s;
	}

	static String textureUrl(String server, String hash) {
		return server + "/v1/textures/" + hash + ".png";
	}

	static String compact(UUID id) {
		return id.toString().replace("-", "");
	}

	/** A UUID from 32 hex digits, dashed or not; null if it isn't one. */
	static UUID uuid(String s) {
		if (s == null) {
			return null;
		}
		String hex = s.replace("-", "");
		if (hex.length() != 32) {
			return null;
		}
		try {
			return new UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16), Long.parseUnsignedLong(hex.substring(16), 16));
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
