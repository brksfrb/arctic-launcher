package com.arcticlauncher.client.looks;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.arcticlauncher.client.Lang;
/**
 * Arctic looks: every player picks their own skin and cape and publishes
 * it; this shows everyone's. Lookups are batched and cached, and nothing
 * here ever blocks the render thread.
 *
 * <p>Everything from the server is treated as untrusted: hashes must be
 * plain SHA-1 hex (they become texture names), images must be skin- or
 * cape-sized before they're decoded, names are cleaned, and no reply,
 * however broken, can stop the lookup worker or reach the render thread.
 */
public final class Looks {
	private static final long TTL_MS = TimeUnit.MINUTES.toMillis(10);
	/**
	 * Someone not on Arctic is asked about again this soon: a player who just joined checks in
	 * a few seconds after you first see them, and the first answer would otherwise hide their
	 * snowflake for the whole {@link #TTL_MS}. Offline matches can also change as players leave.
	 */
	private static final long PRESENCE_TTL_MS = TimeUnit.SECONDS.toMillis(20);
	/** A few missed refreshes are tolerable, but an offline name may now belong to someone else. */
	private static final long OFFLINE_MAX_AGE_MS = 4 * PRESENCE_TTL_MS;
	/** Your own look, changed in the launcher, shows in the game this soon. */
	private static final long OWN_TTL_MS = TimeUnit.SECONDS.toMillis(15);
	/** While the Looks menu is open, sooner. */
	private static final long OWN_TTL_OPEN_MS = TimeUnit.SECONDS.toMillis(2);
	/** A try-on lasts this long unless it's asked for again (every frame while hovered). */
	private static final long TRY_ON_MS = 150;
	private static final long RETRY_MS = TimeUnit.MINUTES.toMillis(1);
	/** Requests for names that came together in this time go out as one. */
	private static final long LOOKUP_GATHER_MS = 25;
	/** After a failed lookup the next one waits this long, doubling with each failure in a row up to the maximum. */
	private static final long LOOKUP_BACKOFF_MS = TimeUnit.SECONDS.toMillis(4);
	private static final long LOOKUP_BACKOFF_MAX_MS = TimeUnit.MINUTES.toMillis(1);
	/** The catalog of cosmetics is asked for ahead of need at most this often while it hasn't loaded. */
	private static final long PREFETCH_EVERY_MS = TimeUnit.SECONDS.toMillis(30);
	/**
	 * Someone the server just called an Arctic player who is then reported not to be (a check-in that is a few
	 * seconds late) keeps the snowflake for this long: the server counts a check-in for 150 s.
	 */
	private static final long ARCTIC_GRACE_MS = TimeUnit.SECONDS.toMillis(150);
	private static final int BATCH = 100;
	private static final Gson GSON = new Gson();
	/** Animated capes: playback speed and size limits (as the launcher and server). */
	private static final int DEFAULT_CAPE_FPS = 8;
	private static final int MAX_CAPE_FPS = 30;
	private static final int MAX_CAPE_FRAMES = 32;
	private static final int MAX_CAPE_STRIP_HEIGHT = 12288;
	private static final int MIN_CAPE_WIDTH = 64;
	private static final int MAX_CAPE_WIDTH = 1024;
	/** {@link #putLook} cape argument prefix: publish this texture hash (an animated cape's still). */
	private static final String HASH_PREFIX = "\u0000hash:";
	private static final int SKIN_SIZE = 64;
	private static final int MAX_SKIN_SIZE = 512;
	private static final int HASH_LENGTH = 40;
	private static final int MAX_NAME = 32;
	private static final int MAX_PRESETS = 200;
	/** Check in this often while in a world; the server counts one for 150 s. */
	private static final long CHECK_IN_MS = TimeUnit.MINUTES.toMillis(1);
	private static final long SESSION_REREAD_MS = TimeUnit.SECONDS.toMillis(5);
	private static final long CHECK_IN_POLL_MS = TimeUnit.SECONDS.toMillis(10);
	/** How long quitting may wait to sign off. */
	private static final long SIGN_OFF_WAIT_MS = 1500;
	/** How often to ask which emotes the players in view are playing. */
	private static final long EMOTE_POLL_MS = 1000;

