package com.arcticlauncher.client.looks;

import com.arcticlauncher.client.Platform;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 3D cosmetics and emotes: the catalog, each item's files (downloaded and
 * checked on first use), and who is playing which emote right now.
 * Everything from the server is untrusted and checked before use.
 */
public final class Cosmetics {
	private static final Gson GSON = new Gson();
	/** The newest player rig this client plays (see Rig); the catalog leaves out emotes needing more. */
	private static final int RIG = 2;
	private static final int MAX_ITEMS = 500;
	private static final int MAX_ID = 32;
	/** Most cosmetics one player can wear (one per slot). */
	private static final int MAX_WORN = 8;
	/** Watch players' emotes for this long after they were last drawn. */
	private static final long WATCH_MS = 3000;
	private static final int BATCH = 100;

	public static final class Item {
		public final String id;
		public final String name;
		public final String slot;
		final String model;
		final String texture;
		/** The glow texture's hash, or null. */
		final String glow;
		final String animation;
		/** The sculpted version's hash (a .glb), or null. */
		final String mesh;
		/** Parsed files, once loaded (null until then or if broken). */
		public volatile Geometry geometry;
		public volatile MeshModel meshModel;
		public volatile Animation idle;
		/** The adapter has baked it; it can be drawn. */
		public volatile boolean ready;
		volatile boolean requested;
		/** Failed loads so far (it is asked for again after a wait, a few times). */
		volatile int attempts;

		Item(String id, String name, String slot, String model, String texture, String glow, String animation, String mesh) {
			this.id = id;
			this.name = name;
			this.slot = slot;
			this.model = model;
			this.texture = texture;
			this.glow = glow;
			this.animation = animation;
			this.mesh = mesh;
		}
	}

	public static final class Emote {
		public final String id;
		public final String name;
		final String file;
		final String resource;
		public volatile Animation animation;
		volatile boolean requested;
		volatile int attempts;

		Emote(String id, String name, String file) {
			this(id, name, file, null);
		}

		Emote(String id, String name, String file, String resource) {
			this.id = id;
			this.name = name;
			this.file = file;
			this.resource = resource;
		}
	}

	/** An emote being played: which, and since when (local clock). */
	public static final class Playing {
		public final Emote emote;
		public final long since;
		final boolean local;
		volatile long serverElapsed;
		/** Held at this many seconds (self-test screenshots), or below 0 to play on. */
		private final float held;
		/** When graceful outro playback started (<= 0 when not in outro). */
		private final long outroSince;
		private volatile Animation active;

		Playing(Emote emote, long since) {
			this(emote, since, false, 0L, -1f, 0L, null);
		}

		private Playing(Emote emote, long since, boolean local, long serverElapsed, float held, long outroSince, Animation active) {
			this.emote = emote;
			this.since = since;
			this.local = local;
			this.serverElapsed = serverElapsed;
			this.held = held;
			this.outroSince = outroSince;
			this.active = active;
		}

		/** The animation phase active right now (full, reduced-motion single pass, or outro). */
		public Animation animation() {
			return active != null ? active : emote.animation;
		}

		public float seconds() {
			if (held >= 0) {
				return held;
			}
			long start = outroSince > 0L ? outroSince : since;
			return (System.currentTimeMillis() - start) / 1000f;
		}

		boolean inOutro() {
			return outroSince > 0L;
		}
	}

	private final Platform platform;
	private final String baseUrl;
	private final java.util.function.Predicate<UUID> canShowEmote;
	private final java.util.function.BooleanSupplier reduceMotion;
	/**
	 * The catalog, cosmetic files and emotes load here, not on the looks thread: a slow download must not hold up
	 * every player's skin and cape lookups (and two at a time keep one hung request from stopping the rest).
	 */
	private final ScheduledThreadPoolExecutor downloads = newDownloads();
	private volatile List<Item> items = Collections.emptyList();
	private volatile List<Emote> emotes = bundledEmotes();
	private volatile boolean catalogAsked;
	/** When the catalog last loaded (0: never). */
	private volatile long catalogAt;
	private final Map<UUID, Playing> playing = new ConcurrentHashMap<UUID, Playing>();
	private final Map<UUID, Long> watched = new ConcurrentHashMap<UUID, Long>();
	/** How stale a player's "on screen" time may get before it's refreshed. */
	private static final long WATCH_REFRESH_MS = 1000;

