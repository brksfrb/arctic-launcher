package com.arcticlauncher.client.looks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Draws the Cosmetics screen's pictures off the game thread, each kind on its own thread: the live
 * player on the right (a new picture as soon as it is turned, zoomed or dressed differently, and a
 * few a second for its idle motion, only while it is asked for) and the small picture on every card
 * (each drawn once, when its card first shows, then kept), so a page of new cards never holds up the
 * player being turned. The game thread only ever hands a finished picture to the game as a texture.
 */
public final class DollStudio {
	/** What a picture shows. Two equal looks are the same picture. */
	public static final class Spec {
		/** The skin's texture hash; null: the account's own Minecraft skin. */
		public final String skin;
		public final boolean slim;
		/** The flat cape's texture hash, or null. */
		public final String cape;
		public final List<String> cosmetics;
		final Map<String, Fit> fits;
		/** No player at all: just the cosmetics (a card's picture of one item). */
		public final boolean bare;

		public Spec(String skin, boolean slim, String cape, List<String> cosmetics, Map<String, Fit> fits, boolean bare) {
			this.skin = skin;
			this.slim = slim;
			this.cape = cape;
			this.cosmetics = cosmetics == null ? Collections.<String>emptyList() : cosmetics;
			this.fits = fits == null ? Collections.<String, Fit>emptyMap() : fits;
			this.bare = bare;
		}

		/** Just one cosmetic, for its card. */
		public static Spec item(String id) {
			return new Spec(null, false, null, Collections.singletonList(id), null, true);
		}

		/** Just a skin on the player, for its card. */
		public static Spec skin(String hash, boolean slim) {
			return new Spec(hash, slim, null, null, null, false);
		}

		/** A whole look. */
		public static Spec of(Look look) {
			return look == null ? new Spec(null, false, null, null, null, false)
					: new Spec(look.skin, look.slim, look.cape, look.cosmetics, look.fits, false);
		}

		/** Whether {@code o} shows the same as this (a new Spec is made for the same look every frame). */
		boolean same(Spec o) {
			return o == this || o != null && slim == o.slim && bare == o.bare && eq(skin, o.skin) && eq(cape, o.cape)
					&& cosmetics.equals(o.cosmetics) && fits.equals(o.fits);
		}

		private static boolean eq(String a, String b) {
			return a == null ? b == null : a.equals(b);
		}

		public Spec withSkin(String hash, boolean slimArms) {
			return new Spec(hash, slimArms, cape, cosmetics, fits, bare);
		}

		public Spec withCape(String hash) {
			return new Spec(skin, slim, hash, cosmetics, fits, bare);
		}

		public Spec withCosmetics(List<String> ids) {
			return new Spec(skin, slim, cape, ids, fits, bare);
		}
	}

	/** A finished picture of the live player. */
	public static final class Frame {
		public final int[] argb;
		public final int width;
		public final int height;
		/** Goes up with every new picture. */
		public final long serial;

		Frame(int[] argb, int width, int height, long serial) {
			this.argb = argb;
			this.width = width;
			this.height = height;
			this.serial = serial;
		}
	}

	/** A card's picture: {@link #argb} once drawn (SIZE × SIZE), until the screen has made a texture of it. */
	public static final class Thumb {
		public static final int SIZE = 96;
		final Spec spec;
		final float yaw;
		public volatile int[] argb;
		/** Drawn, or given up on (nothing to draw). */
		public volatile boolean done;
		/** The texture key the screen made of it (the screen's to set). */
		public String texture;
		volatile long askedAt;
		/** The worker's own: when it first tried, and when it may try again (its files were still loading, or failed). */
		long firstTried;
		long notBefore;

		Thumb(Spec spec, float yaw) {
			this.spec = spec;
			this.yaw = yaw;
		}
	}

	/** The name of the card picture of the account's own Minecraft skin. */
	public static final String OWN_SKIN = "skin/own"; // i18n-ignore: a picture's name

