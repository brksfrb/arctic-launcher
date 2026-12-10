package com.arcticlauncher.client.hud;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Page;

/** North-up, pannable view of the HUD minimap's terrain grid. */
public final class FullscreenMap extends Page {
	private static final int HEADER = 20;
	private static final int FOOTER = 18;
	private static final int BACKGROUND = 0xFF0A1422;
	private static final int GRID = MinimapView.GRID;

	private final MinimapView view;
	private final String binding;
	private final int[] terrain = new int[GRID * GRID];
	private int uploadedVersion = -1;
	private String texture;
	private double centerX;
	private double centerZ;
	private double zoom = 1;
	private boolean dragging;
	private double dragX;
	private double dragY;

	FullscreenMap(MinimapView view, double[] position, String binding) {
		this.view = view;
		this.binding = binding;
		centerX = position[0];
		centerZ = position[2];
	}

	public static boolean matches(String binding, String key) {
		return binding != null && binding.startsWith("key.keyboard.") && !binding.endsWith(".unknown")
				&& binding.equals(key);
	}

	@Override
	protected void build() {
		dragging = false;
	}

	@Override
	public boolean ownBackground() {
		return false;
	}

	@Override
	public boolean dimWorld() {
		return false;
	}

	@Override
	public boolean pausesGame() {
		return false;
	}

	@Override
	protected boolean animatesIn() {
		return false;
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		Platform platform = ArcticClient.platform();
		double[] position = platform.position();
		g.fill(0, 0, width, height, BACKGROUND);
		if (position == null || height <= HEADER + FOOTER) {
			return;
		}

		view.update(platform::mapColumns, position[0], position[2], System.nanoTime());
		if (texture == null || uploadedVersion != view.gridVersion()) {
			view.copyTerrain(terrain);
			texture = platform.fullscreenMapPixels(terrain, GRID);
			uploadedVersion = view.gridVersion();
		}
		g.scissor(0, HEADER, width, height - FOOTER);
		g.fill(0, HEADER, width, height - FOOTER, MinimapView.UNLOADED);
		if (texture != null) {
			g.push();
			g.translate((float) screenX(view.gridX()), (float) screenY(view.gridZ()));
			g.scale((float) scale());
			g.texture(texture, 0, 0, GRID, GRID, 0, 0, GRID, GRID, GRID, GRID);
			g.pop();
		}
		drawPlayer(g, s, position);
		g.endScissor();

		g.fill(0, HEADER - 1, width, HEADER, s.border);
		g.fill(0, height - FOOTER, width, height - FOOTER + 1, s.border);
		String coords = Lang.t("mods.fullscreen_map_position", MinimapView.floor(position[0]),
				MinimapView.floor(position[1]), MinimapView.floor(position[2]));
		Draw.centered(g, coords, width / 2, 6, s.text, true);
		g.text("N", 8, 6, s.accent, true); // i18n-ignore
		String hint = Lang.t("mods.fullscreen_map_controls", platform.keyLabel(binding));
		Draw.centered(g, Draw.fitCentered(g, hint, width - 12, width / 2, height - 12),
				width / 2, height - 12, s.text, true);
	}

	private void drawPlayer(Gfx g, Style s, double[] position) {
		double x = screenX(position[0]);
		double y = screenY(position[2]);
		if (x < -10 || x > width + 10 || y < HEADER - 10 || y > height - FOOTER + 10) {
			return;
		}
		g.push();
		g.translate((float) x, (float) y);
		g.rotate((float) Math.toDegrees(MinimapView.screenAngle(position[3], false, 0)));
		for (int row = -8; row <= 5; row++) {
			int half = (row + 8) / 2;
			g.fill(-half - 1, row, half + 2, row + 1, 0xFF000000);
		}
		for (int row = -6; row <= 4; row++) {
			int half = (row + 6) / 2;
			g.fill(-half, row, half + 1, row + 1, s.accent);
		}
		g.pop();
	}

	private double scale() {
		return Math.max(1, Math.min(width, height - HEADER - FOOTER)) * zoom / GRID;
	}

	private double mapMiddleY() {
		return (HEADER + height - FOOTER) / 2.0;
	}

	double screenX(double x) {
		return width / 2.0 + (x - centerX) * scale();
	}

	double screenY(double z) {
		return mapMiddleY() + (z - centerZ) * scale();
	}

	@Override
	public boolean mouseClicked(double x, double y, int button) {
		if (button != Keys.MOUSE_LEFT || y < HEADER || y >= height - FOOTER) {
			return false;
		}
		dragging = true;
		dragX = x;
		dragY = y;
		return true;
	}

	@Override
	public boolean mouseDragged(double x, double y, int button) {
		if (!dragging || button != Keys.MOUSE_LEFT) {
			return false;
		}
		centerX -= (x - dragX) / scale();
		centerZ -= (y - dragY) / scale();
		dragX = x;
		dragY = y;
		return true;
	}

	@Override
	public boolean mouseReleased(double x, double y, int button) {
		if (button != Keys.MOUSE_LEFT || !dragging) {
			return false;
		}
		dragging = false;
		return true;
	}

	@Override
	public boolean mouseScrolled(double x, double y, double amount) {
		if (amount == 0 || !Double.isFinite(amount) || y < HEADER || y >= height - FOOTER) {
			return false;
		}
		double oldScale = scale();
		zoom = Math.max(0.5, Math.min(8, zoom * Math.pow(1.25, amount)));
		double shift = 1 / oldScale - 1 / scale();
		centerX += (x - width / 2.0) * shift;
		centerZ += (y - mapMiddleY()) * shift;
		return true;
	}

	@Override
	public boolean keyPressed(int key, int nativeKey) {
		if (key == Keys.ESCAPE || matches(binding, ArcticClient.platform().keyName(nativeKey))) {
			close();
			return true;
		}
		return false;
	}
}
