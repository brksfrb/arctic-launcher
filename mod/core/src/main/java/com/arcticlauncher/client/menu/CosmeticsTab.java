package com.arcticlauncher.client.menu;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.FilePicker;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.looks.DollStudio;
import com.arcticlauncher.client.looks.LauncherSkins;
import com.arcticlauncher.client.looks.Look;
import com.arcticlauncher.client.looks.LookEdit;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.looks.Preset;
import com.arcticlauncher.client.looks.SkinFiles;
import com.arcticlauncher.client.looks.SkinNames;
import com.arcticlauncher.client.looks.Wardrobe;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Label;
import com.arcticlauncher.client.ui.Scroll;
import com.arcticlauncher.client.ui.TextField;
import com.arcticlauncher.client.ui.Widget;

/**
 * The Cosmetics screen: the launcher's Cosmetics tabs in the game (Skins, Capes, one for each
 * cosmetic slot, Legacy), each a grid of cards with a picture of the item, and you on the right,
 * wearing what's picked and trying on what's pointed at. The player on the right is drawn here
 * ({@link DollStudio}), not by the game, so it shows on the title screen as it does in a world.
 * Clicking wears or takes off (one per slot); every change is saved the way the launcher saves it
 * ({@link Looks#apply}) and shows at once.
 */
final class CosmeticsTab implements MenuTab {
	private static final int GAP = 5;
	private static final int CHIP_H = 17;
	private static final int ROW_H = 18;
	private static final int CARD_MIN = 68;
	private static final int ERROR = 0xFFFF7A85;
	private static final long TOAST_MS = 6000;
	/** The player turns by itself this long after it was last dragged (as in the launcher). */
	private static final long AUTO_TURN_AFTER_MS = 4000;
	private static final float AUTO_TURN_SPEED = 0.35f;
	private static final float MIN_ZOOM = 0.6f;
	private static final float MAX_ZOOM = 3.5f;
	private static final float START_YAW = 0.45f;
	private static final float START_PITCH = 0.14f;
	private static final long DOUBLE_CLICK_MS = 350;

	/** The tab last open, the search and the filter: remembered while the game runs. */
	static String section = Wardrobe.SKINS;
	private static String search = "";
	private static boolean equippedOnly;
	private static float yaw = START_YAW;
	private static float pitch = START_PITCH;
	private static float zoom = 1f;

	private final TextField searchBox = new TextField(Lang.t("looks.search"), 24, TextField.ANY).clearable();
	private final TextField nameBox = new TextField(Lang.t("looks.skin_name"), SkinNames.MAX, TextField.ANY);
	private final TextField pathBox = new TextField(Lang.t("looks.path_to_a_png_skin_file"), 260, TextField.ANY);
	private final Preview preview = new Preview();
	private final GalleryView gallery = new GalleryView(new GalleryView.Fitting() {
		@Override
		public DollStudio.Spec wearing() {
			return preview.wearing();
		}

		@Override
		public void tryOn(DollStudio.Spec spec, String name) {
			trying = spec;
			tryingName = name;
		}
	});
	private boolean requested;
	/** The "Add skin" form is showing instead of the skin cards. */
	private boolean adding;
	/** Arm model picked in the form: 0 by the file, 1 classic, 2 slim. */
	private int addModel;
	private String addProblem;
	private volatile List<File> found;
	private volatile boolean finding;
	private int foundSerial;
	private String previewSkinPath;
	private String previewSkinHash;
	private boolean previewSkinSlim;
	private boolean previewSkinStandard;

	/** What the card under the mouse would make you look like (this frame), and its name. */
	private DollStudio.Spec trying;
	private String tryingName;
	private String toast;
	private long toastAt;
	private int seenFailure = -1;
	private boolean previewShown;
	private int left;
	private int listRight;
	private int bottom;

	CosmeticsTab() {
		searchBox.text(search);
		searchBox.onChange(() -> search = searchBox.text());
		nameBox.onChange(() -> addProblem = null);
		pathBox.onChange(() -> {
			addProblem = null;
			refreshSkinPreview();
		});
	}

	@Override
	public String title() {
		return Lang.t("mods.cosmetics");
	}

	@Override
	public String hint() {
		if (GalleryView.SECTION.equals(section)) {
			return gallery.hint();
		}
		return Lang.t(Wardrobe.SKINS.equals(section) ? "looks.arctic_players_see_the_skin_you_pick_here"
				: Wardrobe.CAPES.equals(section) ? "looks.arctic_players_see_an_arctic_cape" : "looks.one_per_slot_point_at_one_to_try_it_on");
	}

	@Override
	public String status() {
		Looks looks = ArcticClient.looks();
		return looks.busy() && looks.status() != null && !looks.status().isEmpty() ? looks.status() : null;
	}

	@Override
	public boolean rebuildWhileTyping() {
		return true;
	}

