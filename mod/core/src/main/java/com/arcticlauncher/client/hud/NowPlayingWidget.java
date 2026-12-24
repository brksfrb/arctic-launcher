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
