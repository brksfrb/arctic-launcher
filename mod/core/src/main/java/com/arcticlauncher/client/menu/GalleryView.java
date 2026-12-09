package com.arcticlauncher.client.menu;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.looks.DollStudio;
import com.arcticlauncher.client.looks.Gallery;
import com.arcticlauncher.client.looks.LauncherSkins;
import com.arcticlauncher.client.looks.LookEdit;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.looks.Wardrobe;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Label;
import com.arcticlauncher.client.ui.Scroll;
import com.arcticlauncher.client.ui.TextField;
import com.arcticlauncher.client.ui.Widget;

/**
 * The Cosmetics screen's Gallery tab: the launcher's community skin and cape galleries in the
 * game. Cards with a picture of each shared skin or cape, a search (asked for once typing pauses),
 * Popular or New, more as you scroll down. Pointing at a card tries it on; a click picks it, and
 * the picked one can be worn (the way the launcher takes it) or saved as a PNG file.
 * The requests run on their own threads; what they bring is taken in on the render thread.
 */
final class GalleryView {
	static final String SECTION = "gallery";
	private static final int GAP = 4;
	private static final int ROW_H = 16;
	private static final int CARD_MIN = 62;
	private static final long DEBOUNCE_MS = 350;

	/** Where the cards show what is pointed at (the Cosmetics screen's player). */
	interface Fitting {
		DollStudio.Spec wearing();

		void tryOn(DollStudio.Spec spec, String name);
	}

	/** Remembered while the game runs, like the other tabs' search. */
	private static boolean capes;
	private static boolean newest;
	private static String search = "";

	private final Fitting fitting;
	private final TextField skinSearch = new TextField(Lang.t("looks.gallery_search_skins"), 40, TextField.ANY).clearable();
	private final TextField capeSearch = new TextField(Lang.t("looks.gallery_search_capes"), 40, TextField.ANY).clearable();
	private long typedAt;

	// Render thread only.
	/** What the shown list is for (kind, sort, search); null before the first ask. */
	private String shownKey;
	private List<Gallery.Item> items = Collections.emptyList();
	private long total;
	/** Where the next page starts on the server: moved by what it sent, not by what is shown. */
	private int nextOffset;
	/** The server has nothing more (an empty page, or one with nothing new). */
	private boolean exhausted;
	private boolean loading;
	private String error;
	private Gallery.Item picked;
	private int serial;
	private String note;
	private int left;

	/** A finished request, handed from its thread to the render thread. */
	private static final class Result {
		final int serial;
		final boolean more;
		final Gallery.Page page;
		final String error;

		Result(int serial, boolean more, Gallery.Page page, String error) {
			this.serial = serial;
			this.more = more;
			this.page = page;
			this.error = error;
		}
	}

	private volatile Result pending;
	private volatile String pendingNote;
	private volatile boolean working;

	GalleryView(Fitting fitting) {
		this.fitting = fitting;
		skinSearch.text(search);
		capeSearch.text(search);
		Runnable typed = () -> {
			search = (capes ? capeSearch : skinSearch).text();
			typedAt = System.currentTimeMillis();
		};
		skinSearch.onChange(typed);
		capeSearch.onChange(typed);
	}

	/** The Cosmetics screen's tabs with Gallery after Capes. */
	static List<String> withGallery(List<String> sections) {
		List<String> out = new ArrayList<String>(sections);
		int at = out.indexOf(Wardrobe.CAPES);
		out.add(at < 0 ? out.size() : at + 1, SECTION);
		return out;
	}

	/** Room the tab chip's globe takes before its label. */
	static final int CHIP_ICON = 10;
	/** Extra room before the tab chip, with a thin line in it: it is a place to find more, not one more kind of thing to wear. */
	static final int CHIP_GAP = 7;

