package com.arcticlauncher.client.feature;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * The title screen's background. Panorama mode uses the game's spinning cube map with either the bundled
 * Arctic faces or a capture (see {@link PanoramaCapture}). A launcher choice arrives through the session file
 * and applies once, like the menu style.
 *
 * <p>Each version swaps the textures its cube map binds and loads them through its {@link Textures}.
 */
public final class TitlePanorama {
	/** The vanilla faces' path: {@code minecraft:textures/gui/title/background/panorama_0.png} .. {@code _5}. */
	public static final String VANILLA_BASE = "textures/gui/title/background/panorama";
	/** How long a "the folder is still there" check is trusted (it runs on the render thread every frame). */
	private static final long RECHECK_NANOS = 2_000_000_000L;

	/** One version's texture side. */
	public interface Textures {
		/**
		 * Starts loading the faces for {@code generation}; true once they can be drawn. A null folder
		 * uses the bundled faces. Called at client init and on the render thread.
		 */
		boolean ready(File folder, int generation);
		boolean failed(int generation);
	}

	public enum Background {
		VANILLA, BACKDROP, PANORAMA
	}

	private static Textures textures;
	private static Background currentBackground = Background.BACKDROP;
	/** The launcher's bridge (null when the game wasn't started from Arctic Launcher). */
	private static String bridgeUrl;
	private static String bridgeSecret;
	private static int generation = 1;
	private static File textureFolder;
	private static boolean captureFailed;
	private static String checkedPath;
	private static boolean checkedOk;
	private static long checkedAt;

	private TitlePanorama() {}

	/** Called once by the version's code. */
	public static void install(Textures t) {
		textures = t;
		// Decode during startup and let the texture backend queue registration on the render thread.
		background();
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
		choiceChanged();
		return true;
	}

	/** The game folder (the config folder's parent, as everywhere in the client), or null if unset. */
	public static File gameDir() {
		com.arcticlauncher.client.Platform p = ArcticClient.platform();
		File dir = p == null ? null : p.configDir();
		return dir == null ? null : dir.getAbsoluteFile().getParentFile();
	}

	/** Where this game's captures are, or null when no config directory exists. */
	public static File capturesDir() {
		File game = gameDir();
		return game == null ? null : new File(game, PanoramaCapture.ROOT);
	}

	/** The chosen capture folder, or null. Relative paths are inside the game folder. */
	public static File chosen() {
		ClientConfig c = ArcticClient.config();
		if (c == null || c.titlePanorama == null || c.titlePanorama.trim().isEmpty()) {
			return null;
		}
		String path = c.titlePanorama.trim().replace('\\', File.separatorChar).replace('/', File.separatorChar);
		File f = new File(path);
		if (f.isAbsolute()) {
			return f;
		}
		File game = gameDir();
		return game == null ? null : new File(game, path);
	}

	/** Show {@code folder} behind the title screen (saved). */
	public static void set(File folder) {
		ClientConfig c = ArcticClient.config();
		File game = gameDir();
		c.titlePanorama = game == null ? folder.getAbsolutePath() : stored(game, folder);
		choiceChanged();
		ArcticClient.saveConfig();
	}

	/** Restore the default title background (saved). */
	public static void reset() {
		ClientConfig c = ArcticClient.config();
		if (c.titlePanorama == null || !c.titlePanorama.isEmpty()) {
			c.titlePanorama = "";
			choiceChanged();
			ArcticClient.saveConfig();
		}
	}

	private static void choiceChanged() {
		generation++;
		currentBackground = Background.BACKDROP;
		textureFolder = null;
		captureFailed = false;
		checkedPath = null;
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

	/** Selects the title background and starts loading the current choice if needed. */
	public static Background background() {
		ClientConfig c = ArcticClient.config();
		int mode = c == null ? ClientConfig.TITLE_BG_PANORAMA : c.titleBackgroundMode;
		currentBackground = background(textures, ArcticClient.restyles(), chosen(), mode);
		return currentBackground;
	}

	/** Whether menus outside a world show the spinning panorama behind frosted glass. */
	public static boolean showBehindMenus() {
		ClientConfig c = ArcticClient.config();
		return ArcticClient.restyles()
				&& c != null
				&& c.menuPanorama
				&& background() == Background.PANORAMA;
	}

	/** The decision made before drawing the cube, shared by all of its texture binds. */
	public static boolean showing() {
		return currentBackground == Background.PANORAMA;
	}

	static Background background(Textures t, boolean restyles, File selected) {
		return background(t, restyles, selected, ClientConfig.TITLE_BG_PANORAMA);
	}

	static Background background(Textures t, boolean restyles, File selected, int mode) {
		if (mode == ClientConfig.TITLE_BG_BACKDROP && selected == null) {
			return Background.BACKDROP;
		}
		if (mode == ClientConfig.TITLE_BG_VANILLA && selected == null) {
			return Background.VANILLA;
		}
		if (!restyles && selected == null) {
			return Background.VANILLA;
		}
		if (t == null) {
			return Background.BACKDROP;
		}
		File folder = selected;
		if (folder != null && (captureFailed || !present(folder))) {
			folder = null;
		}
		if (!Objects.equals(folder, textureFolder)) {
			textureFolder = folder;
			generation++;
		}
		if (t.ready(folder, generation)) {
			return Background.PANORAMA;
		}
		if (folder != null && t.failed(generation)) {
			captureFailed = true;
			textureFolder = null;
			generation++;
			if (t.ready(null, generation)) {
				return Background.PANORAMA;
			}
		}
		return Background.BACKDROP;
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

	public static InputStream openFace(File folder, int i) throws IOException {
		String name = PanoramaCapture.fileName(i);
		if (folder != null) {
			return new FileInputStream(new File(folder, name));
		}
		InputStream in = TitlePanorama.class.getResourceAsStream("/assets/arctic/panorama/" + name);
		if (in == null) {
			throw new IOException("missing bundled panorama face " + name);
		}
		return in;
	}

	/** The finished captures in {@code root} (a game's screenshots/panoramas), newest first. */
	public static List<File> captures(File root) {
		List<File> out = new ArrayList<File>();
		File[] dirs = root == null ? null : root.listFiles();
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
