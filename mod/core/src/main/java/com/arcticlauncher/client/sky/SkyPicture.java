package com.arcticlauncher.client.sky; // i18n-ignore-file: reasons for the log, nothing people read in the game.

import java.io.IOException;
import java.io.InputStream;

/**
 * A sky picture's size, read from the start of its file before anything is decoded: a pack can name a picture of
 * any size, and decoding one that is far too large would take all the memory there is.
 */
public final class SkyPicture {
	/** The longest side a picture may have. */
	public static final int MAX_SIDE = 16384;
	/** The most pixels a picture may have: six faces of 4096, the largest skies packs come with (about 400 MB decoded). */
	public static final long MAX_PIXELS = 12288L * 8192L;
	/** A PNG's signature, the length and name of its first chunk (always the header), then width and height. */
	private static final int[] START = {0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 13, 'I', 'H', 'D', 'R'};

	private SkyPicture() {}

	/** Width and height as a PNG file's header gives them; null when the file isn't a PNG. Reads 24 bytes. */
	public static int[] size(InputStream in) throws IOException {
		byte[] head = new byte[24];
		int have = 0;
		while (have < head.length) {
			int n = in.read(head, have, head.length - have);
			if (n < 0) {
				return null;
			}
			have += n;
		}
		for (int i = 0; i < START.length; i++) {
			if ((head[i] & 0xFF) != START[i]) {
				return null;
			}
		}
		return new int[] {number(head, 16), number(head, 20)};
	}

	private static int number(byte[] b, int at) {
		return (b[at] & 0xFF) << 24 | (b[at + 1] & 0xFF) << 16 | (b[at + 2] & 0xFF) << 8 | (b[at + 3] & 0xFF);
	}

	/**
	 * Why a picture of this size can't be loaded, or null when it can.
	 *
	 * @param cardMax the longest side the graphics card takes (0 or less: unknown)
	 */
	public static String refusal(int width, int height, int cardMax) {
		// A PNG's sizes are unsigned: past two thousand million they read as negative here.
		if (width <= 0 || height <= 0) {
			return "has no size or an impossible one";
		}
		String size = width + "x" + height;
		if (width > MAX_SIDE || height > MAX_SIDE || (long) width * height > MAX_PIXELS) {
			return "is " + size + ", too large to load (at most " + MAX_SIDE + " a side and 12288x8192 in all)";
		}
		if (cardMax > 0 && (width > cardMax || height > cardMax)) {
			return "is " + size + ", larger than this graphics card takes (" + cardMax + ")";
		}
		return null;
	}
}
