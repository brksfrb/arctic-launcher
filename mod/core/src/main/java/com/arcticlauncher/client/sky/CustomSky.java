package com.arcticlauncher.client.sky;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Custom skies from resource packs, in OptiFine's format ({@code assets/minecraft/optifine/sky/world<N>/skyN.properties})
 * and MCPatcher's older one ({@code mcpatcher/sky/...}). This is the part every Minecraft version shares: finding and
 * reading the layers, and working out each frame how bright and how far turned each one is. The game's side (a
 * {@link Host}) only opens files, loads pictures and draws the boxes.
 *
 * <p>Layers are read once per world after packs load ({@link #invalidate}); a frame without custom skies costs two
 * comparisons, and one with them some arithmetic per layer and nothing allocated.
 */
public final class CustomSky {
	/** What the game's side does for the shared code. All of it is called on the render thread. */
	public interface Host {
		/** A file of the active resource packs (the top pack that has it), or null when none does. */
		InputStream open(String namespace, String path) throws IOException;

		/**
		 * Loads a picture for drawing; null when it can't be (missing, not a picture, of no size). Only asked for
		 * pictures whose size (read from the file's header) passed {@link SkyPicture#refusal}. The picture is the
		 * caller's alone: {@link #freeTexture} may destroy it.
		 */
		Object loadTexture(String namespace, String path);

		/** The longest side of a picture the graphics card takes, or 0 when unknown. */
		int maxTextureSize();

		/** Lets go of a picture {@link #loadTexture} gave. */
		void freeTexture(Object texture);

		/**
		 * The biome at the camera, or null when unknown: its id ("minecraft:plains"; a mod's biome has the mod's
		 * namespace) where the version has ids, else its name. Asked a few times a second at most.
		 */
		String biome();

		/**
		 * The biome's name as the game shows it ("Ice Plains"), on the versions whose packs list biomes that way
		 * (before 1.13, where OptiFine goes by the name); null elsewhere. Asked together with {@link #biome}.
		 */
		default String biomeName() {
			return null;
		}

		void warn(String message);
	}

	/** World folders: the overworld, the Nether and the End (others by their number). */
	public static final int OVERWORLD = 0;
	public static final int NETHER = -1;
	public static final int END = 1;

	private static final SkyLayer[] NONE = new SkyLayer[0];
	/** How many numbers in a row may be missing before the search for skyN.properties stops. */
	private static final int GAP = 16;
	private static final int MAX_LAYERS = 1000;
	private static final long BIOME_NANOS = 250_000_000L;

	private static volatile boolean dirty = true;
	private static final Map<Integer, SkyLayer[]> WORLDS = new HashMap<Integer, SkyLayer[]>();
	private static final Map<String, Object> TEXTURES = new HashMap<String, Object>();
	private static int lastWorld = Integer.MIN_VALUE;
	private static SkyLayer[] lastLayers = NONE;
	private static boolean lastPlaced;
	private static long lastFrame;
	private static long lastBiomeAt;
	private static String lastBiomeRaw;
	private static String lastBiome;
	private static String lastBiomeNameRaw;
	private static String lastBiomeName;
	/** Only the thread that loaded these textures may release them. */
	private static Host owner;
	private static volatile Thread ownerThread;
	private static final float[] TMP = new float[32];

	private CustomSky() {}

	/** Release on reload or disable. A reload from another thread defers cleanup to the next render frame. */
	public static void invalidate() {
		dirty = true;
		releaseIfOwner();
	}

	private static void releaseIfOwner() {
		if (Thread.currentThread() == ownerThread) {
			release(owner);
		}
	}

	/**
	 * Whether there is certainly nothing to draw for this world: the feature is off, or the packs were read and have
	 * no sky for it. The game's side asks this first, so a frame without custom skies costs next to nothing.
	 */
	public static boolean idle(int world) {
		ClientConfig config = ArcticClient.config();
		if (config != null && !config.customSky) {
			// Turned off some other way than its switch (which frees at once): nothing stays loaded.
			releaseIfOwner();
			return true;
		}
		return !dirty && world == lastWorld && lastLayers.length == 0;
	}

	/** How many layers the world last drawn has (for the self-tests). */
	public static int loadedLayers() {
		return lastLayers.length;
	}

	/**
	 * This frame's layers for a world, each with its {@link SkyLayer#brightness} (0: skip it), colour and turn worked
	 * out; or null when there is nothing to draw (the feature is off, no pack has a sky for this world, or it's all
	 * faded out).
	 *
	 * @param worldTime the world's day time in ticks (keeps counting over days)
	 * @param celestial the sun's angle, 0-1
	 * @param rain rain strength 0-1
	 * @param thunder the storm's strength within the rain, 0-rain
	 * @param y the camera's height
	 */
	public static SkyLayer[] frame(Host host, int world, long worldTime, float celestial, float rain, float thunder, double y) {
		ClientConfig config = ArcticClient.config();
		if (config != null && !config.customSky) {
			releaseIfOwner();
			return null;
		}
		if (config != null && config.timeLock >= 0) {
			// The player's own time of day (Time Changer): the fades follow what the sky shows.
			worldTime = config.timeLock;
		}
		if (dirty) {
			dirty = false;
			releaseIfOwner();
		}
		SkyLayer[] layers;
		if (world == lastWorld) {
			layers = lastLayers;
		} else {
			Integer key = Integer.valueOf(world);
			layers = WORLDS.get(key);
			if (layers == null) {
				owner = host;
				ownerThread = Thread.currentThread();
				layers = load(host, world);
				WORLDS.put(key, layers);
			}
			lastWorld = world;
			lastLayers = layers;
			lastPlaced = false;
			for (SkyLayer l : layers) {
				l.position = -1f;
				lastPlaced |= l.biomes != null;
			}
		}
		if (layers.length == 0) {
			return null;
		}
		long now = System.nanoTime();
		float dt = (now - lastFrame) / 1e9f;
		boolean snap = lastFrame == 0L || dt > 1f || dt < 0f;
		lastFrame = now;
		String biome = null;
		String biomeName = null;
		if (lastPlaced) {
			if (now - lastBiomeAt > BIOME_NANOS || lastBiomeAt == 0L) {
				lastBiomeAt = now;
				String raw = host.biome();
				if (raw == null) {
					lastBiomeRaw = null;
					lastBiome = null;
				} else if (!raw.equals(lastBiomeRaw)) {
					lastBiomeRaw = raw;
					lastBiome = SkyLayer.biomeKey(raw);
				}
				// A bare pack name belongs to Minecraft. Never let a modded id match it by display name.
				String rawName = raw != null && raw.startsWith("minecraft:") ? host.biomeName() : null;
				if (rawName == null) {
					lastBiomeNameRaw = null;
					lastBiomeName = null;
				} else if (!rawName.equals(lastBiomeNameRaw)) {
					lastBiomeNameRaw = rawName;
					lastBiomeName = SkyLayer.biomeKey(rawName);
				}
			}
			biome = lastBiome;
			biomeName = lastBiomeName;
		}
		int height = (int) Math.floor(y);
		boolean any = false;
		for (int i = 0; i < layers.length; i++) {
			SkyLayer l = layers[i];
			float b = 1f;
			if (l.placed()) {
				float target = l.matchesPlace(biome, biomeName, height) ? 1f : 0f;
				l.position = snap || l.position < 0f ? target : SkyMath.approach(l.position, target, dt, l.transition);
				b = l.position;
			}
			if (b > 0f && l.activeAt(worldTime)) {
				b *= l.fadeAt(worldTime) * SkyMath.weather(l.weatherClear, l.weatherRain, l.weatherThunder, rain, thunder);
			} else {
				b = 0f;
			}
			b = SkyMath.clamp(b);
			if (b < 1e-4f) {
				l.brightness = 0f;
				continue;
			}
			any = true;
			l.brightness = b;
			l.red = l.green = l.blue = l.blend.rgb(b);
			l.alpha = l.blend.alpha(b);
			SkyMath.identity(l.model);
			SkyMath.rotate(l.model, -90f, 0f, 1f, 0f, TMP);
			if (l.rotate) {
				SkyMath.rotate(l.model, SkyMath.angle(worldTime, celestial, l.speed), l.axisX, l.axisY, l.axisZ, TMP);
			}
		}
		return any ? layers : null;
	}

	/** Forgets everything loaded (and frees the pictures). */
	private static void release(Host host) {
		for (Object texture : TEXTURES.values()) {
			if (texture != null) {
				try {
					host.freeTexture(texture);
				} catch (RuntimeException e) {
					host.warn("Custom sky: a texture could not be freed: " + e);
				}
			}
		}
		TEXTURES.clear();
		WORLDS.clear();
		lastWorld = Integer.MIN_VALUE;
		lastLayers = NONE;
		lastBiomeAt = 0L;
		owner = null;
		ownerThread = null;
	}

	/** Every usable layer of a world, in the order of their numbers. Bad files are named in the log and left out. */
	static SkyLayer[] load(Host host, int world) {
		List<SkyLayer> out = new ArrayList<SkyLayer>();
		try {
			loadFolder(host, "optifine", "optifine/sky/world" + world, out);
			if (out.isEmpty()) {
				loadFolder(host, "mcpatcher", "mcpatcher/sky/world" + world, out);
			}
			if (out.isEmpty() && world == OVERWORLD) {
				// MCPatcher's first layout: the overworld's files straight in the sky folder.
				loadFolder(host, "mcpatcher", "mcpatcher/sky", out);
			}
		} catch (RuntimeException e) {
			host.warn("Custom sky: world" + world + " could not be read: " + e);
		}
		return out.isEmpty() ? NONE : out.toArray(new SkyLayer[0]);
	}

	private static void loadFolder(Host host, String root, String folder, List<SkyLayer> out) {
		int missing = 0;
		for (int n = 0; n < MAX_LAYERS && missing < GAP; n++) {
			String file = folder + "/sky" + n + ".properties";
			Properties p = new Properties();
			try {
				InputStream in = host.open("minecraft", file);
				if (in == null) {
					missing++;
					continue;
				}
				try {
					p.load(in);
				} finally {
					in.close();
				}
			} catch (IOException e) {
				missing++;
				continue;
			} catch (RuntimeException e) {
				// A broken \\u escape, or a pack that fails on this path.
				missing = 0;
				host.warn("Custom sky: " + file + " skipped: unreadable (" + e + ")");
				continue;
			}
			missing = 0;
			try {
				SkyLayer layer = SkyLayer.parse(p);
				Object texture = texture(host, layer.source, root, folder, "sky" + n);
				if (texture == null) {
					host.warn("Custom sky: " + file + " skipped: its texture"
							+ (layer.source == null ? "" : " \"" + layer.source + "\"") + " is missing or not a picture");
					continue;
				}
				layer.texture = texture;
				out.add(layer);
			} catch (SkyLayer.Invalid e) {
				host.warn("Custom sky: " + file + " skipped: " + e.getMessage());
			} catch (RuntimeException e) {
				host.warn("Custom sky: " + file + " skipped: " + e);
			}
		}
	}

	private static Object texture(Host host, String source, String root, String folder, String ownName) throws SkyLayer.Invalid {
		for (String candidate : candidates(source, root, folder, ownName)) {
			Object known = TEXTURES.get(candidate);
			if (known != null) {
				return known;
			}
			int colon = candidate.indexOf(':');
			String namespace = candidate.substring(0, colon);
			String path = candidate.substring(colon + 1);
			int[] size = size(host, namespace, path);
			if (size == null) {
				continue;
			}
			// Before a single pixel is decoded: a picture that is far too large would take all the memory there is.
			String refusal = SkyPicture.refusal(size[0], size[1], host.maxTextureSize());
			if (refusal != null) {
				throw new SkyLayer.Invalid("its texture \"" + path + "\" " + refusal); // i18n-ignore: a log line
			}
			Object texture = host.loadTexture(namespace, path);
			if (texture != null) {
				TEXTURES.put(candidate, texture);
				return texture;
			}
		}
		return null;
	}

	/** A picture's width and height from its file's header; null when it is missing or not a PNG. */
	private static int[] size(Host host, String namespace, String path) {
		try {
			InputStream in = host.open(namespace, path);
			if (in == null) {
				return null;
			}
			try {
				return SkyPicture.size(in);
			} finally {
				in.close();
			}
		} catch (IOException e) {
			return null;
		} catch (RuntimeException e) {
			return null;
		}
	}

	/**
	 * Where a layer's picture may be, as "namespace:path", most likely first.
	 *
	 * @param source the {@code source} property (null: the properties file's own name)
	 * @param root "optifine" or "mcpatcher" (what {@code ~} stands for)
	 * @param folder the properties file's folder
	 * @param ownName the properties file's name without its ending
	 */
	static List<String> candidates(String source, String root, String folder, String ownName) {
		List<String> out = new ArrayList<String>(2);
		if (source == null || source.trim().isEmpty()) {
			out.add("minecraft:" + folder + "/" + ownName + ".png");
			return out;
		}
		String s = source.trim().replace('\\', '/');
		if (!s.toLowerCase(java.util.Locale.ROOT).endsWith(".png")) {
			s += ".png";
		}
		String namespace = "minecraft";
		String path;
		String second = null;
		String plain = s.startsWith("/") ? s.substring(1) : s;
		if (plain.startsWith("assets/")) {
			// assets/<namespace>/<path>
			String rest = plain.substring("assets/".length());
			int slash = rest.indexOf('/');
			if (slash <= 0) {
				return out;
			}
			namespace = rest.substring(0, slash);
			path = rest.substring(slash + 1);
		} else if (plain.startsWith("~/")) {
			path = root + "/" + plain.substring(2);
		} else if (s.startsWith("./")) {
			path = folder + "/" + s.substring(2);
		} else if (s.startsWith("/")) {
			path = root + "/" + plain;
		} else if (s.indexOf(':') > 0) {
			namespace = s.substring(0, s.indexOf(':'));
			path = s.substring(s.indexOf(':') + 1);
		} else {
			// Next to the properties file; failing that, from the pack's own root (as textures/... paths are).
			path = folder + "/" + s;
			second = s;
		}
		add(out, namespace, path);
		if (second != null) {
			add(out, namespace, second);
		}
		return out;
	}

	/** Adds the location with "." and ".." worked out, unless it isn't one the game accepts. */
	private static void add(List<String> out, String namespace, String path) {
		List<String> parts = new ArrayList<String>();
		for (String part : path.split("/")) {
			if (part.isEmpty() || part.equals(".")) {
				continue;
			}
			if (part.equals("..")) {
				if (parts.isEmpty()) {
					return;
				}
				parts.remove(parts.size() - 1);
			} else {
				parts.add(part);
			}
		}
		if (parts.isEmpty() || !valid(namespace, "_-.") ) {
			return;
		}
		StringBuilder joined = new StringBuilder();
		for (String part : parts) {
			if (!valid(part, "_-.")) {
				return;
			}
			if (joined.length() > 0) {
				joined.append('/');
			}
			joined.append(part);
		}
		out.add(namespace + ":" + joined);
	}

	/** Resource locations are lowercase letters, digits and a few signs (newer versions refuse anything else). */
	private static boolean valid(String text, String signs) {
		if (text.isEmpty()) {
			return false;
		}
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (!(c >= 'a' && c <= 'z') && !(c >= '0' && c <= '9') && signs.indexOf(c) < 0) {
				return false;
			}
		}
		return true;
	}
}