	@Override
	public void build(Host host, int x, int top, int w, int bottom) {
		TroubleLink.add(host, x, bottom, w);
		bottom -= TroubleLink.HEIGHT + 1;
		Looks looks = ArcticClient.looks();
		if (!requested) {
			// The cape catalog (and the Arctic sign-in), the cosmetics and the launcher's skins load the first time this opens.
			requested = true;
			if (looks.presets().isEmpty() && !looks.busy()) {
				looks.open();
			}
			looks.refreshOwn();
			ArcticClient.launcherSkins().refresh();
			if (ArcticClient.accounts() != null) {
				ArcticClient.accounts().refresh();
			}
			seenFailure = looks.failure() == null ? 0 : looks.failure().serial;
		}
		this.left = x;
		this.bottom = bottom;
		// A rebuild takes the mouse away from whatever held it: a drag of the player ends here.
		preview.endDrag();
		// You, on the right: a third of the room, as much as a narrow window can spare.
		int previewW = w < 190 ? 0 : Math.max(84, Math.min(240, w * 36 / 100));
		int listW = previewW == 0 ? w : w - previewW - 8;
		this.listRight = x + listW;
		List<Wardrobe.Entry> entries = Wardrobe.entries(looks.cosmetics().items());
		int y = chips(host, entries, x, top, listW);
		if (adding && Wardrobe.SKINS.equals(section)) {
			addForm(host, x, y, listW, bottom);
		} else if (GalleryView.SECTION.equals(section)) {
			gallery.build(host, x, y, listW, bottom);
		} else {
			if (Wardrobe.SKINS.equals(section)) {
				y = skinBanner(host, x, y, listW);
			}
			y = tools(host, x, y, listW);
			Scroll scroll = host.scroll(x, y, x + listW - 6, bottom);
			int end;
			if (Wardrobe.SKINS.equals(section)) {
				end = skins(host, scroll, y, listW - 6);
			} else if (Wardrobe.CAPES.equals(section)) {
				end = capes(host, scroll, y, listW - 6);
			} else {
				end = cosmetics(host, scroll, entries, y, listW - 6);
			}
			scroll.extendTo(end);
			scroll.settle();
		}
		previewShown = previewW > 0;
		if (previewW > 0) {
			// Last, so the cards have said what is pointed at by the time it is drawn.
			host.add(preview).bounds(x + w - previewW, top, previewW, bottom - top);
			int bx = x + w - 5;
			int by = bottom - 5 - 15;
			host.add(new Button("+", () -> zoom = Math.min(MAX_ZOOM, zoom * 1.25f))).bounds(bx - 15, by, 15, 15);
			host.add(new Button("-", () -> zoom = Math.max(MIN_ZOOM, zoom / 1.25f))).bounds(bx - 32, by, 15, 15);
			if (previewW >= 110) {
				String resetLabel = Lang.t("looks.reset");
				String flipLabel = Lang.t("looks.flip_view");
				int px0 = x + w - previewW + 5;
				int room = Math.max(36, previewW - 46);
				int resetW = Math.min(Math.max(38, room / 2), textWidth(resetLabel) + 10);
				int flipW = Math.min(room - resetW - 3, Math.max(32, textWidth(flipLabel) + 10));
				host.add(new Button(resetLabel, CosmeticsTab::resetView)).bounds(px0, by, resetW, 15);
				if (flipW >= 26) {
					host.add(new Button(flipLabel, CosmeticsTab::flipView)).bounds(px0 + resetW + 3, by, flipW, 15);
				}
			}
		}
	}

	private static void resetView() {
		yaw = START_YAW;
		pitch = START_PITCH;
		zoom = 1f;
		Preview.draggedAt = 0;
	}

	private static void flipView() {
		double turn = ((yaw - START_YAW) % (Math.PI * 2) + Math.PI * 2) % (Math.PI * 2);
		boolean facingBack = turn > Math.PI * 0.5 && turn < Math.PI * 1.5;
		yaw = START_YAW + (facingBack ? 0f : (float) Math.PI);
		Preview.draggedAt = System.currentTimeMillis();
	}

	/** The tabs, as many to a row as fit; returns where the content starts. */
	private int chips(Host host, List<Wardrobe.Entry> entries, int x, int top, int w) {
		Map<String, Integer> counts = Wardrobe.counts(entries);
		boolean catalog = ArcticClient.looks().cosmetics().loaded();
		int cx = x;
		int cy = top;
		for (final String id : GalleryView.withGallery(Wardrobe.sections())) {
			String name = sectionName(id);
			Integer n = counts.get(id);
			// A narrow window has no room for the counts.
			boolean roomy = w >= 300;
			String label = roomy && Wardrobe.listsCosmetics(id) && !GalleryView.SECTION.equals(id) && catalog ? name + " " + (n == null ? 0 : n) : name;
			boolean gallery = GalleryView.SECTION.equals(id);
			int cw = Math.min(w, Math.max(roomy ? 30 : 24, textWidth(label) + (roomy ? 12 : 7) + (gallery ? GalleryView.CHIP_ICON : 0)));
			if (gallery && cx > x) {
				cx += GalleryView.CHIP_GAP - 3;
			}
			if (cx > x && cx + cw > x + w) {
				cx = x;
				cy += CHIP_H + (roomy ? 3 : 2);
			}
			Runnable pick = () -> {
				section = id;
				adding = false;
				host.rebuild();
			};
			if (gallery) {
				if (cx > x) {
					host.add(GalleryView.separator()).bounds(cx - (GalleryView.CHIP_GAP + 1) / 2 - 1, cy, 1, CHIP_H);
				}
				host.add(GalleryView.chip(label, id.equals(section), pick)).bounds(cx, cy, cw, CHIP_H);
				cx += cw + GalleryView.CHIP_GAP;
				continue;
			}
			host.add(new Button(label, pick).selected(id.equals(section))).bounds(cx, cy, cw, CHIP_H);
			cx += cw + 3;
		}
		return cy + CHIP_H + 5;
	}

	/** A label's width before anything is drawn (the game's font averages about six pixels a letter). */
	private static int textWidth(String text) {
		return text.length() * 6;
	}

