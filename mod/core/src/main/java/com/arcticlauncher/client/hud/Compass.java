package com.arcticlauncher.client.hud;

import java.util.Arrays;
import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.waypoints.Waypoint;

import com.arcticlauncher.client.Lang;
/**
 * A compass strip: the directions ahead of you, and your waypoints as
 * dots with their distance. The middle is where you look.
 */
final class Compass extends HudWidget {
	private static final int WIDTH = 180;
	/** Just the directions; the row of waypoints below makes it taller. */
	private static final int HEIGHT = 13;
	private static final int WITH_WAYPOINTS = 24;
	/** Degrees shown to each side of the middle. */
	private static final double HALF_VIEW = 90;
	private static final String[] NAMES = {"S", "SW", "W", "NW", "N", "NE", "E", "SE"};
	private static final int DOT = 3;
	private static final int EDGE = 6;

	Compass() {
		super("compass", Lang.t("hud.compass"), Lang.t("hud.directions_ahead_with_your_waypoints_and_how"), false, Column.LEFT);
	}

	@Override
	public int width(Gfx g) {
		return WIDTH;
	}

	@Override
	public int height() {
		return ArcticClient.hud().previewing() || anyShown() ? WITH_WAYPOINTS : HEIGHT;
	}

	/** Waypoints to show here (else the strip has no second row). */
	private static boolean anyShown() {
		if (ArcticClient.platform().position() == null) {
			return false;
		}
		for (Waypoint w : ArcticClient.waypoints().here(ArcticClient.platform())) {
			if (w.shown) {
				return true;
			}
		}
		return false;
	}

	private long lastContentHash;
	private Long lastContentKey;

	@Override
	public Object content(boolean preview) {
		if (look.chroma) {
			return null;
		}
		double[] p = ArcticClient.platform() == null ? null : ArcticClient.platform().position();
		double yaw = p == null ? 180.0 : p[3];
		long qYaw = Math.round((((yaw % 360.0) + 360.0) % 360.0) * 2.0);
		long h = 0x9E3779B97F4A7C15L;
		h = h * 31L + qYaw;
		h = h * 31L + (preview ? 1 : 0);
		h = h * 31L + (ArcticClient.config() == null ? 0 : ArcticClient.config().compassPointer);
		if (!preview && p != null) {
			List<Waypoint> list = ArcticClient.waypoints().here(ArcticClient.platform());
			if (!list.isEmpty()) {
				h = h * 31L + Math.round(p[0]);
				h = h * 31L + Math.round(p[2]);
				for (int i = 0, n = list.size(); i < n; i++) {
					Waypoint w = list.get(i);
					if (w.shown) {
						h = h * 31L + w.x;
						h = h * 31L + w.z;
						h = h * 31L + w.color;
					}
				}
			}
		}
		if (lastContentKey == null || lastContentHash != h) {
			lastContentHash = h;
			lastContentKey = Long.valueOf(h);
		}
		return lastContentKey;
	}

	@Override
	public void render(Gfx g, Style s, boolean preview) {
		panel(g, s, 0, 0, WIDTH, height());
		double[] p = ArcticClient.platform().position();
		double yaw = p == null ? 180 : p[3];
		int mid = WIDTH / 2;
		for (int i = 0; i < NAMES.length; i++) {
			int x = xFor(i * 45.0, yaw);
			if (x >= 0) {
				boolean main = i % 2 == 0;
				String name = NAMES[i];
				Draw.centered(g, name, x, 3, main ? text() : muted(), shadow());
			}
		}
		int pointer = ArcticClient.config().compassPointer;
		g.fill(mid, 1, mid + 1, 3, pointer != 0 ? pointer : accent());
		List<Waypoint> list = preview || p == null ? samples() : ArcticClient.waypoints().here(ArcticClient.platform());
		double px = preview || p == null ? 0 : p[0];
		double pz = preview || p == null ? 0 : p[2];
		// Nearest first: it gets its label; ones that would overlap show just their dot.
		final double fx = px;
		final double fz = pz;
		if (list.isEmpty()) {
			return;
		}
		List<Waypoint> sorted = new java.util.ArrayList<Waypoint>(list);
		sorted.sort((a, b) -> Double.compare(a.distance(fx, fz), b.distance(fx, fz)));
		List<int[]> taken = new java.util.ArrayList<int[]>();
		for (Waypoint w : sorted) {
			if (!w.shown) {
				continue;
			}
			int x = xFor(w.yawFrom(px, pz), yaw);
			if (x < 0) {
				continue;
			}
			Draw.round(g, x - DOT, 13, x + DOT, 13 + DOT * 2, DOT, w.color);
			int d = (int) Math.round(w.distance(px, pz));
			String label = d < 1000 ? d + "m" : Num.fixed(d / 1000.0, 1) + "k";
			int from = x + DOT + 2;
			int to = from + g.textWidth(label);
			boolean free = to <= WIDTH;
			for (int[] t : taken) {
				free &= to < t[0] || from > t[1];
			}
			if (free) {
				g.text(label, from, 13, w.color, shadow());
				taken.add(new int[] {x - DOT, to});
			}
		}
	}

	/** X on the strip for a direction, or -1 when it's behind you. */
	private static int xFor(double angle, double yaw) {
		double diff = ((angle - yaw) % 360 + 540) % 360 - 180;
		if (Math.abs(diff) > HALF_VIEW) {
			return -1;
		}
		int x = (int) Math.round(WIDTH / 2.0 + diff / HALF_VIEW * (WIDTH / 2.0 - EDGE));
		return Math.max(EDGE, Math.min(WIDTH - EDGE, x));
	}

	private static List<Waypoint> samples() {
		Waypoint home = new Waypoint();
		home.name = Lang.t("hud.home");
		home.x = -40;
		home.z = 120;
		Waypoint mine = new Waypoint();
		mine.name = Lang.t("hud.mine");
		mine.x = 300;
		mine.z = 200;
		mine.color = 0xFFFDE047;
		return Arrays.asList(home, mine);
	}
}
