package com.arcticlauncher.client.replay;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;

/** Narrow public bridge so other packages can read Vorbis samples without exposing {@link AudioDecoder}. */
public final class OggSamples implements Closeable {
	private final AudioDecoder decoder;

	private OggSamples(AudioDecoder decoder) {
		this.decoder = decoder;
	}

	public static OggSamples open(File file) throws Exception {
		return new OggSamples(AudioDecoder.open(file));
	}

	public int channels() {
		return decoder.channels;
	}

	public int rate() {
		return decoder.rate;
	}

	/** Next block of interleaved samples; empty at end of stream. */
	public short[] read() throws Exception {
		return decoder.read();
	}

	@Override
	public void close() throws IOException {
		decoder.close();
	}
}
