package com.arcticlauncher.mod;

import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Inter's line box, read from the font file's {@code hhea} table (ascent, descent and line gap) at the
 * same em the chat font is drawn at. Chat used to space lines by a hardcoded 9 while the letters are this
 * tall. It parses the table directly instead of asking java.awt, whose first font use loads a native
 * library that took several seconds on some machines, so it never blocks and never changes after first use.
 */
public final class FancyFontMetrics {
	/** Em size in GUI pixels, the {@code size} in the smooth-font pack. */
	public static final float EM = 8.5f;
	private static final String FILE = "/resourcepacks/smooth_font/assets/arctic/font/inter.ttf";
	/** Vanilla's line, the minimum and the result whenever the font cannot be read. */
	private static final int VANILLA = 9;
	private static volatile int line = -1;

	private FancyFontMetrics() {}

	/** Computes the line height now (a few KB of file reads). Safe to call more than once. */
	public static void prewarm() {
		lineHeight();
	}

	/** Whole GUI pixels from one line's top to the next, at least the vanilla 9. Constant after first use. */
	public static int lineHeight() {
		int value = line;
		if (value < 0) {
			value = measure();
			line = value;
		}
		return value;
	}

	private static int measure() {
		try (InputStream in = FancyFontMetrics.class.getResourceAsStream(FILE)) {
			if (in == null) {
				return VANILLA;
			}
			return Math.max(VANILLA, Math.round(height(read(in), EM)));
		} catch (Throwable t) {
			return VANILLA;
		}
	}

	private static byte[] read(InputStream in) throws java.io.IOException {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		byte[] buf = new byte[16384];
		int n;
		while ((n = in.read(buf)) > 0) {
			out.write(buf, 0, n);
		}
		return out.toByteArray();
	}

	/** (ascent - descent + lineGap) scaled to {@code em}, or 0 when the font is not a readable TrueType file. */
	static float height(byte[] data, float em) {
		try {
			ByteBuffer b = ByteBuffer.wrap(data);
			int tables = b.getShort(4) & 0xFFFF;
			int hhea = -1;
			int head = -1;
			for (int i = 0; i < tables; i++) {
				int rec = 12 + i * 16;
				int tag = b.getInt(rec);
				int offset = b.getInt(rec + 8);
				if (tag == 0x68686561) {
					hhea = offset;
				} else if (tag == 0x68656164) {
					head = offset;
				}
			}
			if (hhea < 0 || head < 0) {
				return 0;
			}
			int unitsPerEm = b.getShort(head + 18) & 0xFFFF;
			if (unitsPerEm == 0) {
				return 0;
			}
			int ascent = b.getShort(hhea + 4);
			int descent = b.getShort(hhea + 6);
			int gap = b.getShort(hhea + 8);
			return (ascent - descent + gap) * em / unitsPerEm;
		} catch (RuntimeException e) {
			return 0;
		}
	}
}
