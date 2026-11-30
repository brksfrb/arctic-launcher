package com.arcticlauncher.client.hud;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Gfx;

/**
 * Rideable HUD: on a horse, donkey, mule, camel, strider and the like the game swaps your hunger bar for the
 * mount's health (and the XP bar for the jump bar on jumping mounts). This keeps your hunger and XP too.
 *
 * <p>Both are the game's own bars, drawn by the game's own code (or, where a version draws them inline, the
 * same sprites the same way), just higher up. The game's mount health and jump bar stay untouched. Hunger sits
 * on the row right above the mount's hearts (each 10 hearts is a row, so a 15-heart horse has two), where the
 * real hunger bar would be. That is the row the air bubbles use, so under water they overlap: that is why this
 * is off by default. On jumping mounts the full XP bar, with its level, moves up as a whole until it clears
 * both your hearts (and armor) and the hunger row. Mounts without a jump bar (strider, pig) keep the game's XP
 * bar where it is, so only hunger is added.
 */
public final class RideableHud {
	/** The hunger bar's right edge, right of the screen's middle. */
	private static final int RIGHT = 91;
	/** The status rows (hearts, hunger, mount hearts) start this far above the screen's bottom. */
	private static final int ABOVE_BOTTOM = 39;
	private static final int ROW = 10;
	/** The game's XP bar starts this far above the screen's bottom, 5 pixels tall, its level 6 pixels higher. */
	private static final int XP_ABOVE_BOTTOM = 29;
	/** The XP bar's height plus the one-pixel gap the game leaves between it and the hearts. */
	private static final int XP_CLEARANCE = 6;

	private RideableHud() {}

	/** Whether to add the hunger bar: the setting is on and the game hides it for this mount. */
	public static boolean showHunger(boolean enabled, float[] bars) {
		return enabled && bars != null && bars.length >= 4;
	}

	/** Whether to add the XP bar: as hunger, and the game also swapped the XP bar for the jump bar. */
	public static boolean showXp(boolean enabled, float[] bars) {
		return showHunger(enabled, bars) && bars[1] >= 0.5f;
	}

	/** Rows of hearts the game draws for a mount: (max health + 0.5) / 2 hearts, at most 30, 10 per row. */
	public static int mountRows(float maxHealth) {
		int hearts = Math.min(30, (int) (Math.max(0f, maxHealth) + 0.5f) / 2);
		return (hearts + 9) / 10;
	}

	/** Pixels above the screen's bottom where the hunger icons start: just over the mount's heart rows. */
	public static int hungerAbove(float maxHealth) {
		return ABOVE_BOTTOM + mountRows(maxHealth) * ROW;
	}

	/**
	 * Pixels above the screen's bottom where your own hearts (or your armor, above them) start, laid out as the
	 * game does: one row per 10 hearts of max health plus absorption, rows squeezed closer as they add up.
	 */
	public static int playerAbove(float healthAndAbsorption, int armor) {
		int rows = Math.max(1, (int) Math.ceil(Math.max(0f, healthAndAbsorption) / 2f / 10f));
		int rowHeight = Math.max(10 - (rows - 2), 3);
		return ABOVE_BOTTOM + (rows - 1) * rowHeight + (armor > 0 ? ROW : 0);
	}

	/** How many pixels the game's XP bar (and level) moves up: until it sits right above both columns of icons. */
	public static int xpShift(float[] bars) {
		int clear = Math.max(hungerAbove(bars[0]), playerAbove(bars[2], (int) bars[3]));
		return clear + XP_CLEARANCE - XP_ABOVE_BOTTOM;
	}

	/**
	 * Whether Rideable HUD draws the XP bar (and level) higher up this frame. The versions that also draw the
	 * level over the jump bar (1.21.6 and newer) skip that one then, so the level moves with its bar.
	 */
	public static boolean movesXp() {
		ClientConfig c = ArcticClient.config();
		Platform p = ArcticClient.platform();
		return c != null && p != null && c.keepBarsWhileRiding && com.arcticlauncher.client.replay.Replays.viewer() == null
				&& p.inWorld() && !p.hudHidden() && showXp(true, p.mountedBars());
	}

	public static void render(Gfx g, Platform platform, boolean saturation) {
		float[] bars = platform.mountedBars();
		if (!showHunger(true, bars)) {
			return;
		}
		int top = g.height() - hungerAbove(bars[0]);
		if (platform.vanillaFood(g, top, g.width() / 2 + RIGHT) && saturation) {
			SaturationBar.renderAt(g, platform, top);
		}
		if (showXp(true, bars)) {
			platform.vanillaXp(g, xpShift(bars));
		}
	}
}
