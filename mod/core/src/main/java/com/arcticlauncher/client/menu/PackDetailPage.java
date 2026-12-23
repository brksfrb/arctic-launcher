package com.arcticlauncher.client.menu;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.packs.MarkdownText;
import com.arcticlauncher.client.packs.PackBrowser;
import com.arcticlauncher.client.packs.PackIcons;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Hints;
import com.arcticlauncher.client.ui.Label;
import com.arcticlauncher.client.ui.Scroll;
import com.arcticlauncher.client.ui.Widget;

/**
 * A Modrinth pack's own page in the Packs &amp; Shaders tab: picture and
 * summary, gallery, description and versions (each with its Install button).
 * Everything is placed before it goes into the scroll box.
 */
final class PackDetailPage {
	private static final int BTN_H = 16;
	private static final int GAP = 4;
	private static final int LINE = 10;
	private static final int ICON = 40;
	private static final int ACTION_W = 66;
	private static final int VERSION_H = 26;

	private PackDetailPage() {}

	/** Back button, name and Install in a fixed header; returns where the scroll box starts. */
	static int header(Host host, int x, int y, int w, PackBrowser.Pack pack, Button install, Runnable back) {
		host.add(new Button(Lang.t("looks.packs.back"), back)).bounds(x, y, 60, BTN_H);
		host.add(new Label(pack.title, Label.Kind.SECTION)).bounds(x + 60 + GAP * 2, y, w - 60 - ACTION_W - GAP * 3, BTN_H);
		host.add(install).bounds(x + w - ACTION_W, y, ACTION_W, BTN_H);
		return y + BTN_H + GAP * 2;
	}

	/** The scrolling part; {@code g} measures text for wrapping, {@code install} makes a version's button. */
	static void content(Host host, Scroll scroll, int x, int top, int w, Gfx g, PackBrowser browser, PackBrowser.Pack pack,
			java.util.function.Function<PackBrowser.Version, Button> install) {
		int rowW = w - 8;
		int y = top;
		PackBrowser.Detail d = browser.detail();
		String problem = browser.detailError();
		if (d == null) {
			String text = problem != null ? problem : Lang.t("looks.loading");
			y = text(host, scroll, g, x, y, rowW, text, Kind.MUTED);
			scroll.settle();
			return;
		}
		final PackIcons icons = ArcticClient.packIcons();
		final String iconUrl = d.iconUrl.isEmpty() ? pack.iconUrl : d.iconUrl;
		StringBuilder meta = new StringBuilder(Lang.t("looks.gallery_by_author", pack.author));
		meta.append(" · ").append(PacksTab.downloads(d.downloads));
		for (String c : d.categories) {
			meta.append(" · ").append(capitalise(c));
		}
		ImageBox icon = new ImageBox(() -> icons.remote(iconUrl), pack.title);
		put(host, scroll, icon, x, y, ICON, ICON);
		int textX = x + ICON + 8;
		int blockEnd = text(host, scroll, g, textX, y, rowW - ICON - 8, meta.toString(), Kind.MUTED);
		blockEnd = text(host, scroll, g, textX, blockEnd, rowW - ICON - 8, pack.description, Kind.PLAIN);
		y = Math.max(y + ICON, blockEnd) + GAP * 2;

		if (!d.gallery.isEmpty()) {
			y = section(host, scroll, Lang.t("looks.packs.gallery"), x, y, rowW);
			int cols = rowW >= 320 ? 2 : 1;
			int cw = (rowW - (cols - 1) * GAP) / cols;
			int ch = cw * 9 / 16;
			for (int i = 0; i < d.gallery.size(); i++) {
				final PackBrowser.Shot shot = d.gallery.get(i);
				put(host, scroll, new GalleryBox(icons, shot.url, shot.thumb), x + (i % cols) * (cw + GAP), y + (i / cols) * (ch + GAP), cw, ch);
			}
			y += (d.gallery.size() + cols - 1) / cols * (ch + GAP) + GAP;
		}

		y = section(host, scroll, Lang.t("looks.packs.description"), x, y, rowW);
		List<MarkdownText.Block> blocks = MarkdownText.parse(d.body);
		if (blocks.isEmpty()) {
			y = text(host, scroll, g, x, y, rowW, Lang.t("looks.packs.no_description"), Kind.MUTED);
		}
		for (MarkdownText.Block b : blocks) {
			int before = y;
			if (b.kind == MarkdownText.Kind.HEADING) {
				y = text(host, scroll, g, x, y + GAP, rowW, b.text, Kind.HEADING);
			} else if (b.kind == MarkdownText.Kind.ITEM) {
				y = text(host, scroll, g, x + 8, y, rowW - 8, "• " + b.text, Kind.PLAIN);
			} else {
				y = text(host, scroll, g, x, y, rowW, b.text, Kind.PLAIN);
			}
			y += before == y ? 0 : 3;
		}
		y += GAP;

		y = section(host, scroll, Lang.t("looks.packs.versions"), x, y, rowW);
		if (d.versions.isEmpty()) {
			y = text(host, scroll, g, x, y, rowW, Lang.t("looks.packs.no_versions"), Kind.MUTED);
		}
		for (PackBrowser.Version v : d.versions) {
			put(host, scroll, new PackRow(v.name, versionLine(v), () -> null, ACTION_W + 4, !v.compatible).plain(), x, y, rowW, VERSION_H);
			put(host, scroll, install.apply(v), x + rowW - ACTION_W, y + (VERSION_H - BTN_H) / 2, ACTION_W, BTN_H);
			y += VERSION_H + 2;
		}
		scroll.extendTo(y + GAP);
		scroll.settle();
	}