	/** Search, the "Equipped" filter and, on Skins, the arm model; returns where the cards start. */
	private int tools(Host host, int x, int y, int w) {
		Looks looks = ArcticClient.looks();
		int equippedW = Math.min(64, Math.max(40, w / 4));
		boolean skinsTab = Wardrobe.SKINS.equals(section);
		int armsW = skinsTab ? Math.min(156, Math.max(96, w * 2 / 5)) : 0;
		int searchW = Math.max(40, w - 6 - equippedW - GAP - (armsW > 0 ? armsW + GAP : 0));
		if (searchW < 70 && armsW > 0) {
			// Too narrow for all three in a row: the arm model gets its own.
			searchW = w - 6 - equippedW - GAP;
		}
		host.add(searchBox).bounds(x, y, searchW, ROW_H);
		host.add(new Button(Lang.t("looks.equipped"), () -> {
			equippedOnly = !equippedOnly;
			host.rebuild();
		}).selected(equippedOnly)).bounds(x + searchW + GAP, y, equippedW, ROW_H);
		if (skinsTab) {
			final Look mine = looks.myLook();
			boolean own = mine != null && mine.skin != null;
			boolean slim = own ? mine.slim : looks.studio().ownSkinSlim();
			int ax = x + searchW + GAP + equippedW + GAP;
			int ay = y;
			if (ax + armsW > x + w - 6 + 1) {
				ax = x;
				ay = y + ROW_H + GAP;
				armsW = Math.min(armsW, w - 6);
			}
			int half = (armsW - 2) / 2;
			// Both signed-in and offline local sessions can switch Classic vs Slim arms.
			Button classic = new Button(Lang.t("looks.classic_arms"), () -> {
				if (looks.signedIn()) {
					looks.apply(LookEdit.skin(mine.skin, false));
				} else {
					looks.setLocalArmModel(false);
				}
			});
			Button slimArms = new Button(Lang.t("looks.slim_arms"), () -> {
				if (looks.signedIn()) {
					looks.apply(LookEdit.skin(mine.skin, true));
				} else {
					looks.setLocalArmModel(true);
				}
			});
			host.add(classic.selected(!slim).enabled(own)).bounds(ax, ay, half, ROW_H);
			host.add(slimArms.selected(slim).enabled(own)).bounds(ax + half + 2, ay, half, ROW_H);
			if (ay != y) {
				y = ay;
			}
		}
		return y + ROW_H + 5;
	}

	private int skinBanner(final Host host, int x, int y, int w) {
		final Looks looks = ArcticClient.looks();
		final LauncherSkins library = ArcticClient.launcherSkins();
		final boolean offline = looks.isOfflineAccount();
		final String player = ArcticClient.platform().playerName();
		final String kind = Lang.t(offline ? "accounts.offline" : "accounts.microsoft");
		final String badge = player == null || player.isEmpty() ? kind : kind + " · " + player;
		final boolean hasMojangSync = !offline && (library.available() || ArcticClient.platform().minecraftAccessToken() != null);
		final String detail = offline
				? Lang.t(looks.signedIn() || library.available() ? "looks.skin_mode_offline" : "looks.skin_mode_local")
				: Lang.t(hasMojangSync ? "looks.skin_mode_microsoft" : looks.signedIn() ? "looks.skin_mode_arctic" : "looks.skin_mode_local");
		final int boxW = w - 6;
		final int uploadW = Math.min(110, Math.max(66, boxW / 3));
		host.add(new Widget() {
			@Override
			protected void draw(Gfx g, Style s, int mx, int my, float dt) {
				Skin.inset(g, s, x, y, x + w, y + h);
				int textRoom = Math.max(40, w - 12);
				String b = Draw.fit(g, badge, textRoom);
				g.text(b, x + 6, y + 3, s.accent, false);
				int bw = g.textWidth(b);
				if (textRoom - bw > 36) {
					g.text(Draw.fit(g, detail, textRoom - bw - 8), x + 6 + bw + 8, y + 3, s.muted, false);
				}
			}
		}).bounds(x, y, boxW - uploadW - GAP, ROW_H);
		host.add(new Button(Lang.t("looks.change_skin"), () -> {
			adding = true;
			addProblem = null;
			findFiles();
			refreshSkinPreview();
			host.rebuild();
		}).primary()).bounds(x + boxW - uploadW, y, uploadW, ROW_H);
		return y + ROW_H + GAP;
	}

	private int columns(int w) {
		return Math.max(1, (w + GAP) / (CARD_MIN + GAP));
	}

	/** Lay {@code cards} out as a grid from {@code y0}; returns the bottom edge. */
	/** Placed first, then handed to the scroll box, which records where it sits unscrolled. */
	static void put(Host host, Scroll scroll, Widget w, int x, int y, int ww, int h) {
		w.bounds(x, y, ww, h);
		scroll.add(host.add(w));
	}

	private int grid(Host host, Scroll scroll, List<Card> cards, int y0, int w) {
		int cols = columns(w);
		int cardW = (w - (cols - 1) * GAP) / cols;
		int cardH = Math.min(cardW, 60) + 24;
		for (int i = 0; i < cards.size(); i++) {
			put(host, scroll, cards.get(i), left + (i % cols) * (cardW + GAP), y0 + (i / cols) * (cardH + GAP), cardW, cardH);
		}
		int end = y0 + (cards.size() + cols - 1) / cols * (cardH + GAP);
		return end;
	}

	private int note(Host host, Scroll scroll, String text, int y, int w) {
		put(host, scroll, new Label(text, Label.Kind.MUTED), left, y, w, 12);
		return y + 12 + GAP;
	}

	// ---- Skins ---------------------------------------------------------------------------------