	/** The Gallery tab's chip: a small globe before the label, in the accent color. */
	static Widget chip(final String label, final boolean selected, final Runnable action) {
		return new Widget() {
			@Override
			protected void draw(Gfx g, Style s, int mx, int my, float dt) {
				int color;
				if (selected) {
					Skin.primary(g, s, x, y, w, h, true, hover);
					color = s.onAccent;
				} else {
					Skin.button(g, s, x, y, w, h, true, hover);
					color = s.text;
				}
				int tw = g.textWidth(label);
				int left = x + Math.max(3, (w - tw - CHIP_ICON) / 2);
				int ty = y + (h - 8) / 2;
				globe(g, left, ty, selected ? s.onAccent : s.accent);
				String text = Draw.fit(g, label, Math.max(0, x + w - 3 - (left + CHIP_ICON)));
				g.text(text, left + CHIP_ICON, ty, color, !selected);
			}

			@Override
			public boolean click(double mx, double my, int button) {
				if (button != Keys.MOUSE_LEFT) {
					return false;
				}
				action.run();
				return true;
			}
		};
	}

	/** A 7×7 globe (an outline, its equator and a meridian) at (x, y). */
	private static void globe(Gfx g, int x, int y, int color) {
		Draw.outline(g, x, y, x + 7, y + 7, 3, color);
		g.fill(x + 1, y + 3, x + 6, y + 4, color);
		g.fill(x + 3, y + 1, x + 4, y + 6, color);
	}

	/** The thin line in the gap before the chip, from {@code y0} to {@code y1}. */
	static Widget separator() {
		return new Widget() {
			@Override
			protected void draw(Gfx g, Style s, int mx, int my, float dt) {
				g.fill(x, y + 2, x + 1, y + h - 2, Draw.alpha(s.border, 0.9f));
			}
		};
	}

	private static String key() {
		return (capes ? "c" : "s") + (newest ? "n" : "p") + "|" + search.trim();
	}

	/** Each frame on the render thread: takes in finished requests, and asks again once typing pauses. */
	void tick() {
		Result r = pending;
		if (r != null) {
			pending = null;
			if (r.serial == serial) {
				loading = false;
				if (r.error != null) {
					error = r.error;
				} else {
					error = null;
					List<Gallery.Item> joined = r.more ? Gallery.append(items, r.page.items) : r.page.items;
					if (r.more && (r.page.returned == 0 || joined.size() == items.size())) {
						exhausted = true;
					}
					items = joined;
					total = r.page.total;
					nextOffset += r.page.returned;
				}
			}
		}
		String n = pendingNote;
		if (n != null) {
			pendingNote = null;
			note = n;
		}
		String want = key();
		if (!want.equals(shownKey) && (shownKey == null || System.currentTimeMillis() - typedAt >= DEBOUNCE_MS)) {
			ask(false);
		}
	}

	/** Ask for the first page again, or the next one. */
	private void ask(final boolean more) {
		final String base = ArcticClient.looks().baseUrl();
		final boolean kind = capes;
		final boolean sort = newest;
		final String query = search;
		final int offset = more ? nextOffset : 0;
		final int ticket = ++serial;
		if (!more) {
			shownKey = key();
			items = Collections.emptyList();
			total = 0;
			nextOffset = 0;
			exhausted = false;
			picked = null;
			note = null;
		}
		loading = true;
		error = null;
		run("arctic-gallery", () -> {
			try {
				pending = new Result(ticket, more, Gallery.browse(base, kind, sort, query, offset), null);
			} catch (Exception e) {
				ArcticClient.platform().log(false, "gallery: " + e.getClass().getSimpleName());
				pending = new Result(ticket, more, null, Lang.t("looks.couldnt_reach_arctic_try_again_later"));
			}
		});
	}

	private static void run(String name, Runnable r) {
		Thread t = new Thread(r, name);
		t.setDaemon(true);
		t.start();
	}

	/** What the menu shows; it lays the tab out again when this changes. */
	String state() {
		return key() + '|' + shownKey + '|' + items.size() + '|' + total + '|' + loading + '|' + error + '|' + (picked == null ? null : picked.id)
				+ '|' + note + '|' + working;
	}

	String hint() {
		return Lang.t("looks.gallery_hint");
	}

