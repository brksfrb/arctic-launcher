package com.arcticlauncher.client.feature;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * A captured panorama (see {@link PanoramaCapture}) as the title screen's background: the game's own spinning
 * cube map, with the six faces read from the capture's folder instead of the resource pack. The choice is
 * {@link ClientConfig#titlePanorama}, set here (the Mods menu's Panorama card) or in the launcher (it arrives in
 * the session file and wins once, like the menu style).
 *
 * <p>Each version swaps the textures its cube map binds ({@link #remapFace}/{@link #isVanillaCube}) and loads
 * them through its {@link Textures}; until they are up, the usual background shows. Nothing changes for a
 * player who never picks one.
 */
public final class TitlePanorama {
	/** The vanilla faces' path: {@code minecraft:textures/gui/title/background/panorama_0.png} .. {@code _5}. */
	public static final String VANILLA_BASE = "textures/gui/title/background/panorama";
	/** How long a "the folder is still there" check is trusted (it runs on the render thread every frame). */
	private static final long RECHECK_NANOS = 2_000_000_000L;

	/** One version's texture side. */
	public interface Textures {
		/**
		 * Starts loading {@code folder}'s faces for {@code generation} if they aren't yet (off the render thread
		 * where possible); true once they can be drawn. Called on the render thread every frame the title
		 * screen shows, so it must be cheap once loaded.
		 */
		boolean ready(File folder, int generation);
	}

	private static Textures textures;
	/** The launcher's bridge (null when the game wasn't started from Arctic Launcher). */
	private static String bridgeUrl;
	private static String bridgeSecret;
	private static int generation = 1;
	private static String checkedPath;
	private static boolean checkedOk;
	private static long checkedAt;

	private TitlePanorama() {}

	/** Called once by the version's code. */
	public static void install(Textures t) {
		textures = t;
	}

	/** Where the launcher listens (from the session file). */
	public static void bridge(int port, String secret) {
		bridgeUrl = port > 0 && secret != null ? "http://127.0.0.1:" + port : null;
		bridgeSecret = secret;
	}

	/** Whether Arctic Launcher can be asked to make a video (the game was started from it). */
	public static boolean launcherReachable() {
		return bridgeUrl != null;
	}

	/**
	 * Ask Arctic Launcher to open {@code folder} on its Panoramas page, ready to export as a video (the
	 * encoder lives in the launcher). The answer shows as a notice. Any thread; the request runs on its own.
	 */
	public static void exportInLauncher(final File folder) {
		final String url = bridgeUrl;
		if (url == null) {
			return;
		}
		Thread t = new Thread(() -> {
			try {
				com.google.gson.JsonObject body = new com.google.gson.JsonObject();
				body.addProperty("dir", folder.getAbsolutePath());
				body.addProperty("action", "export");
				com.arcticlauncher.client.looks.Http.send("POST", url + "/v1/panorama", bridgeSecret, body.toString());
				com.arcticlauncher.client.notice.Notices.post(com.arcticlauncher.client.Lang.t("mods.panorama_video"),
						com.arcticlauncher.client.Lang.t("mods.panorama_opened_in_launcher", folder.getName()));
			} catch (Exception e) {
				com.arcticlauncher.client.notice.Notices.post(com.arcticlauncher.client.Lang.t("mods.panorama_video"),
						com.arcticlauncher.client.Lang.t("mods.panorama_launcher_failed", String.valueOf(e.getMessage())));
			}
		}, "arctic-panorama-video");
		t.setDaemon(true);
		t.start();
	}

	/** Bumped on every change of choice: the version's textures reload under a new id. */
	public static int generation() {
		return generation;
	}

	/** Takes the launcher's choice if it is newer than the one last taken from it; true when it did (save the config). */
	public static boolean fromLauncher(ClientConfig config, String dir, long set) {
		if (dir == null || set <= config.titlePanoramaFromLauncher) {
			return false;
		}
		config.titlePanorama = dir.trim();
		config.titlePanoramaFromLauncher = set;
		generation++;
		return true;
	}

	/** The game folder (the config folder's parent, as everywhere in the client). */
	public static File gameDir() {
		return ArcticClient.platform().configDir().getAbsoluteFile().getParentFile();
	}

	/** Where this game's captures are. */
	public static File capturesDir() {
		return new File(gameDir(), PanoramaCapture.ROOT);
	}

	/** The chosen folder, or null for the usual background. Relative paths are inside the game folder. */
	public static File chosen() {
		ClientConfig c = ArcticClient.config();
		if (c == null || c.titlePanorama == null || c.titlePanorama.trim().isEmpty()) {
			return null;
		}
		File f = new File(c.titlePanorama.trim());
		return f.isAbsolute() ? f : new File(gameDir(), c.titlePanorama.trim());
	}

	/** Show {@code folder} behind the title screen (saved). */
	public static void set(File folder) {
		ClientConfig c = ArcticClient.config();
		c.titlePanorama = stored(gameDir(), folder);
		generation++;
		ArcticClient.saveConfig();
	}

	/** Back to the style's own background (saved). */
	public static void reset() {
		ClientConfig c = ArcticClient.config();
		if (c.titlePanorama == null || !c.titlePanorama.isEmpty()) {
			c.titlePanorama = "";
			generation++;
			ArcticClient.saveConfig();
		}
	}

	/** How a folder is saved: relative when it's in the game folder (the instance can move), else absolute. */
	static String stored(File gameDir, File folder) {
		String game = gameDir.getAbsolutePath();
		String path = folder.getAbsolutePath();
		if (path.startsWith(game + File.separator)) {
			return path.substring(game.length() + 1).replace(File.separatorChar, '/');
		}
		return path;
	}

	/**
	 * Whether the chosen panorama draws now: one is chosen, its six faces are there, and the version has them
	 * loaded. Render thread; starts the loading when needed.
	 */
	public static boolean showing() {
		Textures t = textures;
		File folder = chosen();
		if (t == null || folder == null || !present(folder)) {
			return false;
		}
		return t.ready(folder, generation);
	}

	/** The six faces are there (checked at most every couple of seconds). */
	private static boolean present(File folder) {
		long now = System.nanoTime();
		String path = folder.getPath();
		if (!path.equals(checkedPath) || now - checkedAt > RECHECK_NANOS) {
			checkedPath = path;
			checkedAt = now;
			checkedOk = complete(folder);
		}
		return checkedOk;
	}

	/** Whether {@code folder} holds all six faces. */
	public static boolean complete(File folder) {
		for (int i = 0; i < PanoramaCapture.FACES; i++) {
			if (!new File(folder, PanoramaCapture.fileName(i)).isFile()) {
				return false;
			}
		}
		return true;
	}

	public static File face(File folder, int i) {
		return new File(folder, PanoramaCapture.fileName(i));
	}

	/** The finished captures in {@code root} (a game's screenshots/panoramas), newest first. */
	public static List<File> captures(File root) {
		List<File> out = new ArrayList<File>();
		File[] dirs = root.listFiles();
		if (dirs == null) {
			return out;
		}
		for (File d : dirs) {
			if (d.isDirectory() && complete(d)) {
				out.add(d);
			}
		}
		// Folder names are timestamps (yyyy-MM-dd_HH.mm.ss[_n]): newest first by name.
		Collections.sort(out, (a, b) -> b.getName().compareTo(a.getName()));
		return out;
	}

	/**
	 * Which vanilla face (0..5) a texture id names, or -1: {@code minecraft:textures/gui/title/background/panorama_N.png}.
	 * Versions up to 1.21.5 bind one texture per face.
	 */
	public static int vanillaFace(String namespace, String path) {
		if (!"minecraft".equals(namespace) || path == null || path.length() != VANILLA_BASE.length() + 6
				|| !path.startsWith(VANILLA_BASE + "_") || !path.endsWith(".png")) {
			return -1;
		}
		char c = path.charAt(VANILLA_BASE.length() + 1);
		return c >= '0' && c <= '5' ? c - '0' : -1;
	}

	/** Whether a texture id is vanilla's whole cube map ({@code minecraft:textures/gui/title/background/panorama}, 1.21.6+). */
	public static boolean isVanillaCube(String namespace, String path) {
		return "minecraft".equals(namespace) && VANILLA_BASE.equals(path);
	}

	/** The Arctic texture path for {@code generation}'s face {@code i} (or the whole cube when i is -1). */
	public static String texturePath(int generation, int i) {
		return "title_panorama/" + generation + (i < 0 ? "/cube" : "/face_" + i);
	}
}