	Cosmetics(Platform platform, String baseUrl, java.util.function.Predicate<UUID> canShowEmote) {
		this(platform, baseUrl, canShowEmote, () -> false);
	}

	Cosmetics(Platform platform, String baseUrl, java.util.function.Predicate<UUID> canShowEmote,
			java.util.function.BooleanSupplier reduceMotion) {
		this.platform = platform;
		this.baseUrl = baseUrl;
		this.canShowEmote = canShowEmote;
		this.reduceMotion = reduceMotion;
	}

	private static ScheduledThreadPoolExecutor newDownloads() {
		ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(4, new ThreadFactory() {
			@Override
			public Thread newThread(Runnable r) {
				Thread t = new Thread(r, "arctic-cosmetics");
				t.setDaemon(true);
				return t;
			}
		});
		pool.setRemoveOnCancelPolicy(true);
		return pool;
	}

	/** A load that failed is tried again after this long (times the failures so far), up to {@link #MAX_ATTEMPTS} times. */
	private static final long LOAD_RETRY_MS = TimeUnit.SECONDS.toMillis(30);
	private static final int MAX_ATTEMPTS = 5;

	private void retryItem(final Item item) {
		if (++item.attempts >= MAX_ATTEMPTS) {
			return;
		}
		downloads.schedule(new Runnable() {
			@Override
			public void run() {
				item.requested = false;
			}
		}, LOAD_RETRY_MS * item.attempts, TimeUnit.MILLISECONDS);
	}

	private void retryEmote(final Emote emote) {
		if (++emote.attempts >= MAX_ATTEMPTS) {
			return;
		}
		downloads.schedule(new Runnable() {
			@Override
			public void run() {
				emote.requested = false;
			}
		}, LOAD_RETRY_MS * emote.attempts, TimeUnit.MILLISECONDS);
	}

	/** The catalog has loaded (once). */
	public boolean loaded() {
		return catalogAt > 0;
	}

	/** The catalog is asked for now, not when a cosmetic is first drawn (a player list has arrived). */
	public void prefetch() {
		askCatalog();
	}

	/** Ids worn by players seen so far: their files load as soon as the catalog is there, drawn or not. */
	private final java.util.Set<String> wanted = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

	public void preload(List<String> ids) {
		boolean added = false;
		for (String id : ids) {
			added |= wanted.add(id);
		}
		if (added) {
			if (catalogAt > 0) {
				loadWanted();
			} else {
				askCatalog();
			}
		}
	}

	private void loadWanted() {
		for (String id : wanted) {
			Item item = null;
			for (Item i : items) {
				if (i.id.equals(id)) {
					item = i;
					break;
				}
			}
			if (item != null) {
				drawable(id);
			}
		}
	}

	public List<Item> items() {
		askCatalog();
		return items;
	}

	public List<Emote> emotes() {
		askCatalog();
		return emotes;
	}

	public Item item(String id) {
		for (Item i : items()) {
			if (i.id.equals(id)) {
				return i;
			}
		}
		// Someone wears a cosmetic added since the catalog loaded.
		refreshAfter(MISSING_RETRY_MS);
		return null;
	}

	public Emote emote(String id) {
		for (Emote e : emotes()) {
			if (e.id.equals(id)) {
				return e;
			}
		}
		return null;
	}

	/** An item that can be drawn now; starts loading it on first ask. */
	public Item drawable(String id) {
		Item item = item(id);
		if (item == null) {
			return null;
		}
		if (!item.requested) {
			item.requested = true;
			downloads.execute(new Runnable() {
				@Override
				public void run() {
					if (!load(item)) {
						retryItem(item);
					}
				}
			});
		}
		return item.ready ? item : null;
	}

	/** The adapter baked an item's model and texture. */
	public void ready(String id) {
		Item item = item(id);
		if (item != null) {
			item.ready = true;
		}
	}

	// ---- Emotes -------------------------------------------------------------------

