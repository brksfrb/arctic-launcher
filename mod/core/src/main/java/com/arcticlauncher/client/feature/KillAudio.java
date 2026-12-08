package com.arcticlauncher.client.feature;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.replay.Ffmpeg;
import com.arcticlauncher.client.replay.Replays;

/**
 * Plays customizable {@code .mp3}, {@code .wav}, and {@code .ogg} kill songs / sound effects
 * asynchronously without blocking the game render or tick threads.
 */
public final class KillAudio {
	public static final String RANDOM_TRACK = "*";
	/** Maximum custom audio file size accepted on import (25 MiB). */
	public static final long MAX_IMPORT_BYTES = 25L * 1024 * 1024;
	/** Upper bound in seconds for "Full" playback so an oversized song cannot play indefinitely. */
	public static final int MAX_SONG_SECONDS = 180;

	private static final long AFCONVERT_TIMEOUT_SECONDS = 30;
	private static final AtomicLong GENERATION = new AtomicLong();
	private static final AtomicBoolean MP3_NOTICE_SHOWN = new AtomicBoolean(false);
	private static final AtomicBoolean AUDIO_UNAVAILABLE_SHOWN = new AtomicBoolean(false);
	private static volatile boolean audioUnsupported;
	private static volatile boolean playing;

	@FunctionalInterface
	interface Cancellation {
		boolean active(long gen);
	}

	/** Thrown when an imported audio file exceeds {@link #MAX_IMPORT_BYTES}. */
	public static final class FileTooLargeException extends IOException {
		public final long bytes;

		FileTooLargeException(long bytes) {
			super("audio file exceeds limit (" + bytes + " > " + MAX_IMPORT_BYTES + ")"); // i18n-ignore
			this.bytes = bytes;
		}
	}

	/** Thrown when importing would overwrite a different existing track and {@code overwrite} is false. */
	public static final class TrackExistsException extends IOException {
		public final File existing;

		TrackExistsException(File existing) {
			super("track already exists: " + existing.getName()); // i18n-ignore
			this.existing = existing;
		}
	}

	private KillAudio() {}

