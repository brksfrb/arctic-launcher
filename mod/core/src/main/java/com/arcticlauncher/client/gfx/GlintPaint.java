package com.arcticlauncher.client.gfx;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * The Glint Colorizer's picture work, kept off the render thread: decoding the pack's glint, recoloring it and
 * encoding it again run on one background thread, and only in memory (ImageIO's default stream cache is a temp file,
 * and closing one took seconds on a player's machine, crash #1057). The render thread only uploads the result.
 */
public final class GlintPaint {
	/** The game's purple per channel, which 1.8.9 - 1.14 multiply the grey glint by. */
	private static final double[] GAME_PURPLE = {0.5, 0.25, 0.8};
	private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Arctic glint"); // i18n-ignore: a thread name
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY);
		return t;
	});

	/** Work that may fail, run on the glint thread. */
	public interface Job<T> {
		T run() throws Exception;
	}

	private GlintPaint() {}

	/** Runs {@code job} on the glint thread; the future fails with what it threw. */
	public static <T> CompletableFuture<T> submit(Job<T> job) {
		return CompletableFuture.supplyAsync(() -> {
			try {
				return job.run();
			} catch (RuntimeException e) {
				throw e;
			} catch (Exception e) {
				throw new CompletionException(e);
			}
		}, WORKER);
	}

	/** A PNG (or other ImageIO format) decoded in memory, never through a temp file. */
	public static BufferedImage decode(byte[] png) throws IOException {
		ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(png));
		// ImageIO.read closes the stream itself, except when no reader takes it.
		BufferedImage image = ImageIO.read(in);
		if (image == null) {
			in.close();
			throw new IOException("not an image"); // i18n-ignore: a log message
		}
		return image;
	}

	/** The image as PNG bytes, encoded in memory, never through a temp file. */
	public static byte[] encode(BufferedImage image) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
			if (!ImageIO.write(image, "png", out)) {
				throw new IOException("no PNG writer"); // i18n-ignore: a log message
			}
		}
		return bytes.toByteArray();
	}

	/**
	 * The same pattern with its average pixel the {@code target} color (brighter pixels go up from it, darker ones
	 * down). With {@code dividePurple} (games that multiply the glint by their purple: 1.8.9 - 1.14) the purple is
	 * divided out so the product comes out as the target, its brightness about 60% of the pick as the game's purple is.
	 */
	public static BufferedImage tint(BufferedImage image, int target, boolean dividePurple) {
		int w = image.getWidth();
		int h = image.getHeight();
		int[] argb = image.getRGB(0, 0, w, h, null, 0, w);
		double total = 0;
		for (int p : argb) {
			total += luma(p);
		}
		double mean = Math.max(1e-3, total / Math.max(1, argb.length));
		double[] scale = new double[3];
		for (int i = 0; i < 3; i++) {
			int channel = target >> (16 - 8 * i) & 0xFF;
			scale[i] = dividePurple ? 255 * Math.min(1, channel / 255.0 / GAME_PURPLE[i] * 0.6) : channel;
		}
		for (int i = 0; i < argb.length; i++) {
			int p = argb[i];
			double t = luma(p) / mean;
			argb[i] = (p & 0xFF000000) | clamp(scale[0] * t) << 16 | clamp(scale[1] * t) << 8 | clamp(scale[2] * t);
		}
		BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
		out.setRGB(0, 0, w, h, argb, 0, w);
		return out;
	}

	private static double luma(int argb) {
		return 0.299 * (argb >> 16 & 0xFF) + 0.587 * (argb >> 8 & 0xFF) + 0.114 * (argb & 0xFF);
	}

	private static int clamp(double v) {
		return (int) Math.max(0, Math.min(255, Math.round(v)));
	}
}
