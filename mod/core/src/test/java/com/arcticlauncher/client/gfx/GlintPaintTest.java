package com.arcticlauncher.client.gfx;

import java.awt.image.BufferedImage;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GlintPaintTest {
	private static BufferedImage pattern() {
		BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < 8; y++) {
			for (int x = 0; x < 8; x++) {
				int v = 40 + 20 * ((x + y) % 8);
				image.setRGB(x, y, 0xFF000000 | v << 16 | v << 8 | v);
			}
		}
		return image;
	}

	@Test
	void roundTripsInMemory() throws Exception {
		BufferedImage image = pattern();
		BufferedImage back = GlintPaint.decode(GlintPaint.encode(image));
		assertArrayEquals(image.getRGB(0, 0, 8, 8, null, 0, 8), back.getRGB(0, 0, 8, 8, null, 0, 8));
	}

	@Test
	void notAnImageFails() {
		assertThrows(java.io.IOException.class, () -> GlintPaint.decode(new byte[] {1, 2, 3}));
	}

	@Test
	void averageBecomesTheTarget() {
		BufferedImage out = GlintPaint.tint(pattern(), 0x335577, false);
		long r = 0, g = 0, b = 0;
		for (int p : out.getRGB(0, 0, 8, 8, null, 0, 8)) {
			r += p >> 16 & 0xFF;
			g += p >> 8 & 0xFF;
			b += p & 0xFF;
		}
		assertEquals(0x33, r / 64.0, 2);
		assertEquals(0x55, g / 64.0, 2);
		assertEquals(0x77, b / 64.0, 2);
	}

	@Test
	void purpleIsDividedOutForOldGames() {
		// A flat grey pixel is at the mean: the result is 255 * min(1, c / 255 / purple * 0.6) per channel.
		BufferedImage flat = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
		flat.setRGB(0, 0, 0xFF808080);
		int p = GlintPaint.tint(flat, 0x204060, true).getRGB(0, 0);
		assertEquals(Math.round(255 * Math.min(1, 0x20 / 255.0 / 0.5 * 0.6)), p >> 16 & 0xFF);
		assertEquals(Math.round(255 * Math.min(1, 0x40 / 255.0 / 0.25 * 0.6)), p >> 8 & 0xFF);
		assertEquals(Math.round(255 * Math.min(1, 0x60 / 255.0 / 0.8 * 0.6)), p & 0xFF);
	}

	@Test
	void runsOffTheCallingThreadAndReportsFailures() throws Exception {
		Thread caller = Thread.currentThread();
		CompletableFuture<Thread> ran = GlintPaint.submit(Thread::currentThread);
		Thread worker = ran.get(10, TimeUnit.SECONDS);
		assertNotSame(caller, worker);
		assertTrue(worker.isDaemon());
		CompletableFuture<Object> failed = GlintPaint.submit(() -> {
			throw new java.io.IOException("bad");
		});
		CompletionException e = assertThrows(CompletionException.class, failed::join);
		assertTrue(e.getCause() instanceof java.io.IOException);
	}
}