	/** The live picture stops being drawn this long after it was last asked for. */
	private static final long LIVE_MS = 400;
	/** At most this many live pictures a second (while it is turned by hand). */
	private static final long FRAME_NANOS = 1_000_000_000L / 144;
	/** While nothing about it changes: this often, for its idle motion. */
	private static final long IDLE_FRAME_NANOS = 1_000_000_000L / 30;
	/** A turn or tip smaller than this (radians) waits for the next idle picture. */
	private static final float NUDGE = 0.01f;
	/** A card whose files never arrive is given up on after this long. */
	private static final long THUMB_GIVE_UP_MS = 20_000;
	private static final long TEXTURE_RETRY_MS = 30_000;
	/** A card's picture is drawn while the card was on screen this recently. */
	private static final long THUMB_FRESH_MS = 1500;
	/** Pictures up to this many pixels are drawn at twice the size and shrunk, for smooth edges. */
	private static final int SMOOTH_PIXELS = 700_000;
	/** Smooth edges are dropped when a picture takes longer than this (a slow device). */
	private static final long SLOW_NANOS = 14_000_000L;
	private static final int MAX_SIDE = 2048;
	private static final float THUMB_PITCH = 0.14f;

	private final Looks looks;
	private final String baseUrl;
	private final com.arcticlauncher.client.Platform platform;
	private final Doll doll = new Doll();
	private final Doll thumbDoll = new Doll();
	private volatile MojangSkin mojang = new MojangSkin();
	/** Whose Minecraft skin {@link #mojang} holds (an account switched in game gets its own). */
	private volatile UUID mojangFor;
	private final Object lock = new Object();
	private Thread worker;
	private final Object thumbLock = new Object();
	private Thread thumbWorker;
	/** What the newest live picture shows (the live worker's own). */
	private Spec drawnSpec;
	private int drawnWidth;
	private int drawnHeight;
	private float drawnYaw;
	private float drawnPitch;
	private float drawnZoom;
	private long drawnAt;

	/** Drop the cached Mojang profile skin so it reloads after a skin upload. */
	public void invalidateOwnMojangSkin() {
		synchronized (thumbs) {
			mojang = new MojangSkin();
			thumbs.remove(OWN_SKIN);
		}
		drawnSpec = null;
	}

	/** Decoded textures by hash; {@link #MISSING} for one that failed (asked again later). */
	private final Map<String, Pixels> textures = new ConcurrentHashMap<String, Pixels>();
	private final Map<String, Long> failed = new ConcurrentHashMap<String, Long>();
	private final Set<String> loading = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
	/** PNGs that are not on the Arctic server (the launcher's skin library), by hash. */
	private final Map<String, byte[]> local = new ConcurrentHashMap<String, byte[]>();
	private final Map<MeshModel, Pixels[]> meshImages = Collections.synchronizedMap(new IdentityHashMap<MeshModel, Pixels[]>());
	private final ExecutorService loader = Executors.newFixedThreadPool(2, new ThreadFactory() {
		@Override
		public Thread newThread(Runnable r) {
			Thread t = new Thread(r, "arctic-doll-files");
			t.setDaemon(true);
			return t;
		}
	});

	// The live picture: what is wanted (written by the game thread)...
	private volatile Spec liveSpec;
	private volatile int liveWidth;
	private volatile int liveHeight;
	private volatile float liveYaw;
	private volatile float livePitch;
	private volatile float liveZoom = 1f;
	private volatile long liveAskedAt;
	// ...and three buffers: one being drawn, one finished, one the game thread is reading.
	private final int[][] buffers = new int[3][];
	private final int[][] sizes = new int[3][2];
	private int finished = -1;
	private int held = -1;
	private long serial;
	/** 2: drawn at twice the size and shrunk (smooth edges); 1: as is; 0: at half the size. */
	private int quality = 2;
	private int slowFrames;
	private int fastFrames;
	private Raster liveRaster;

	private final Map<String, Thumb> thumbs = new ConcurrentHashMap<String, Thumb>();
	private Raster thumbRaster;

	DollStudio(Looks looks, com.arcticlauncher.client.Platform platform, String baseUrl) {
		this.looks = looks;
		this.platform = platform;
		this.baseUrl = baseUrl;
	}

	/** The name the server keeps a PNG under (its SHA-1). */
	public static String hashOf(byte[] png) {
		return AssetCache.sha1(png);
	}

	/** A PNG to draw from that the Arctic server doesn't serve (a skin from the launcher's library). */
	public void remember(String hash, byte[] png) {
		if (Looks.isHash(hash) && png != null && local.size() < 256) {
			local.put(hash, png);
		}
	}