	private final Platform platform;
	private final ClientConfig config;
	private final String baseUrl;
	private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
		@Override
		public Thread newThread(Runnable r) {
			Thread t = new Thread(r, "arctic-looks");
			t.setDaemon(true);
			return t;
		}
	});

	/**
	 * Look lookups have a thread of their own: the other worker's check-ins, emote polls and texture downloads
	 * (each a blocking request, up to 18 s when a server is slow) must not hold up the badge on someone's name.
	 */
	private final ScheduledExecutorService lookupWorker = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
		@Override
		public Thread newThread(Runnable r) {
			Thread t = new Thread(r, "arctic-looks-lookup");
			t.setDaemon(true);
			return t;
		}
	});
	/** Skin and cape downloads, a few at a time (a full server's worth used to go one after another). */
	private final java.util.concurrent.ExecutorService textureWorker = Executors.newFixedThreadPool(4, new ThreadFactory() {
		@Override
		public Thread newThread(Runnable r) {
			Thread t = new Thread(r, "arctic-looks-texture");
			t.setDaemon(true);
			return t;
		}
	});
	/** A lookup is already queued to run in a moment. */
	private final java.util.concurrent.atomic.AtomicBoolean lookupQueued = new java.util.concurrent.atomic.AtomicBoolean();
	/** Lookups wait for this time after one failed (the badges already known stay as they are). */
	private volatile long lookupBackoffUntil;
	private volatile int lookupFailures;
	private volatile long ownLookRetryAt;
	private volatile long lastPrefetch;
	/** When each player was last told to be on Arctic (to ride out one answer that says otherwise). */
	private final Map<UUID, Long> arcticSeen = new ConcurrentHashMap<UUID, Long>();

	private final OptifineCapes optifine = new OptifineCapes(this);
	private final Map<UUID, Look> players = new ConcurrentHashMap<UUID, Look>();
	private final Set<UUID> pending = Collections.newSetFromMap(new ConcurrentHashMap<UUID, Boolean>());
	/** Texture hash → frame count (1 unless an animated cape). */
	private final Map<String, Integer> ready = new ConcurrentHashMap<String, Integer>();
	/** Hashes known to be capes, which may be animated. */
	private final Set<String> capes = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
	private final Set<String> externalCapes = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
	private final Set<String> loading = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
	/** Bumped whenever something the menu shows changes. */
	private final AtomicInteger version = new AtomicInteger();

	private final Cosmetics cosmetics;
	private volatile String token;
	/**
	 * The launcher was still signing in to Arctic when the game started (a slow server): the token comes into
	 * the session file later and is read from there. Off after an account switch, which sets the token itself.
	 */
	private volatile boolean waitingForLauncher;
	private static final long RE_SIGN_IN_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(5);
	private volatile long lastSessionRead;
	private volatile long lastReSignInAttempt;
	private volatile String rejectedToken;
	private volatile long lastCheckIn;
	/** The in-world UUID last reported (compact), or null when not in a world. */
	private volatile String playingAs;
	/** Game-thread snapshot. The check-in worker never iterates live Minecraft collections. */
	private UUID listedAs;
	private Set<UUID> listed;
	private volatile String reportedTab;
	private int worldGeneration;
	private volatile boolean busy;
	private volatile String status = "";
	private volatile List<Preset> presets = Collections.emptyList();
	/** Playback speed (frames a second) of preset capes, by texture hash. */
	private volatile java.util.Map<String, Integer> capeFps = Collections.emptyMap();
	/** Session-only skin override when playing without an Arctic account session. */
	private volatile Look localSkin;

	private volatile boolean shareServer;
	private volatile List<String> hiddenServers = Collections.emptyList();

	public Looks(Platform platform, ClientConfig config, String baseUrl, String token) {
		this.platform = platform;
		this.config = config;
		this.baseUrl = baseUrl;
		this.token = token;
		this.waitingForLauncher = token == null;
		this.cosmetics = new Cosmetics(platform, baseUrl, player -> isMe(player) || peekArctic(player));
	}

	public Cosmetics cosmetics() {
		return cosmetics;
	}

	/** Include the server address in check-ins (friends may see it). */
	public void shareServer(boolean share) {
		shareServer = share;
	}

	public void hiddenServers(List<String> servers) {
		if (servers == null || servers.isEmpty()) {
			hiddenServers = Collections.emptyList();
			return;
		}
		List<String> norm = new ArrayList<String>(servers.size());
		for (String raw : servers) {
			String h = normalizeHost(raw);
			if (!h.isEmpty()) norm.add(h);
		}
		hiddenServers = norm;
	}

	private static String normalizeHost(String raw) {
		if (raw == null) return "";
		String t = raw.trim().toLowerCase(java.util.Locale.ROOT);
		if (t.startsWith("[")) {
			int close = t.indexOf(']');
			if (close > 1) t = t.substring(1, close);
		} else {
			int colon = t.indexOf(':');
			if (colon >= 0) t = t.substring(0, colon);
		}
		while (t.endsWith(".")) t = t.substring(0, t.length() - 1);
		return t;
	}

	private boolean isServerHidden(String server) {
		List<String> hidden = hiddenServers;
		if (hidden.isEmpty() || server == null) return false;
		String host = normalizeHost(server);
		if (host.isEmpty()) return false;
		for (String pat : hidden) {
			if (host.equals(pat) || (host.length() > pat.length() && host.endsWith(pat)
					&& host.charAt(host.length() - pat.length() - 1) == '.')) {
				return true;
			}
		}
		return false;
	}

	public void start() {
		lookupWorker.scheduleWithFixedDelay(new Runnable() {
			@Override
			public void run() {
				// A task that throws is never run again: keep the worker alive.
				try {
					flushLookups();
				} catch (Throwable t) {
					survive(t, "look lookups"); // i18n-ignore
				}
			}
		}, 1, 1, TimeUnit.SECONDS);
		worker.scheduleWithFixedDelay(new Runnable() {
			@Override
			public void run() {
				try {
					checkIn();
				} catch (Throwable t) {
					survive(t, Lang.t("looks.arctic_check_in"));
				}
			}
		}, CHECK_IN_POLL_MS, CHECK_IN_POLL_MS, TimeUnit.MILLISECONDS);
		worker.scheduleWithFixedDelay(new Runnable() {
			@Override
			public void run() {
				try {
					if (platform.inWorld()) {
						cosmetics.pollEmotes(platform.worldPlayerId(), Looks.this::peekArctic);
					}
				} catch (Throwable t) {
					survive(t, "emotes");
				}
			}
		}, EMOTE_POLL_MS, EMOTE_POLL_MS, TimeUnit.MILLISECONDS);
		Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
			@Override
			public void run() {
				signOffOnQuit();
			}
		}, "arctic-sign-off"));
	}

	/**
	 * Check in every minute, or on the next ten-second poll if the UUID
	 * or reported tab set changed. Leaving sends a sign-off instead.
	 */
	private void checkIn() {
		if (token == null) {
			adoptLauncherToken();
		}
		int generation;
		String session;
		UUID inWorld;
		Set<UUID> snapshot;
		synchronized (this) {
			generation = worldGeneration;
			session = token;
			inWorld = listedAs;
			snapshot = listed;
		}
		String as = inWorld == null ? null : compact(inWorld);
		if (session == null && as == null) {
			checkInResult = Lang.t("looks.signed_off_not_in_a_world");
			return;
		}
		long now = System.currentTimeMillis();
		String tab = inWorld == null ? null : TabList.encode(inWorld, snapshot);
		boolean joined = as != null && (reportedTab == null || !as.equals(playingAs));
		boolean changed = as == null ? playingAs != null : joined || !tab.equals(reportedTab);
		if (!changed && (as == null || now - lastCheckIn < CHECK_IN_MS)) {
			return;
		}
		try {
			// Address resolution may block. Recheck after it, without holding the game thread up for HTTP.
			String body = checkInBody(as, tab, session != null);
			// A replay still has a world and a camera player. A cleared snapshot can always sign off.
			UUID current = inWorld != null && platform.inWorld() ? platform.worldPlayerId() : null;
			synchronized (this) {
				if (generation != worldGeneration || !Objects.equals(session, token)
						|| !Objects.equals(inWorld, current) || !Objects.equals(inWorld, listedAs)
						|| !Objects.equals(snapshot, listed)) return;
				lastCheckIn = now;
			}
			Http.send("POST", baseUrl + "/v1/online", session, body);
			synchronized (this) {
				if (!Objects.equals(session, token)) return;
				// If we left during the POST, the next poll still needs to sign off.
				playingAs = as;
				if (as == null) lastCheckIn = 0;
				if (generation != worldGeneration) return;
				reportedTab = tab;
			}
			checkInAt = now;
			checkInResult = as == null
					? Lang.t("looks.signed_off_not_in_a_world")
					: (session == null ? "ok (guest badge), as " + as : "ok, as " + as); // i18n-ignore: diagnostics, read by support
			if (joined) {
				// The first lookup can beat our heartbeat. Retry offline rows now that the server knows us.
				for (UUID id : snapshot) {
					if (id != null && id.version() == 3) want(id);
				}
				// Show our own snowflake without waiting for the cache.
				if (inWorld.version() != 3 || !inWorld.equals(ownId())) players.remove(inWorld);
				want(inWorld);
			}
		} catch (Http.Failed e) {
			checkInAt = now;
			checkInResult = "failed: " + e;
			platform.log(false, "Arctic check-in: " + e);
			if (e.status == 401 && session != null) {
				recoverExpiredToken(session, now);
			}
		} catch (Exception e) {
			checkInAt = now;
			checkInResult = "failed: " + e;
			platform.log(false, "Arctic check-in: " + e);
		}
	}

	/** Why a check-in last did what it did, for {@link #diagnostics()}. */
	private volatile String checkInResult = Lang.t("looks.none_yet");
	private volatile long checkInAt;

	/**
	 * What this client knows about looks, in plain lines (the "Cosmetics check" page): whether
	 * it's signed in to Arctic, which UUID it is in the world as, and what it found for the
	 * players it has asked about.
	 */
	public List<String> diagnostics() {
		List<String> out = new ArrayList<String>();
		UUID account = null;
		try {
			account = platform.playerId();
		} catch (RuntimeException ignored) {
			// no session yet
		}
		UUID world = platform.worldPlayerId();
		out.add(Lang.t("looks.signed_in_to_arctic") + (token == null ? "no" : "yes"));
		out.add(Lang.t("looks.account") + (account == null ? "?" : compact(account)));
		out.add(Lang.t("looks.in_this_world_as") + (world == null ? "not in a world" : compact(world)));
		long ago = checkInAt == 0 ? -1 : (System.currentTimeMillis() - checkInAt) / 1000;
		out.add(Lang.t("looks.last_check_in") + (ago < 0 ? "none yet" : ago + " s ago") + " - " + checkInResult); // i18n-ignore: diagnostics, read by support
		int arctic = 0;
		for (Look look : players.values()) {
			if (look.arctic) {
				arctic++;
			}
		}
		out.add(Lang.t("looks.players_looked_up") + players.size() + ", on Arctic now: " + arctic); // i18n-ignore: diagnostics, read by support
		int shown = 0;
		for (Map.Entry<UUID, Look> e : players.entrySet()) {
			if (shown++ >= 12) {
				break;
			}
			Look look = e.getValue();
			String id = compact(e.getKey());
			out.add(id.substring(0, 8) + (isMe(e.getKey()) ? " (you)" : "") + ": "
					+ (look.arctic ? Lang.t("looks.on_arctic") : Lang.t("looks.not_on_arctic")) + ", skin " + (look.skin != null ? "yes" : "no") // i18n-ignore: diagnostics, read by support
					+ ", cape " + (look.cape != null ? "yes" : "no") + ", cosmetics " + look.cosmetics.size()); // i18n-ignore: diagnostics, read by support
		}
		return out;
	}

	/** Check in again now instead of at the next poll (the page's button). */
	public void checkInNow() {
		// Force a new report without forgetting a pending sign-off.
		reportedTab = null;
		for (UUID known : players.keySet()) {
			want(known);
		}
		version.incrementAndGet();
	}

	/** The server's marks, worked out once per address (it looks the name up). */
	private List<String> serverMarks() {
		String server;
		try {
			server = platform.inWorld() ? platform.server() : null;
		} catch (RuntimeException e) {
			server = null;
		}
		String key = server == null ? "" : server;
		if (!key.equals(marksFor)) {
			marks = ServerMarks.of(server);
			marksFor = key;
		}
		return marks;
	}

	private volatile String marksFor;
	private volatile List<String> marks = Collections.emptyList();

	private String checkInBody(String as, String tab, boolean signedIn) {
		JsonObject body = new JsonObject();
		body.addProperty("as", as);
		if (tab != null) body.addProperty("tab", tab);
		String server = signedIn && as != null && shareServer ? platform.server() : null;
		if (server != null && !"Singleplayer".equals(server) && !isServerHidden(server)) {
			body.addProperty("server", server);
		}
		// Keep address marks for older viewers and non-offline lookups.
		List<String> marks = as == null ? Collections.<String>emptyList() : serverMarks();
		if (!marks.isEmpty()) {
			com.google.gson.JsonArray at = new com.google.gson.JsonArray();
			for (String mark : marks) {
				at.add(new com.google.gson.JsonPrimitive(mark));
			}
			body.add("at", at);
		}
		return body.toString();
	}

	private void signOff(String session) {
		try {
			Http.send("POST", baseUrl + "/v1/online", session, checkInBody(null, null, true));
		} catch (Exception e) {
			// Best effort: the check-in expires on its own.
		}
	}

	/** The game is closing while in a world: sign off, briefly (never hold up quitting). */
	private void signOffOnQuit() {
		String session = token;
		if (session == null || playingAs == null) {
			return;
		}
		Thread off = new Thread(() -> signOff(session), "arctic-sign-off-send");
		off.setDaemon(true);
		off.start();
		try {
			off.join(SIGN_OFF_WAIT_MS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	public String baseUrl() {
		return baseUrl;
	}

	/** The Arctic sign-in the launcher gave (null without one). */
	public String token() {
		return token;
	}

	/** Register a picture of Arctic's own (a chat screenshot…) as {@code look:<hash>}. */
	public void registerOwn(String hash, byte[] png) {
		platform.registerTexture(hash, png, false);
	}

	/** Register one of the player's own uploaded capes from the launcher library. */
	public void registerOwnCape(String hash, byte[] png) {
		capes.add(hash);
		if (!ready.containsKey(hash)) {
			platform.registerTexture(hash, CapeFormat.withElytra(png), true);
			ready.put(hash, 1);
		}
		studio().remember(hash, png);
	}

	private volatile java.util.List<String> tryOn;
	private volatile String tryCapeHash;
	private volatile long tryCapeUntil;

	private volatile java.util.Map<String, Fit> tryFits;
	private volatile long tryOnUntil;
	private volatile long menuOpenUntil;
	/** Cosmetics picked while a save was going; sent when it finishes (only the newest). */
	private volatile java.util.List<String> nextCosmetics;

	private boolean isMe(UUID player) {
		return player.equals(platform.playerId()) || player.equals(platform.worldPlayerId());
	}

	/** Show these cosmetics on you for a moment (call every frame while previewing). */
	public void tryOn(java.util.List<String> ids) {
		tryOn(ids, null);
	}

	/** Try cosmetics on, sitting like this ({@code fits} null: as you wear them). */
	public void tryOn(java.util.List<String> ids, java.util.Map<String, Fit> fits) {
		tryFits = fits;
		tryOn = ids;
		tryOnUntil = System.currentTimeMillis() + TRY_ON_MS;
	}

	/** Preview a catalog cape on the local player without publishing a look. Refresh while showing it. */
	public void tryCape(String presetId) {
		tryCape(presetId, false);
	}

	/** Preview a preset's static fallback when animation is switched off. */
	public void tryCape(String presetId, boolean still) {
		Preset p = preset(presetId);
		tryCapeHash = p == null ? null : still && p.still != null ? p.still : p.texture;
		tryCapeUntil = System.currentTimeMillis() + TRY_ON_MS;
	}

	/** The Looks menu is showing: pick up changes made in the launcher quickly. */
	public void menuOpen() {
		menuOpenUntil = System.currentTimeMillis() + OWN_TTL_OPEN_MS * 2;
	}

	/** Ask for your own look again soon (it was changed elsewhere). */
	public void refreshOwn() {
		want(platform.playerId());
	}

	/** A registered texture (a look, a chat picture…) can be drawn. */
	public boolean isReady(String hash) {
		return ready.containsKey(hash);
	}

	// ---- Rendering side -----------------------------------------------------

	/** Ask about this player now: a lookup goes out within a moment (the one-a-second poll is only the backstop). */
	private void want(UUID player) {
		// Sign-in queues our first authenticated lookup. Until then there is no account lookup to make.
		if (player.version() == 3 && (token == null || System.currentTimeMillis() < ownLookRetryAt)
				&& player.equals(ownId())) return;
		if (pending.add(player)) {
			kick();
		}
	}

	/** An answer that has gone stale: asked again with the next one-a-second batch (a whole server's go out together). */
	private void refresh(UUID player) {
		pending.add(player);
	}

	private void kick() {
		if (System.currentTimeMillis() < lookupBackoffUntil || !lookupQueued.compareAndSet(false, true)) {
			return;
		}
		try {
			lookupWorker.schedule(new Runnable() {
				@Override
				public void run() {
					lookupQueued.set(false);
					try {
						flushLookups();
					} catch (Throwable t) {
						survive(t, "look lookups"); // i18n-ignore
					}
				}
			}, LOOKUP_GATHER_MS, TimeUnit.MILLISECONDS);
		} catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
			lookupQueued.set(false);
		}
	}

	/** Drop offline names on disconnect, even if we rejoin as the same UUID before the next poll. */
	public synchronized void leftWorld() {
		if (listed == null && reportedTab == null) return;
		worldGeneration++;
		listedAs = null;
		listed = null;
		reportedTab = null;
		UUID me = ownId();
		players.keySet().removeIf(id -> id.version() == 3 && !id.equals(me));
	}

	/** Only listed profiles count for presence. Hidden profiles in expectSlow are lookup hints only. */
	public synchronized void expect(java.util.Collection<UUID> players) {
		UUID inWorld = platform.worldPlayerId();
		if (listed != null && !Objects.equals(inWorld, listedAs)) leftWorld();
		listedAs = inWorld;
		Set<UUID> previous = listed;
		Set<UUID> current = new HashSet<UUID>(players);
		listed = current;
		if (previous != null) {
			for (UUID id : previous) {
				if (id != null && id.version() == 3 && !current.contains(id) && !isMe(id)) {
					this.players.remove(id);
				}
			}
		}
		for (UUID player : players) {
			if (player == null) continue;
			Look look = this.players.get(player);
			if (look == null) {
				want(player);
			}
		}
		// The catalog of cosmetics is wanted as soon as anyone might wear one.
		long now = System.currentTimeMillis();
		if (!players.isEmpty() && config.showCosmetics && !cosmetics.loaded() && now - lastPrefetch > PREFETCH_EVERY_MS) {
			lastPrefetch = now;
			cosmetics.prefetch();
		}
	}

	/** Limit stale offline matches even during lookup backoff, including cache-only badge and emote reads. */
	private Look cached(UUID player) {
		Look look = players.get(player);
		if (look != null && look.arctic && player.version() == 3
				&& System.currentTimeMillis() - look.fetched > OFFLINE_MAX_AGE_MS && !player.equals(ownId())) {
			players.remove(player, look);
			return null;
		}
		return look;
	}

	/** The local player's look, or a remote player's look while on Arctic. Queues lookups as needed. */
	public Look lookFor(UUID player) {
		// Asked for every player every frame: the UUID's text only when someone is hidden.
		if (!config.showCosmetics || !config.hiddenPlayers.isEmpty() && config.hiddenPlayers.contains(player.toString())) {
			return null;
		}
		// Streamer mode: nothing on you that viewers could recognise.
		if (config.streamerMode && player.equals(platform.worldPlayerId())) {
			return null;
		}
		Look look = cached(player);
		boolean mine = isMe(player);
		long now = System.currentTimeMillis();
		long ttl = !mine ? othersTtl(player, look) : now < menuOpenUntil ? OWN_TTL_OPEN_MS : OWN_TTL_MS;
		if (look == null) {
			want(player);
		} else if (now - look.fetched > ttl) {
			refresh(player);
		}
		// Hovering a cosmetic in the Looks menu: shown on you, only here.
		java.util.List<String> trying = tryOn;
		String capeTrying = tryCapeHash;
		boolean previewCape = mine && capeTrying != null && now < tryCapeUntil;
		if (mine && trying != null && now < tryOnUntil) {
			return look == null ? new Look(null, false, previewCape ? capeTrying : null, trying, true, now,
					tryFits != null ? tryFits : java.util.Collections.<String, Fit>emptyMap())
					: new Look(look.skin, look.slim, previewCape ? capeTrying : look.cape, trying, look.arctic, look.fetched,
							tryFits != null ? tryFits : look.fits, look.badgeStyle, look.badgeRole, look.nametag);
		}
		if (previewCape) {
			return look == null ? new Look(null, false, capeTrying,
					java.util.Collections.<String>emptyList(), true, now)
					: new Look(look.skin, look.slim, capeTrying, look.cosmetics, look.arctic, look.fetched, look.fits,
							look.badgeStyle, look.badgeRole, look.nametag);
		}
		if (mine && localSkin != null && token == null) {
			return localSkin;
		}
		return look == null || (!mine && !look.arctic) || look.isEmpty() ? null : look;
	}

	/**
	 * {@link #lookFor(UUID)}, and for a player with no cape of Arctic's, their OptiFine cape (by name) when
	 * that setting is on.
	 */
	public Look lookFor(UUID player, String name) {
		Look look = lookFor(player);
		if (!config.optifineCapes || name == null || look != null && look.cape != null || !config.showCosmetics
				|| !config.hiddenPlayers.isEmpty() && config.hiddenPlayers.contains(player.toString())
				|| config.streamerMode && player.equals(platform.worldPlayerId())) {
			return look;
		}
		String hash = optifine.hashFor(name);
		if (hash == null) {
			return look;
		}
		return look == null
				? new Look(null, false, hash, java.util.Collections.<String>emptyList(), false, System.currentTimeMillis())
				: new Look(look.skin, look.slim, hash, look.cosmetics, look.arctic, look.fetched, look.fits,
						look.badgeStyle, look.badgeRole, look.nametag);
	}

	/** A cape from somewhere other than Arctic's server (OptiFine's): registered, never downloaded from the server. */
	void adoptCape(String hash, byte[] png) {
		externalCapes.add(hash);
		capes.add(hash);
		loading.add(hash);
		platform.registerTexture(hash, CapeFormat.withElytra(png), true);
	}

	void log(String message) {
		platform.log(false, message);
	}

	/** Whether this player is playing with Arctic (from the lookup cache; queues one if needed). */
	public boolean isArctic(UUID player) {
		Look look = cached(player);
		if (look == null) {
			want(player);
		} else if (System.currentTimeMillis() - look.fetched > othersTtl(player, look)) {
			refresh(player);
		}
		return look != null && look.arctic;
	}

	/** The server-assigned role from the cached look. */
	public String badgeRole(UUID player) {
		if (player == null) return null;
		Look look = cached(player);
		if (look == null || System.currentTimeMillis() - look.fetched > TimeUnit.SECONDS.toMillis(20)) pending.add(player);
		return look == null ? null : look.badgeRole;
	}

	/** Badges share the looks cache but refresh promptly when another wearer changes their choice. */
	public int badgeStyle(UUID player) {
		if (player == null) return 0;
		Look look = cached(player);
		if (look == null) {
			want(player);
		} else if (System.currentTimeMillis() - look.fetched > TimeUnit.SECONDS.toMillis(20)) {
			refresh(player);
		}
		return look == null ? 0 : look.badgeStyle;
	}

	/** Custom nametag & badge animation style for an Arctic player, defaulting to {@link NametagStyle#DEFAULT}. */
	public NametagStyle nametag(UUID player) {
		if (player == null || !config.customNametags) return NametagStyle.DEFAULT;
		if (config.streamerMode && player.equals(platform.worldPlayerId())) return NametagStyle.DEFAULT;
		Look look = cached(player);
		if (look == null) {
			want(player);
			return NametagStyle.DEFAULT;
		}
		if (System.currentTimeMillis() - look.fetched > TimeUnit.SECONDS.toMillis(20)) {
			refresh(player);
		}
		return !look.arctic && !isMe(player) ? NametagStyle.DEFAULT : look.nametag;
	}

	/** Cache-only nametag read for render paths that must not enqueue new lookups (e.g. player list). */
	public NametagStyle peekNametag(UUID player) {
		if (player == null || !config.customNametags) return NametagStyle.DEFAULT;
		if (config.streamerMode && player.equals(platform.worldPlayerId())) return NametagStyle.DEFAULT;
		Look look = cached(player);
		if (look == null || (!look.arctic && !isMe(player))) return NametagStyle.DEFAULT;
		return look.nametag;
	}

	/** Whether this player is on Arctic by the cache alone. Never queues a lookup (for rows drawn every frame that must not cause traffic). */
	public boolean peekArctic(UUID player) {
		Look look = cached(player);
		return look != null && look.arctic;
	}

	/** Whether an answer for this player is cached (Arctic or not). Never queues a lookup. */
	public boolean hasAnswer(UUID player) {
		return cached(player) != null;
	}

	/**
	 * Unlisted entries (tab list plugins' hidden real players and stand-ins): asked about once when first seen, and again
	 * only after {@link #TTL_MS}, not on the 20 second schedule listed players have.
	 */
	public void expectSlow(java.util.Collection<UUID> players) {
		long now = System.currentTimeMillis();
		for (UUID player : players) {
			if (player == null) {
				continue;
			}
			Look look = this.players.get(player);
			if (look == null) {
				want(player);
			} else if (now - look.fetched > TTL_MS) {
				refresh(player);
			}
		}
	}

	private static long othersTtl(UUID player, Look look) {
		return look != null && look.arctic && player.version() != 3 ? TTL_MS : PRESENCE_TTL_MS;
	}

	/**
	 * Another account's Arctic session (after an in-game account switch);
	 * null means none, so looks can't be changed until relaunching.
	 */
	public synchronized void useSession(String newToken) {
		String old = token;
		// lastCheckIn is set before the POST, even for a first heartbeat still in flight.
		// Queue on the same single worker so the old heartbeat cannot undo the sign-off.
		if (old != null && lastCheckIn != 0) {
			worker.execute(() -> signOff(old));
		}
		worldGeneration++;
		reportedTab = null;
		listedAs = null;
		listed = null;
		waitingForLauncher = false;
		token = Looks.isToken(newToken) ? newToken : null;
		if (token != null) {
			localSkin = null;
		}
		ownLookRetryAt = 0;
		playingAs = null;
		lastReSignInAttempt = 0;
		rejectedToken = null;
		lastCheckIn = 0;
		players.clear();
		want(platform.playerId());
		version.incrementAndGet();
	}

	/** A token the launcher wrote into the session file after the game started (at most every few seconds). */
	private void adoptLauncherToken() {
		long now = System.currentTimeMillis();
		if (!waitingForLauncher || now - lastSessionRead < SESSION_REREAD_MS) {
			return;
		}
		lastSessionRead = now;
		String late = com.arcticlauncher.client.config.Session.read(platform.configDir()).token;
		synchronized (this) {
			if (Looks.isToken(late) && !late.equals(rejectedToken) && token == null && waitingForLauncher) {
				token = late;
				waitingForLauncher = false;
				lastCheckIn = 0;
				want(platform.playerId());
				version.incrementAndGet();
			}
		}
	}

	/**
	 * A check-in got HTTP 401 (expired or rotated Arctic token). Drop the rejected token,
	 * adopt a newer launcher session if one was written, or re-authenticate via Mojang so
	 * presence recovers without restarting; if neither yields a token, leave {@code token}
	 * null so subsequent check-ins fall back to guest badge presence instead of looping on 401.
	 */
	private void recoverExpiredToken(String rejected, long now) {
		String late = com.arcticlauncher.client.config.Session.read(platform.configDir()).token;
		synchronized (this) {
			if (!Objects.equals(rejected, token)) {
				return;
			}
			if (Looks.isToken(late) && !late.equals(rejected)) {
				token = late;
				waitingForLauncher = false;
				lastCheckIn = 0;
				playingAs = null;
				reportedTab = null;
				version.incrementAndGet();
				return;
			}
			rejectedToken = rejected;
			token = null;
			waitingForLauncher = true;
			lastCheckIn = 0;
			playingAs = null;
			reportedTab = null;
			version.incrementAndGet();
		}
		UUID account = ownId();
		if (account == null || account.version() == 3) {
			return;
		}
		if (now - lastReSignInAttempt < RE_SIGN_IN_COOLDOWN_MS) {
			return;
		}
		lastReSignInAttempt = now;
		try {
			signInWithMojang();
			synchronized (this) {
				if (token != null) {
					waitingForLauncher = false;
					lastCheckIn = 0;
					version.incrementAndGet();
				}
			}
			platform.log(false, "Arctic check-in: refreshed expired session via Mojang");
		} catch (Exception e) {
			platform.log(false, "Arctic re-sign-in failed (falling back to guest badge): " + e);
		}
	}

	/** A session token as the server issues them (printable, short). */
	static boolean isToken(String s) {
		if (s == null || s.isEmpty() || s.length() > 512) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c <= ' ' || c > '~') {
				return false;
			}
		}
		return true;
	}

	/** Play an emote as the local player (null stops it); others see it within a second. */
	public void playEmote(final Cosmetics.Emote emote) {
		UUID me = platform.worldPlayerId();
		if (me == null) {
			return;
		}
		cosmetics.playLocal(me, emote);
		if (token == null) {
			return;
		}
		worker.execute(new Runnable() {
			@Override
			public void run() {
				try {
					JsonObject body = new JsonObject();
					body.addProperty("id", emote == null ? null : emote.id);
					Http.send("POST", baseUrl + "/v1/emote", token, body.toString());
				} catch (Exception e) {
					platform.log(false, "emote: " + e);
				}
			}
		});
	}

	/** Wear these cosmetics (catalog ids, one per slot), keeping the skin and cape. */
	public void wearCosmetics(final List<String> ids) {
		apply(LookEdit.cosmetics(ids));
	}

	// ---- Saving changes ---------------------------------------------------------------------

	/** A save that failed: what to tell the player, and a number that goes up with each failure. */
	public static final class Failure {
		public final String message;
		public final int serial;

		Failure(String message, int serial) {
			this.message = message;
			this.serial = serial;
		}
	}

	private final Object saveLock = new Object();
	/** A save is going (guarded by {@link #saveLock}). */
	private boolean saving;
	/** Changes made while a save was going, merged; sent when it finishes. */
	private LookEdit queued;
	/** What the server had before the unsaved changes: put back if they can't be saved. */
	private Look rollback;
	private boolean hasRollback;
	private volatile Failure failure;
	private final AtomicInteger failures = new AtomicInteger();

	/** The last save that failed, or null. */
	public Failure failure() {
		return failure;
	}

	/** A save is going or waiting: your own look isn't replaced by an older answer meanwhile. */
	private boolean unsaved() {
		synchronized (saveLock) {
			return saving || System.currentTimeMillis() < shownUntil;
		}
	}

	/** What the server last said your look is (null: not asked yet). Guarded by {@link #saveLock}. */
	private Look serverLook;

	/** The account's UUID, or null before there is a session. */
	private UUID ownId() {
		try {
			return platform.playerId();
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** While something else saves a change (see {@link #showMeanwhile}). */
	private volatile long shownUntil;
	private static final long SHOWN_MS = 4000;

	/**
	 * Show a change on you that the launcher is saving (a skin from its library): it stays for a few
	 * seconds, by when your look has been asked for again and says what the server now has.
	 */
	public void showMeanwhile(LookEdit edit) {
		UUID me = platform.playerId();
		synchronized (saveLock) {
			players.put(me, edit.applyTo(players.get(me), System.currentTimeMillis()));
			shownUntil = System.currentTimeMillis() + SHOWN_MS;
		}
		version.incrementAndGet();
	}

	/** Something that changes your look outside {@link #apply} failed (the launcher couldn't be reached): say so, and show the truth again. */
	public void failed(String message) {
		shownUntil = 0;
		want(platform.playerId());
		fail(message);
	}

	/**
	 * Make a change to your look. It shows on you at once; the save goes out in the background, as the
	 * launcher's does: changes made while one is going are merged and sent after it, and if the server
	 * refuses (or can't be reached) your look goes back to what it was and {@link #failure()} says why.
	 */
	public void apply(final LookEdit edit) {
		if (token == null) {
			fail(Lang.t("looks.launch_through_arctic_launcher_to_change"));
			return;
		}
		final UUID me = platform.playerId();
		final Look before;
		synchronized (saveLock) {
			Look shown = players.get(me);
			if (!hasRollback) {
				rollback = shown;
				hasRollback = true;
			}
			// The request is built on what the server has. While the launcher is saving a skin of its own
			// (showMeanwhile), that is not yet what is shown.
			before = System.currentTimeMillis() < shownUntil && serverLook != null && !saving ? serverLook : shown;
			byte[] png = edit.skinPng();
			if (png != null) {
				// The new skin's picture, so it can be drawn before the server has it.
				Look after = edit.applyTo(shown, System.currentTimeMillis());
				studio().remember(after.skin, png);
				platform.registerTexture(after.skin, SkinFormat.modern(png), false);
			}
			players.put(me, edit.applyTo(shown, System.currentTimeMillis()));
			version.incrementAndGet();
			if (saving) {
				queued = queued == null ? edit : queued.then(edit);
				unsent = unsent == null ? edit : unsent.then(edit);
				return;
			}
			saving = true;
			unsent = edit;
		}
		setBusy(true, Lang.t("looks.saving"));
		worker.execute(new Runnable() {
			@Override
			public void run() {
				boolean saved = false;
				try {
					Look published = before;
					if (published == null) {
						// Your look hasn't arrived yet (the screen was only just opened): ask, so that the
						// parts this change doesn't touch are sent as they are, not taken off.
						published = parseLook(fetchOwnLook(token), System.currentTimeMillis());
						synchronized (saveLock) {
							players.put(me, unsent.applyTo(published, System.currentTimeMillis()));
						}
						version.incrementAndGet();
					}
					LookEdit sending = edit;
					while (sending != null) {
						published = send(sending, published);
						synchronized (saveLock) {
							serverLook = published;
							sending = queued;
							queued = null;
							unsent = sending;
							if (sending == null) {
								saving = false;
								hasRollback = false;
								rollback = null;
								if (System.currentTimeMillis() >= shownUntil) {
									players.put(me, published);
								}
								// (Else the launcher is still saving a skin: what is shown, with this change in it, stays.)
							}
						}
					}
					saved = true;
				} catch (Throwable t) {
					survive(t, Lang.t("looks.arctic_look"));
					synchronized (saveLock) {
						queued = null;
						unsent = null;
						saving = false;
						if (rollback != null) {
							players.put(me, rollback);
						} else {
							players.remove(me);
						}
						hasRollback = false;
						rollback = null;
					}
					String why = edit.setsNametag() ? nametagProblem(t) : problem(t);
					try {
						want(me);
					} finally {
						setBusy(false, why);
						fail(why);
					}
				}
				if (saved) {
					// The save is done whatever happens here.
					setBusy(false, Lang.t("looks.every_arctic_player_sees_your_cosmetics"));
					try {
						want(me);
						UUID world = platform.worldPlayerId();
						if (world != null && !world.equals(me)) {
							players.remove(world);
							want(world);
						}
					} catch (RuntimeException e) {
						survive(e, Lang.t("looks.arctic_look"));
					}
				}
			}
		});
	}

	/** Everything not yet sent in the save that is going: the change being sent, then the queued ones. Guarded by {@link #saveLock}. */
	private LookEdit unsent;

	/** An invalid account reply must never become an empty base for a later edit. */
	private JsonObject fetchOwnLook(String session) throws java.io.IOException {
		JsonObject look = GSON.fromJson(Http.getText(baseUrl + "/v1/look", session), JsonObject.class);
		if (look == null) throw new java.io.IOException("not a look");
		return look;
	}

	/** An expired account token must not back off or requeue other players. */
	private JsonObject lookupOwnLook(String session) {
		if (System.currentTimeMillis() < ownLookRetryAt) return null;
		try {
			return fetchOwnLook(session);
		} catch (Exception | StackOverflowError e) {
			synchronized (this) {
				if (session.equals(token)) ownLookRetryAt = System.currentTimeMillis() + OWN_TTL_MS;
			}
			platform.log(false, "own look: " + e);
			return null;
		}
	}

	/** Send one change on top of what the server has; returns what it has afterwards. */
	private Look send(LookEdit edit, Look published) throws Exception {
		String response = Http.send("PUT", baseUrl + "/v1/look", token, edit.body(published).toString());
		return parseLook(GSON.fromJson(response, JsonElement.class), System.currentTimeMillis());
	}

	private void fail(String message) {
		failure = new Failure(message, failures.incrementAndGet());
		version.incrementAndGet();
	}

	/** Validation/entitlement error formatter tolerant of HTTP 403 custom messages on nametag updates. */
	static String nametagProblem(Throwable t) {
		if (t instanceof Http.Failed) {
			int status = ((Http.Failed) t).status;
			if (status == 403) {
				String said = t.getMessage();
				if (said != null && !said.startsWith("HTTP ") && said.length() <= 120) {
					return sanitizeServerMessage(said);
				}
			}
		}
		return problem(t);
	}

	private static String sanitizeServerMessage(String said) {
		StringBuilder plain = new StringBuilder();
		for (int i = 0; i < said.length(); i++) {
			char c = said.charAt(i);
			plain.append(c >= ' ' && c != '\u007f' && c != '\u00a7' ? c : ' ');
		}
		String clean = plain.toString().trim();
		return clean.isEmpty() ? Lang.t("looks.couldnt_save_your_look") : clean;
	}

	/** Why a save failed, for the player: never the request itself (which carries the sign-in). */
	static String problem(Throwable t) {
		if (t instanceof Http.Failed) {
			int status = ((Http.Failed) t).status;
			if (status == 401 || status == 403) {
				return Lang.t("looks.launch_through_arctic_launcher_to_change");
			}
			if (status == 429) {
				return Lang.t("looks.too_many_changes_wait_a_minute");
			}
			String said = t.getMessage();
			// The server's own words when it gave any ("HTTP 500" otherwise).
			if (said == null || said.startsWith("HTTP ") || said.length() > 120) {
				return Lang.t("looks.couldnt_save_your_look");
			}
			StringBuilder plain = new StringBuilder();
			for (int i = 0; i < said.length(); i++) {
				char c = said.charAt(i);
				plain.append(c >= ' ' && c != '\u007f' && c != '\u00a7' ? c : ' ');
			}
			return Lang.t("looks.couldnt_save") + plain.toString().trim();
		}
		if (t instanceof java.io.IOException) {
			return Lang.t("looks.couldnt_reach_arctic_try_again_later");
		}
		return Lang.t("looks.couldnt_save_your_look");
	}

	private volatile DollStudio studio;

	/** Draws the Cosmetics screen's player and card pictures. */
	public DollStudio studio() {
		DollStudio s = studio;
		if (s == null) {
			synchronized (saveLock) {
				s = studio;
				if (s == null) {
					s = new DollStudio(this, platform, baseUrl);
					studio = s;
				}
			}
		}
		return s;
	}

	/** Request a cape whose hash can come directly from the gallery, before it is worn. */
	public boolean capeTexture(String hash) {
		if (!isHash(hash)) {
			return false;
		}
		capes.add(hash);
		return texture(hash);
	}

	/** True once a texture can be drawn; starts the download on first ask. */
	public boolean texture(final String hash) {
		if (!isHash(hash)) {
			return false;
		}
		if (ready.containsKey(hash)) {
			return true;
		}
		if (loading.add(hash)) {
			textureWorker.execute(new Runnable() {
				@Override
				public void run() {
					try {
						loadTexture(hash);
					} catch (Throwable t) {
						survive(t, "texture " + hash);
					}
				}
			});
		}
		return false;
	}

	/** OptiFine capes retain their existing vanilla elytra texture path. */
	public boolean externalCape(String hash) {
		return hash != null && externalCapes.contains(hash);
	}

	public static final class Elytra {
		public final ElytraModel model;
		public final String texture;

		Elytra(ElytraModel model, String texture) {
			this.model = model;
			this.texture = texture;
		}
	}

	/** Capes drawn as modeled cosmetics, whose art is on a cube's faces rather than in the 64 by 32 cape layout. */
	private static final Set<String> MODELED_CAPES = new java.util.HashSet<String>(java.util.Arrays.asList(
			"glacier_core_cape", "northern_lights_cape", "portal_cloak", "prism_wave_cape", "royal_crest_cape",
			"frost_glitch_cape"));

	/**
	 * Resolve a single replacement for either a local or a remote wearer: vanilla's elytra shape and
	 * animation, drawn with the cape's art on vanilla's UV layout. Until the art is ready the adapter
	 * leaves its vanilla wing pass alone.
	 */
	public Elytra elytra(UUID player, boolean showCape, boolean equipped) {
		if (player == null || !showCape || !equipped) {
			return null;
		}
		Look look = lookFor(player);
		if (look == null) {
			return null;
		}
		// A modeled cape takes the same priority here as it does when the chest slot is empty.
		for (String id : look.cosmetics) {
			Cosmetics.Item cape = MODELED_CAPES.contains(id) ? cosmetics.drawable(id) : null;
			if (cape != null && cape.texture != null) {
				return modeledElytra(cape.texture, "elytra/" + id + "/" + cape.texture);
			}
		}
		String hash = look.cape;
		if (externalCape(hash) || !texture(hash)) {
			return null;
		}
		return new Elytra(ElytraModel.VANILLA, frame(hash));
	}

	private Elytra modeledElytra(String hash, String key) {
		if (isReady(key)) {
			return new Elytra(ElytraModel.VANILLA, key);
		}
		if (loading.add(key)) {
			textureWorker.execute(() -> {
				try {
					byte[] png = AssetCache.get(hash, () -> Http.get(baseUrl + "/v1/textures/" + hash + ".png", null));
					platform.registerTexture(key, CapeFormat.fromModeledCape(png), true);
				} catch (Exception e) {
					platform.log(false, "elytra " + hash + ": " + e);
					worker.schedule(() -> loading.remove(key), RETRY_MS, TimeUnit.MILLISECONDS);
				}
			});
		}
		return null;
	}

	/** The adapter registered a texture (with its frames); it can be drawn now. */
	public void textureReady(String hash, int frames) {
		ready.put(hash, Math.max(1, frames));
		version.incrementAndGet();
	}

	/**
	 * The texture to draw now for a ready hash: {@code hash}, or for an
	 * animated cape {@code hash/frame}, cycling at the cape's own speed
	 * (8 frames a second unless its preset says otherwise). With "Freeze
	 * animated capes" on, every animated cape stays on its first frame.
	 */
	public String frame(String hash) {
		Integer frames = ready.get(hash);
		if (frames == null || frames < 2) {
			return hash;
		}
		if (config.reduceCapeMotion) {
			return hash + "/0";
		}
		Integer fps = capeFps.get(hash);
		return hash + "/" + capeFrameAt(System.currentTimeMillis(), frames,
				fps == null ? DEFAULT_CAPE_FPS : fps);
	}

	/** The frame of an animated cape to show now ({@code frames} in its image), by hash, whether or not the game has it loaded. */
	long capeFrameNow(String hash, int frames) {
		if (frames < 2 || config.reduceCapeMotion) {
			return 0;
		}
		Integer fps = capeFps.get(hash);
		return capeFrameAt(System.currentTimeMillis(), frames, fps == null ? DEFAULT_CAPE_FPS : fps);
	}

	/** Scale milliseconds before dividing so fractional frame durations do not accumulate drift. */
	static long capeFrameAt(long timeMs, int frames, int fps) {
		return (timeMs * fps / 1000L) % frames;
	}

	/** Frames in a cape image: 1 plain, more when animated, 0 if invalid. */
	public static int capeFrames(int width, int height) {
		int frame = width / 2;
		if (frame == 0 || height % frame != 0 || height > MAX_CAPE_STRIP_HEIGHT) {
			return 0;
		}
		int frames = height / frame;
		return frames <= MAX_CAPE_FRAMES ? frames : 0;
	}

	/** The preset cape with this id, or null. */
	public Preset preset(String id) {
		for (Preset p : presets) {
			if (p.id.equals(id)) {
				return p;
			}
		}
		return null;
	}

	/** The preset cape whose image (animated or still) is {@code hash}, or null. */
	public Preset presetFor(String hash) {
		for (Preset p : presets) {
			if (p.has(hash)) {
				return p;
			}
		}
		return null;
	}

	private void loadTexture(final String hash) {
		try {
			byte[] png = AssetCache.get(hash, () -> Http.get(baseUrl + "/v1/textures/" + hash + ".png", null));
			boolean cape = capes.contains(hash);
			if (!fitsTexture(png, cape)) {
				throw new java.io.IOException("not a " + (cape ? "cape" : "skin") + Lang.t("looks.sized_png")); // i18n-ignore: diagnostics, read by support
			}
			// Old 64x32 skins into the layout the player model reads (Minecraft does this for its own downloads).
			platform.registerTexture(hash, cape ? CapeFormat.withElytra(png) : SkinFormat.modern(png), cape);
		} catch (Exception e) {
			platform.log(false, "texture " + hash + ": " + e);
			worker.schedule(new Runnable() {
				@Override
				public void run() {
					loading.remove(hash);
				}
			}, RETRY_MS, TimeUnit.MILLISECONDS);
		}
	}

	/** Keep the existing address hints for non-offline UUIDs in the batch. */
	private String whereParam() {
		List<String> here = serverMarks();
		if (here.isEmpty()) {
			return "";
		}
		StringBuilder out = new StringBuilder("&at=");
		for (String mark : here) {
			out.append(out.length() == 4 ? "" : ",").append(mark);
		}
		return out.toString();
	}

	private void flushLookups() {
		if (pending.isEmpty() || System.currentTimeMillis() < lookupBackoffUntil) {
			return;
		}
		List<UUID> batch = new ArrayList<UUID>();
		for (Iterator<UUID> it = pending.iterator(); it.hasNext() && batch.size() < BATCH; ) {
			batch.add(it.next());
			it.remove();
		}
		try {
			int generation;
			String session;
			String tab;
			UUID me;
			boolean directOwn;
			synchronized (this) {
				generation = worldGeneration;
				session = token;
				tab = reportedTab;
				me = ownId();
				// A name lookup can only identify our account after we checked in as that UUID.
				directOwn = me != null && me.version() == 3 && (session == null || tab == null || !compact(me).equals(playingAs));
			}
			boolean fetchMine = directOwn && batch.remove(me);
			StringBuilder ids = new StringBuilder();
			for (UUID id : batch) {
				ids.append(ids.length() == 0 ? "" : ",").append(compact(id));
			}
			// Apply the other answers first. Without a session, wait for sign-in to queue the account again.
			if (fetchMine && session != null) batch.add(me);
			JsonObject found = ids.length() == 0 ? new JsonObject()
					: GSON.fromJson(Http.getText(baseUrl + "/v1/players?uuids=" + ids + whereParam(), session), JsonObject.class);
			if (found == null) throw new java.io.IOException("not a player list");
			for (UUID player : batch) {
				boolean offline = player.version() == 3;
				JsonElement entry = found.get(compact(player));
				if (offline && player.equals(me)) {
					if (fetchMine || entry == null || !entry.isJsonObject()) {
						entry = lookupOwnLook(session);
						if (entry == null) continue;
					}
				} else if (offline && (session == null || tab == null)) {
					entry = null;
				}
				long now = System.currentTimeMillis();
				Look look = parseLook(entry, now);
				synchronized (this) {
					if (generation != worldGeneration || !Objects.equals(session, token)) continue;
					Set<UUID> current = listed;
					if (offline && look.arctic && (current == null || !current.contains(player)) && !isMe(player)) {
						look = parseLook(null, now);
					}
					look = keepArctic(player, look, now);
					if (player.equals(me)) {
						synchronized (saveLock) {
							serverLook = look;
							if (!unsaved()) {
								players.put(player, look);
							}
						}
						// (While a change is unsaved, what was just picked stays on you until its save has an answer.)
					} else {
						players.put(player, look);
					}
				}
				if (look.arctic && !look.cosmetics.isEmpty() && config.showCosmetics) {
					cosmetics.preload(look.cosmetics);
				}
			}
			lookupFailures = 0;
			version.incrementAndGet();
		} catch (Exception | StackOverflowError e) {
			// A failed request does not renew the cached match. Ask again after a short backoff.
			int failures = lookupFailures;
			lookupFailures = Math.min(failures + 1, 10);
			lookupBackoffUntil = System.currentTimeMillis() + Math.min(LOOKUP_BACKOFF_MAX_MS, LOOKUP_BACKOFF_MS << failures);
			pending.addAll(batch);
			platform.log(false, "look lookup: " + e);
		}
		if (!pending.isEmpty() && System.currentTimeMillis() >= lookupBackoffUntil) {
			kick();
		}
	}

	/** {@code fresh}, unless it calls a player not on Arctic whom the server called on Arctic a moment ago. */
	private Look keepArctic(UUID player, Look fresh, long now) {
		// A missing offline look can mean a different wearer or a lost mutual match.
		if (player.version() == 3) return fresh;
		if (fresh.arctic) {
			arcticSeen.put(player, now);
			return fresh;
		}
		Look old = players.get(player);
		Long seen = arcticSeen.get(player);
		if (old != null && old.arctic && seen != null && now - seen < ARCTIC_GRACE_MS) {
			return new Look(old.skin, old.slim, old.cape, old.cosmetics, true, now, old.fits, old.badgeStyle, old.badgeRole, old.nametag);
		}
		arcticSeen.remove(player);
		return fresh;
	}

	/** One player's look; anything malformed counts as no look. */
	Look parseLook(JsonElement e, long now) {
		if (e == null || !e.isJsonObject()) {
			return new Look(null, false, null, java.util.Collections.<String>emptyList(), false, now);
		}
		JsonObject o = e.getAsJsonObject();
		String skin = hash(o, "skin");
		String cape = hash(o, "cape");
		if (cape != null) {
			capes.add(cape);
		}
		JsonElement arctic = o.get("arctic");
		boolean onArctic = arctic != null && arctic.isJsonPrimitive() && arctic.getAsJsonPrimitive().isBoolean() && arctic.getAsBoolean();
		return new Look(skin, "slim".equals(stringField(o, "model")), cape, Cosmetics.worn(o.get("cosmetics")), onArctic, now,
				Fit.parse(o.get("fit")), parseBadgeStyle(o.get("badge_style")), stringField(o, "badge_role"),
				NametagStyle.parse(o.get("nametag")));
	}

	/** Only integer JSON numbers are styles: strings, fractions and huge numbers use the default. */
	static int parseBadgeStyle(JsonElement e) {
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return 0;
		try {
			return com.arcticlauncher.client.feature.Badge.normalize(new java.math.BigDecimal(e.getAsString()).intValueExact());
		} catch (RuntimeException invalid) {
			return 0;
		}
	}

	/** A string field, or null when missing or not a string. */
	static String stringField(JsonObject o, String key) {
		JsonElement e = o.get(key);
		return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
	}

	private static String hash(JsonObject o, String key) {
		String value = stringField(o, key);
		return isHash(value) ? value : null;
	}

	/** A texture hash: 40 lowercase hex digits (it becomes a texture name). */
	static boolean isHash(String s) {
		if (s == null || s.length() != HASH_LENGTH) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
				return false;
			}
		}
		return true;
	}

	/** Lowercase hex, 1 to 64 digits (a Mojang texture name). */
	static boolean isHashLike(String s) {
		if (s == null || s.isEmpty() || s.length() > 64) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Whether a PNG's header says skin size (64, 128, 256 or 512 square, or half as tall: the old 64×32 and its
	 * HD versions) or cape size
	 * (2:1 frames, 64 to 1024 wide, up to 32 stacked, at most 8192 tall), checked before any
	 * pixels are decoded: a tiny file can claim to be gigapixels.
	 */
	static boolean fitsTexture(byte[] png, boolean cape) {
		int[] size = pngSize(png);
		if (size == null) {
			return false;
		}
		int w = size[0];
		int h = size[1];
		if (!cape) {
			return isSkinSize(w, h);
		}
		boolean powerOfTwo = (w & (w - 1)) == 0;
		return w >= MIN_CAPE_WIDTH && w <= MAX_CAPE_WIDTH && powerOfTwo && capeFrames(w, h) > 0;
	}

	/** 64, 128, 256 or 512 wide and as tall, or half as tall (legacy layout). */
	static boolean isSkinSize(int w, int h) {
		if (w < SKIN_SIZE || w > MAX_SKIN_SIZE || (w & (w - 1)) != 0) {
			return false;
		}
		return h == w || w / 2 == h;
	}

	private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
	private static final int IHDR_END = 24;

	/** {width, height} from a PNG's IHDR chunk, or null if it isn't one. */
	static int[] pngSize(byte[] png) {
		if (png == null || png.length < IHDR_END) {
			return null;
		}
		for (int i = 0; i < PNG_SIGNATURE.length; i++) {
			if (png[i] != PNG_SIGNATURE[i]) {
				return null;
			}
		}
		if (png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') {
			return null;
		}
		int w = readInt(png, 16);
		int h = readInt(png, 20);
		return w > 0 && h > 0 ? new int[] {w, h} : null;
	}

	private static int readInt(byte[] b, int at) {
		return (b[at] & 0xFF) << 24 | (b[at + 1] & 0xFF) << 16 | (b[at + 2] & 0xFF) << 8 | (b[at + 3] & 0xFF);
	}

	/** Log a failure on the worker and carry on (only a real JVM failure escapes). */
	void survive(Throwable t, String what) {
		if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
			throw (VirtualMachineError) t;
		}
		platform.log(false, what + ": " + t);
	}

	// ---- Menu side ----------------------------------------------------------

	public int version() {
		return version.get();
	}

	public boolean signedIn() {
		return token != null;
	}

	/** Store a share bundle on the server; returns its code. Blocking. */
	public String createShare(String bundleJson) throws java.io.IOException {
		String t = token;
		if (t == null) {
			throw new java.io.IOException("not signed in");
		}
		JsonObject reply = GSON.fromJson(Http.send("POST", baseUrl + "/v1/shares", t, bundleJson), JsonObject.class);
		if (reply == null || !reply.has("code") || !reply.get("code").isJsonPrimitive()) {
			throw new java.io.IOException("no code in the reply");
		}
		return reply.get("code").getAsString();
	}

	/** The bundle behind a (cleaned) share code. Blocking. */
	public String readShare(String code) throws java.io.IOException {
		return Http.getText(baseUrl + "/v1/shares/" + code, null);
	}

	public boolean busy() {
		return busy;
	}

	public String status() {
		return status;
	}

	public List<Preset> presets() {
		return presets;
	}

	/** Whether {@code id} is an offline (name-derived v3) UUID. */
	public static boolean isOfflineUuid(UUID id) {
		return id != null && id.version() == 3;
	}

	/** Whether {@code png} is 64x64 or 64x32 (accepted by Mojang's skin API). */
	public static boolean isStandardSkinSize(byte[] png) {
		return MojangSkin.isMojangSize(png);
	}

	/** Auto-detect whether the current Minecraft session is an offline account (vs Microsoft). */
	public boolean isOfflineAccount() {
		UUID id = ownId();
		com.arcticlauncher.client.account.AccountSwitcher switcher = com.arcticlauncher.client.ArcticClient.accounts();
		if (switcher != null && switcher.available()) {
			String current = platform.playerName();
			if (current != null && id != null) {
				UUID offlineId = UUID.nameUUIDFromBytes(("OfflinePlayer:" + current).getBytes(java.nio.charset.StandardCharsets.UTF_8));
				for (com.arcticlauncher.client.account.AccountSwitcher.Entry e : switcher.accounts()) {
					if (e.name.equalsIgnoreCase(current) && id.equals(offlineId) != e.microsoft) {
						return !e.microsoft;
					}
				}
			}
		}
		return platform.offlineSession() || isOfflineUuid(id);
	}

	/**
	 * Auto-detect account type and apply {@code png} accordingly:
	 * via launcher bridge when available, Arctic look + Mojang sync for standalone Microsoft
	 * (standard 64px skins), or Arctic look / local session fallback for offline accounts.
	 */
	public void applySkinForActiveAccount(final String name, final byte[] png, final boolean slim,
			final LauncherSkins library) {
		final LookEdit edit = LookEdit.skinPng(png, slim);
		if (library != null && library.available()) {
			library.add(name, png, slim, new LauncherSkins.Added() {
				@Override
				public void done(boolean inLibrary) {
					if (inLibrary) {
						studio().remember(DollStudio.hashOf(png), png);
						if (signedIn()) {
							showMeanwhile(LookEdit.skin(DollStudio.hashOf(png), slim));
						} else {
							applyLocalSkin(png, slim);
						}
					} else {
						applyDirectlyForAccount(edit, png, slim);
					}
				}

				@Override
				public void refused(String why) {
					failed(Lang.t("looks.couldnt_save") + why);
				}
			});
			return;
		}
		applyDirectlyForAccount(edit, png, slim);
	}

	private void applyDirectlyForAccount(LookEdit edit, final byte[] png, final boolean slim) {
		if (signedIn()) {
			apply(edit);
		} else {
			applyLocalSkin(png, slim);
		}
		if (isOfflineAccount()) {
			return;
		}
		final String mcToken = platform.minecraftAccessToken();
		if (mcToken == null || !isStandardSkinSize(png)) {
			return;
		}
		worker.execute(new Runnable() {
			@Override
			public void run() {
				try {
					MojangSkin.upload(mcToken, png, slim);
					studio().invalidateOwnMojangSkin();
					setBusy(false, Lang.t("looks.skin_synced_minecraft"));
				} catch (Exception e) {
					survive(e, "mojang skin upload"); // i18n-ignore
					fail(Lang.t("looks.couldnt_change_your_skin"));
				}
			}
		});
	}

	/** Apply a local PNG skin for this session when running without an Arctic sign-in token. */
	public void applyLocalSkin(byte[] png, boolean slim) {
		if (png == null) {
			return;
		}
		String hash = DollStudio.hashOf(png);
		studio().remember(hash, png);
		platform.registerTexture(hash, SkinFormat.modern(png), false);
		UUID me = ownId();
		Look base = myLook();
		Look next = LookEdit.skin(hash, slim).applyTo(base, System.currentTimeMillis());
		localSkin = next;
		if (me != null) {
			players.put(me, next);
		}
		version.incrementAndGet();
		setBusy(false, Lang.t("looks.local_session_skin"));
	}

	/** Switch Classic vs Slim arms on a local session skin. */
	public void setLocalArmModel(boolean slim) {
		Look cur = localSkin;
		if (cur == null || cur.skin == null) {
			return;
		}
		UUID me = ownId();
		Look next = LookEdit.skin(cur.skin, slim).applyTo(cur, System.currentTimeMillis());
		localSkin = next;
		if (me != null) {
			players.put(me, next);
		}
		version.incrementAndGet();
	}

	/** Clear the local session skin override and revert to the account's default skin. */
	public void clearLocalSkin() {
		localSkin = null;
		UUID me = ownId();
		if (me != null) {
			players.remove(me);
			want(me);
		}
		version.incrementAndGet();
	}

	/** The local player's look (from the lookup cache). */
	public Look myLook() {
		Look cached = players.get(platform.playerId());
		if (cached != null) {
			return cached;
		}
		return token == null ? localSkin : null;
	}

	/** Load presets; sign in through Mojang if the launcher gave no session. */
	public void open() {
		if (busy) {
			return;
		}
		setBusy(true, Lang.t("looks.connecting_to_arctic"));
		worker.execute(new Runnable() {
			@Override
			public void run() {
				try {
					loadCatalog();
				} catch (Throwable t) {
					survive(t, Lang.t("looks.arctic_catalog"));
					setBusy(false, Lang.t("looks.couldnt_reach_arctic_try_again_later"));
				}
			}
		});
	}

	private void loadCatalog() {
		try {
			Preset[] items = GSON.fromJson(Http.getText(baseUrl + "/v1/catalog", null), Preset[].class);
			presets = cleanPresets(items);
			java.util.Map<String, Integer> speeds = new java.util.HashMap<String, Integer>();
			for (Preset p : presets) {
				// Only marked as capes: HD animated ones are big, so each loads when it is first drawn.
				capes.add(p.texture);
				speeds.put(p.texture, p.fps);
				if (p.still != null) {
					capes.add(p.still);
				}
			}
			capeFps = Collections.unmodifiableMap(speeds);
			platform.log(false, "Arctic capes: " + presets.size() + " from " + baseUrl);
		} catch (Exception e) {
			platform.log(true, "Arctic catalog: " + e);
			setBusy(false, Lang.t("looks.couldnt_reach_arctic_try_again_later"));
			return;
		}
		if (token == null) {
			try {
				signInWithMojang();
			} catch (Exception e) {
				platform.log(false, "Arctic sign-in: " + e);
				setBusy(false, Lang.t("looks.launch_through_arctic_launcher_to_change"));
				return;
			}
		}
		want(platform.playerId());
		setBusy(false, "");
	}

	/** Presets with a real id and texture, and a short, plain name. */
	private static List<Preset> cleanPresets(Preset[] items) {
		if (items == null) {
			return Collections.emptyList();
		}
		List<Preset> out = new ArrayList<Preset>();
		for (Preset p : items) {
			if (out.size() >= MAX_PRESETS) {
				break;
			}
			if (p == null || p.id == null || p.id.isEmpty() || p.id.length() > MAX_NAME || !isHash(p.texture)) {
				continue;
			}
			p.name = cleanName(p.name);
			if (p.still != null && !isHash(p.still)) {
				p.still = null;
			}
			p.frames = Math.max(1, p.frames);
			p.fps = p.fps < 1 || p.fps > MAX_CAPE_FPS ? DEFAULT_CAPE_FPS : p.fps;
			out.add(p);
		}
		return Collections.unmodifiableList(out);
	}

	/** Printable text only (no control or formatting codes), at most MAX_NAME long. */
	static String cleanName(String name) {
		if (name == null) {
			return Lang.t("looks.cape");
		}
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < name.length() && out.length() < MAX_NAME; i++) {
			char c = name.charAt(i);
			if (c >= ' ' && c != '\u007f' && c != '\u00a7' && !Character.isISOControl(c)) {
				out.append(c);
			}
		}
		String cleaned = out.toString().trim();
		return cleaned.isEmpty() ? Lang.t("looks.cape") : cleaned;
	}

	private void signInWithMojang() throws Exception {
		UUID account = ownId();
		String challenge = Http.send("POST", baseUrl + "/v1/auth/challenge", null, "{}");
		String serverId = GSON.fromJson(challenge, JsonObject.class).get("server_id").getAsString();
		platform.joinServer(serverId);
		JsonObject verify = new JsonObject();
		verify.addProperty("name", platform.playerName());
		verify.addProperty("server_id", serverId);
		String session = Http.send("POST", baseUrl + "/v1/auth/verify", null, verify.toString());
		synchronized (this) {
			if (token == null && Objects.equals(account, ownId())) {
				token = GSON.fromJson(session, JsonObject.class).get("token").getAsString();
			}
		}
	}

	/** Wear a preset cape (null = none), keeping the current skin. */
	public void wearCape(final String presetId) {
		apply(capeEdit(presetId));
	}

	/** The change that wears a preset cape (null: none): its still image when "Animate" is off for it. */
	public LookEdit capeEdit(String presetId) {
		Preset p = presetId == null ? null : preset(presetId);
		if (p == null) {
			return LookEdit.noCape();
		}
		if (p.hasStill() && config.capeStill.contains(presetId)) {
			return LookEdit.capeHash(p.still);
		}
		return LookEdit.capePreset(p.id, p.texture);
	}

	/** {@link #putLook} cape argument: keep the current cape. */
	private static final String KEEP_CAPE = "\u0000keep";

	/** Save or clear the player's custom nametag & badge animation via {@code PUT /v1/look}. */
	public void wearNametag(final NametagStyle style) {
		apply(LookEdit.nametag(style));
	}

	/** Publish the chosen badge through the same authenticated looks API as capes and cosmetics. */
	public void wearBadgeStyle(final int style) {
		if (busy || token == null) return;
		setBusy(true, Lang.t("looks.saving_badge"));
		worker.execute(new Runnable() {
			@Override public void run() {
				try {
					putLook(KEEP_CAPE, null, com.arcticlauncher.client.feature.Badge.normalize(style));
					List<String> queued = nextCosmetics;
					nextCosmetics = null;
					while (queued != null) {
						putLook(KEEP_CAPE, queued);
						queued = nextCosmetics;
						nextCosmetics = null;
					}
					setBusy(false, Lang.t("looks.every_arctic_player_sees_your_badge"));
				} catch (Throwable t) {
					survive(t, "badge save"); // i18n-ignore
					nextCosmetics = null;
					want(platform.playerId());
					setBusy(false, Lang.t("looks.couldnt_save_your_badge_try_again"));
				}
			}
		});
	}

	/**
	 * Publish the look: the current skin, a preset cape ({@code null} = none,
	 * {@link #KEEP_CAPE} = the current one) and, when given, worn cosmetics.
	 */
	private void putLook(String capePreset, List<String> cosmeticIds) throws Exception {
		putLook(capePreset, cosmeticIds, null);
	}

	private void putLook(String capePreset, List<String> cosmeticIds, Integer badgeStyle) throws Exception {
		JsonObject body = new JsonObject();
		Look mine = myLook();
		if (badgeStyle != null) {
			// Read the latest look so an early picker click cannot clear a skin/cape before the cache fills.
			mine = parseLook(fetchOwnLook(token), System.currentTimeMillis());
			body.addProperty("badge_style", badgeStyle);
		}
		if (mine != null && mine.skin != null) {
			JsonObject skin = new JsonObject();
			skin.addProperty("hash", mine.skin);
			skin.addProperty("model", mine.slim ? "slim" : "classic");
			body.add("skin", skin);
		}
		if (KEEP_CAPE.equals(capePreset)) {
			if (mine != null && mine.cape != null) {
				JsonObject cape = new JsonObject();
				cape.addProperty("hash", mine.cape);
				body.add("cape", cape);
			}
		} else if (capePreset != null && capePreset.startsWith(HASH_PREFIX)) {
			JsonObject cape = new JsonObject();
			cape.addProperty("hash", capePreset.substring(HASH_PREFIX.length()));
			body.add("cape", cape);
		} else if (capePreset != null) {
			JsonObject cape = new JsonObject();
			cape.addProperty("preset", capePreset);
			body.add("cape", cape);
		}
		if (cosmeticIds != null) {
			com.google.gson.JsonArray list = new com.google.gson.JsonArray();
			for (String id : cosmeticIds) {
				list.add(new com.google.gson.JsonPrimitive(id));
			}
			body.add("cosmetics", list);
		}
		String response = Http.send("PUT", baseUrl + "/v1/look", token, body.toString());
		Look saved = parseLook(GSON.fromJson(response, JsonElement.class), System.currentTimeMillis());
		if (badgeStyle != null && saved.badgeStyle != badgeStyle.intValue()) {
			throw new java.io.IOException("badge choice was not accepted");
		}
		players.put(platform.playerId(), saved);
		want(platform.playerId());
		UUID world = platform.worldPlayerId();
		if (world != null && !world.equals(platform.playerId())) {
			players.remove(world);
			want(world);
		}
	}

	private void setBusy(boolean now, String message) {
		busy = now;
		status = message;
		version.incrementAndGet();
	}

	static String compact(UUID uuid) {
		return uuid.toString().replace("-", "");
	}
}
