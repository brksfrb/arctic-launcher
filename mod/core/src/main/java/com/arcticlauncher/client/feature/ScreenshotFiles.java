package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.social.Social;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Publishes complete screenshots only; temporary files never have a .png extension. */
public final class ScreenshotFiles {
	@FunctionalInterface
	public interface Encoder {
		void write(File temporary) throws IOException;
	}

	private static final Set<File> RESERVED = new HashSet<>();
	private static final Set<Path> GAME_CAPTURES = new HashSet<>();
	private static final ThreadPoolExecutor WRITER = new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
		Thread thread = new Thread(r, "arctic-screenshot");
		// Finish accepted screenshots even if the game exits straight after F2.
		thread.setDaemon(false);
		return thread;
	});

	private ScreenshotFiles() {
	}

	/** Called on the client thread before handing off a capture in the watched folder. */
	public static boolean captureInGame(File screenshotsDir) {
		Social social = ArcticClient.social();
		return social != null && System.getProperty("arctic.selftest") == null
				&& path(screenshotsDir).equals(path(social.screenshotsDir())) && ArcticClient.inGame();
	}

	// Vanilla passes the message consumer through both the GPU readback and the I/O job.
	public static <T> Consumer<T> captureCallback(Consumer<T> callback, File gameDir) {
		return captureInGame(new File(gameDir, "screenshots")) ? new GameCapture<>(callback) : callback;
	}

	public static boolean fromGame(Consumer<?> callback) {
		return callback instanceof GameCapture;
	}

	private static final class GameCapture<T> implements Consumer<T> {
		private final Consumer<T> callback;

		GameCapture(Consumer<T> callback) {
			this.callback = callback;
		}

		@Override
		public void accept(T message) {
			callback.accept(message);
		}
	}

	private static Path path(File file) {
		return file.toPath().toAbsolutePath().normalize();
	}

	/** Consume the capture's origin once the watcher has found its published PNG. */
	public static boolean takeGameOrigin(File file) {
		synchronized (GAME_CAPTURES) {
			return GAME_CAPTURES.remove(path(file));
		}
	}

	/** Vanilla's timestamp naming also needs to account for captures still queued for writing. */
	public static synchronized File reserve(File candidate) {
		File file = candidate.getAbsoluteFile();
		String name = file.getName();
		String stem = name.endsWith(".png") ? name.substring(0, name.length() - 4) : name;
		int suffix = 2;
		while (file.exists() || RESERVED.contains(file)) {
			file = new File(candidate.getAbsoluteFile().getParentFile(), stem + "_" + suffix++ + ".png");
		}
		RESERVED.add(file);
		return file;
	}

	/** Legacy's capture owns its BufferedImage before submitting; no framebuffer is used here. */
	public static CompletableFuture<Void> submit(File file, Encoder encoder) {
		return submit(file, encoder, false);
	}

	public static CompletableFuture<Void> submit(File file, Encoder encoder, boolean fromGame) {
		return CompletableFuture.runAsync(() -> {
			try {
				write(file, encoder, fromGame);
			} catch (IOException e) {
				throw new java.util.concurrent.CompletionException(e);
			}
		}, WRITER);
	}

	/** Called on a worker, including vanilla's existing NativeImage I/O worker on Fabric. */
	public static void write(File file, Encoder encoder) throws IOException {
		write(file, encoder, false);
	}

	public static void write(File file, Encoder encoder, boolean fromGame) throws IOException {
		Path temporary = null;
		try {
			temporary = Files.createTempFile(file.getAbsoluteFile().getParentFile().toPath(), ".arctic-screenshot-", ".tmp");
			encoder.write(temporary.toFile());
			Path target = path(file);
			// The watcher can see the PNG as soon as the move finishes.
			synchronized (GAME_CAPTURES) {
				Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				if (fromGame) {
					GAME_CAPTURES.removeIf(capture -> !Files.exists(capture));
					GAME_CAPTURES.add(target);
				} else {
					GAME_CAPTURES.remove(target);
				}
			}
		} finally {
			try {
				if (temporary != null) {
					Files.deleteIfExists(temporary);
				}
			} finally {
				synchronized (ScreenshotFiles.class) {
					RESERVED.remove(file.getAbsoluteFile());
				}
			}
		}
	}
}
