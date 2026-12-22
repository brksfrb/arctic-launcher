package com.arcticlauncher.mod;

import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.awt.font.LineMetrics;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

import com.arcticlauncher.client.Lang;
/**
 * Inter's line box, measured from the font file (ascent, descent and leading) at the same em the
 * chat font is drawn at. Chat used to space lines by a hardcoded 9 while the letters are this tall.
 */
public final class FancyFontMetrics {
	/** Em size in GUI pixels, the {@code size} in the smooth-font pack. */
	public static final float EM = 8.5f;
	private static final String FILE = "/resourcepacks/smooth_font/assets/arctic/font/inter.ttf";
	/** Vanilla's line, used until the measurement is ready and whenever it fails. */
	private static final int VANILLA = 9;
	private static volatile int line = -1;
	private static final AtomicBoolean STARTED = new AtomicBoolean();

	private FancyFontMetrics() {}

	/**
	 * Measures on a background daemon thread. The first use of java.awt fonts loads the native font
	 * library, which took several seconds on some machines and froze the render thread when it ran there.
	 * Safe to call more than once.
	 */
	public static void prewarm() {
		if (!STARTED.compareAndSet(false, true)) {
			return;
		}
		try {
			Thread thread = new Thread(() -> line = measure(), "Arctic font metrics");
			thread.setDaemon(true);
			thread.setPriority(Thread.MIN_PRIORITY);
			thread.start();
		} catch (Throwable t) {
			line = VANILLA;
		}
	}

	/**
	 * Whole GUI pixels from one line's top to the next, at least the vanilla 9. Never blocks: until the
	 * background measurement has finished (started at mod init, so normally long before chat draws) it is 9.
	 */
	public static int lineHeight() {
		int value = line;
		if (value >= 0) {
			return value;
		}
		prewarm();
		return VANILLA;
	}

	private static int measure() {
		try (InputStream in = FancyFontMetrics.class.getResourceAsStream(FILE)) {
			if (in == null) {
				return VANILLA;
			}
			Font font = Font.createFont(Font.TRUETYPE_FONT, in).deriveFont(EM);
			LineMetrics metrics = font.getLineMetrics("Agjpq[]|", new FontRenderContext(null, true, true)); // i18n-ignore
			return Math.max(VANILLA, Math.round(metrics.getHeight()));
		} catch (Exception e) {
			return VANILLA;
		}
	}
}
