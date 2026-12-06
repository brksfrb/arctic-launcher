package com.arcticlauncher.legacy;

import java.util.Arrays;
import java.util.Locale;

/**
 * Smooth frames in a real (titled, resizable) LWJGL 2 window on Windows, 1.8.9-1.12.2.
 *
 * <p>Theory, not confirmed on a player's machine: windowed OpenGL on Windows is shown by the desktop compositor (DWM), which copies the
 * window's GDI surface once per refresh ("Composed: Copy with GPU GDI" in PresentMon). Nothing
 * on that path pushes back on the game: at 200 FPS several frames land between two compositions,
 * the GPU queue fills ahead of the compositor, and what reaches the screen is an uneven pick of
 * them (dropped frames, 15-180 Hz cadence). Exclusive fullscreen flips instead and is smooth.
 *
 * <p>In a window this waits for the compositor after every presented frame (dwmapi
 * {@code DwmFlush}), so one frame is handed over per composition and the game starts the next one
 * right after it, and sets the WGL swap interval to 0 meanwhile so a driver vblank wait doesn't
 * double up with the compositor's (the same pairing GLFW used under DWM on Vista/7 and mpv's
 * {@code opengl-dwmflush=windowed}). The window frame rate then follows the refresh rate, which is
 * all a composed window can show anyway. Exclusive fullscreen is left untouched, and the player's
 * VSync setting comes back as soon as the game goes fullscreen.
 *
 * <p>Off unless asked for: {@code -Darctic.windowedPacing=dwm} or {@code finish} (glFinish after
 * each frame: keeps the GPU queue short without capping the frame rate); anything else is off.
 * DwmFlush pacing was the default once and made windowed 1% lows far worse on a player's machine
 * (200+ down to 10-20 FPS), so it stays an experiment. {@code -Darctic.windowedPacing.stats=true}
 * logs frame-interval spread every 10 seconds while a mode is on; {@code -Darctic.frameStats=true}
 * ({@link LegacyFrameStats}) is the general frame-time log.
 */
public final class LegacyWindowedPacing {
	public enum Mode {
		DWM, FINISH, OFF;

		static Mode parse(String value, boolean windows) {
			if (!windows) {
				return OFF;
			}
			if (value == null) {
				return OFF;
			}
			switch (value.trim().toLowerCase(Locale.ROOT)) {
				case "dwm": case "dwmflush": return DWM;
				case "finish": case "glfinish": return FINISH;
				default: return OFF;
			}
		}
	}

	/** The window, the GL context and the compositor; the real ones are LWJGL 2 and dwmapi. */
	public interface Host {
		/** Window shown (not minimized). */
		boolean visible();

		boolean fullscreen();

		/** The player's VSync option. */
		boolean vsyncOption();

		void setSwapInterval(int interval);

		void finish();

		/** Waits for the next composition; false when the compositor refused (composition off). */
		boolean dwmFlush();

		long nanoTime();

		void log(String message);
	}

	/** DwmFlush failing this many frames in a row (composition off, old Windows) turns pacing off. */
	static final int MAX_FAILURES = 3;
	private static final long STATS_PERIOD = 10_000_000_000L;

	private static LegacyWindowedPacing instance;
	private static boolean installed;

	private final Mode mode;
	private final Host host;
	private boolean dwmUsable = true;
	private int failures;
	/** Last swap interval set, and the vanilla state it was set against; -1 before the first frame. */
	private int appliedInterval = -1;
	private boolean appliedVsync;
	private boolean appliedFullscreen;
	private final Stats stats;

	LegacyWindowedPacing(Mode mode, Host host, boolean logStats) {
		this.mode = mode;
		this.host = host;
		this.stats = logStats ? new Stats() : null;
	}

	/** On the first frame (Fabric and Forge alike); picks the mode from the OS and {@code arctic.windowedPacing}. */
	private static void install() {
		installed = true;
		boolean windows = System.getProperty("os.name", "").startsWith("Windows");
		Mode mode = Mode.parse(System.getProperty("arctic.windowedPacing"), windows);
		if (mode == Mode.OFF) {
			return;
		}
		instance = new LegacyWindowedPacing(mode, new LwjglHost(), Boolean.getBoolean("arctic.windowedPacing.stats"));
		ArcticLegacy.LOG.info("Arctic: windowed frame pacing {}", mode.name().toLowerCase(Locale.ROOT));
	}

	/** The active mode for logs: "off" when no pacing is installed (yet). */
	static String modeName() {
		LegacyWindowedPacing pacing = instance;
		return pacing == null ? "off" : pacing.mode.name().toLowerCase(Locale.ROOT);
	}

	/** After the game presents a frame ({@code MinecraftClient.updateDisplay}). */
	public static void afterPresent() {
		if (!installed) {
			install();
		}
		LegacyWindowedPacing pacing = instance;
		if (pacing != null) {
			pacing.frame();
		}
	}

	Mode mode() {
		return mode;
	}

	boolean dwmPacing() {
		return mode == Mode.DWM && dwmUsable;
	}

