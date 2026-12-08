package com.arcticlauncher.client.feature;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;

/**
 * The chat line after a screenshot: "Screenshot saved [Open] [Copy] [Folder] [Delete]". Everything here runs
 * on the client; a click never reaches the server. The game versions only build the chat text from
 * {@link Line#parts()} and put clicks onto {@link ChatCopy.Data#action}.
 */
public final class ScreenshotChat {
	/** A second click on Delete within this long deletes; after it the button is back to Delete. */
	static final long CONFIRM_MS = 3000;
	private static final long TOOL_TIMEOUT_S = 10;

	/** What each game version provides. */
	public interface Host {
		/** A fresh chat message for {@code line}, remembered so {@link #refresh} can change it. */
		Object create(Line line);

		/** Rebuild the line's chat text from {@link Line#parts()} (game thread). */
		void refresh(Line line);

		/** A one-line chat note of Arctic's own (game thread). */
		void note(String text);
	}

	public static final class Part {
		public final String text;
		/** Null for plain text. */
		public final String hover;
		public final Runnable click;
		public final String key;

		Part(String text, String hover, Runnable click, String key) {
			this.text = text;
			this.hover = hover;
			this.click = click;
			this.key = key;
		}
	}

	private enum State { SAVED, CONFIRM, DELETED }

	public static final class Line {
		final File file;
		private State state = State.SAVED;
		private long confirmUntil;
		private boolean copied;
		private final ScreenshotChat chat;
		/** The chat text the version builds (kept so it can be changed later). */
		public Object root;

		Line(ScreenshotChat chat, File file) {
			this.chat = chat;
			this.file = file;
		}

		/** Plain parts are text; the others are buttons, in order. */
		public synchronized List<Part> parts() {
			List<Part> out = new ArrayList<>();
			if (state == State.DELETED) {
				out.add(new Part(Lang.t("hud.screenshot_deleted"), null, null, "deleted"));
				return out;
			}
			out.add(new Part(Lang.t("social.screenshot_saved"), null, null, "saved"));
			if (Capabilities.canOpen()) {
				out.add(button(Lang.t("hud.shot_open"), Lang.t("hud.shot_open_tip"), "open", this::open));
			}
			out.add(button(copied ? Lang.t("hud.shot_copied") : Lang.t("hud.shot_copy"), Lang.t("hud.shot_copy_tip"), "copy", this::copy));
			if (Capabilities.canShowFolder()) {
				out.add(button(Lang.t("hud.shot_folder"), Lang.t("hud.shot_folder_tip"), "folder", this::folder));
			}
			out.add(button(state == State.CONFIRM ? Lang.t("hud.shot_confirm") : Lang.t("hud.shot_delete"),
					state == State.CONFIRM ? Lang.t("hud.shot_confirm_tip") : Lang.t("hud.shot_delete_tip"), "delete", this::delete));
			return out;
		}

		private Part button(String label, String tip, String key, Runnable click) {
			return new Part("[" + label + "]", tip, click, key);
		}

		/** The key that makes the button's style differ from other lines' (and from each other). */
		public String id(Part part) {
			return "arctic-screenshot:" + part.key + ":" + part.text + ":" + file.getPath();
		}

		private void refresh() {
			chat.onGameThread(() -> chat.host.refresh(this));
		}

		private boolean gone() {
			if (file.isFile()) {
				return false;
			}
			chat.onGameThread(() -> chat.host.note(Lang.t("hud.shot_missing")));
			return true;
		}

		private void open() {
			if (gone()) {
				return;
			}
			worker(() -> {
				if (!Capabilities.openFile(file)) {
					chat.onGameThread(() -> chat.host.note(Lang.t("hud.shot_open_failed")));
				}
			});
		}

		private void folder() {
			if (gone()) {
				return;
			}
			worker(() -> {
				if (!Capabilities.showInFolder(file)) {
					chat.onGameThread(() -> chat.host.note(Lang.t("hud.shot_open_failed")));
				}
			});
		}

		private void copy() {
			if (gone()) {
				return;
			}
			ScreenshotCopy copier = ArcticClient.screenshotCopy();
			if (copier == null) {
				copyFailed();
				return;
			}
			copier.copy(file, ok -> chat.onGameThread(() -> {
				if (!ok) {
					copyFailed();
					return;
				}
				synchronized (this) {
					copied = true;
				}
				chat.host.refresh(this);
			}));
		}

		/** The picture couldn't go on the clipboard: say so and put the path there instead. */
		private void copyFailed() {
			if (ArcticClient.platform() != null) {
			ArcticClient.platform().setClipboard(file.getAbsolutePath());
		}
			chat.host.note(Lang.t("hud.shot_copy_failed"));
		}

		private void delete() {
			long now = System.currentTimeMillis();
			synchronized (this) {
				if (state == State.SAVED || state == State.CONFIRM && now > confirmUntil) {
					state = State.CONFIRM;
					confirmUntil = now + CONFIRM_MS;
					chat.expire(this, CONFIRM_MS + 50);
					refresh();
					return;
				}
			}
			worker(() -> {
				boolean ok;
				try {
					Files.deleteIfExists(file.toPath());
					ok = true;
				} catch (IOException e) {
					ok = false;
				}
				final boolean deleted = ok;
				chat.onGameThread(() -> {
					synchronized (this) {
						state = deleted ? State.DELETED : State.SAVED;
					}
					chat.host.refresh(this);
					if (!deleted) {
						chat.host.note(Lang.t("hud.shot_delete_failed"));
					}
				});
			});
		}