	public static boolean isSupportedAudioFile(String name) {
		if (name == null) {
			return false;
		}
		String lower = name.toLowerCase(Locale.ROOT);
		return lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".ogg");
	}

	/** Clamp requested clip length: {@code <= 0} ("Full") uses {@link #MAX_SONG_SECONDS}. */
	public static int effectiveMaxSeconds(int requestedSeconds) {
		if (requestedSeconds <= 0) {
			return MAX_SONG_SECONDS;
		}
		return Math.min(MAX_SONG_SECONDS, requestedSeconds);
	}

	/** List supported custom tracks inside {@code dir}, sorted alphabetically. */
	public static String[] listTracks(File dir) {
		if (dir == null) {
			return new String[0];
		}
		if (!dir.exists()) {
			dir.mkdirs();
		}
		File[] files = dir.listFiles();
		if (files == null || files.length == 0) {
			return new String[0];
		}
		String[] matches = new String[files.length];
		int count = 0;
		for (File file : files) {
			if (file.isFile() && !file.isHidden() && isSupportedAudioFile(file.getName())) {
				matches[count++] = file.getName();
			}
		}
		String[] out = Arrays.copyOf(matches, count);
		Arrays.sort(out, String.CASE_INSENSITIVE_ORDER);
		return out;
	}

	/** Resolve a specific filename or {@link #RANDOM_TRACK} safely inside {@code dir}. */
	public static File resolveTrack(File dir, String setting, Random rng) {
		if (dir == null || setting == null || setting.isEmpty()) {
			return null;
		}
		if (RANDOM_TRACK.equals(setting)) {
			String[] tracks = listTracks(dir);
			if (tracks.length == 0) {
				return null;
			}
			int pick = rng == null ? 0 : rng.nextInt(tracks.length);
			return new File(dir, tracks[pick]);
		}
		if (setting.indexOf('/') >= 0 || setting.indexOf('\\') >= 0 || setting.indexOf('\0') >= 0
				|| setting.equals(".") || setting.equals("..")) {
			return null;
		}
		try {
			java.nio.file.Path base = dir.toPath().toAbsolutePath().normalize();
			java.nio.file.Path resolved = base.resolve(setting).normalize();
			if (!resolved.startsWith(base) || !base.equals(resolved.getParent())) {
				return null;
			}
			File candidate = new File(dir, setting);
			return candidate.isFile() && isSupportedAudioFile(candidate.getName()) ? candidate : null;
		} catch (java.nio.file.InvalidPathException e) {
			return null;
		}
	}

	/** Copy a user-selected track into {@code dir}; rejects oversized files and silent overwrites. */
	public static File importTrack(File source, File dir) throws IOException {
		return importTrack(source, dir, false);
	}

	/** Copy a user-selected {@code .mp3}, {@code .wav}, or {@code .ogg} file into {@code dir}. */
	public static File importTrack(File source, File dir, boolean overwrite) throws IOException {
		if (source == null || !source.isFile() || dir == null) {
			throw new IOException("missing source file or folder");
		}
		String safeName = new File(source.getName()).getName();
		if (safeName.isEmpty() || !isSupportedAudioFile(safeName)) {
			throw new IllegalArgumentException("unsupported audio format: " + source.getName());
		}
		long bytes = source.length();
		if (bytes > MAX_IMPORT_BYTES) {
			throw new FileTooLargeException(bytes);
		}
		if (!dir.isDirectory() && !dir.mkdirs()) {
			throw new IOException("could not create folder: " + dir.getAbsolutePath());
		}
		File dest = new File(dir, safeName);
		if (source.getCanonicalFile().equals(dest.getCanonicalFile())) {
			return dest;
		}
		if (dest.exists() && !overwrite) {
			throw new TrackExistsException(dest);
		}
		if (overwrite) {
			Files.copy(source.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
		} else {
			try {
				Files.copy(source.toPath(), dest.toPath());
			} catch (FileAlreadyExistsException e) {
				throw new TrackExistsException(dest);
			}
		}
		return dest;
	}

	public static boolean isPlaying() {
		return playing;
	}

	static boolean isAudioUnsupported() {
		return audioUnsupported;
	}

	public static void stop() {
		GENERATION.incrementAndGet();
		playing = false;
	}

	public static void play(final File track, int volumePercent, int maxSeconds) {
		if (audioUnsupported || track == null || !track.isFile()) {
			return;
		}
		final float volume = Math.max(0f, Math.min(1f, volumePercent / 100f));
		if (volume <= 0f || currentMasterScale() <= 0f) {
			stop();
			return;
		}
		final int limitSeconds = effectiveMaxSeconds(maxSeconds);
		final long myGen = GENERATION.incrementAndGet();
		Thread worker = new Thread(() -> runPlayback(track, volume, limitSeconds, myGen), "Arctic Kill Audio");
		worker.setDaemon(true);
		worker.start();
	}

	static float currentMasterScale() {
		Platform platform = ArcticClient.platform();
		if (platform == null) {
			return 1f;
		}
		try {
			float scale = platform.killAudioScale();
			return Float.isNaN(scale) ? 1f : Math.max(0f, Math.min(1f, scale));
		} catch (Throwable ignored) {
			return 1f;
		}
	}

	private static void runPlayback(File track, float volume, int maxSeconds, long myGen) {
		playing = true;
		try {
			Cancellation check = g -> GENERATION.get() == g;
			String lower = track.getName().toLowerCase(Locale.ROOT);
			if (lower.endsWith(".ogg")) {
				JavaSoundSink.playOgg(track, volume, maxSeconds, myGen, check, KillAudio::currentMasterScale);
			} else if (lower.endsWith(".mp3")) {
				playMp3(track, volume, maxSeconds, myGen, check);
			} else {
				JavaSoundSink.playWav(track, volume, maxSeconds, myGen, check, KillAudio::currentMasterScale);
			}
		} catch (Throwable t) {
			if (isMissingAudioBackend(t)) {
				audioUnsupported = true;
				if (AUDIO_UNAVAILABLE_SHOWN.compareAndSet(false, true)) {
					Notices.post(Lang.t("mods.custom_kill_song"), Lang.t("mods.audio_unavailable"));
				}
			}
			if (ArcticClient.platform() != null) {
				ArcticClient.platform().log(true, "kill audio (" + track.getName() + "): " + t.getMessage());
			}
		} finally {
			if (GENERATION.get() == myGen) {
				playing = false;
			}
		}
	}

	static boolean isMissingAudioBackend(Throwable t) {
		while (t != null) {
			if (t instanceof LinkageError || t instanceof ClassNotFoundException) {
				return true;
			}
			t = t.getCause();
		}
		return false;
	}

	private static void playMp3(File track, float volume, int maxSeconds, long myGen, Cancellation check)
			throws Exception {
		File ffmpeg = findFfmpeg();
		if (ffmpeg != null) {
			Process proc = new ProcessBuilder(
					ffmpeg.getAbsolutePath(),
					"-v", "error",
					"-i", track.getAbsolutePath(),
					"-f", "s16le",
					"-acodec", "pcm_s16le",
					"-ac", "2",
					"-ar", "44100",
					"pipe:1")
					.redirectErrorStream(false)
					.start();
			try (InputStream pcmIn = proc.getInputStream()) {
				JavaSoundSink.playMp3Stream(pcmIn, volume, maxSeconds, myGen, check, KillAudio::currentMasterScale);
			} finally {
				proc.destroyForcibly();
			}
			return;
		}
		File afconvert = new File("/usr/bin/afconvert");
		if (afconvert.isFile()) {
			File tmp = File.createTempFile("arctic-kill-", ".wav");
			Process conv = null;
			try {
				// afconvert (macOS only) prints next to nothing; send both streams to /dev/null so a chatty
				// run can never block on a full pipe (Redirect.DISCARD needs Java 9).
				File devNull = new File("/dev/null");
				conv = new ProcessBuilder(
						afconvert.getAbsolutePath(), "-f", "WAVE", "-d", "LEI16@44100", // i18n-ignore
						track.getAbsolutePath(), tmp.getAbsolutePath())
						.redirectErrorStream(true)
						.redirectOutput(ProcessBuilder.Redirect.appendTo(devNull))
						.start();
				// A stuck conversion falls through to the MP3 notice below instead of hanging the player.
				if (conv.waitFor(AFCONVERT_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
						&& conv.exitValue() == 0 && tmp.isFile() && check.active(myGen)) {
					JavaSoundSink.playWav(tmp, volume, maxSeconds, myGen, check, KillAudio::currentMasterScale);
					return;
				}
			} finally {
				if (conv != null && conv.isAlive()) {
					conv.destroyForcibly();
					try {
						conv.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				// Removes the partial output of a timed-out or failed run too.
				tmp.delete();
			}
		}
		if (MP3_NOTICE_SHOWN.compareAndSet(false, true)) {
			final Ffmpeg manager = Replays.ffmpeg();
			if (manager != null) {
				Notices.post(
						track.getName(),
						Lang.t("mods.mp3_needs_ffmpeg"),
						null, 0, 0,
						Lang.t("mods.download_ffmpeg"),
						manager::download);
			} else {
				Notices.post(track.getName(), Lang.t("mods.mp3_needs_ffmpeg"));
			}
		}
	}

	static File findFfmpeg() {
		Ffmpeg manager = Replays.ffmpeg();
		if (manager != null) {
			File exe = manager.get();
			if (exe != null && exe.isFile() && !manager.builtin(exe)) {
				return exe;
			}
		}
		File onPath = Ffmpeg.onPath();
		if (onPath != null) {
			return onPath;
		}
		for (String known : new String[] {"/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg"}) {
			File f = new File(known);
			if (f.isFile()) {
				return f;
			}
		}
		return null;
	}
}