	/** The emote a player is playing now (and keep watching them for changes). */
	public Playing playingFor(UUID player) {
		if (playing.isEmpty()) {
			return null;
		}
		Playing p = playing.get(player);
		if (p == null) {
			return null;
		}
		Animation base = animation(p.emote);
		if (base == null) {
			return null;
		}
		if (!canShowEmote.test(player)) {
			return null;
		}
		boolean reduced = reduceMotion.getAsBoolean();
		Animation resolved = p.inOutro() ? base.outroAnimation() : (reduced && base.looping ? base.once() : base);
		if (resolved == null) {
			playing.remove(player, p);
			return null;
		}
		if (p.active != resolved) {
			p.active = resolved;
		}
		if (resolved.finished(p.seconds())) {
			if (p.held < 0 && (!base.looping || p.inOutro())) {
				playing.remove(player, p);
			}
			return null;
		}
		return p;
	}

	/**
	 * A player is on screen, so their emotes are polled. Called for every
	 * player every frame; the map is only written a few times a second.
	 */
	public void watch(UUID player) {
		long now = System.currentTimeMillis();
		Long seen = watched.get(player);
		if (seen == null || now - seen > WATCH_REFRESH_MS) {
			watched.put(player, now);
		}
	}

	/** Play (or with null, stop immediately) an emote as the local player, whose in-world UUID is {@code me}. */
	public void playLocal(UUID me, Emote emote) {
		if (emote == null) {
			playing.remove(me);
		} else {
			animation(emote);
			playing.put(me, new Playing(emote, System.currentTimeMillis(), true, 0L, -1f, 0L, null));
		}
	}

	/**
	 * Transition the local player's emote into its outro phase if one is authored, or stop immediately.
	 * Returns true if an outro clip is now playing.
	 */
	public boolean stopLocalGracefully(UUID me) {
		Playing p = playing.get(me);
		if (p == null) {
			return false;
		}
		Animation base = p.emote.animation;
		if (base != null && base.hasOutro() && !p.inOutro()) {
			playing.put(me, new Playing(p.emote, p.since, true, 0L, -1f, System.currentTimeMillis(), base.outroAnimation()));
			return true;
		}
		playing.remove(me, p);
		return false;
	}

	/** Whether the local player currently has an active (or reduced-motion-settled) emote to clear on move. */
	public boolean hasLocalEmote(UUID me) {
		Playing p = playing.get(me);
		return p != null && p.local;
	}

	/** Hold the local player in {@code emote}'s pose at {@code seconds} (self-test screenshots). */
	public void holdLocal(UUID me, Emote emote, float seconds) {
		animation(emote);
		playing.put(me, new Playing(emote, System.currentTimeMillis(), true, 0L, seconds, 0L, null));
	}

	/** The emote's animation, loading it on first ask. */
	public Animation animation(final Emote emote) {
		if (emote.animation == null && emote.resource != null && emote.file == null) {
			try {
				emote.animation = Animation.parse(resourceJson(emote.resource));
			} catch (Exception | StackOverflowError e) {
				platform.log(false, "bundled emote " + emote.id + ": " + e);
			}
			return emote.animation;
		}
		if (emote.animation == null && !emote.requested) {
			emote.requested = true;
			downloads.execute(new Runnable() {
				@Override
				public void run() {
					try {
						emote.animation = Animation.parse(json(emote.file));
					} catch (Exception | StackOverflowError e) {
						platform.log(false, "emote " + emote.id + ": " + e);
						retryEmote(emote);
					}
				}
			});
		}
		return emote.animation;
	}

	/** Once a second: which emotes the players we can see are playing. */
	void pollEmotes(UUID me, java.util.function.Predicate<UUID> onArctic) throws Exception {
		long now = System.currentTimeMillis();
		List<UUID> asked = new ArrayList<UUID>();
		for (Map.Entry<UUID, Long> e : watched.entrySet()) {
			if (now - e.getValue() > WATCH_MS) {
				watched.remove(e.getKey(), e.getValue());
			} else if (!e.getKey().equals(me) && onArctic.test(e.getKey()) && asked.size() < BATCH) {
				asked.add(e.getKey());
			}
		}
		if (asked.isEmpty()) {
			return;
		}
		StringBuilder ids = new StringBuilder();
		for (UUID id : asked) {
			ids.append(ids.length() == 0 ? "" : ",").append(Looks.compact(id));
		}
		JsonElement reply = GSON.fromJson(Http.getText(baseUrl + "/v1/emotes?uuids=" + ids, null), JsonElement.class);
		JsonObject found = reply != null && reply.isJsonObject() ? reply.getAsJsonObject() : new JsonObject();
		for (UUID id : asked) {
			JsonElement e = found.get(Looks.compact(id));
			Emote emote = null;
			long elapsed = 0;
			if (e != null && e.isJsonObject()) {
				JsonObject o = e.getAsJsonObject();
				emote = emote(Looks.stringField(o, "id"));
				elapsed = longField(o, "elapsed");
			}
			Playing current = playing.get(id);
			if (emote == null) {
				playing.remove(id);
			} else if (current == null || current.emote != emote || elapsed + 500 < current.serverElapsed) {
				animation(emote);
				playing.put(id, new Playing(emote, now - elapsed, false, elapsed, -1f, 0L, null));
			} else {
				current.serverElapsed = elapsed;
			}
		}
	}

