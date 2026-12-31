package com.arcticlauncher.client.hud;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * Bedrock-style Paper Doll HUD widget: renders a live mini 3D model of the local player
 * mirroring their movement, armor, held items, and cosmetics in the corner of the screen.
 */
public final class PaperDollWidget extends HudWidget {
	private static final int WIDTH = 56;
	private static final int HEIGHT = 76;
	private static final int BASE_SCALE = 28;
	private static final long IDLE_HIDE_MS = 1500L;

	private long lastActiveMs;

	public PaperDollWidget() {
		super("paperdoll", Lang.t("hud.paperdoll"), Lang.t("hud.paperdoll_description"), false, Column.LEFT);
	}

	@Override
	public int width(Gfx g) {
		return WIDTH;
	}

	@Override
	public int height() {
		return HEIGHT;
	}

	@Override
	public boolean shown(boolean preview) {
		if (preview) {
			return true;
		}
		Platform p = ArcticClient.platform();
		if (p == null || !p.inWorld()) {
			return false;
		}
		ClientConfig c = ArcticClient.config();
		if (c != null && c.paperDollOnlyMoving) {
			long now = System.currentTimeMillis();
			if (p.localMoving()) {
				lastActiveMs = now;
				return true;
			}
			return lastActiveMs > 0L && (now - lastActiveMs) < IDLE_HIDE_MS;
		}
		return true;
	}

	@Override
	public void render(Gfx g, Style s, boolean preview) {
		panel(g, s, 0, 0, WIDTH, HEIGHT);
		Platform p = ArcticClient.platform();
		if (preview && (p == null || !p.inWorld())) {
			Draw.centered(g, name, WIDTH / 2, HEIGHT / 2 - 4, muted(), shadow());
		}
	}

	/**
	 * Draw the 3D player model in screen coordinates (identity pose) so InventoryScreen /
	 * EntityPortraitWidget scissor boxes align accurately across Minecraft 1.7.10 through 26.4.
	 */
	void renderModel(Gfx g, int rx, int ry, int rw, int rh, float scale) {
		Platform p = ArcticClient.platform();
		if (p == null || !p.inWorld()) {
			return;
		}
		float safeScale = scale > 0.05f ? scale : 1f;
		int modelScale = Math.max(10, Math.round(BASE_SCALE * safeScale));
		boolean onLeft = (rx + rw / 2) < (g.width() / 2);
		int lookOffset = Math.round(32f * safeScale);
		int lookX = onLeft ? (rx + rw + lookOffset) : (rx - lookOffset);
		int lookY = ry + Math.round(rh * 0.30f);
		g.player(rx, ry, rx + rw, ry + rh, modelScale, lookX, lookY);
	}
}