	/**
	 * Ask for the live player: {@code width} × {@code height} pixels, turned and zoomed like this.
	 * Call every frame while it shows; drawing stops shortly after the calls do.
	 */
	public void show(Spec spec, int width, int height, float yaw, float pitch, float zoom) {
		liveSpec = spec;
		liveWidth = Math.max(1, Math.min(MAX_SIDE, width));
		liveHeight = Math.max(1, Math.min(MAX_SIDE, height));
		liveYaw = yaw;
		livePitch = pitch;
		liveZoom = zoom;
		liveAskedAt = System.currentTimeMillis();
		wake();
	}

	/** Whether the live picture asked for now looks different enough from the newest one to draw it at once. */
	private boolean liveChanged() {
		return drawnSpec == null || !drawnSpec.same(liveSpec) || drawnWidth != liveWidth || drawnHeight != liveHeight || drawnZoom != liveZoom
				|| Math.abs(drawnYaw - liveYaw) >= NUDGE || Math.abs(drawnPitch - livePitch) >= NUDGE;
	}

	/** The newest finished live picture (null before the first). Its pixels stay untouched until the next call. */
	public Frame frame() {
		synchronized (lock) {
			if (finished < 0) {
				return null;
			}
			held = finished;
			return new Frame(buffers[held], sizes[held][0], sizes[held][1], serial);
		}
	}

	/**
	 * The picture for a card ({@code key} names it: an item id, a skin hash). Drawn in the background the
	 * first time it's asked for; cards on screen now are drawn before ones scrolled past.
	 */
	public Thumb thumb(String key, Spec spec, float yaw) {
		Thumb thumb = thumbs.get(key);
		if (thumb == null) {
			thumb = new Thumb(spec, yaw);
			Thumb raced = thumbs.putIfAbsent(key, thumb);
			thumb = raced != null ? raced : thumb;
		}
		thumb.askedAt = System.currentTimeMillis();
		if (!thumb.done) {
			wakeThumbs();
		}
		return thumb;
	}

	/** Whether the account's own Minecraft skin has slim arms (once known). */
	public boolean ownSkinSlim() {
		return mojang.slim();
	}

	private void wake() {
		synchronized (lock) {
			if (worker == null) {
				worker = start("arctic-doll", Thread.NORM_PRIORITY - 1, this::work);
			}
			lock.notifyAll();
		}
	}

	private void wakeThumbs() {
		synchronized (thumbLock) {
			if (thumbWorker == null) {
				thumbWorker = start("arctic-doll-cards", Thread.NORM_PRIORITY - 2, this::workThumbs);
			}
			thumbLock.notifyAll();
		}
	}

	private static Thread start(String name, int priority, Runnable r) {
		Thread t = new Thread(r, name);
		t.setDaemon(true);
		t.setPriority(priority);
		t.start();
		return t;
	}

	/** The live picture: drawn when it changes (woken by {@link #show}), otherwise a few a second for the idle motion. */
	private void work() {
		while (true) {
			try {
				boolean live = System.currentTimeMillis() - liveAskedAt < LIVE_MS && liveSpec != null;
				if (!live) {
					synchronized (lock) {
						lock.wait(2000);
					}
					continue;
				}
				long since = System.nanoTime() - drawnAt;
				long due = liveChanged() ? FRAME_NANOS : IDLE_FRAME_NANOS;
				if (since < due) {
					long wait = Math.max(1L, (due - since) / 1_000_000L);
					synchronized (lock) {
						lock.wait(wait);
					}
					continue;
				}
				long started = System.nanoTime();
				drawLive();
				drawnAt = started;
				pace(System.nanoTime() - started);
			} catch (InterruptedException e) {
				return;
			} catch (Throwable t) {
				survive(t);
			}
		}
	}

	/** The cards' pictures, most recently asked for first. */
	private void workThumbs() {
		while (true) {
			try {
				if (!drawOneThumb()) {
					synchronized (thumbLock) {
						thumbLock.wait(pendingThumbs() ? 120 : 2000);
					}
				}
			} catch (InterruptedException e) {
				return;
			} catch (Throwable t) {
				survive(t);
			}
		}
	}