	// ---- Loading --------------------------------------------------------------------

	/** New cosmetics show up without a restart: the catalog is asked again this often. */
	private static final long CATALOG_TTL_MS = java.util.concurrent.TimeUnit.MINUTES.toMillis(10);
	/** Sooner when something unknown is worn (at most this often). */
	private static final long MISSING_RETRY_MS = java.util.concurrent.TimeUnit.SECONDS.toMillis(30);

	/** One catalog request at a time, and never two within this long of each other (a down server is not hammered). */
	private final java.util.concurrent.atomic.AtomicBoolean loading = new java.util.concurrent.atomic.AtomicBoolean();
	private volatile long lastAttempt;
	private static final long MIN_GAP_MS = 3000;

	/** Asked again once the catalog is older than {@code ageMs}. */
	private void refreshAfter(long ageMs) {
		if (catalogAt > 0 && System.currentTimeMillis() - catalogAt > ageMs) {
			startLoad();
		}
	}

	/**
	 * Called every frame by whoever needs an item: starts the first load, and a new one when the catalog gets
	 * old. Many callers see "old" at the same moment (a load takes a while), so only one request goes out.
	 */
	private void askCatalog() {
		if (!catalogAsked || (catalogAt > 0 && System.currentTimeMillis() - catalogAt > CATALOG_TTL_MS)) {
			startLoad();
		}
	}

	private void startLoad() {
		long now = System.currentTimeMillis();
		if (now - lastAttempt < MIN_GAP_MS || !loading.compareAndSet(false, true)) {
			return;
		}
		lastAttempt = now;
		catalogAsked = true;
		downloads.execute(new Runnable() {
			@Override
			public void run() {
				try {
					loadCatalog();
				} catch (Exception | StackOverflowError e) {
					platform.log(false, "Arctic cosmetics: " + e);
					if (catalogAt == 0) {
						catalogAsked = false;
					}
				} finally {
					loading.set(false);
				}
			}
		});
	}

