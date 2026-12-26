package com.arcticlauncher.client.hud;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.NowPlaying;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;

/**
 * Active Music HUD ("Now Playing"): displays the currently playing song from Spotify / Windows SMTC /
 * MPRIS in either a compact Card layout (album art + title + artist + progress bar) or a wide
 * bossbar-style Bar layout.
 */
public final class NowPlayingWidget extends HudWidget {
	public static final String[] STYLES = {"mods.music.card", "mods.music.bar"};
	private static final int CARD_W = 166;
	private static final int BAR_W = 182;
	private static final int PAD = 6;
	private static final int ART_CARD = 28;
	private static final int ART_BAR = 12;
	private static final int BTN_W = 22;
	private static final int BTN_H = 16;
	private static final int BTN_GAP = 6;
	private static volatile int screenX;
	private static volatile int screenY;
	private static volatile int screenW;
	private static volatile int screenH;
	private static volatile float screenScale = 1f;
	private static volatile int lastLocalW = CARD_W;
	private static volatile int lastLocalH = 44;
	private static volatile long lastDrawnMs;

	public static void setScreenBounds(int x, int y, int w, int h, float scale) {
		screenX = x;
		screenY = y;
		screenW = w;
		screenH = h;
		screenScale = scale > 0.05f ? scale : 1f;
		lastDrawnMs = System.currentTimeMillis();
	}

	private static int buttonStartX(int localW) {
		int totalW = BTN_W * 3 + BTN_GAP * 2;
		return (localW - totalW) / 2;
	}

	private static int buttonStartY(int localH, boolean showProgress) {
		int usableH = showProgress ? (localH - 8) : localH;
		return Math.max(2, (usableH - BTN_H) / 2);
	}

	private static boolean isHoveredInChat() {
		if (!NowPlaying.chatHoverActive || System.currentTimeMillis() - lastDrawnMs > 500L) {
			return false;
		}
		double mx = NowPlaying.chatMouseX;
		double my = NowPlaying.chatMouseY;
		return mx >= screenX && mx <= screenX + screenW && my >= screenY && my <= screenY + screenH;
	}

	/** Handles left-clicks on the prev / play-pause / next buttons when ChatScreen is open. */
	public static boolean click(double mx, double my) {
		if (!NowPlaying.chatHoverActive || System.currentTimeMillis() - lastDrawnMs > 500L) {
			return false;
		}
		ClientConfig c = config();
		if (!NowPlaying.current(c).active) {
			return false;
		}
		if (mx < screenX || mx > screenX + screenW || my < screenY || my > screenY + screenH) {
			return false;
		}
		float sc = screenScale;
		double lx = (mx - screenX) / sc;
		double ly = (my - screenY) / sc;
		boolean showProgress = c == null || c.musicProgress;
		int bx = buttonStartX(lastLocalW);
		int by = buttonStartY(lastLocalH, showProgress);
		if (ly < by || ly > by + BTN_H) {
			return false;
		}
		String[] actions = {"prev", "play_pause", "next"}; // i18n-ignore
		for (int i = 0; i < 3; i++) {
			int x0 = bx + i * (BTN_W + BTN_GAP);
			if (lx >= x0 && lx <= x0 + BTN_W) {
				NowPlaying.control(actions[i], c);
				return true;
			}
		}
		return false;
	}

	private static final NowPlaying.State SAMPLE = new NowPlaying.State(
			true, false, "Midnight City", "M83", 150_000L, 243_000L, "", 0L); // i18n-ignore

	public NowPlayingWidget() {
		super("nowplaying", Lang.t("hud.now_playing"), Lang.t("hud.shows_the_song_currently_playing_from"), false, Column.LEFT);
	}

	private static ClientConfig config() {
		return ArcticClient.config();
	}

	private static NowPlaying.State state(boolean preview) {
		NowPlaying.State s = NowPlaying.current(config());
		if (s.active) {
			return s;
		}
		return preview ? SAMPLE : NowPlaying.State.INACTIVE;
	}

