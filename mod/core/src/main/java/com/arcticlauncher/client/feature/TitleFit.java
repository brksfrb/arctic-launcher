package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * Title Fixer: the render scale of the on-screen /title and subtitle so a long line fits the screen.
 *
 * <p>Vanilla draws the title at 4x and the subtitle at 2x no matter how long they are, so a long one runs
 * off both edges. Here each is shrunk (never enlarged) until it fits inside {@link #FILL} of the screen's
 * scaled width, leaving the rest as an even margin on both sides. Pure arithmetic: the version hooks give
 * it the text width their own font measured.
 */
public final class TitleFit {
	/** Vanilla's scale of the main title. */
	public static final float TITLE_SCALE = 4.0f;
	/** Vanilla's scale of the subtitle. */
	public static final float SUBTITLE_SCALE = 2.0f;
	/** Share of the screen width a line may take up (5% margin on each side). */
	public static final float FILL = 0.9f;
	/** The smallest scale handed out: a line that is still too long at this one overflows rather than vanishes. */
	public static final float MIN_SCALE = 0.5f;

	private TitleFit() {}

	/**
	 * The scale to draw a line at.
	 *
	 * @param vanilla    the game's scale for this line ({@link #TITLE_SCALE} or {@link #SUBTITLE_SCALE}); returned as is when
	 *                   it is not a usable number
	 * @param textWidth  the line's width in unscaled font pixels (from the game's font)
	 * @param screenWidth the GUI-scaled width of the screen
	 * @return {@code vanilla} if the line fits (or nothing can be worked out), else the largest scale that fits, never
	 *         below {@link #MIN_SCALE} and never above {@code vanilla}
	 */
	public static float fit(float vanilla, int textWidth, int screenWidth) {
		if (!(vanilla > 0f) || Float.isInfinite(vanilla)) {
			return vanilla;
		}
		if (textWidth <= 0 || screenWidth <= 0) {
			return vanilla;
		}
		float available = screenWidth * FILL;
		if (textWidth * vanilla <= available) {
			return vanilla;
		}
		float scale = available / textWidth;
		// A vanilla scale already under the floor is never raised to it.
		return Math.min(vanilla, Math.max(MIN_SCALE, scale));
	}

	/** {@link #fit} when Title Fixer is {@code enabled}, else exactly {@code vanilla}. */
	public static float scale(boolean enabled, float vanilla, int textWidth, int screenWidth) {
		return enabled ? fit(vanilla, textWidth, screenWidth) : vanilla;
	}

	/** True when Title Fixer is on in the player's settings (and on before the settings have loaded). */
	public static boolean enabled() {
		ClientConfig c = ArcticClient.config();
		return c == null || c.titleFixer;
	}

	/** What the version hooks call: the scale for a line with the settings applied. */
	public static float hudScale(float vanilla, int textWidth, int screenWidth) {
		return scale(enabled(), vanilla, textWidth, screenWidth);
	}
}