	/** The tab's content in {@code x..x+w}, from {@code y} down to {@code bottom}. */
	void build(final Host host, int x, int y, int w, int bottom) {
		this.left = x;
		int inner = w - 6;
		// Skins or capes, then the sort.
		int half = Math.min(70, (inner - GAP * 3) / 4);
		host.add(new Button(Lang.t("looks.skins"), () -> kind(host, false)).selected(!capes)).bounds(x, y, half, ROW_H);
		host.add(new Button(Lang.t("looks.capes"), () -> kind(host, true)).selected(capes)).bounds(x + half + 2, y, half, ROW_H);
		int sx = x + inner - half * 2 - 2;
		host.add(new Button(Lang.t("looks.gallery_popular"), () -> sort(host, false)).selected(!newest)).bounds(sx, y, half, ROW_H);
		host.add(new Button(Lang.t("looks.gallery_new"), () -> sort(host, true)).selected(newest)).bounds(sx + half + 2, y, half, ROW_H);
		y += ROW_H + 4;
		host.add(capes ? capeSearch : skinSearch).bounds(x, y, inner, ROW_H);
		y += ROW_H + 5;
		if (picked != null) {
			y = pickedBar(host, x, y, inner);
		}
		Scroll scroll = host.scroll(x, y, x + w - 6, bottom);
		// First, so a card pointed at (drawn after it) wins: the picked one stays on you.
		host.add(new Pinned()).bounds(x, y, 0, 0);
		int end = grid(host, scroll, y, inner);
		if (error != null) {
			end = note(host, scroll, error, end, inner);
			CosmeticsTab.put(host, scroll, new Button(Lang.t("common.retry"), () -> ask(!items.isEmpty())), left, end, 90, 18);
			end += 18 + GAP;
		} else if (loading) {
			end = note(host, scroll, Lang.t("looks.loading"), end, inner);
		} else if (items.isEmpty() && shownKey != null) {
			String empty = search.trim().isEmpty() ? "looks.gallery_nothing" : capes ? "looks.gallery_no_capes" : "looks.gallery_no_skins";
			end = note(host, scroll, Lang.t(empty), end, inner);
		} else if (!exhausted && items.size() < total) {
			// Scrolled down to here: the next page.
			CosmeticsTab.put(host, scroll, new More(), left, end, inner, 12);
			end += 12 + GAP;
		}
		scroll.extendTo(end);
		scroll.settle();
	}

	private void kind(Host host, boolean toCapes) {
		if (capes != toCapes) {
			capes = toCapes;
			(capes ? capeSearch : skinSearch).text(search);
			host.rebuild();
		}
	}

	private void sort(Host host, boolean toNew) {
		if (newest != toNew) {
			newest = toNew;
			host.rebuild();
		}
	}

	private int note(Host host, Scroll scroll, String text, int y, int w) {
		CosmeticsTab.put(host, scroll, new Label(text, Label.Kind.MUTED), left, y, w, 12);
		return y + 12 + GAP;
	}

	/** The picked one's name and maker, Wear and Save as PNG. */
	private int pickedBar(Host host, int x, int y, int w) {
		final Gallery.Item item = picked;
		final boolean cape = capes;
		String by = Lang.t("looks.gallery_by_author", item.author);
		host.add(new Label(item.name + " · " + by, Label.Kind.TEXT)).bounds(x, y, w, 10); // i18n-ignore: a separator
		y += 13;
		int bw = Math.min(110, (w - GAP) / 2);
		host.add(new Button(Lang.t("looks.gallery_wear"), () -> wear(item, cape)).primary().enabled(!working)).bounds(x, y, bw, ROW_H);
		host.add(new Button(Lang.t("looks.gallery_download_png"), () -> download(item, cape)).enabled(!working)).bounds(x + bw + GAP, y, bw, ROW_H);
		if (note != null) {
			int nx = x + 2 * (bw + GAP);
			host.add(new Label(note, Label.Kind.MUTED)).bounds(nx, y + 4, Math.max(0, x + w - nx), 10);
		}
		return y + ROW_H + 5;
	}

	/** Lays the cards out as a grid from {@code y0}; returns the bottom edge. */
	private int grid(Host host, Scroll scroll, int y0, int w) {
		int cols = Math.max(1, (w + GAP) / (CARD_MIN + GAP));
		int cardW = (w - (cols - 1) * GAP) / cols;
		int cardH = Math.min(cardW, 60) + 24;
		List<Gallery.Item> shown = items;
		for (int i = 0; i < shown.size(); i++) {
			CosmeticsTab.put(host, scroll, new Card(host, shown.get(i), capes), left + (i % cols) * (cardW + GAP), y0 + (i / cols) * (cardH + GAP), cardW, cardH);
		}
		return y0 + (shown.size() + cols - 1) / cols * (cardH + GAP);
	}

