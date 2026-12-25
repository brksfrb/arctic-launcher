package com.arcticlauncher.client.loading;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.arcticlauncher.client.style.Style;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LoadingPainterTest {
	private static final class Counting implements LoadingTextures {
		final AtomicInteger staged = new AtomicInteger(), discarded = new AtomicInteger();

		@Override public Object stage(String name, int[] argb, int w, int h) {
			staged.incrementAndGet();
			return name;
		}

		@Override public void discard(Object picture) {
			discarded.incrementAndGet();
		}

		@Override public String publish(Object picture) {
			return (String) picture;
		}

		@Override public String stream(String name, int[] argb, int w, int h) {
			return name;
		}

		@Override public void release(String key) {}
	}

	private static int[] sky(LoadingPainter painter) throws InterruptedException {
		for (int i = 0; i < 500; i++) {
			int[] sky = painter.takeSky();
			if (sky != null) return sky;
			Thread.sleep(10);
		}
		return null;
	}

	@Test
	void theSkyGoesOnAfterTheGameHasHung() throws Exception {
		LoadingPainter painter = new LoadingPainter(new Counting(), new LoadingPalette(Style.ARCTIC));
		painter.start();
		try {
			assertNotNull(sky(painter));
			// Longer than any frame: nobody takes a picture for a while.
			Thread.sleep(3500);
			assertNotNull(sky(painter));
			assertNotNull(sky(painter));
			assertNull(painter.failure());
		} finally {
			painter.stop();
		}
	}

	@Test
	void artNobodyTookIsFreedWhenItStops() throws Exception {
		Counting textures = new Counting();
		LoadingPainter painter = new LoadingPainter(textures, new LoadingPalette(Style.AURORA));
		painter.want(640, 360);
		painter.start();
		for (int i = 0; i < 500 && textures.staged.get() < 1 + LoadingArt.RIDGES; i++) Thread.sleep(10);
		Thread.sleep(100);
		painter.stop();
		assertEquals(1 + LoadingArt.RIDGES, textures.staged.get());
		assertEquals(textures.staged.get(), textures.discarded.get());
	}
}