	private void loadCatalog() throws Exception {
		JsonObject catalog = Geometry.object(GSON.fromJson(Http.getText(baseUrl + "/v1/cosmetics?rig=" + RIG, null), JsonElement.class));
		List<Item> found = new ArrayList<Item>();
		for (JsonElement e : list(catalog, "cosmetics")) {
			if (!e.isJsonObject() || found.size() >= MAX_ITEMS) {
				continue;
			}
			JsonObject o = e.getAsJsonObject();
			String id = Looks.stringField(o, "id");
			String slot = Looks.stringField(o, "slot");
			String model = Looks.stringField(o, "model");
			String texture = Looks.stringField(o, "texture");
			String glow = Looks.stringField(o, "glow");
			String animation = Looks.stringField(o, "animation");
			String mesh = Looks.stringField(o, "mesh");
			if (isId(id) && isId(slot) && Looks.isHash(model) && Looks.isHash(texture) && (glow == null || Looks.isHash(glow))
					&& (animation == null || Looks.isHash(animation)) && (mesh == null || Looks.isHash(mesh))) {
				found.add(new Item(id, Looks.cleanName(Looks.stringField(o, "name")), slot, model, texture, glow, animation, mesh));
			}
		}
		// Sculpted cosmetics that have no cuboid version.
		for (JsonElement e : list(catalog, "meshes")) {
			if (!e.isJsonObject() || found.size() >= MAX_ITEMS) {
				continue;
			}
			JsonObject o = e.getAsJsonObject();
			String id = Looks.stringField(o, "id");
			String slot = Looks.stringField(o, "slot");
			String mesh = Looks.stringField(o, "mesh");
			if (isId(id) && isId(slot) && Looks.isHash(mesh)) {
				found.add(new Item(id, Looks.cleanName(Looks.stringField(o, "name")), slot, null, null, null, null, mesh));
			}
		}
		List<Emote> moves = new ArrayList<Emote>();
		Set<String> seen = new HashSet<String>();
		for (JsonElement e : list(catalog, "emotes")) {
			if (!e.isJsonObject() || moves.size() >= MAX_ITEMS) {
				continue;
			}
			JsonObject o = e.getAsJsonObject();
			String id = Looks.stringField(o, "id");
			String file = Looks.stringField(o, "animation");
			if (isId(id) && Looks.isHash(file) && seen.add(id)) {
				moves.add(new Emote(id, Looks.cleanName(Looks.stringField(o, "name")), file));
			}
		}
		for (Emote b : bundledEmotes()) {
			if (moves.size() >= MAX_ITEMS) {
				break;
			}
			if (seen.add(b.id)) {
				moves.add(b);
			}
		}
		items = Collections.unmodifiableList(keepLoaded(found));
		emotes = Collections.unmodifiableList(keepLoadedEmotes(moves));
		catalogAt = System.currentTimeMillis();
		platform.log(false, "Arctic cosmetics: " + found.size() + " items, " + moves.size() + " emotes");
		loadWanted();
	}

	private static List<Emote> bundledEmotes() {
		try {
			JsonElement root = resourceJson("/assets/arctic/emotes/catalog.json");
			if (root == null || !root.isJsonArray()) {
				return Collections.emptyList();
			}
			List<Emote> out = new ArrayList<Emote>();
			for (JsonElement e : root.getAsJsonArray()) {
				if (!e.isJsonObject()) {
					continue;
				}
				JsonObject o = e.getAsJsonObject();
				String id = Looks.stringField(o, "id");
				String name = Looks.cleanName(Looks.stringField(o, "name"));
				String anim = Looks.stringField(o, "animation");
				if (isId(id) && !name.isEmpty() && anim != null && !anim.contains("..")) {
					out.add(new Emote(id, name, null, "/assets/arctic/emotes/" + anim));
				}
			}
			return Collections.unmodifiableList(out);
		} catch (Exception e) {
			return Collections.emptyList();
		}
	}

	private static JsonElement resourceJson(String path) throws Exception {
		try (InputStream in = Cosmetics.class.getResourceAsStream(path)) {
			if (in == null) {
				throw new IllegalArgumentException("missing resource: " + path);
			}
			return GSON.fromJson(new InputStreamReader(in, StandardCharsets.UTF_8), JsonElement.class);
		}
	}

	/** Items already loaded stay (their model is baked); only new or changed ones load. */
	private List<Item> keepLoaded(List<Item> fresh) {
		List<Item> out = new ArrayList<Item>(fresh.size());
		for (Item f : fresh) {
			Item kept = null;
			for (Item old : items) {
				if (old.id.equals(f.id) && java.util.Objects.equals(old.model, f.model) && java.util.Objects.equals(old.texture, f.texture)
						&& java.util.Objects.equals(old.mesh, f.mesh)
						&& (old.glow == null ? f.glow == null : old.glow.equals(f.glow))
						&& (old.animation == null ? f.animation == null : old.animation.equals(f.animation))) {
					kept = old;
				}
			}
			out.add(kept != null ? kept : f);
		}
		return out;
	}

	private List<Emote> keepLoadedEmotes(List<Emote> fresh) {
		List<Emote> out = new ArrayList<Emote>(fresh.size());
		for (Emote f : fresh) {
			Emote kept = null;
			for (Emote old : emotes) {
				if (old.id.equals(f.id) && Objects.equals(old.file, f.file) && Objects.equals(old.resource, f.resource)) {
					kept = old;
				}
			}
			out.add(kept != null ? kept : f);
		}
		return out;
	}

