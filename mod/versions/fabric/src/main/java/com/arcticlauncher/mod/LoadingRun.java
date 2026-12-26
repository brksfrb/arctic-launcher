//#if MC >= 1.18
package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.loading.LoadingClock;
import com.arcticlauncher.client.loading.LoadingScene;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.mod.compat.KeyCodes;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Arctic's loading screen on one loading overlay ({@code LoadingOverlayMixin}), from its first frame to its
 * last: the game's own red screen is never drawn in between, not even if this one fails.
 */
public final class LoadingRun {
	/** Set by ReloadSliceMixin when main-thread reload tasks yielded after the per-frame budget. */
	public static volatile boolean yieldedReloadTasks;

	private static volatile boolean overlayActive;

	/** True while Arctic LoadingOverlay is currently active (startup or resource-pack reload). */
	public static boolean isOverlayActive() {
		return overlayActive;
	}

	private final int night;
	private final long shownAt = System.nanoTime();
	private final long hold = LoadingClock.hold();
	private LoadingScene scene;
	private GfxImpl gfx;

	private LoadingRun(Style style) {
		overlayActive = true;
		night = LoadingScene.night(style);
		try {
			scene = new LoadingScene(style, LoadingPixels.INSTANCE);
		} catch (Throwable e) {
			failed(e);
		}
	}

	/** Arctic's screen for a new overlay, or null when it is switched off. */
	public static LoadingRun begin() {
		com.arcticlauncher.client.config.ClientConfig config = ArcticClient.config();
		if (config != null && !config.arcticLoadingScreen) {
			return null;
		}
		return new LoadingRun(config == null ? Style.ARCTIC : ArcticClient.style());
	}

	/** Everything is loaded: may the fade out start? {@code sinceIn} is how long the fade in has been going. */
	public boolean mayLeave(boolean fadeIn, long sinceIn) {
		return LoadingClock.mayLeave(fadeIn, sinceIn, (System.nanoTime() - shownAt) / 1_000_000L, hold);
	}

	/**
	 * One frame over what is there already. When this is not see-through it covers every pixel, so nothing
	 * behind it can show.
	 */
	public void draw(GuiGraphicsExtractor g, float progress, float alpha, boolean leaving) {
		Minecraft mc = Minecraft.getInstance();
		Window window = mc.getWindow();
		int width = window.getWidth(), height = window.getHeight();
		if (gfx == null) {
			gfx = new GfxImpl(g);
		} else {
			gfx.bind(g);
		}
		if (alpha >= 1f) {
			gfx.fill(0, 0, gfx.width(), gfx.height(), night);
		}
		//#if MC < 1.21.5
		// Text and items drawn just before may have left either of these off.
		com.mojang.blaze3d.systems.RenderSystem.enableBlend();
		com.mojang.blaze3d.systems.RenderSystem.defaultBlendFunc();
		//#endif
		if (scene != null) {
			try {
				//#if MC >= 26.4
				double scale = window.getGuiScale();
				double x = mc.mouseHandler.getScaledXPos(window) * scale, y = mc.mouseHandler.getScaledYPos(window) * scale;
				//#else
				double x = mc.mouseHandler.xpos() * width / Math.max(1, window.getScreenWidth());
				double y = mc.mouseHandler.ypos() * height / Math.max(1, window.getScreenHeight());
				//#endif
				boolean busy = yieldedReloadTasks;
				yieldedReloadTasks = false;
				scene.draw(gfx, width, height, x, y, Compat.mouseHeld(KeyCodes.MOUSE_LEFT), progress, leaving, alpha, busy);
				return;
			} catch (Throwable e) {
				failed(e);
			}
		}
		plain(progress, alpha);
	}

	/** Without the scene: the night color and a plain bar. */
	private void plain(float progress, float alpha) {
		int w = gfx.width(), h = gfx.height(), half = Math.min(120, w / 3), y = h * 7 / 10;
		int veil = Math.round(alpha * 255f) << 24;
		gfx.fill(0, 0, w, h, veil | night & 0xFFFFFF);
		gfx.fill(w / 2 - half, y, w / 2 + half, y + 4, veil | 0x22354D);
		gfx.fill(w / 2 - half, y, w / 2 - half + Math.round(2 * half * Math.max(0f, Math.min(1f, progress))), y + 4, veil | 0x7DD3FC);
	}

	/**
	 * Before 1.21.5 the clear color stays set until something else changes it. The game's overlay leaves it red,
	 * and up to 1.20 the title screen then fades in over that; here it is the night's.
	 */
	public void clearColor() {
		//#if MC < 1.21.5
		com.mojang.blaze3d.platform.GlStateManager._clearColor((night >> 16 & 255) / 255f, (night >> 8 & 255) / 255f, (night & 255) / 255f, 1f);
		//#endif
	}

	/** The overlay is gone. */
	public void end() {
		overlayActive = false;
		yieldedReloadTasks = false;
		LoadingScene ending = scene;
		scene = null;
		if (ending != null) {
			try {
				ending.close();
			} catch (Throwable e) {
				ArcticMod.LOG.warn("Arctic loading screen: {}", e.toString());
			}
		}
	}

	private void failed(Throwable e) {
		ArcticMod.LOG.warn("Arctic loading screen: drawing the plain one", e);
		end();
	}
}
//#endif