	/** The look with {@code item} on, from the look now. */
	private static DollStudio.Spec on(DollStudio.Spec now, Gallery.Item item, boolean cape) {
		if (!cape) {
			return now.withSkin(item.texture, item.slim);
		}
		// A flat cape takes the place of a 3D one (as on the Capes tab).
		List<String> kept = Wardrobe.withoutCapes(Wardrobe.entries(ArcticClient.looks().cosmetics().items()), now.cosmetics);
		DollStudio.Spec with = now.withCape(item.texture);
		return kept == null ? with : with.withCosmetics(kept);
	}

	/**
	 * Wear it the way the launcher takes a gallery item: count the use, then a skin goes into the
	 * launcher's library and is worn from there (straight to Arctic without a launcher), a cape is
	 * worn as a custom cape.
	 */
	private void wear(final Gallery.Item item, final boolean cape) {
		if (working) {
			return;
		}
		final Looks looks = ArcticClient.looks();
		final String base = looks.baseUrl();
		working = true;
		run("arctic-gallery-wear", () -> {
			try {
				String hash = Gallery.use(base, cape, item.id);
				if (cape) {
					LookEdit edit = LookEdit.capeHash(hash);
					List<Wardrobe.Entry> entries = Wardrobe.entries(looks.cosmetics().items());
					List<String> worn = looks.myLook() == null ? Collections.<String>emptyList() : looks.myLook().cosmetics;
					List<String> kept = Wardrobe.withoutCapes(entries, worn);
					looks.apply(kept == null ? edit : edit.then(LookEdit.cosmetics(kept)));
					return;
				}
				final LookEdit edit = LookEdit.skin(hash, item.slim);
				LauncherSkins library = ArcticClient.launcherSkins();
				if (!library.available() || !looks.signedIn()) {
					looks.apply(edit);
					return;
				}
				final byte[] png = Gallery.png(base, hash);
				library.add(item.name, png, item.slim, new LauncherSkins.Added() {
					@Override
					public void done(boolean inLibrary) {
						if (inLibrary) {
							looks.studio().remember(DollStudio.hashOf(png), png);
							looks.showMeanwhile(LookEdit.skin(DollStudio.hashOf(png), item.slim));
						} else {
							looks.apply(edit);
						}
					}

					@Override
					public void refused(String why) {
						// The launcher wants another name (too short, taken…): wear it anyway.
						looks.apply(edit);
					}
				});
			} catch (Exception e) {
				ArcticClient.platform().log(false, "gallery wear: " + e.getClass().getSimpleName());
				looks.failed(Lang.t(cape ? "looks.gallery_could_not_get_cape" : "looks.gallery_could_not_get_skin"));
			} finally {
				working = false;
			}
		});
	}

	/** Save the PNG in the game folder's skins (or capes) folder, where Add skin finds it. */
	private void download(final Gallery.Item item, final boolean cape) {
		if (working) {
			return;
		}
		final String base = ArcticClient.looks().baseUrl();
		File config = ArcticClient.platform().configDir();
		final File gameDir = config == null ? null : config.getParentFile();
		working = true;
		run("arctic-gallery-save", () -> {
			try {
				if (gameDir == null) {
					throw new IOException("no game folder");
				}
				byte[] png = Gallery.png(base, item.texture);
				File dir = new File(gameDir, cape ? "capes" : "skins");
				if (!dir.isDirectory() && !dir.mkdirs()) {
					throw new IOException("can't make the folder");
				}
				String name = Gallery.fileName(item.name, cape ? "cape" : "skin");
				File file = write(dir, name, png);
				pendingNote = Lang.t("looks.gallery_saved_to", (cape ? "capes/" : "skins/") + file.getName()); // i18n-ignore: folder names
			} catch (Exception e) {
				ArcticClient.platform().log(false, "gallery save: " + e.getClass().getSimpleName());
				ArcticClient.looks().failed(Lang.t(cape ? "looks.gallery_could_not_get_cape" : "looks.gallery_could_not_get_skin"));
			} finally {
				working = false;
			}
		});
	}

