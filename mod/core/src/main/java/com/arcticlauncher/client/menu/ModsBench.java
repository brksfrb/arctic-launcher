package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.gfx.Gfx;

/**
 * Development measurement, only with {@code -Darctic.modsbench=true}: opens the Mods screen on the All page
 * a few seconds after start, times its frames (the whole frame, and Arctic's drawing of the page on the
 * game thread) and writes the result to {@code modsbench.txt} in the game folder, then quits.
 */
public final class ModsBench {
	private static final boolean ON = Boolean.getBoolean("arctic.modsbench");
	private static final int WARMUP = 120;
	private static final int FRAMES = 600;
	private static int ticks;
	private static boolean opened;
	private static int frame;
	private static long lastEnd;
	private static final long[] DRAW = new long[FRAMES];
	private static final long[] WALL = new long[FRAMES];

	private ModsBench() {}

	/** Each client tick. */
	public static void tick(com.arcticlauncher.client.Platform platform) {
		if (ON && !opened && ++ticks == 200) {
			opened = true;
			platform.openPage(new ModsScreen());
		}
	}

	static boolean active() {
		return ON && opened;
	}

	/** Around the page's drawing. */
	static void render(ModsScreen page, Gfx g, int mx, int my, Runnable draw) {
		long t0 = System.nanoTime();
		draw.run();
		long t1 = System.nanoTime();
		int i = frame++ - WARMUP;
		if (i >= 0 && i < FRAMES) {
			DRAW[i] = t1 - t0;
			WALL[i] = lastEnd == 0 ? 0 : t1 - lastEnd;
		}
		lastEnd = t1;
		if (i == FRAMES) {
			finish(page);
		}
	}

	private static void finish(ModsScreen page) {
		String text = String.format("modsbench cards=%d frames=%d draw-ms avg=%.3f median=%.3f p95=%.3f  frame-ms avg=%.3f median=%.3f p95=%.3f%n", // i18n-ignore: dev bench output
				page.cardCount(), FRAMES, avg(DRAW), pct(DRAW, 0.5), pct(DRAW, 0.95), avg(WALL), pct(WALL, 0.5), pct(WALL, 0.95));
		try {
			java.nio.file.Files.write(java.nio.file.Paths.get("modsbench.txt"), text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (java.io.IOException e) {
			// The log below has it.
		}
		System.out.println(text);
		Runtime.getRuntime().halt(0);
	}

	private static double avg(long[] v) {
		double sum = 0;
		for (long x : v) {
			sum += x;
		}
		return sum / v.length / 1e6;
	}

	private static double pct(long[] v, double p) {
		long[] c = v.clone();
		java.util.Arrays.sort(c);
		return c[(int) Math.min(c.length - 1, Math.round(p * (c.length - 1)))] / 1e6;
	}
}