	private void survive(Throwable t) {
		looks.survive(t, "cosmetics preview"); // i18n-ignore
		try {
			Thread.sleep(500);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * Keep the live picture quick: smooth edges while pictures are fast, plain ones when they aren't, and
	 * half the size (shown stretched) on a device where even that is slow. Stepped up again only after a
	 * long run of fast pictures, so it doesn't flicker between two levels.
	 */
	private void pace(long spentNanos) {
		if (spentNanos > SLOW_NANOS) {
			fastFrames = 0;
			if (++slowFrames >= 4 && quality > 0) {
				quality--;
				slowFrames = 0;
			}
		} else {
			slowFrames = 0;
			if (spentNanos < SLOW_NANOS / 5 && ++fastFrames >= 240 && quality < 2) {
				quality++;
				fastFrames = 0;
			}
		}
	}

	/** A card on screen now still waits for its picture (ones scrolled away wait until they show again: a new ask wakes the worker). */
	private boolean pendingThumbs() {
		long now = System.currentTimeMillis();
		for (Thumb t : thumbs.values()) {
			if (!t.done && now - t.askedAt < THUMB_FRESH_MS && t.notBefore - now < 1000) {
				return true;
			}
		}
		return false;
	}

	private void drawLive() {
		Spec spec = liveSpec;
		int askedW = liveWidth;
		int askedH = liveHeight;
		int w = askedW;
		int h = askedH;
		if (quality == 0) {
			w = Math.max(1, w / 2);
			h = Math.max(1, h / 2);
		}
		int factor = quality == 2 && w * h <= SMOOTH_PIXELS ? 2 : 1;
		if (liveRaster == null || liveRaster.width != w * factor || liveRaster.height != h * factor) {
			liveRaster = new Raster(w * factor, h * factor);
		}
		Raster r = liveRaster;
		r.clear();
		r.measuring = false;
		float zoom = liveZoom;
		float yaw = liveYaw;
		float pitch = livePitch;
		drawnSpec = spec;
		drawnWidth = askedW;
		drawnHeight = askedH;
		drawnYaw = yaw;
		drawnPitch = pitch;
		drawnZoom = zoom;
		// Zooming in grows the figure around its face, so close up you look at what's worn there.
		float focus = Math.max(0f, Math.min(1f, (zoom - 1f) / 2f));
		// The whole player fits, with room to the sides for what's worn on the back and shoulders.
		r.scale = Math.min(r.height * 0.84f / Doll.HEIGHT, r.width * 0.8f / Doll.WIDTH) * zoom;
		r.centerX = r.width / 2f;
		r.centerY = r.height / 2f + focus * 0.62f * r.scale;
		Doll.Outfit outfit = outfit(spec, new boolean[1]);
		doll.draw(r, outfit, yaw, pitch, (System.currentTimeMillis() % 3_600_000L) / 1000f);
		int target;
		synchronized (lock) {
			target = 0;
			while (target == finished || target == held) {
				target++;
			}
		}
		if (buffers[target] == null || buffers[target].length != w * h) {
			buffers[target] = new int[w * h];
		}
		if (factor == 1) {
			System.arraycopy(r.color, 0, buffers[target], 0, w * h);
		} else {
			r.shrinkDrawnInto(buffers[target], factor);
		}
		if (zoom <= 1.25f) {
			paintStudioShadow(buffers[target], w, h, zoom);
		}
		synchronized (lock) {
			sizes[target][0] = w;
			sizes[target][1] = h;
			finished = target;
			serial++;
		}
	}

	/** Soft studio floor shadow behind transparent pixels under the standing player. */
	private static void paintStudioShadow(int[] argb, int w, int h, float zoom) {
		if (w < 16 || h < 16) {
			return;
		}
		float cx = w * 0.5f;
		float cy = h * (0.875f + (zoom - 1f) * 0.14f);
		float rx = Math.max(8f, Math.min(w, h) * 0.19f * zoom);
		float ry = Math.max(3f, rx * 0.28f);
		int y0 = Math.max(0, (int) Math.floor(cy - ry));
		int y1 = Math.min(h - 1, (int) Math.ceil(cy + ry));
		int x0 = Math.max(0, (int) Math.floor(cx - rx));
		int x1 = Math.min(w - 1, (int) Math.ceil(cx + rx));
		for (int py = y0; py <= y1; py++) {
			float ny = (py - cy) / ry;
			float ny2 = ny * ny;
			if (ny2 >= 1f) continue;
			for (int px = x0; px <= x1; px++) {
				int idx = py * w + px;
				if ((argb[idx] >>> 24) >= 250) continue;
				float nx = (px - cx) / rx;
				float d2 = nx * nx + ny2;
				if (d2 >= 1f) continue;
				float falloff = 1f - d2;
				int shadowAlpha = Math.round(falloff * falloff * 82f);
				if (shadowAlpha <= 0) continue;
				int existingA = argb[idx] >>> 24;
				if (existingA == 0) {
					argb[idx] = (shadowAlpha << 24) | 0x050C18;
				}
			}
		}
	}

	/** Draw the most recently asked-for card picture that isn't drawn yet; false when there was none to draw. */
	private boolean drawOneThumb() {
		Thumb next = null;
		long now = System.currentTimeMillis();
		for (Thumb t : thumbs.values()) {
			// Cards scrolled out of sight a while ago wait until they show again.
			if (!t.done && now >= t.notBefore && now - t.askedAt < THUMB_FRESH_MS && (next == null || t.askedAt > next.askedAt)) {
				next = t;
			}
		}
		if (next == null) {
			return false;
		}
		if (next.firstTried == 0) {
			next.firstTried = now;
		}
		boolean[] complete = new boolean[1];
		Doll.Outfit outfit = outfit(next.spec, complete);
		if (!complete[0]) {
			if (now - next.firstTried > THUMB_GIVE_UP_MS) {
				// Its files aren't coming (no connection, a broken item): look again in a while, not every frame.
				next.notBefore = now + TEXTURE_RETRY_MS;
				next.firstTried = 0;
			} else {
				// Its files are on the way: let the other cards go first.
				next.notBefore = now + 150;
			}
			return false;
		}
		int size = Thumb.SIZE * 2;
		if (thumbRaster == null) {
			thumbRaster = new Raster(size, size);
		}
		Raster r = thumbRaster;
		// Once to see how large it is, then to fill the card with it.
		r.measuring = true;
		r.resetBounds();
		thumbDoll.draw(r, outfit, next.yaw, THUMB_PITCH, -1f);
		r.measuring = false;
		float bw = r.bounds[2] - r.bounds[0];
		float bh = r.bounds[3] - r.bounds[1];
		if (!(bw > 0f) || !(bh > 0f)) {
			next.done = true;
			return true;
		}
		r.clear();
		r.scale = size * 0.9f / Math.max(bw, bh);
		r.centerX = size / 2f - (r.bounds[0] + r.bounds[2]) / 2f * r.scale;
		r.centerY = size / 2f - (r.bounds[1] + r.bounds[3]) / 2f * r.scale;
		thumbDoll.draw(r, outfit, next.yaw, THUMB_PITCH, -1f);
		if (r.drawn() > 0) {
			int[] out = new int[Thumb.SIZE * Thumb.SIZE];
			r.shrinkInto(out, 2);
			next.argb = out;
		}
		next.done = true;
		forget(next.spec);
		return true;
	}

	/**
	 * A card's picture is drawn once: the decoded textures it needed are let go again (a catalog's worth of
	 * them is a lot of memory on a phone), except what the live player is wearing right now.
	 */
	private void forget(Spec pictured) {
		if (!pictured.bare) {
			return;
		}
		Spec live = liveSpec;
		Cosmetics cosmetics = looks.cosmetics();
		for (String id : pictured.cosmetics) {
			if (live != null && live.cosmetics.contains(id)) {
				continue;
			}
			Cosmetics.Item item = cosmetics.item(id);
			if (item == null) {
				continue;
			}
			MeshModel sculpted = item.meshModel;
			if (sculpted != null) {
				meshImages.remove(sculpted);
			}
			if (item.texture != null) {
				textures.remove(item.texture);
			}
			if (item.glow != null) {
				textures.remove(item.glow);
			}
		}
	}

	/** Everything {@code spec} needs, decoded; {@code complete[0]}: nothing is still loading. */
	private Doll.Outfit outfit(Spec spec, boolean[] complete) {
		Doll.Outfit outfit = new Doll.Outfit();
		boolean all = true;
		if (!spec.bare) {
			if (spec.skin != null) {
				outfit.skin = texture(spec.skin, false);
				outfit.slim = spec.slim;
				all &= outfit.skin != null;
			} else {
				UUID me = null;
				try {
					me = platform.playerId();
				} catch (RuntimeException e) {
					// No session yet.
				}
				MojangSkin own;
				// (Both workers come here.)
				synchronized (thumbs) {
					own = mojang;
					if (me != null && !me.equals(mojangFor)) {
						// Another account (switched in game): its own skin, and its card drawn again.
						own = new MojangSkin();
						mojang = own;
						mojangFor = me;
						thumbs.remove(OWN_SKIN);
					}
				}
				if (me != null && own.claim(System.currentTimeMillis())) {
					final UUID id = me;
					final MojangSkin loading = own;
					loader.execute(new Runnable() {
						@Override
						public void run() {
							loading.load(id);
						}
					});
				}
				outfit.skin = own.pixels();
				outfit.slim = own.slim();
				all &= me == null || own.settled();
			}
			if (outfit.skin == null) {
				// Never an empty stage: the game's default skin until the real one is here.
				outfit.skin = mojang.fallback();
			}
			if (spec.cape != null) {
				outfit.cape = texture(spec.cape, true);
				all &= outfit.cape != null;
				if (outfit.cape != null) {
					outfit.capeFrames = Math.max(1, Looks.capeFrames(outfit.cape.width, outfit.cape.height));
					outfit.capeFrame = (int) looks.capeFrameNow(spec.cape, outfit.capeFrames);
				}
			}
		}
		List<Doll.Worn> worn = new ArrayList<Doll.Worn>();
		Cosmetics cosmetics = looks.cosmetics();
		all &= spec.cosmetics.isEmpty() || cosmetics.loaded();
		for (String id : spec.cosmetics) {
			Cosmetics.Item item = cosmetics.item(id);
			if (item == null) {
				continue;
			}
			// Starts its download the first time; the files it parsed are what is drawn.
			cosmetics.drawable(id);
			Doll.Worn w = new Doll.Worn(item, spec.fits.get(id));
			MeshModel sculpted = item.meshModel;
			if (sculpted != null) {
				w.images = images(sculpted);
			} else if (item.geometry != null && item.texture != null) {
				w.texture = texture(item.texture, false);
				w.glow = item.glow == null ? null : texture(item.glow, false);
				all &= w.texture != null;
			} else {
				// Not loaded (yet, or its download failed and is tried again later): no picture of it for now.
				all = false;
				continue;
			}
			worn.add(w);
		}
		outfit.worn = worn;
		complete[0] = all;
		return outfit;
	}

	private Pixels[] images(MeshModel sculpted) {
		Pixels[] known = meshImages.get(sculpted);
		if (known == null) {
			known = new Pixels[sculpted.images.size()];
			for (int i = 0; i < known.length; i++) {
				known[i] = Pixels.decode(sculpted.images.get(i));
			}
			meshImages.put(sculpted, known);
		}
		return known;
	}

	/** A texture by hash, decoded; null while it loads (or after it failed, until it is tried again). */
	private Pixels texture(final String hash, final boolean cape) {
		Pixels known = textures.get(hash);
		if (known != null) {
			return known;
		}
		Long failedAt = failed.get(hash);
		if (failedAt != null && System.currentTimeMillis() - failedAt < TEXTURE_RETRY_MS) {
			return null;
		}
		if (Looks.isHash(hash) && loading.add(hash)) {
			loader.execute(new Runnable() {
				@Override
				public void run() {
					try {
						byte[] png = local.get(hash);
						if (png == null) {
							png = AssetCache.get(hash, () -> Http.get(baseUrl + "/v1/textures/" + hash + ".png", null));
						}
						// Old 64×32 skins into the layout the model reads; capes and cosmetic textures as they are.
						int[] size = Looks.pngSize(png);
						boolean oldSkin = !cape && size != null && size[0] == 64 && size[1] == 32;
						Pixels decoded = Pixels.decode(oldSkin ? SkinFormat.modern(png) : png);
						if (decoded == null) {
							throw new java.io.IOException("not a picture");
						}
						failed.remove(hash);
						textures.put(hash, decoded);
					} catch (Throwable t) {
						failed.put(hash, System.currentTimeMillis());
						looks.survive(t, "preview texture " + hash); // i18n-ignore
					} finally {
						loading.remove(hash);
					}
				}
			});
		}
		return null;
	}
}