	@Override
	public boolean shown(boolean preview) {
		if (preview) {
			return true;
		}
		return NowPlaying.current(config()).active;
	}

	@Override
	public Object content(boolean preview) {
		// Progress bar animates smoothly every frame when playing.
		return null;
	}

	@Override
	public int width(Gfx g) {
		if (ArcticClient.hud() != null && ArcticClient.hud().inCard()) {
			return 108;
		}
		ClientConfig c = config();
		return (c != null && c.musicStyle == 1) ? BAR_W : CARD_W;
	}

	@Override
	public int height() {
		ClientConfig c = config();
		boolean bar = c != null && c.musicStyle == 1;
		boolean artist = c == null || c.musicArtist;
		boolean progress = c == null || c.musicProgress;
		boolean art = c == null || c.musicArt;
		if (bar) {
			int topH = art ? 14 : 11;
			return PAD + topH + (progress ? 7 : 0) + PAD - 2;
		}
		int textH = 10 + (artist ? 10 : 0);
		int bodyH = art ? Math.max(ART_CARD, textH) : textH;
		return PAD + bodyH + (progress ? 10 : 0) + PAD;
	}

	@Override
	public void render(Gfx g, Style s, boolean preview) {
		ClientConfig c = config();
		NowPlaying.State st = state(preview);
		if (!st.active) {
			return;
		}
		boolean bar = c != null && c.musicStyle == 1;
		boolean showArt = c == null || c.musicArt;
		boolean showArtist = c == null || c.musicArtist;
		boolean showProgress = c == null || c.musicProgress;

		int w = width(g);
		int h = height();
		int bg = s != null ? s.panel : 0xCC0D1520;
		int border = s != null ? s.border : 0x557DD3FC;
		int accent = s != null ? s.accent : 0xFF7DD3FC;
		int text = s != null ? s.text : 0xFFEAF2FA;
		int muted = s != null ? s.muted : 0xFF94A3B8;

		Draw.round(g, 0, 0, w, h, 5, bg);
		Draw.outline(g, 0, 0, w, h, 5, border);

		String texKey = showArt ? NowPlaying.artTextureKey(st) : null;
		float prog = st.progress();

		if (bar) {
			int x = PAD;
			if (showArt) {
				drawArt(g, texKey, x, PAD - 1, ART_BAR, accent, border);
				x += ART_BAR + 5;
			}
			String line = (showArtist && !st.artist.isEmpty())
					? st.title + " - " + st.artist // i18n-ignore
					: st.title;
			int avail = w - x - PAD;
			line = clip(g, line, avail);
			g.text(line, x, PAD + (showArt ? 1 : 0), text, true);
			if (showProgress) {
				int by = h - PAD - 3;
				int bw = w - PAD * 2;
				Draw.round(g, PAD, by, PAD + bw, by + 4, 2, 0x44FFFFFF);
				int fill = Math.max(prog > 0f ? 3 : 0, Math.round(bw * prog));
				if (fill > 0) {
					Draw.round(g, PAD, by, PAD + fill, by + 4, 2, accent);
				}
			}
			if (!preview) {
				lastLocalW = w;
				lastLocalH = h;
				drawHoverControls(g, w, h, showProgress, st.playing, accent, text);
			}
			return;
		}

		// Card layout
		int tx = PAD;
		if (showArt) {
			drawArt(g, texKey, PAD, PAD, ART_CARD, accent, border);
			tx += ART_CARD + 6;
		}
		int avail = w - tx - PAD;
		int ty = PAD + (showArt && !showArtist ? 9 : 2);
		g.text(clip(g, st.title, avail), tx, ty, text, true);
		if (showArtist && !st.artist.isEmpty()) {
			g.text(clip(g, st.artist, avail), tx, ty + 11, muted, false);
		}
		if (showProgress) {
			int by = h - PAD - 3;
			int bw = w - PAD * 2;
			Draw.round(g, PAD, by, PAD + bw, by + 3, 1, 0x38FFFFFF);
			int fill = Math.max(prog > 0f ? 2 : 0, Math.round(bw * prog));
			if (fill > 0) {
				Draw.round(g, PAD, by, PAD + fill, by + 3, 1, accent);
			}
		}
		if (!preview) {
			lastLocalW = w;
			lastLocalH = h;
			drawHoverControls(g, w, h, showProgress, st.playing, accent, text);
		}
	}

