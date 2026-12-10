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
import com.arcticlauncher.client.gfx.Backdrop;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * The title screen's background. Panorama mode uses the game's spinning cube map with either the bundled
 * Arctic faces or a capture (see {@link PanoramaCapture}). A launcher choice arrives through the session file
 * and applies once, like the menu style.
 *
 * <p>Each version swaps the textures its cube map binds and loads them through its {@link Textures}.
 */
public final class TitlePanorama {
	public enum Background { PANORAMA, STATIC, SOLID, STYLE }

	/** The vanilla faces' path: {@code minecraft:textures/gui/title/background/panorama_0.png} .. {@code _5}. */
	public static final String VANILLA_BASE = "textures/gui/title/background/panorama";
	/** How long a "the folder is still there" check is trusted (it runs on the render thread every frame). */
	private static final long RECHECK_NANOS = 2_000_000_000L;

	/** One version's texture side. */
	public interface Textures {
		/**
		 * Starts loading the faces for {@code generation}; true once they can be drawn. A null folder
		 * uses the bundled faces. Called each frame on the render thread.
		 */
		boolean ready(File folder, int generation);
		boolean failed(int generation);
	}

	private static Textures textures;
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
		config.titleBackground = Background.PANORAMA;
		config.titlePanoramaFromLauncher = set;
		choiceChanged();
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

	public static Background background() {
		ClientConfig c = ArcticClient.config();
		return c == null ? Background.PANORAMA : c.titleBackground;
	}

	/** Draw the selected background if it replaces Minecraft's panorama. */
	public static boolean renderBackdrop(Gfx g) {
		switch (background()) {
			case STATIC:
				Backdrop.renderStill(g, ArcticClient.style());
				return true;
			case SOLID:
				Style style = ArcticClient.style();
				g.fill(0, 0, g.width(), g.height(), style.skyTop);
				return true;
			case STYLE:
				if (ArcticClient.restyles()) {
					Backdrop.render(g, ArcticClient.style());
					return true;
				}
				return false;
			default:
				return false;
		}
	}

	/** The chosen capture folder, or null. Relative paths are inside the game folder. */
	public static File chosen() {
		ClientConfig c = ArcticClient.config();
		if (c == null || c.titleBackground != Background.PANORAMA || c.titlePanorama == null
				|| c.titlePanorama.trim().isEmpty()) {
			return null;
		}
		File f = new File(c.titlePanorama.trim());
		return f.isAbsolute() ? f : new File(gameDir(), c.titlePanorama.trim());
	}

	/** Show {@code folder} behind the title screen (saved). */
	public static void set(File folder) {
		ClientConfig c = ArcticClient.config();
		c.titlePanorama = stored(gameDir(), folder);
		c.titleBackground = Background.PANORAMA;
		choiceChanged();
		ArcticClient.saveConfig();
	}

	/** Choose a built-in background (saved). */
	public static void setBackground(Background mode) {
		ClientConfig c = ArcticClient.config();
		c.titleBackground = mode;
		c.titlePanorama = "";
		choiceChanged();
		ArcticClient.saveConfig();
	}

	/** Restore the bundled panorama. */
	public static void reset() {
		setBackground(Background.PANORAMA);
	}

	private static void choiceChanged() {
		generation++;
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

	/**
	 * Whether Arctic's panorama textures are ready to render. Starts loading them when needed.
	 */
	public static boolean showing() {
		Textures t = textures;
		if (t == null || background() != Background.PANORAMA) {
			return false;
		}
		File folder = chosen();
		if (folder != null && (captureFailed || !present(folder))) {
			folder = null;
		}
		if (!Objects.equals(folder, textureFolder)) {
			textureFolder = folder;
			generation++;
		}
		if (t.ready(folder, generation)) {
			return true;
		}
		if (folder != null && t.failed(generation)) {
			captureFailed = true;
			textureFolder = null;
			return t.ready(null, ++generation);
		}
		return false;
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