	void frame() {
		boolean fullscreen = host.fullscreen();
		boolean vsync = host.vsyncOption();
		boolean windowed = !fullscreen;
		syncSwapInterval(windowed, vsync, fullscreen);
		if (!windowed || !host.visible()) {
			if (stats != null) {
				stats.reset();
			}
			return;
		}
		if (mode == Mode.FINISH) {
			host.finish();
		} else if (dwmPacing()) {
			if (host.dwmFlush()) {
				failures = 0;
			} else if (++failures >= MAX_FAILURES) {
				dwmUsable = false;
				host.log("Arctic: DwmFlush keeps failing (desktop composition off?); windowed frame pacing off");
				syncSwapInterval(windowed, vsync, fullscreen);
			}
		}
		if (stats != null) {
			String line = stats.frame(host.nanoTime());
			if (line != null) {
				host.log("Arctic: windowed pacing " + mode.name().toLowerCase(Locale.ROOT) + " " + line);
			}
		}
	}

	/**
	 * Swap interval 0 while DwmFlush paces a window, the player's VSync otherwise. Vanilla sets
	 * VSync itself when the option or fullscreen changes, so this reapplies on those changes too.
	 */
	private void syncSwapInterval(boolean windowed, boolean vsync, boolean fullscreen) {
		int wanted = windowed && dwmPacing() ? 0 : vsync ? 1 : 0;
		if (wanted == appliedInterval && vsync == appliedVsync && fullscreen == appliedFullscreen) {
			return;
		}
		host.setSwapInterval(wanted);
		appliedInterval = wanted;
		appliedVsync = vsync;
		appliedFullscreen = fullscreen;
	}

	/** Frame-interval spread over a period: mean, standard deviation, p99 and long frames. */
	static final class Stats {
		private long[] intervals = new long[1024];
		private int count;
		private long last = -1;
		private long periodStart = -1;

		void reset() {
			last = -1;
			periodStart = -1;
			count = 0;
		}

		/** Returns a log line when a period ends. */
		String frame(long now) {
			if (last >= 0) {
				if (count == intervals.length) {
					intervals = Arrays.copyOf(intervals, count * 2);
				}
				intervals[count++] = now - last;
			} else {
				periodStart = now;
			}
			last = now;
			if (now - periodStart < STATS_PERIOD || count < 2) {
				return null;
			}
			String line = summary(Arrays.copyOf(intervals, count));
			count = 0;
			periodStart = now;
			return line;
		}

		static String summary(long[] nanos) {
			long[] sorted = nanos.clone();
			Arrays.sort(sorted);
			double sum = 0;
			for (long n : sorted) {
				sum += n;
			}
			double mean = sum / sorted.length;
			double var = 0;
			for (long n : sorted) {
				var += (n - mean) * (n - mean);
			}
			double sd = Math.sqrt(var / sorted.length);
			long median = sorted[sorted.length / 2];
			long p99 = sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * 0.99) - 1)];
			int longFrames = 0;
			for (long n : sorted) {
				if (n > median * 3 / 2) {
					longFrames++;
				}
			}
			return String.format(Locale.ROOT, "frames=%d mean=%.2fms sd=%.2fms p99=%.2fms long(>1.5x median)=%d", // i18n-ignore: log line
					sorted.length, mean / 1e6, sd / 1e6, p99 / 1e6, longFrames);
		}
	}

	/** LWJGL 2 Display and dwmapi through the game's own JNA (3.4.0 on 1.8.9-1.11.2, 4.4.0 on 1.12.2). */
	private static final class LwjglHost implements Host {
		private Object dwmFlush;
		private boolean loadFailed;

		@Override
		public boolean visible() {
			return org.lwjgl.opengl.Display.isVisible();
		}

		@Override
		public boolean fullscreen() {
			return org.lwjgl.opengl.Display.isFullscreen();
		}

		@Override
		public boolean vsyncOption() {
			net.minecraft.client.MinecraftClient client = net.minecraft.client.MinecraftClient.getInstance();
			return client != null && client.options != null && client.options.vsync;
		}

		@Override
		public void setSwapInterval(int interval) {
			org.lwjgl.opengl.Display.setSwapInterval(interval);
		}

		@Override
		public void finish() {
			org.lwjgl.opengl.GL11.glFinish();
		}

		@Override
		public boolean dwmFlush() {
			if (loadFailed) {
				return false;
			}
			try {
				if (dwmFlush == null) {
					dwmFlush = com.sun.jna.NativeLibrary.getInstance("dwmapi").getFunction("DwmFlush"); // i18n-ignore: dwmapi export name
				}
				return ((com.sun.jna.Function) dwmFlush).invokeInt(new Object[0]) == 0;
			} catch (Throwable e) {
				loadFailed = true;
				ArcticLegacy.LOG.warn("Arctic: no DwmFlush ({})", e.toString());
				return false;
			}
		}

		@Override
		public long nanoTime() {
			return System.nanoTime();
		}

		@Override
		public void log(String message) {
			ArcticLegacy.LOG.info(message);
		}
	}
}