	/** Load an item's files; false when that failed and should be tried again later. */
	private boolean load(Item item) {
		if (item.mesh != null) {
			try {
				item.meshModel = MeshModel.parse(AssetCache.get(item.mesh, () -> Http.get(baseUrl + "/v1/assets/" + item.mesh, null)));
				platform.registerMesh(item.id, item.meshModel);
				return true;
			} catch (Exception | StackOverflowError e) {
				platform.log(false, "cosmetic " + item.id + " (mesh): " + e);
				if (item.model == null) {
					return false;
				}
				// A cuboid version stands in for a mesh this client can't use.
			}
		}
		if (item.model == null) {
			return true;
		}
		try {
			// The model, its idle animation and the pictures are asked for together, not one after the other.
			java.util.concurrent.Future<JsonElement> modelFile = FETCH.submit(() -> json(item.model));
			java.util.concurrent.Future<JsonElement> idleFile = item.animation == null ? null : FETCH.submit(() -> json(item.animation));
			java.util.concurrent.Future<byte[]> pngFile = FETCH.submit(() -> texture(item.texture));
			java.util.concurrent.Future<byte[]> glowFile = item.glow == null ? null : FETCH.submit(() -> texture(item.glow));
			item.geometry = Geometry.parse(await(modelFile));
			if (idleFile != null) {
				item.idle = Animation.parse(await(idleFile));
			}
			byte[] png = await(pngFile);
			byte[] glow = glowFile == null ? null : await(glowFile);
			platform.registerCosmetic(item.id, item.geometry, png, glow);
			return true;
		} catch (Exception | StackOverflowError e) {
			platform.log(false, "cosmetic " + item.id + ": " + e);
			return false;
		}
	}

	/** Requests inside one item's load (the item itself runs on {@link #downloads}). */
	private static final java.util.concurrent.ExecutorService FETCH = java.util.concurrent.Executors.newCachedThreadPool(new ThreadFactory() {
		@Override
		public Thread newThread(Runnable r) {
			Thread t = new Thread(r, "arctic-cosmetics-fetch");
			t.setDaemon(true);
			return t;
		}
	});

	private static <T> T await(java.util.concurrent.Future<T> file) throws Exception {
		try {
			return file.get();
		} catch (java.util.concurrent.ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof Exception) {
				throw (Exception) cause;
			}
			if (cause instanceof Error) {
				throw (Error) cause;
			}
			throw e;
		}
	}

	/** A cosmetic texture by hash; it must be a PNG within the size limit. */
	private byte[] texture(String hash) throws Exception {
		byte[] png = AssetCache.get(hash, () -> Http.get(baseUrl + "/v1/textures/" + hash + ".png", null));
		int[] size = Looks.pngSize(png);
		if (size == null || size[0] > Geometry.MAX_TEXTURE_SIDE || size[1] > Geometry.MAX_TEXTURE_SIDE) {
			throw new IllegalArgumentException("texture isn't a small PNG");
		}
		return png;
	}

	private JsonElement json(String hash) throws Exception {
		byte[] bytes = AssetCache.get(hash, () -> Http.get(baseUrl + "/v1/assets/" + hash, null));
		return GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonElement.class);
	}

	private static List<JsonElement> list(JsonObject o, String key) {
		JsonElement e = o.get(key);
		List<JsonElement> out = new ArrayList<JsonElement>();
		if (e != null && e.isJsonArray()) {
			JsonArray a = e.getAsJsonArray();
			for (JsonElement x : a) {
				out.add(x);
			}
		}
		return out;
	}

	private static long longField(JsonObject o, String key) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
			return 0;
		}
		long v = e.getAsLong();
		return v < 0 ? 0 : v;
	}

	/** Catalog ids and slots: 1-32 of a-z, 0-9, _ and -. */
	static boolean isId(String s) {
		if (s == null || s.isEmpty() || s.length() > MAX_ID) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '-')) {
				return false;
			}
		}
		return true;
	}

	/** Worn cosmetic ids from a lookup (checked; at most one list's worth). */
	static List<String> worn(JsonElement e) {
		List<String> out = new ArrayList<String>();
		if (e != null && e.isJsonArray()) {
			for (JsonElement x : e.getAsJsonArray()) {
				String id = x.isJsonPrimitive() && x.getAsJsonPrimitive().isString() ? x.getAsString() : null;
				if (isId(id) && out.size() < MAX_WORN) {
					out.add(id);
				}
			}
		}
		return Collections.unmodifiableList(out);
	}
}
