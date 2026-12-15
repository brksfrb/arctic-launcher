package com.arcticlauncher.client.feature;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * One-key title-panorama capture: the six cube faces, in the order and orientation of
 * vanilla's own panorama screenshot, saved under screenshots/panoramas/&lt;timestamp&gt;.
 * Everything here is version-independent; each Minecraft version renders the faces
 * itself and calls back into the {@link Controller} state machine.
 */
public final class PanoramaCapture {
	/** Edge of each square face, in pixels (what the title screen's panorama uses). */
	public static final int SIZE = 1024;
	public static final int FACES = 6;
	/** Vanilla's face file name stem: panorama_0.png .. panorama_5.png. */
	public static final String FILE_PREFIX = "panorama_";
	/** Where a capture's folder goes, under the game folder. */
	public static final String ROOT = "screenshots/panoramas";
	/** How long the PNG writes may take after the last face was rendered before the capture counts as failed. */
	public static final long WRITE_TIMEOUT_NANOS = 60_000_000_000L;

	private PanoramaCapture() {}

	/** Heading of a face: 0 front (the player's yaw), 1 right (+90), 2 back (+180), 3 left (-90), 4 and 5 keep it. As vanilla. */
	public static float yaw(float base, int face) {
		switch (face) {
			case 1:
				return (base + 90.0F) % 360.0F;
			case 2:
				return (base + 180.0F) % 360.0F;
			case 3:
				return (base - 90.0F) % 360.0F;
			default:
				return base;
		}
	}

	/** Pitch of a face: level for the four sides, straight up (-90) for 4, straight down (90) for 5. */
	public static float pitch(int face) {
		return face == 4 ? -90.0F : face == 5 ? 90.0F : 0.0F;
	}

	public static String fileName(int face) {
		return FILE_PREFIX + face + ".png";
	}

	/** Vanilla's screenshot timestamp, e.g. 2026-12-09_17.49.05. */
	public static String stamp(Date when) {
		return new SimpleDateFormat("yyyy-MM-dd_HH.mm.ss", Locale.ROOT).format(when);
	}

	/** Makes a new folder for a capture under {@code gameDir}/screenshots/panoramas: the stamp, or stamp_2, stamp_3… if taken. */
	public static File newFolder(File gameDir, String stamp) {
		File root = new File(gameDir, ROOT);
		root.mkdirs();
		for (int n = 1; ; n++) {
			File folder = new File(root, n == 1 ? stamp : stamp + "_" + n);
			// mkdir is atomic: only one caller can make a given folder, so an existing one is never reused.
			if (folder.mkdir()) {
				return folder;
			}
			if (n > 1000) {
				throw new IllegalStateException("No free panorama folder under " + root);
			}
		}
	}

	/** The folder as the chat shows it, relative to the game folder. */
	public static String shownPath(File folder) {
		return ROOT + "/" + folder.getName();
	}

	/** A face's output path, spelled so vanilla's own screenshot writer ({@code <dir>/screenshots/<name>}) lands in the capture folder. */
	public static String writerName(int face) {
		return "../" + fileName(face);
	}

	/** The empty "screenshots" folder vanilla's writer makes inside the capture folder; removed once the faces are written. */
	public static void tidy(File folder) {
		new File(folder, "screenshots").delete();
	}

	public enum State { IDLE, RENDERING, WRITING, DONE, FAILED }

	/** One capture: rendering the faces on the game thread, then waiting for their PNGs to be written. */
	public static final class Job {
		private final File folder;
		private State state = State.RENDERING;
		private long renderedAt;

		public Job(File folder) {
			this.folder = folder;
		}

		public File folder() {
			return folder;
		}

		public State state() {
			return state;
		}

		/** All six faces were rendered and handed to the writer. */
		public void rendered(long nowNanos) {
			if (state == State.RENDERING) {
				state = State.WRITING;
				renderedAt = nowNanos;
			}
		}

		public void fail() {
			state = State.FAILED;
		}

		/** Checks the writer's progress: done when all six PNGs exist (they are published atomically), failed on timeout. */
		public State poll(long nowNanos) {
			if (state == State.WRITING) {
				boolean all = true;
				for (int i = 0; i < FACES && all; i++) {
					all = new File(folder, fileName(i)).isFile();
				}
				if (all) {
					state = State.DONE;
				} else if (nowNanos - renderedAt > WRITE_TIMEOUT_NANOS) {
					state = State.FAILED;
				}
			}
			return state;
		}
	}

	/** Renders and queues the six faces (on the game thread, synchronously). */
	public interface Renderer {
		void render(Job job) throws Exception;
	}

	/** What the player is told. */
	public interface Notifier {
		void saved(File folder);

		void failed();
	}

	/** The key-press state machine: IDLE → RENDERING → WRITING → DONE/FAILED, one capture at a time. */
	public static final class Controller {
		private Job job;
		/** False after a capture until the key is let go: a held key (auto-repeat) is one press, not many. */
		private boolean armed = true;

		public boolean busy() {
			return job != null;
		}

		/**
		 * Once per client tick. {@code pressed}: the key was pressed since the last tick; {@code held}: it is down now.
		 * A press with a screen open, outside a world, while a capture is still being written, or by a key still held
		 * from the last capture, is ignored.
		 */
		public void tick(boolean pressed, boolean held, boolean inWorld, boolean screenOpen, File gameDir, long nowNanos, Renderer renderer, Notifier notifier) {
			if (!held) {
				armed = true;
			}
			if (job != null) {
				State state = job.poll(nowNanos);
				if (state == State.DONE || state == State.FAILED) {
					Job finished = job;
					job = null;
					tidy(finished.folder());
					if (state == State.DONE) {
						notifier.saved(finished.folder());
					} else {
						notifier.failed();
					}
				}
				return;
			}
			if (!pressed || !armed || !inWorld || screenOpen) {
				return;
			}
			armed = false;
			try {
				job = new Job(newFolder(gameDir, stamp(new Date())));
			} catch (RuntimeException e) {
				notifier.failed();
				return;
			}
			try {
				renderer.render(job);
				job.rendered(nowNanos);
			} catch (Throwable e) {
				e.printStackTrace();
				job.fail();
			}
		}
	}
}