		/** The confirm window passed without a second click. */
		synchronized boolean expire() {
			if (state == State.CONFIRM && System.currentTimeMillis() >= confirmUntil) {
				state = State.SAVED;
				return true;
			}
			return false;
		}
	}

	private static final ScreenshotChat INSTANCE = new ScreenshotChat();

	private volatile Host host;
	private final java.util.concurrent.ScheduledExecutorService timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-screenshot-buttons");
		t.setDaemon(true);
		return t;
	});

	private ScreenshotChat() {
	}

	/** The game version says how it makes and changes chat text. */
	public static void host(Host host) {
		INSTANCE.host = host;
	}

	/**
	 * For the game's own "saved screenshot" message: the line to show instead, or null to keep the game's
	 * message (buttons off, no host, or the file isn't one of ours).
	 */
	public static Line replace(String vanillaText) {
		if (INSTANCE.host == null || ArcticClient.config() == null || !ArcticClient.config().screenshotButtons) {
			return null;
		}
		File file = ScreenshotFiles.take(vanillaText);
		return file == null ? null : new Line(INSTANCE, file);
	}

	/** Build the chat text for {@code line} (the game version's {@link Host#create}). */
	public static Object create(Line line) {
		line.root = INSTANCE.host.create(line);
		return line.root;
	}

	private void expire(Line line, long afterMs) {
		timer.schedule(() -> {
			if (line.expire()) {
				onGameThread(() -> host.refresh(line));
			}
		}, afterMs, TimeUnit.MILLISECONDS);
	}

	private void onGameThread(Runnable r) {
		if (ArcticClient.platform() == null) {
			r.run();
			return;
		}
		ArcticClient.platform().runOnGameThread(r);
	}

	/** Tests: a line for {@code file} without the config check. */
	static Line forFile(File file) {
		return new Line(INSTANCE, file);
	}

	private static void worker(Runnable r) {
		Thread t = new Thread(r, "arctic-screenshot-action");
		t.setDaemon(true);
		t.start();
	}

	/** What this system can do with a file. */
	public static final class Capabilities {
		private Capabilities() {
		}

		static String os() {
			return System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		}

		/** Phones have no file manager to open a folder in (and no desktop viewer to open the picture). */
		public static boolean android() {
			return System.getenv("ANDROID_ROOT") != null || System.getProperty("java.vendor", "").toLowerCase(Locale.ROOT).contains("android")
					|| System.getProperty("arctic.android") != null;
		}

		public static boolean canOpen() {
			return !android();
		}

		public static boolean canShowFolder() {
			return !android();
		}

		/** The picture in the system's viewer. */
		public static boolean openFile(File file) {
			String os = os();
			String path = file.getAbsolutePath();
			if (os.contains("win")) {
				return run(Arrays.asList("rundll32", "url.dll,FileProtocolHandler", path));
			}
			if (os.contains("mac")) {
				return run(Arrays.asList("open", path));
			}
			return run(Arrays.asList("xdg-open", path)) || awtOpen(file);
		}

		/** The screenshots folder, with the file selected where the system can. */
		public static boolean showInFolder(File file) {
			String os = os();
			String path = file.getAbsolutePath();
			if (os.contains("win")) {
				// explorer exits 1 even when it worked, so the exit code is not checked.
				return start(Arrays.asList("explorer.exe", "/select," + path));
			}
			if (os.contains("mac")) {
				return run(Arrays.asList("open", "-R", path));
			}
			String uri = file.toURI().toString();
			if (run(Arrays.asList("dbus-send", "--session", "--print-reply", "--dest=org.freedesktop.FileManager1",
					"/org/freedesktop/FileManager1", "org.freedesktop.FileManager1.ShowItems",
					"array:string:" + uri, "string:"))) {
				return true;
			}
			return run(Arrays.asList("xdg-open", file.getAbsoluteFile().getParent())) || awtOpen(file.getAbsoluteFile().getParentFile());
		}

		private static boolean awtOpen(File file) {
			try {
				if (java.awt.GraphicsEnvironment.isHeadless() || !java.awt.Desktop.isDesktopSupported()) {
					return false;
				}
				java.awt.Desktop.getDesktop().open(file);
				return true;
			} catch (Throwable e) {
				return false;
			}
		}

		private static boolean start(List<String> command) {
			try {
				new ProcessBuilder(command).redirectErrorStream(true).start();
				return true;
			} catch (IOException e) {
				return false;
			}
		}

		private static boolean run(List<String> command) {
			try {
				Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
				// Viewers and file managers can stay running: that is a start, not a failure.
				if (!p.waitFor(TOOL_TIMEOUT_S, TimeUnit.SECONDS)) {
					return true;
				}
				return p.exitValue() == 0;
			} catch (IOException e) {
				return false;
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
	}
}