	private static void drawHoverControls(Gfx g, int w, int h, boolean showProgress, boolean playing, int accent, int text) {
		if (!isHoveredInChat()) {
			return;
		}
		int overlayH = showProgress ? Math.max(BTN_H + 4, h - 9) : h;
		Draw.round(g, 1, 1, w - 1, overlayH, 4, 0xCC0A111A);
		double lx = (NowPlaying.chatMouseX - screenX) / screenScale;
		double ly = (NowPlaying.chatMouseY - screenY) / screenScale;
		int bx = buttonStartX(w);
		int by = buttonStartY(h, showProgress);
		for (int i = 0; i < 3; i++) {
			int x0 = bx + i * (BTN_W + BTN_GAP);
			boolean hov = lx >= x0 && lx <= x0 + BTN_W && ly >= by && ly <= by + BTN_H;
			int bgCol = hov ? 0x557DD3FC : 0x28FFFFFF;
			int fgCol = hov ? accent : text;
			Draw.round(g, x0, by, x0 + BTN_W, by + BTN_H, 4, bgCol);
			int cx = x0 + BTN_W / 2;
			int cy = by + BTN_H / 2;
			if (i == 0) {
				g.fill(cx - 4, cy - 4, cx - 2, cy + 4, fgCol);
				drawLeftTri(g, cx - 1, cy, 4, fgCol);
			} else if (i == 1) {
				if (playing) {
					g.fill(cx - 3, cy - 4, cx - 1, cy + 4, fgCol);
					g.fill(cx + 1, cy - 4, cx + 3, cy + 4, fgCol);
				} else {
					drawRightTri(g, cx - 2, cy, 4, fgCol);
				}
			} else {
				drawRightTri(g, cx - 4, cy, 4, fgCol);
				g.fill(cx + 2, cy - 4, cx + 4, cy + 4, fgCol);
			}
		}
	}

	private static void drawRightTri(Gfx g, int x, int cy, int halfH, int color) {
		for (int dx = 0; dx < halfH + 1; dx++) {
			int h = halfH - dx;
			g.fill(x + dx, cy - h, x + dx + 1, cy + h + 1, color);
		}
	}

	private static void drawLeftTri(Gfx g, int x, int cy, int halfH, int color) {
		for (int dx = 0; dx < halfH + 1; dx++) {
			int h = dx;
			g.fill(x + dx, cy - h, x + dx + 1, cy + h + 1, color);
		}
	}

	private static void drawArt(Gfx g, String texKey, int x, int y, int size, int accent, int border) {
		if (texKey != null) {
			g.texture(texKey, x, y, size, size, 0, 0, 64, 64, 64, 64);
			Draw.outline(g, x, y, x + size, y + size, 2, border);
		} else {
			Draw.round(g, x, y, x + size, y + size, 3, 0x337DD3FC);
			Draw.outline(g, x, y, x + size, y + size, 3, border);
			Draw.centered(g, "♫", x + size / 2, y + (size - 8) / 2, accent, false); // i18n-ignore
		}
	}

	private static String clip(Gfx g, String text, int maxW) {
		if (text == null || text.isEmpty() || maxW <= 8 || g.textWidth(text) <= maxW) {
			return text == null ? "" : text;
		}
		String ell = "..."; // i18n-ignore
		int ellW = g.textWidth(ell);
		int end = text.length();
		while (end > 1 && g.textWidth(text.substring(0, end)) + ellW > maxW) {
			end--;
		}
		return text.substring(0, end) + ell;
	}
}
