package com.arcticlauncher.client.feature;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.replay.AudioDecoder;
import com.arcticlauncher.client.replay.Ffmpeg;
import com.arcticlauncher.client.replay.Replays;

/**
 * Plays customizable {@code .mp3}, {@code .wav}, and {@code .ogg} kill songs / sound effects
 * asynchronously without blocking the game render or tick threads.
 */
public final class KillAudio {
	public static final String RANDOM_TRACK = "*";
	private static final int BUFFER_FRAMES = 2048;
	private static final int FADE_OUT_MS = 250;
	private static final float MP3_SAMPLE_RATE = 44100f;
	private static final AtomicLong GENERATION = new AtomicLong();
	private static volatile boolean playing;

	private KillAudio() {}

	public static boolean isSupportedAudioFile(String name) {
		if (name == null) {
			return false;
		}
		String lower = name.toLowerCase(Locale.ROOT);
		return lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".ogg");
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
		if (setting.contains("/") || setting.contains("\\") || setting.contains("..")) {
			return null;
		}
		File candidate = new File(dir, setting);
		return candidate.isFile() && isSupportedAudioFile(candidate.getName()) ? candidate : null;
	}

	/** Copy a user-selected {@code .mp3}, {@code .wav}, or {@code .ogg} file into {@code dir}. */
	public static File importTrack(File source, File dir) throws IOException {
		if (source == null || !source.isFile() || dir == null) {
			throw new IOException("missing source file or folder");
		}
		String safeName = new File(source.getName()).getName();
		if (safeName.isEmpty() || !isSupportedAudioFile(safeName)) {
			throw new IllegalArgumentException("unsupported audio format: " + source.getName());
		}
		if (!dir.isDirectory() && !dir.mkdirs()) {
			throw new IOException("could not create folder: " + dir.getAbsolutePath());
		}
		File dest = new File(dir, safeName);
		if (!source.getCanonicalFile().equals(dest.getCanonicalFile())) {
			Files.copy(source.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
		}
		return dest;
	}

	public static boolean isPlaying() {
		return playing;
	}

	public static void stop() {
		GENERATION.incrementAndGet();
		playing = false;
	}

	public static void play(final File track, int volumePercent, int maxSeconds) {
		if (track == null || !track.isFile()) {
			return;
		}
		final float volume = Math.max(0f, Math.min(1f, volumePercent / 100f));
		if (volume <= 0f) {
			stop();
			return;
		}
		final int limitSeconds = Math.max(0, maxSeconds);
		final long myGen = GENERATION.incrementAndGet();
		Thread worker = new Thread(() -> runPlayback(track, volume, limitSeconds, myGen), "Arctic Kill Audio");
		worker.setDaemon(true);
		worker.start();
	}

	private static void runPlayback(File track, float volume, int maxSeconds, long myGen) {
		playing = true;
		try {
			String lower = track.getName().toLowerCase(Locale.ROOT);
			if (lower.endsWith(".ogg")) {
				playOgg(track, volume, maxSeconds, myGen);
			} else if (lower.endsWith(".mp3")) {
				playMp3(track, volume, maxSeconds, myGen);
			} else {
				playWav(track, volume, maxSeconds, myGen);
			}
		} catch (Exception e) {
			if (ArcticClient.platform() != null) {
				ArcticClient.platform().log(true, "kill audio (" + track.getName() + "): " + e.getMessage());
			}
		} finally {
			if (GENERATION.get() == myGen) {
				playing = false;
			}
		}
	}

	private static void playOgg(File track, float volume, int maxSeconds, long myGen) throws Exception {
		try (AudioDecoder decoder = AudioDecoder.open(track)) {
			int channels = Math.max(1, Math.min(2, decoder.channels));
			int rate = Math.max(8000, decoder.rate);
			AudioFormat format = new AudioFormat(rate, 16, channels, true, false);
			DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
			try (SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info)) {
				line.open(format);
				line.start();
				long maxFrames = maxSeconds <= 0 ? Long.MAX_VALUE : (long) rate * maxSeconds;
				long fadeFrames = maxSeconds <= 0 ? 0 : Math.min(maxFrames / 2, (long) rate * FADE_OUT_MS / 1000);
				long playedFrames = 0;
				byte[] pcm = new byte[BUFFER_FRAMES * channels * 2];
				while (GENERATION.get() == myGen && playedFrames < maxFrames) {
					short[] samples = decoder.read();
					if (samples.length == 0) {
						break;
					}
					int frames = samples.length / decoder.channels;
					int offset = 0;
					while (offset < frames && GENERATION.get() == myGen && playedFrames < maxFrames) {
						int chunkFrames = (int) Math.min(BUFFER_FRAMES, Math.min(frames - offset, maxFrames - playedFrames));
						int bytes = 0;
						for (int i = 0; i < chunkFrames; i++) {
							float gain = gainAt(volume, playedFrames + i, maxFrames, fadeFrames);
							for (int c = 0; c < channels; c++) {
								int srcIdx = (offset + i) * decoder.channels + Math.min(c, decoder.channels - 1);
								int scaled = Math.round(samples[srcIdx] * gain);
								scaled = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, scaled));
								pcm[bytes++] = (byte) (scaled & 0xFF);
								pcm[bytes++] = (byte) ((scaled >>> 8) & 0xFF);
							}
						}
						line.write(pcm, 0, bytes);
						playedFrames += chunkFrames;
						offset += chunkFrames;
					}
				}
				finishLine(line, myGen);
			}
		}
	}

	private static void playMp3(File track, float volume, int maxSeconds, long myGen) throws Exception {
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
				AudioFormat pcmFormat = new AudioFormat(
						AudioFormat.Encoding.PCM_SIGNED, MP3_SAMPLE_RATE, 16, 2, 4, MP3_SAMPLE_RATE, false);
				playPcmStream(pcmIn, pcmFormat, volume, maxSeconds, myGen);
			} finally {
				proc.destroyForcibly();
			}
			return;
		}
		File afconvert = new File("/usr/bin/afconvert");
		if (afconvert.isFile()) {
			File tmp = File.createTempFile("arctic-kill-", ".wav");
			try {
				Process conv = new ProcessBuilder(
						afconvert.getAbsolutePath(), "-f", "WAVE", "-d", "LEI16@44100", // i18n-ignore
						track.getAbsolutePath(), tmp.getAbsolutePath())
						.start();
				if (conv.waitFor() == 0 && tmp.isFile() && GENERATION.get() == myGen) {
					playWav(tmp, volume, maxSeconds, myGen);
					return;
				}
			} finally {
				tmp.delete();
			}
		}
		if (Replays.ffmpeg() != null) {
			Replays.ffmpeg().download();
		}
		Notices.post(track.getName(), Lang.t("mods.mp3_needs_ffmpeg"));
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

	private static void playWav(File track, float volume, int maxSeconds, long myGen) throws Exception {
		try (AudioInputStream raw = AudioSystem.getAudioInputStream(track)) {
			AudioFormat base = raw.getFormat();
			int channels = Math.max(1, Math.min(2, base.getChannels()));
			float rate = base.getSampleRate() > 0 ? base.getSampleRate() : MP3_SAMPLE_RATE;
			AudioFormat pcmFormat = new AudioFormat(
					AudioFormat.Encoding.PCM_SIGNED, rate, 16, channels, channels * 2, rate, false);
			try (AudioInputStream decoded = AudioSystem.getAudioInputStream(pcmFormat, raw)) {
				playPcmStream(decoded, pcmFormat, volume, maxSeconds, myGen);
			}
		}
	}

	private static void playPcmStream(
			InputStream decoded, AudioFormat pcmFormat, float volume, int maxSeconds, long myGen) throws Exception {
		int channels = pcmFormat.getChannels();
		float rate = pcmFormat.getSampleRate();
		int frameBytes = channels * 2;
		DataLine.Info info = new DataLine.Info(SourceDataLine.class, pcmFormat);
		try (SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info)) {
			line.open(pcmFormat);
			line.start();
			byte[] buf = new byte[BUFFER_FRAMES * frameBytes];
			long maxFrames = maxSeconds <= 0 ? Long.MAX_VALUE : (long) (rate * maxSeconds);
			long fadeFrames = maxSeconds <= 0 ? 0 : Math.min(maxFrames / 2, (long) (rate * FADE_OUT_MS / 1000));
			long playedFrames = 0;
			while (GENERATION.get() == myGen && playedFrames < maxFrames) {
				int read = readFully(decoded, buf, (int) Math.min(buf.length, (maxFrames - playedFrames) * frameBytes));
				if (read <= 0) {
					break;
				}
				int frames = read / frameBytes;
				for (int i = 0; i < frames; i++) {
					float gain = gainAt(volume, playedFrames + i, maxFrames, fadeFrames);
					if (gain < 0.999f) {
						for (int c = 0; c < channels; c++) {
							int p = (i * channels + c) * 2;
							short s = (short) ((buf[p] & 0xFF) | (buf[p + 1] << 8));
							int scaled = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(s * gain)));
							buf[p] = (byte) (scaled & 0xFF);
							buf[p + 1] = (byte) ((scaled >>> 8) & 0xFF);
						}
					}
				}
				line.write(buf, 0, frames * frameBytes);
				playedFrames += frames;
			}
			finishLine(line, myGen);
		}
	}

	private static int readFully(InputStream in, byte[] buf, int limit) throws IOException {
		int total = 0;
		while (total < limit) {
			int n = in.read(buf, total, limit - total);
			if (n < 0) {
				break;
			}
			total += n;
		}
		return total;
	}

	private static float gainAt(float baseVolume, long frame, long maxFrames, long fadeFrames) {
		if (fadeFrames <= 0 || maxFrames == Long.MAX_VALUE || frame < maxFrames - fadeFrames) {
			return baseVolume;
		}
		float remaining = Math.max(0f, maxFrames - frame) / (float) fadeFrames;
		return baseVolume * remaining;
	}

	private static void finishLine(SourceDataLine line, long myGen) {
		if (GENERATION.get() == myGen) {
			line.drain();
		} else {
			line.flush();
		}
		line.stop();
	}
}
