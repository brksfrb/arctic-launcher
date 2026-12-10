package com.arcticlauncher.legacy;

import java.util.Locale;

/**
 * Frame-time diagnostics for LWJGL 2 games (1.8.9-1.12.2, Fabric and Forge), on with
 * {@code -Darctic.frameStats=true}. Once a second one "Arctic frameStats:" line goes to the game log:
 * frames, the longest frame, the average time per frame in each phase (game ticks, the render pass,
 * Display.update = SwapBuffers and the window's message pump, Display.sync = the FPS limiter, other),
 * the longest frame's own breakdown and how many frames took over 20 and 50 ms. The window's state
 * (fullscreen, size, focus, VSync, limit, pacing) is logged at the start and whenever it changes.
 *
 * <p>Off: each hook is one check of a constant. On: {@link System#nanoTime} around the phases and
 * no allocation per frame (only the once-a-second log line); no GL calls per frame.
 */
public final class LegacyFrameStats {
	public static final boolean ON = Boolean.getBoolean("arctic.frameStats");

	public static final int TICK = 0;
	public static final int RENDER = 1;
	public static final int UPDATE = 2;
	public static final int SYNC = 3;
	static final int OTHER = 4;
	private static final String[] NAMES = {"tick", "render", "update", "sync", "other"}; // i18n-ignore: log keys
	private static final long PERIOD = 1_000_000_000L;
	private static final long OVER_20 = 20_000_000L;
	private static final long OVER_50 = 50_000_000L;

	private static final LegacyFrameStats INSTANCE = ON ? new LegacyFrameStats() : null;
	/** The game's frame rate limit this frame (getMaxFramerate, after Dynamic FPS). */
	private static int limit;
	private static String lastState;

	final long[] started = new long[4];
	private final long[] phase = new long[4];
	private long frameStart = -1;
	private long periodStart;
	private int frames;
	private final long[] sum = new long[5];
	private long worst;
	private final long[] worstPhases = new long[5];
	private int over20;
	private int over50;

	public static void begin(int p) {
		if (ON) {
			INSTANCE.started[p] = System.nanoTime();
		}
	}

	public static void end(int p) {
		if (ON) {
			INSTANCE.stop(p, System.nanoTime());
		}
	}

	public static void limit(int value) {
		if (ON) {
			limit = value;
		}
	}

	/** At the top of each frame (runGameLoop): closes the frame before it. */
	public static void frame() {
		if (!ON) {
			return;
		}
		String line = INSTANCE.boundary(System.nanoTime());
		if (line == null) {
			return;
		}
		ArcticLegacy.LOG.info("Arctic frameStats: {} limit={} arcticResize={}", line, limit, LegacyWindowSize.takeRepairs());
		logState();
	}

	void stop(int p, long now) {
		long start = started[p];
		if (start != 0) {
			phase[p] += now - start;
			started[p] = 0;
		}
	}

	/** Returns a summary line when a period ends; {@code now} starts the next frame. */
	String boundary(long now) {
		String line = null;
		if (frameStart < 0) {
			periodStart = now;
		} else {
			long total = now - frameStart;
			long known = 0;
			for (int i = 0; i < 4; i++) {
				sum[i] += phase[i];
				known += phase[i];
			}
			long other = Math.max(0, total - known);
			sum[OTHER] += other;
			frames++;
			if (total > OVER_20) {
				over20++;
			}
			if (total > OVER_50) {
				over50++;
			}
			if (total > worst) {
				worst = total;
				System.arraycopy(phase, 0, worstPhases, 0, 4);
				worstPhases[OTHER] = other;
			}
			if (now - periodStart >= PERIOD) {
				line = summary(now - periodStart);
				periodStart = now;
				frames = 0;
				worst = 0;
				over20 = 0;
				over50 = 0;
				java.util.Arrays.fill(sum, 0);
			}
		}
		java.util.Arrays.fill(phase, 0);
		java.util.Arrays.fill(started, 0);
		frameStart = now;
		return line;
	}

	private String summary(long periodNanos) {
		int worstPhase = 0;
		for (int i = 1; i < 5; i++) {
			if (worstPhases[i] > worstPhases[worstPhase]) {
				worstPhase = i;
			}
		}
		double n = Math.max(1, frames);
		return String.format(Locale.ROOT,
				"fps=%d maxFrame=%.1fms tick=%.2f render=%.2f update=%.2f sync=%.2f other=%.2f worst=%s" // i18n-ignore: log line
						+ " [tick=%.1f render=%.1f update=%.1f sync=%.1f other=%.1f] over20ms=%d over50ms=%d", // i18n-ignore: log line
				Math.round(frames * 1e9 / periodNanos), worst / 1e6,
				sum[TICK] / n / 1e6, sum[RENDER] / n / 1e6, sum[UPDATE] / n / 1e6, sum[SYNC] / n / 1e6, sum[OTHER] / n / 1e6,
				NAMES[worstPhase], worstPhases[TICK] / 1e6, worstPhases[RENDER] / 1e6, worstPhases[UPDATE] / 1e6,
				worstPhases[SYNC] / 1e6, worstPhases[OTHER] / 1e6, over20, over50);
	}

	/** The window's state, logged when it differs from the last one logged (checked once a second). */
	private static void logState() {
		String state;
		try {
			state = state();
		} catch (Throwable e) {
			state = "unavailable (" + e + ")"; // i18n-ignore: log line
		}
		if (!state.equals(lastState)) {
			if (lastState == null) {
				ArcticLegacy.LOG.info("Arctic frameStats: java={} {} lwjgl={} os={} gl={}", // i18n-ignore: log line
						System.getProperty("java.version"), System.getProperty("java.vendor"), org.lwjgl.Sys.getVersion(),
						System.getProperty("os.version"), renderer());
			}
			lastState = state;
			ArcticLegacy.LOG.info("Arctic frameStats: window {}", state); // i18n-ignore: log line
		}
	}

	private static String renderer() {
		try {
			return org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_RENDERER) + " / "
					+ org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_VERSION);
		} catch (Throwable e) {
			return "?";
		}
	}

	private static String state() {
		net.minecraft.client.MinecraftClient mc = net.minecraft.client.MinecraftClient.getInstance();
		com.arcticlauncher.client.config.ClientConfig c = com.arcticlauncher.client.ArcticClient.config();
		org.lwjgl.opengl.DisplayMode desktop = org.lwjgl.opengl.Display.getDesktopDisplayMode();
		return String.format(Locale.ROOT,
				"fullscreen=%s size=%dx%d active=%s visible=%s vsync=%s maxFps=%d pacing=%s desktop=%dx%d@%dHz" // i18n-ignore: log line
						+ " dynamicFps=%s controller=%s replayVideo=%s", // i18n-ignore: log line
				org.lwjgl.opengl.Display.isFullscreen(), org.lwjgl.opengl.Display.getWidth(), org.lwjgl.opengl.Display.getHeight(),
				org.lwjgl.opengl.Display.isActive(), org.lwjgl.opengl.Display.isVisible(), mc.options.vsync,
				mc.options.maxFramerate, LegacyWindowedPacing.modeName(),
				desktop.getWidth(), desktop.getHeight(), desktop.getFrequency(),
				c != null && c.dynamicFps, c != null && c.controller.enabled, c != null && c.replayEnabled && c.replayVideoEnabled);
	}
}