	private int skins(Host host, Scroll scroll, int y0, int w) {
		final Looks looks = ArcticClient.looks();
		final LauncherSkins library = ArcticClient.launcherSkins();
		final Look mine = looks.myLook();
		String worn = mine == null ? null : mine.skin;
		List<Card> cards = new ArrayList<Card>();
		boolean typed = !search.trim().isEmpty();
		// On offline accounts clearing a custom Arctic skin returns to the default Steve/Alex skin.
		String own = Lang.t(looks.isOfflineAccount() ? "looks.default_skin" : "looks.minecraft_skin");
		if (Wardrobe.matches(own, search) && (!equippedOnly || worn == null)) {
			cards.add(new Card(own, null, worn == null, Card.SKIN, DollStudio.OWN_SKIN, DollStudio.Spec.skin(null, false)) {
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					return now.withSkin(null, false);
				}

				@Override
				void pick() {
					if (isWorn) {
						return;
					}
					if (library.available()) {
						looks.showMeanwhile(LookEdit.noSkin());
						library.wear(null);
					} else if (looks.signedIn()) {
						looks.apply(LookEdit.noSkin());
					} else {
						looks.clearLocalSkin();
					}
				}
			});
		}
		boolean inLibrary = false;
		for (final LauncherSkins.Skin skin : library.skins()) {
			boolean isWorn = skin.texture.equals(worn);
			inLibrary |= isWorn;
			if (!Wardrobe.matches(skin.name, search) || (equippedOnly && !isWorn)) {
				continue;
			}
			cards.add(new Card(skin.name, Lang.t(skin.slim ? "looks.slim_arms" : "looks.classic_arms"), isWorn, Card.SKIN,
					"skin/" + skin.texture + (skin.slim ? "s" : "c"), DollStudio.Spec.skin(skin.texture, skin.slim)) { // i18n-ignore: a picture's name
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					return now.withSkin(skin.texture, skin.slim);
				}

				@Override
				void pick() {
					if (!isWorn) {
						// The launcher wears it (the same as clicking it there); it shows on you meanwhile.
						looks.showMeanwhile(LookEdit.skin(skin.texture, skin.slim));
						library.wear(skin.id);
					}
				}
			});
		}
		if (worn != null && !inLibrary && Wardrobe.matches(Lang.t("looks.arctic_skin"), search)) {
			// Worn, but not from this launcher's library (picked on another PC, or from the gallery).
			final boolean slim = mine.slim;
			cards.add(1 <= cards.size() ? 1 : 0, new Card(Lang.t("looks.arctic_skin"), null, true, Card.SKIN,
					"skin/" + worn + (slim ? "s" : "c"), DollStudio.Spec.skin(worn, slim)) { // i18n-ignore: a picture's name
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					return now;
				}

				@Override
				void pick() {}
			});
		}
		if (!typed && !equippedOnly) {
			cards.add(new Card(Lang.t("looks.add_skin"), null, false, Card.ADD, null, null) {
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					return null;
				}

				@Override
				void pick() {
					adding = true;
					addProblem = null;
					findFiles();
					host.rebuild();
				}
			});
		}
		int end = grid(host, scroll, cards, y0, w);
		if (!library.available()) {
			end = note(host, scroll, Lang.t("looks.start_from_arctic_launcher_for_your_saved_skins"), end, w);
		} else if (library.problem() != null) {
			end = note(host, scroll, library.problem(), end, w);
		} else if (!library.loaded()) {
			end = note(host, scroll, Lang.t("looks.loading"), end, w);
		}
		return end;
	}

	/** Look for skin files in the usual folders, in the background. */
	private void findFiles() {
		if (finding) {
			return;
		}
		finding = true;
		final File gameDir = ArcticClient.platform().configDir() == null ? null : ArcticClient.platform().configDir().getParentFile();
		Thread t = new Thread(() -> {
			try {
				found = SkinFiles.find(gameDir);
			} catch (RuntimeException e) {
				found = Collections.emptyList();
			} finally {
				foundSerial++;
				finding = false;
			}
		}, "arctic-skin-files");
		t.setDaemon(true);
		t.start();
	}

	/** "Add skin": a name (required), the file (picked with Browse, clicked from found files, or typed), the arm model. */
	private void addForm(final Host host, int x, int y, int w, int bottom) {
		int fw = Math.min(w - 6, 260);
		host.add(new Label(Lang.t("looks.add_skin"), Label.Kind.TEXT)).bounds(x, y, fw, 10);
		y += 13;
		host.add(nameBox).bounds(x, y, fw, ROW_H);
		y += ROW_H + 3;
		int browseW = Math.min(64, Math.max(46, fw / 4));
		host.add(pathBox).bounds(x, y, fw - browseW - GAP, ROW_H);
		final File gameDir = ArcticClient.platform().configDir() == null ? null : ArcticClient.platform().configDir().getParentFile();
		host.add(new Button(Lang.t("looks.browse"), () -> FilePicker.pickFile(
				Lang.t("looks.pick_skin_file"),
				Lang.t("looks.png_skin_files"),
				SkinFiles.initialBrowseDir(gameDir),
				new String[] {"png"},
				chosen -> {
					pathBox.text(chosen.getPath());
					if (nameBox.text().trim().isEmpty()) {
						nameBox.text(SkinFiles.nameOf(chosen));
					}
					addProblem = null;
					refreshSkinPreview();
					host.rebuild();
				},
				() -> {
					addProblem = Lang.t("looks.no_file_picker");
					host.rebuild();
				}))).bounds(x + fw - browseW, y, browseW, ROW_H);
		y += ROW_H + 3;
		String[] models = {Lang.t("looks.arms_by_the_file"), Lang.t("looks.classic_arms"), Lang.t("looks.slim_arms")};
		int mw = (fw - 2 * 2) / 3;
		for (int i = 0; i < models.length; i++) {
			final int pick = i;
			host.add(new Button(models[i], () -> {
				addModel = pick;
				refreshSkinPreview();
				host.rebuild();
			}).selected(addModel == i)).bounds(x + i * (mw + 2), y, mw, ROW_H);
		}
		y += ROW_H + 3;
		int bw = (fw - GAP) / 2;
		host.add(new Button(Lang.t("looks.add_and_wear"), () -> addSkin(host)).primary()).bounds(x, y, bw, ROW_H);
		host.add(new Button(Lang.t("common.cancel"), () -> {
			adding = false;
			clearSkinPreview();
			host.rebuild();
		})).bounds(x + bw + GAP, y, bw, ROW_H);
		y += ROW_H + 4;
		final Label problem = new Label(addProblem != null ? addProblem : skinTargetHint(),
				addProblem == null ? Label.Kind.MUTED : Label.Kind.ACCENT);
		host.add(problem).bounds(x, y, w - 6, 10);
		y += 14;
		Scroll scroll = host.scroll(x, y, x + w - 6, bottom);
		List<File> files = found;
		int fy = y;
		if (files == null) {
			put(host, scroll, new Label(Lang.t("looks.loading"), Label.Kind.MUTED), x, fy, w - 6, 10);
			fy += 12;
		} else if (files.isEmpty()) {
			put(host, scroll, new Label(Lang.t("looks.no_skin_files_found_type_the_path"), Label.Kind.MUTED), x, fy, w - 6, 10);
			fy += 12;
		} else {
			for (final File file : files) {
				boolean picked = file.getPath().equals(pathBox.text());
				put(host, scroll, new Button(file.getName(), () -> {
					pathBox.text(file.getPath());
					if (nameBox.text().trim().isEmpty()) {
						nameBox.text(SkinFiles.nameOf(file));
					}
					addProblem = null;
					refreshSkinPreview();
					host.rebuild();
				}).selected(picked), x, fy, Math.min(w - 6, 260), 14);
				fy += 16;
			}
		}
		scroll.extendTo(fy);
		scroll.settle();
	}

	private String skinTargetHint() {
		Looks looks = ArcticClient.looks();
		LauncherSkins library = ArcticClient.launcherSkins();
		if (looks.isOfflineAccount()) {
			return Lang.t(library.available() || looks.signedIn() ? "looks.hint_offline_arctic" : "looks.hint_offline_local");
		}
		if (previewSkinHash != null && !previewSkinStandard) {
			return Lang.t("looks.hint_microsoft_hd");
		}
		return Lang.t(library.available() || ArcticClient.platform().minecraftAccessToken() != null
				? "looks.hint_microsoft_sync" : "looks.a_png_skin_file_64_64_or_64_32");
	}

	private void clearSkinPreview() {
		previewSkinPath = null;
		previewSkinHash = null;
		previewSkinStandard = false;
	}

	private void refreshSkinPreview() {
		String path = cleanPath(pathBox.text());
		if (path.isEmpty()) {
			clearSkinPreview();
			return;
		}
		try {
			byte[] png = SkinFiles.read(new File(path));
			String hash = DollStudio.hashOf(png);
			ArcticClient.looks().studio().remember(hash, png);
			previewSkinPath = path;
			previewSkinHash = hash;
			previewSkinSlim = addModel == 0 ? SkinFiles.guessSlim(png) : addModel == 2;
			previewSkinStandard = Looks.isStandardSkinSize(png);
		} catch (java.io.IOException | RuntimeException e) {
			clearSkinPreview();
		}
	}

	private static String cleanPath(String raw) {
		String path = raw == null ? "" : raw.trim();
		if (path.length() > 1 && path.startsWith("\"") && path.endsWith("\"")) {
			path = path.substring(1, path.length() - 1);
		}
		return path;
	}

	private void addSkin(final Host host) {
		final Looks looks = ArcticClient.looks();
		final LauncherSkins library = ArcticClient.launcherSkins();
		final String rawName = nameBox.text().trim();
		String path = cleanPath(pathBox.text());
		final byte[] png;
		try {
			png = SkinFiles.read(path.isEmpty() ? null : new File(path));
		} catch (java.io.IOException | RuntimeException e) {
			String key = e.getMessage();
			addProblem = Lang.t(key != null && key.startsWith("looks.") ? key : "looks.not_a_skin_file");
			host.rebuild();
			return;
		}
		final String name;
		if (library.available() || looks.signedIn()) {
			String nameProblem = SkinNames.problem(rawName);
			if (nameProblem != null) {
				addProblem = Lang.t(nameProblem);
				host.rebuild();
				return;
			}
			name = rawName;
		} else {
			name = rawName.isEmpty() ? SkinFiles.nameOf(new File(path)) : rawName;
		}
		final boolean slim = addModel == 0 ? SkinFiles.guessSlim(png) : addModel == 2;
		adding = false;
		clearSkinPreview();
		nameBox.text("");
		pathBox.text("");
		host.rebuild();
		looks.applySkinForActiveAccount(name, png, slim, library);
	}

	// ---- Capes ---------------------------------------------------------------------------------

	private int capes(Host host, Scroll scroll, int y0, int w) {
		final Looks looks = ArcticClient.looks();
		final Look mine = looks.myLook();
		final String worn = mine == null ? null : mine.cape;
		final List<Wardrobe.Entry> entries = Wardrobe.entries(looks.cosmetics().items());
		List<Card> cards = new ArrayList<Card>();
		if (Wardrobe.matches(Lang.t("looks.no_cape"), search) && (!equippedOnly || worn == null)) {
			cards.add(new Card(Lang.t("looks.no_cape"), null, worn == null, Card.NONE, null, null) {
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					return now.withCape(null);
				}

				@Override
				void pick() {
					if (!isWorn) {
						looks.apply(LookEdit.noCape());
					}
				}
			});
		}
		List<String> ownCapes = new ArrayList<String>(ArcticClient.launcherSkins().capes());
		if (worn != null && looks.presetFor(worn) == null && !ownCapes.contains(worn)) {
			ownCapes.add(0, worn);
		}
		String yourCapeLabel = Lang.t("looks.your_cape");
		for (int i = 0; i < ownCapes.size(); i++) {
			final String hash = ownCapes.get(i);
			final boolean isWorn = hash.equals(worn);
			String label = ownCapes.size() > 1 ? yourCapeLabel + " #" + (i + 1) : yourCapeLabel;
			if (!Wardrobe.matches(label, search) || (equippedOnly && !isWorn)) {
				continue;
			}
			cards.add(new Card(label, null, isWorn, Card.CAPE, hash, null) {
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					List<String> kept = Wardrobe.withoutCapes(entries, now.cosmetics);
					DollStudio.Spec with = now.withCape(hash);
					return kept == null ? with : with.withCosmetics(kept);
				}

				@Override
				void pick() {
					if (isWorn) {
						looks.apply(LookEdit.noCape());
						return;
					}
					LookEdit edit = LookEdit.capeHash(hash);
					List<String> kept = Wardrobe.withoutCapes(entries, wornIds());
					looks.apply(kept == null ? edit : edit.then(LookEdit.cosmetics(kept)));
				}
			});
		}
		for (final Preset p : looks.presets()) {
			final boolean isWorn = p.has(worn);
			if (!Wardrobe.matches(p.name, search) || (equippedOnly && !isWorn)) {
				continue;
			}
			cards.add(new Card(p.name, null, isWorn, Card.CAPE, p.texture, null) {
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					List<String> kept = Wardrobe.withoutCapes(entries, now.cosmetics);
					DollStudio.Spec with = now.withCape(p.texture);
					return kept == null ? with : with.withCosmetics(kept);
				}

				@Override
				void pick() {
					if (isWorn) {
						looks.apply(LookEdit.noCape());
						return;
					}
					// A flat cape takes the place of a 3D one (as in the launcher).
					LookEdit edit = looks.capeEdit(p.id);
					List<String> kept = Wardrobe.withoutCapes(entries, wornIds());
					looks.apply(kept == null ? edit : edit.then(LookEdit.cosmetics(kept)));
				}
			});
		}
		int end = grid(host, scroll, cards, y0, w);
		if (looks.presets().isEmpty()) {
			end = note(host, scroll, looks.busy() ? Lang.t("looks.loading") : Lang.t("looks.couldnt_reach_arctic_try_again_later"), end, w);
			if (!looks.busy()) {
				put(host, scroll, new Button(Lang.t("common.retry"), looks::open), left, end, 90, 18);
				end += 18 + GAP;
			}
		}
		return end;
	}

	// ---- Cosmetics -----------------------------------------------------------------------------

	private int cosmetics(Host host, Scroll scroll, final List<Wardrobe.Entry> entries, int y0, int w) {
		final Looks looks = ArcticClient.looks();
		final List<String> worn = wornIds();
		List<Card> cards = new ArrayList<Card>();
		boolean legacy = Wardrobe.LEGACY.equals(section);
		for (final Wardrobe.Entry e : Wardrobe.in(entries, section, search, equippedOnly, worn)) {
			final boolean isWorn = worn.contains(e.id);
			// Seen from behind where it is worn there.
			boolean behind = "back".equals(e.slot) || Wardrobe.CAPE_SLOT.equals(e.slot);
			cards.add(new Card(e.name, legacy ? sectionName(Wardrobe.slotKey(e.slot)) : null, isWorn, Card.ITEM, "item/" + e.id,
					DollStudio.Spec.item(e.id), behind ? 2.6f : 0.5f) {
				@Override
				DollStudio.Spec onYou(DollStudio.Spec now) {
					return now.withCosmetics(Wardrobe.wearAfter(entries, now.cosmetics, e, isWorn));
				}

				@Override
				void pick() {
					looks.apply(LookEdit.cosmetics(Wardrobe.wearAfter(entries, wornIds(), e, isWorn)));
				}
			});
		}
		int end = grid(host, scroll, cards, y0, w);
		if (cards.isEmpty()) {
			boolean loading = !looks.cosmetics().loaded();
			end = note(host, scroll, Lang.t(loading ? "looks.loading" : "looks.nothing_here_yet"), end, w);
		}
		if (!worn.isEmpty() && search.trim().isEmpty()) {
			put(host, scroll, new Button(Lang.t("looks.remove_all"), () -> looks.apply(LookEdit.cosmetics(Collections.<String>emptyList()))),
					left, end, 90, 16);
			end += 16 + GAP;
		}
		return end;
	}

	private static List<String> wornIds() {
		Look mine = ArcticClient.looks().myLook();
		return mine == null ? Collections.<String>emptyList() : mine.cosmetics;
	}

	static String sectionName(String id) {
		switch (id) {
			case Wardrobe.SKINS:
				return Lang.t("looks.skins");
			case Wardrobe.CAPES:
				return Lang.t("looks.capes");
			case Wardrobe.LEGACY:
				return Lang.t("looks.legacy");
			case GalleryView.SECTION:
				return Lang.t("looks.gallery");
			case "head":
				return Lang.t("looks.head");
			case "face":
				return Lang.t("looks.face");
			case "cape":
				return Lang.t("looks.capes_3d");
			case "back":
				return Lang.t("looks.slot_back");
			case "shoulders":
				return Lang.t("looks.shoulders");
			case "arms":
				return Lang.t("looks.arms");
			case "aura":
				return Lang.t("looks.auras");
			default:
				return Lang.t("looks.body");
		}
	}

	// ---- Drawing ---------------------------------------------------------------------------------

	@Override
	public void draw(Gfx g, Style s, int mx, int my) {
		Looks looks = ArcticClient.looks();
		looks.menuOpen();
		madeThisFrame = 0;
		if (adding && Wardrobe.SKINS.equals(section) && previewSkinHash != null && trying == null) {
			trying = preview.wearing().withSkin(previewSkinHash, previewSkinSlim);
			String typed = nameBox.text().trim();
			tryingName = typed.isEmpty() ? SkinFiles.nameOf(new File(previewSkinPath)) : typed;
		}
		// The cards say what is pointed at while they draw; the player (drawn after them) shows it.
		preview.trying = trying;
		preview.tryingName = tryingName;
		trying = null;
		tryingName = null;
		Looks.Failure failure = looks.failure();
		if (failure != null && failure.serial != seenFailure) {
			seenFailure = failure.serial;
			toast = failure.message;
			toastAt = System.currentTimeMillis();
		}
	}

	/** A failed save says so, over the cards, until it fades. */
	@Override
	public void drawAbove(Gfx g, Style s, int mx, int my) {
		if (toast == null) {
			return;
		}
		long age = System.currentTimeMillis() - toastAt;
		if (age > TOAST_MS) {
			toast = null;
			return;
		}
		float fade = age > TOAST_MS - 400 ? (TOAST_MS - age) / 400f : Math.min(1f, age / 150f);
		int room = Math.max(60, listRight - left - 12);
		String text = Draw.fit(g, toast, room - 14);
		int tw = Math.min(room, g.textWidth(text) + 14);
		int x0 = left + (listRight - left - tw) / 2;
		int y1 = bottom - 6;
		int y0 = y1 - 18;
		Draw.round(g, x0, y0, x0 + tw, y1, 3, Draw.alpha(0xFF2A1218, 0.96f * fade));
		Draw.outline(g, x0, y0, x0 + tw, y1, 3, Draw.alpha(ERROR, fade));
		Draw.centered(g, text, x0 + tw / 2, y0 + 5, Draw.alpha(ERROR, Math.max(0.05f, fade)), false);
	}

	@Override
	public void tick(Host host) {
		if (GalleryView.SECTION.equals(section)) {
			gallery.tick();
		}
	}

	@Override
	public boolean wheel(double mx, double my, double amount) {
		if (!previewShown || !preview.contains(mx, my)) {
			return false;
		}
		zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom * (float) Math.pow(1.12, amount)));
		return true;
	}

	@Override
	public String state() {
		Looks looks = ArcticClient.looks();
		Look mine = looks.myLook();
		LauncherSkins library = ArcticClient.launcherSkins();
		StringBuilder state = new StringBuilder();
		state.append(section).append('|').append(search).append('|').append(equippedOnly).append('|').append(adding).append('|').append(addModel);
		state.append('|').append(addProblem).append('|').append(foundSerial).append('|').append(looks.signedIn());
		state.append('|').append(mine == null ? null : mine.skin).append('|').append(mine != null && mine.slim);
		state.append('|').append(mine == null ? null : mine.cape).append('|').append(mine == null ? null : mine.cosmetics);
		state.append('|').append(looks.presets().size()).append('|').append(looks.cosmetics().items().size()).append('|').append(looks.cosmetics().loaded());
		state.append('|').append(library.skins().size()).append('|').append(library.capes().size()).append('|').append(library.loaded()).append('|').append(library.problem());
		state.append('|').append(looks.presets().isEmpty() && looks.busy()).append('|').append(looks.studio().ownSkinSlim());
		state.append('|').append(looks.isOfflineAccount());
		if (GalleryView.SECTION.equals(section)) {
			state.append('|').append(gallery.state());
		}
		return state.toString();
	}

	/**
	 * One thing to wear: its picture, its name, whether it's on. Pointing at it tries it on; a click
	 * wears it or takes it off.
	 */
	private abstract class Card extends Widget {
		static final int ITEM = 0;
		static final int SKIN = 1;
		static final int CAPE = 2;
		static final int NONE = 3;
		static final int ADD = 4;

		private final String name;
		private final String detail;
		final boolean isWorn;
		private final int kind;
		/** The picture: a card picture's name (skins, items), or a cape's texture hash. */
		private final String picture;
		private final DollStudio.Spec pictured;
		private final float pictureYaw;

		Card(String name, String detail, boolean isWorn, int kind, String picture, DollStudio.Spec pictured) {
			this(name, detail, isWorn, kind, picture, pictured, 0.5f);
		}

		Card(String name, String detail, boolean isWorn, int kind, String picture, DollStudio.Spec pictured, float pictureYaw) {
			this.name = name;
			this.detail = detail;
			this.isWorn = isWorn;
			this.kind = kind;
			this.picture = picture;
			this.pictured = pictured;
			this.pictureYaw = pictureYaw;
		}

		/** The look with this card picked, from the look now (null: nothing to try on). */
		abstract DollStudio.Spec onYou(DollStudio.Spec now);

		abstract void pick();

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			if (!onScreen()) {
				// Scrolled out of sight: nothing drawn, and no picture asked for.
				return;
			}
			if (contains(mx, my)) {
				DollStudio.Spec on = onYou(preview.wearing());
				if (on != null) {
					trying = on;
					tryingName = isWorn && kind == ITEM ? null : name;
				}
			}
			Skin.card(g, s, x, y, w, h, hover, isWorn);
			int box = Math.min(w - 8, h - 26);
			int bx = x + (w - box) / 2;
			int by = y + 4;
			picture(g, s, bx, by, box);
			int ty = y + h - 20;
			Draw.centered(g, Draw.fitCentered(g, name, w - 6, x + w / 2, ty), x + w / 2, ty, isWorn ? s.accent : s.text, false);
			String under = isWorn ? Lang.t("looks.equipped") : detail;
			if (under != null) {
				Draw.centered(g, Draw.fitCentered(g, under, w - 6, x + w / 2, ty + 10), x + w / 2, ty + 10, isWorn ? s.accent : s.muted, false);
			}
		}

		private void picture(Gfx g, Style s, int bx, int by, int box) {
			Looks looks = ArcticClient.looks();
			if (kind == CAPE) {
				int capeW = box * 10 / 16;
				int capeX = bx + (box - capeW) / 2;
				if (!capeThumbnail(g, looks, picture, capeX, by, capeW, box)) {
					placeholder(g, s, capeX, by, capeW, box);
				}
				return;
			}
			if (kind == NONE || kind == ADD) {
				int cx = bx + box / 2;
				int cy = by + box / 2;
				int r = Math.max(6, box / 4);
				Draw.outline(g, cx - r, cy - r, cx + r, cy + r, r, s.muted);
				if (kind == ADD) {
					g.fill(cx - r / 2, cy, cx + r / 2 + 1, cy + 1, s.accent);
					g.fill(cx, cy - r / 2, cx + 1, cy + r / 2 + 1, s.accent);
				} else {
					g.fill(cx - r / 2, cy, cx + r / 2 + 1, cy + 1, s.muted);
				}
				return;
			}
			DollStudio.Thumb thumb = looks.studio().thumb(picture, pictured, pictureYaw);
			String texture = thumbTexture(thumb, picture);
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
			pick();
			return true;
		}
	}

	/** Card pictures made textures this frame: a page of them coming in at once is spread over a few frames. */
	private static int madeThisFrame;
	private static final int MADE_PER_FRAME = 2;

	/** Draw the outside face from the current 2:1 frame, using the logical cape layout at any resolution. */
	static boolean capeThumbnail(Gfx g, Looks looks, String hash, int x, int y, int w, int h) {
		if (!looks.capeTexture(hash)) {
			return false;
		}
		g.texture("look:" + looks.frame(hash), x, y, w, h, 1f, 1f, 10, 16, 64, 32);
		return true;
	}

	/**
	 * A card's finished picture as a texture, made the first time it's drawn: null while it isn't drawn yet,
	 * or this frame has made enough already (it is made on a later one).
	 */
	static String thumbTexture(DollStudio.Thumb thumb, String picture) {
		int[] fresh = thumb.argb;
		if (fresh != null && madeThisFrame < MADE_PER_FRAME) {
			madeThisFrame++;
			thumb.texture = ArcticClient.platform().pixels("thumb/" + textureName(picture), fresh, DollStudio.Thumb.SIZE, DollStudio.Thumb.SIZE);
			thumb.argb = null;
		}
		return thumb.texture;
	}

	/** A texture name from a picture name: lowercase letters, digits, '_', '-' and '/' only. */
	static String textureName(String picture) {
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < picture.length(); i++) {
			char c = Character.toLowerCase(picture.charAt(i));
			out.append(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '-' || c == '/' ? c : '_');
		}
		return out.toString();
	}

	/**
	 * You, on the right: the stand-in player wearing your look (and what's pointed at), turning by
	 * itself until it is dragged. Drag to turn, the wheel (or + and -) to zoom.
	 */
	private static final class Preview extends Widget {
		static long draggedAt;
		DollStudio.Spec trying;
		String tryingName;
		private double lastX;
		private double lastY;
		private boolean dragging;
		private long clickedAt;
		private long lastFrame;
		private long shownSerial = -1;
		private String texture;
		private int textureW;
		private int textureH;

		/** What you wear now (your published look, with unsaved changes). */
		DollStudio.Spec wearing() {
			return DollStudio.Spec.of(ArcticClient.looks().myLook());
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			Skin.inset(g, s, x, y, x + w, y + h);
			long now = System.currentTimeMillis();
			float step = lastFrame == 0 ? 0f : Math.min(0.1f, (now - lastFrame) / 1000f);
			lastFrame = now;
			if (!dragging && now - draggedAt > AUTO_TURN_AFTER_MS) {
				yaw += step * AUTO_TURN_SPEED;
			}
			Looks looks = ArcticClient.looks();
			DollStudio studio = looks.studio();
			float px = g.pixelScale();
			int iw = w - 4;
			int ih = h - 4;
			studio.show(trying != null ? trying : wearing(), Math.round(iw * px), Math.round(ih * px), yaw, pitch, zoom);
			DollStudio.Frame frame = studio.frame();
			if (frame != null && frame.serial != shownSerial) {
				shownSerial = frame.serial;
				texture = ArcticClient.platform().pixels("doll", frame.argb, frame.width, frame.height);
				textureW = frame.width;
				textureH = frame.height;
			}
			if (texture != null) {
				g.texture(texture, x + 2, y + 2, iw, ih, 0, 0, textureW, textureH, textureW, textureH);
			} else {
				Draw.centered(g, Draw.fitCentered(g, Lang.t("looks.loading"), w - 8, x + w / 2, y + h / 2 - 4), x + w / 2, y + h / 2 - 4, s.muted, false);
			}
			String header = tryingName != null
					? Lang.t("looks.trying_on") + ": " + tryingName
					: Lang.t("looks.preview_title");
			int pillW = Math.min(w - 10, g.textWidth(header) + 12);
			int px0 = x + (w - pillW) / 2;
			Skin.outlined(g, px0, y + 4, px0 + pillW, y + 17, 3,
					tryingName != null ? Draw.alpha(s.accent, 0.22f) : Draw.alpha(s.panel, 0.72f),
					tryingName != null ? s.accent : Draw.alpha(s.border, 0.65f));
			String headerText = Draw.fitCentered(g, header, pillW - 6, x + w / 2, y + 7);
			Draw.centered(g, headerText, x + w / 2, y + 7, tryingName != null ? s.accent : s.muted, false);
			if (h > 120 && w >= 110 && zoom <= 1.1f) {
				// (Out of the way once you've zoomed in.) As many parts of the hint to a line as fit, the last line just above the buttons.
				List<String> lines = new ArrayList<String>();
				String line = "";
				for (String part : Lang.t("looks.drag_to_turn_scroll_to_zoom").split(" \u00b7 ")) {
					String longer = line.isEmpty() ? part : line + " \u00b7 " + part;
					if (!line.isEmpty() && g.textWidth(longer) > w - 10) {
						lines.add(line);
						line = part;
					} else {
						line = longer;
					}
				}
				lines.add(line);
				int ty = y + h - 21 - lines.size() * 10;
				for (String text : lines) {
					Draw.centered(g, Draw.fitCentered(g, text, w - 8, x + w / 2, ty), x + w / 2, ty, Draw.alpha(s.muted, 0.8f), false);
					ty += 10;
				}
			}
		}

		@Override
		public boolean click(double mx, double my, int button) {
			if (button != Keys.MOUSE_LEFT) {
				return false;
			}
			long now = System.currentTimeMillis();
			if (now - clickedAt < DOUBLE_CLICK_MS) {
				// A double click puts the view back.
				resetView();
				clickedAt = 0;
				return true;
			}
			clickedAt = now;
			dragging = true;
			lastX = mx;
			lastY = my;
			draggedAt = now;
			return true;
		}

		@Override
		public boolean drag(double mx, double my, int button) {
			if (!dragging) {
				return false;
			}
			yaw -= (float) (mx - lastX) * 0.02f;
			pitch = Math.max(-1.1f, Math.min(1.1f, pitch + (float) (my - lastY) * 0.012f));
			lastX = mx;
			lastY = my;
			draggedAt = System.currentTimeMillis();
			return true;
		}

		@Override
		public void release(double mx, double my, int button) {
			endDrag();
		}

		void endDrag() {
			if (dragging) {
				dragging = false;
				draggedAt = System.currentTimeMillis();
			}
		}
	}
}
