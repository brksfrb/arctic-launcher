package com.arcticlauncher.client.looks;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;

/** A decoded picture (ARGB, row by row) the preview renderer samples: a skin, a cape, a cosmetic's texture. */
public final class Pixels {
	/** One white texel, for parts painted with vertex colors alone. */
	public static final Pixels WHITE = new Pixels(1, 1, new int[] {-1});
	/** Largest side decoded (the same limit as cosmetic textures and capes). */
	private static final int MAX_SIDE = 1024;
	/** A cape strip may be this tall (32 frames of a 1024-wide cape). */
	private static final int MAX_STRIP = 12288;

	public final int width;
	public final int height;
	public final int[] argb;

	public Pixels(int width, int height, int[] argb) {
		this.width = width;
		this.height = height;
		this.argb = argb;
	}

	/** The picture in a PNG, or null when it isn't one or is larger than anything Arctic draws. */
	public static Pixels decode(byte[] png) {
		int[] size = Looks.pngSize(png);
		if (size == null || size[0] > MAX_SIDE || size[1] > MAX_STRIP) {
			return null;
		}
		try {
			BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
			if (image == null) {
				return null;
			}
			int w = image.getWidth();
			int h = image.getHeight();
			return new Pixels(w, h, image.getRGB(0, 0, w, h, null, 0, w));
		} catch (Exception | StackOverflowError e) {
			return null;
		}
	}

	/** A plain color, for a picture that isn't there. */
	public static Pixels solid(int color) {
		return new Pixels(1, 1, new int[] {color});
	}
}
