package com.arcticlauncher.client.feature;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.DoubleSupplier;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;

import com.arcticlauncher.client.replay.OggSamples;

/**
 * Isolated {@code javax.sound.sampled} playback backend so {@link KillAudio} never loads AWT/JavaSound
 * classes unless custom audio actually plays (preserving Android / trimmed-JRE compatibility).
 */
final class JavaSoundSink {
	private static final int BUFFER_FRAMES = 2048;
	private static final int FADE_OUT_MS = 250;
	private static final float MP3_SAMPLE_RATE = 44100f;

	private JavaSoundSink() {}

	static void playOgg(
			File track, float volume, int maxSeconds, long myGen,
			KillAudio.Cancellation check, DoubleSupplier masterScale) throws Exception {
		try (OggSamples decoder = OggSamples.open(track)) {
			int channels = Math.max(1, Math.min(2, decoder.channels()));
			int rate = Math.max(8000, decoder.rate());
			AudioFormat format = new AudioFormat(rate, 16, channels, true, false);
			DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
			try (SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info)) {
				line.open(format);
				line.start();
				long maxFrames = (long) rate * maxSeconds;
				long fadeFrames = Math.min(maxFrames / 2, (long) rate * FADE_OUT_MS / 1000);
				long playedFrames = 0;
				byte[] pcm = new byte[BUFFER_FRAMES * channels * 2];
				while (check.active(myGen) && playedFrames < maxFrames) {
					short[] samples = decoder.read();
					if (samples.length == 0) {
						break;
					}
					int frames = samples.length / decoder.channels();
					int offset = 0;
					while (offset < frames && check.active(myGen) && playedFrames < maxFrames) {
						int chunkFrames = (int) Math.min(BUFFER_FRAMES, Math.min(frames - offset, maxFrames - playedFrames));
						float scale = (float) Math.max(0.0, Math.min(1.0, masterScale.getAsDouble()));
						int bytes = 0;
						for (int i = 0; i < chunkFrames; i++) {
							float gain = gainAt(volume * scale, playedFrames + i, maxFrames, fadeFrames);
							for (int c = 0; c < channels; c++) {
								int srcIdx = (offset + i) * decoder.channels() + Math.min(c, decoder.channels() - 1);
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
				finishLine(line, check, myGen);
			}
		}
	}

	static void playWav(
			File track, float volume, int maxSeconds, long myGen,
			KillAudio.Cancellation check, DoubleSupplier masterScale) throws Exception {
		try (AudioInputStream raw = AudioSystem.getAudioInputStream(track)) {
			AudioFormat base = raw.getFormat();
			int channels = Math.max(1, Math.min(2, base.getChannels()));
			float rate = base.getSampleRate() > 0 ? base.getSampleRate() : MP3_SAMPLE_RATE;
			AudioFormat pcmFormat = new AudioFormat(
					AudioFormat.Encoding.PCM_SIGNED, rate, 16, channels, channels * 2, rate, false);
			try (AudioInputStream decoded = AudioSystem.getAudioInputStream(pcmFormat, raw)) {
				playPcmStream(decoded, pcmFormat, volume, maxSeconds, myGen, check, masterScale);
			}
		}
	}

	static void playMp3Stream(
			InputStream pcmIn, float volume, int maxSeconds, long myGen,
			KillAudio.Cancellation check, DoubleSupplier masterScale) throws Exception {
		AudioFormat pcmFormat = new AudioFormat(
				AudioFormat.Encoding.PCM_SIGNED, MP3_SAMPLE_RATE, 16, 2, 4, MP3_SAMPLE_RATE, false);
		playPcmStream(pcmIn, pcmFormat, volume, maxSeconds, myGen, check, masterScale);
	}

	private static void playPcmStream(
			InputStream decoded, AudioFormat pcmFormat, float volume, int maxSeconds, long myGen,
			KillAudio.Cancellation check, DoubleSupplier masterScale) throws Exception {
		int channels = pcmFormat.getChannels();
		float rate = pcmFormat.getSampleRate();
		int frameBytes = channels * 2;
		DataLine.Info info = new DataLine.Info(SourceDataLine.class, pcmFormat);
		try (SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info)) {
			line.open(pcmFormat);
			line.start();
			byte[] buf = new byte[BUFFER_FRAMES * frameBytes];
			long maxFrames = (long) (rate * maxSeconds);
			long fadeFrames = Math.min(maxFrames / 2, (long) (rate * FADE_OUT_MS / 1000));
			long playedFrames = 0;
			while (check.active(myGen) && playedFrames < maxFrames) {
				int read = readFully(decoded, buf, (int) Math.min(buf.length, (maxFrames - playedFrames) * frameBytes));
				if (read <= 0) {
					break;
				}
				int frames = read / frameBytes;
				float scale = (float) Math.max(0.0, Math.min(1.0, masterScale.getAsDouble()));
				for (int i = 0; i < frames; i++) {
					float gain = gainAt(volume * scale, playedFrames + i, maxFrames, fadeFrames);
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
			finishLine(line, check, myGen);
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

	static float gainAt(float baseVolume, long frame, long maxFrames, long fadeFrames) {
		if (fadeFrames <= 0 || frame < maxFrames - fadeFrames) {
			return baseVolume;
		}
		float remaining = Math.max(0f, maxFrames - frame) / (float) fadeFrames;
		return baseVolume * remaining;
	}

	private static void finishLine(SourceDataLine line, KillAudio.Cancellation check, long myGen) {
		if (check.active(myGen)) {
			line.drain();
		} else {
			line.flush();
		}
		line.stop();
	}
}