	static String versionLine(PackBrowser.Version v) {
		StringBuilder out = new StringBuilder();
		int shown = Math.min(3, v.games.size());
		for (int i = 0; i < shown; i++) {
			out.append(i == 0 ? "" : ", ").append(v.games.get(i));
		}
		if (v.games.size() > shown) {
			out.append(" +").append(v.games.size() - shown);
		}
		if (v.loaders.contains("iris")) {
			out.append(" · ").append(Lang.t("looks.packs.iris"));
		}
		return out.append(" · ").append(v.type).toString();
	}

	private static String capitalise(String s) {
		return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1).replace('-', ' ').toLowerCase(Locale.ROOT);
	}

	/** Placed first, then handed to the scroll box, which records where it sits unscrolled. */
	private static void put(Host host, Scroll scroll, Widget w, int x, int y, int ww, int h) {
		CosmeticsTab.put(host, scroll, w, x, y, ww, h);
	}

	private static int section(Host host, Scroll scroll, String title, int x, int y, int w) {
		put(host, scroll, new Label(title, Label.Kind.SECTION), x, y, w, 16);
		return y + 18;
	}

	private enum Kind { PLAIN, MUTED, HEADING }

	/** Wrapped text as one widget; returns the bottom edge. */
	private static int text(Host host, Scroll scroll, Gfx g, int x, int y, int w, String text, Kind kind) {
		String spaced = text.replaceAll("(\\S{36})(?=\\S)", "$1 ");
		List<String> lines = Hints.wrap(g, spaced, Math.max(40, w));
		if (lines.isEmpty()) {
			return y;
		}
		put(host, scroll, new TextBlock(lines, kind), x, y, w, lines.size() * LINE);
		return y + lines.size() * LINE;
	}

	private static final class TextBlock extends Widget {
		private final List<String> lines;
		private final Kind kind;

		TextBlock(List<String> lines, Kind kind) {
			this.lines = lines;
			this.kind = kind;
			enabled = false;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			int color = kind == Kind.MUTED ? s.muted : kind == Kind.HEADING ? s.accent : s.text;
			for (int i = 0; i < lines.size(); i++) {
				int ly = y + i * LINE;
				if (clip == null || (ly + LINE > clip[1] && ly < clip[3])) {
					g.text(lines.get(i), x, ly, color, false);
				}
			}
		}
	}

	/** A small picture (the pack's icon) with its first letter until it's in. */
	private static final class ImageBox extends Widget {
		private final Supplier<String> icon;
		private final String title;

		ImageBox(Supplier<String> icon, String title) {
			this.icon = icon;
			this.title = title;
			enabled = false;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			String key = icon.get();
			if (key != null) {
				g.texture(key, x, y, w, h, 0, 0, 64, 64, 64, 64);
				return;
			}
			Draw.round(g, x, y, x + w, y + h, 4, Draw.alpha(s.accent, 0.25f));
			String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase(Locale.ROOT);
			Draw.centered(g, letter, x + w / 2, y + (h - 8) / 2, s.text, false);
		}
	}

	/** A gallery picture, loaded only once some of it is on screen, drawn to fit its box. */
	private static final class GalleryBox extends Widget {
		private final PackIcons icons;
		private final String url;
		private final String thumb;

		GalleryBox(PackIcons icons, String url, String thumb) {
			this.icons = icons;
			this.url = url;
			this.thumb = thumb;
			enabled = false;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			Draw.round(g, x, y, x + w, y + h, 3, Draw.alpha(s.accent, 0.12f));
			PackIcons.Image img = icons.gallery(url, thumb);
			if (img == null) {
				Draw.centered(g, Lang.t("looks.loading"), x + w / 2, y + (h - 8) / 2, s.muted, false);
				return;
			}
			float scale = Math.min((float) w / img.w, (float) h / img.h);
			int dw = Math.max(1, Math.round(img.w * scale));
			int dh = Math.max(1, Math.round(img.h * scale));
			g.texture(img.key, x + (w - dw) / 2, y + (h - dh) / 2, dw, dh, 0, 0, img.w, img.h, img.w, img.h);
		}
	}
}