	/** Writes {@code png} to a new file (-2, -3… before .png if taken); never replaces one. */
	static File write(File dir, String name, byte[] png) throws IOException {
		String stem = name.substring(0, name.length() - 4);
		for (int n = 1; n < 100; n++) {
			File file = new File(dir, n == 1 ? name : stem + "-" + n + ".png");
			try (OutputStream out = Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
				out.write(png);
				return file;
			} catch (java.nio.file.FileAlreadyExistsException taken) {
				// Next suffix.
			}
		}
		throw new IOException("too many files with this name");
	}

	/** Keeps the picked card on the player while nothing else is pointed at. */
	private final class Pinned extends Widget {
		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			Gallery.Item item = picked;
			if (item != null) {
				fitting.tryOn(on(fitting.wearing(), item, capes), item.name);
			}
		}
	}

	/** At the end of the cards: once it shows, the next page is asked for. */
	private final class More extends Widget {
		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			if (!onScreen()) {
				return;
			}
			if (!loading && !working && !exhausted && error == null && items.size() < total) {
				ask(true);
			}
			Draw.centered(g, Lang.t("looks.loading"), x + w / 2, y + 2, s.muted, false);
		}
	}

	/** A shared skin or cape: its picture, name and maker. Pointing at it tries it on; a click picks it. */
	private final class Card extends Widget {
		private final Host host;
		private final Gallery.Item item;
		private final boolean cape;
		/** A skin's card picture: its name, and what it shows. */
		private final String picture;
		private final DollStudio.Spec pictured;

		Card(Host host, Gallery.Item item, boolean cape) {
			this.host = host;
			this.item = item;
			this.cape = cape;
			this.picture = "skin/" + item.texture + (item.slim ? "s" : "c"); // i18n-ignore: a picture's name
			this.pictured = DollStudio.Spec.skin(item.texture, item.slim);
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			if (!onScreen()) {
				return;
			}
			if (contains(mx, my)) {
				fitting.tryOn(on(fitting.wearing(), item, cape), item.name);
			}
			boolean isPicked = picked != null && picked.id.equals(item.id);
			Skin.button(g, s, x, y, w, h, true, isPicked ? 1f : hover);
			if (isPicked) {
				Draw.outline(g, x, y, x + w, y + h, 2, s.accent);
			}
			int box = Math.min(w - 8, h - 26);
			int bx = x + (w - box) / 2;
			int by = y + 4;
			picture(g, s, bx, by, box);
			int ty = y + h - 20;
			Draw.centered(g, Draw.fitCentered(g, item.name, w - 6, x + w / 2, ty), x + w / 2, ty, isPicked ? s.accent : s.text, false);
			Draw.centered(g, Draw.fitCentered(g, item.author, w - 6, x + w / 2, ty + 10), x + w / 2, ty + 10, s.muted, false);
		}

		private void picture(Gfx g, Style s, int bx, int by, int box) {
			Looks looks = ArcticClient.looks();
			if (cape) {
				// The cape's outside: (1, 1) 10×16 of the 64×32 layout; animated ones play.
				int capeW = box * 10 / 16;
				if (looks.texture(item.texture)) {
					g.texture("look:" + looks.frame(item.texture), bx + (box - capeW) / 2, by, capeW, box, 2f, 2f, 20, 32, 128, 64);
				} else {
					placeholder(g, s, bx + (box - capeW) / 2, by, capeW, box);
				}
				return;
			}
			String texture = CosmeticsTab.thumbTexture(looks.studio().thumb(picture, pictured, 0.5f), picture);
			if (texture != null) {
				g.texture(texture, bx, by, box, box, 0, 0, DollStudio.Thumb.SIZE, DollStudio.Thumb.SIZE, DollStudio.Thumb.SIZE, DollStudio.Thumb.SIZE);
			} else {
				placeholder(g, s, bx + box / 4, by + box / 4, box / 2, box / 2);
			}
		}

		private void placeholder(Gfx g, Style s, int px, int py, int pw, int ph) {
			float pulse = 0.25f + 0.15f * (float) Math.sin(System.currentTimeMillis() / 300.0);
			Draw.round(g, px, py, px + pw, py + ph, 2, Draw.alpha(s.border, pulse));
		}

		@Override
		public boolean click(double mx, double my, int button) {
			if (button != Keys.MOUSE_LEFT) {
				return false;
			}
			boolean again = picked != null && picked.id.equals(item.id);
			picked = again ? null : item;
			note = null;
			host.rebuild();
			return true;
		}
	}
}
