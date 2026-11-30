package com.arcticlauncher.client.menu;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.looks.Cosmetics;
import com.arcticlauncher.client.looks.Look;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.looks.Preset;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Label;
import com.arcticlauncher.client.ui.Scroll;
import com.arcticlauncher.client.ui.Widget;

/**
 * Wear or take off Arctic capes and cosmetics in game, with you (live) on the
 * right. The cape and cosmetic tiles are the ones the old in-game Looks menu
 * had; saving goes through {@link Looks} like the launcher's Cosmetics tab.
 */
final class CosmeticsTab implements MenuTab {
	private static final int PREVIEW = 90;
	private static final int GAP = 4;
	private static final int CAPE_W = 50;
	private static final int CAPE_H = 58;
	private static final int ITEM_W = 110;
	private static final int ITEM_H = 30;

	/** 0 capes, 1 cosmetics; remembered while the game runs. */
	static int page;
	private boolean requested;
	private int left;
	private int top;
	private int width;
	private int bottom;
	private boolean preview;

	@Override
	public String title() {
		return Lang.t("mods.cosmetics");
	}

	@Override
	public String hint() {
		return Lang.t("looks.every_arctic_player_sees_your_cosmetics");
	}

	@Override
	public String status() {
		String s = ArcticClient.looks().status();
		return s == null || s.isEmpty() ? null : s;
	}

	@Override
	public void build(Host host, int x, int top, int w, int bottom) {
		this.left = x;
		this.top = top;
		this.width = w;
		this.bottom = bottom;
		Looks looks = ArcticClient.looks();
		if (!requested && looks.presets().isEmpty() && !looks.busy()) {
			// The cape catalog (and the Arctic sign-in) load the first time this opens.
			requested = true;
			looks.open();
		}
		preview = w >= 260;
		int listW = preview ? w - PREVIEW - 8 : w;
		String[] pages = {Lang.t("looks.capes"), Lang.t("mods.cosmetics")};
		int pageW = Math.min(90, (listW - GAP) / 2);
		for (int i = 0; i < pages.length; i++) {
			int p = i;
			host.add(new Button(pages[i], () -> {
				page = p;
				host.rebuild();
			}).selected(i == page)).bounds(x + i * (pageW + GAP), top, pageW, 16);
		}
		int listTop = top + 22;
		Scroll scroll = host.scroll(x, listTop, x + listW, bottom);
		int end = page == 0 ? capes(host, scroll, looks, listTop, listW) : cosmetics(host, scroll, listTop, listW);
		if (looks.presets().isEmpty() && !looks.busy()) {
			scroll.add(host.add(new Button(Lang.t("common.retry"), () -> ArcticClient.looks().open())))
					.bounds(left, end, 90, 18);
			end += 18 + GAP;
		}
		scroll.extendTo(end);
		scroll.settle();
	}

	/** "No cape" and every Arctic cape; returns the bottom edge. */
	private int capes(Host host, Scroll scroll, Looks looks, int y0, int listW) {
		List<Preset> presets = looks.presets();
		Look mine = looks.myLook();
		String worn = mine == null ? null : mine.cape;
		int count = presets.size() + 1;
		int cols = Math.max(1, listW / (CAPE_W + GAP));
		int tileW = (listW - (cols - 1) * GAP) / cols;
		boolean canWear = looks.signedIn() && !looks.busy();
		for (int i = 0; i < count; i++) {
			Preset p = i == 0 ? null : presets.get(i - 1);
			boolean isWorn = p == null ? worn == null : p.has(worn);
			CapeTile tile = new CapeTile(p == null ? null : p.id, p == null ? Lang.t("looks.no_cape") : p.name,
					p == null ? null : p.texture, isWorn);
			tile.enabled = canWear;
			scroll.add(host.add(tile)).bounds(left + (i % cols) * (tileW + GAP), y0 + (i / cols) * (CAPE_H + GAP), tileW, CAPE_H);
		}
		return y0 + (count + cols - 1) / cols * (CAPE_H + GAP);
	}

	/** Every Arctic cosmetic, and "Remove all" while something is worn; returns the bottom edge. */
	private int cosmetics(Host host, Scroll scroll, int y0, int listW) {
		Looks looks = ArcticClient.looks();
		Look mine = looks.myLook();
		List<Cosmetics.Item> items = looks.cosmetics().items();
		int cols = Math.max(1, listW / ITEM_W);
		int tileW = (listW - (cols - 1) * GAP) / cols;
		// Clicks while a save is going are queued (the newest is sent next).
		boolean canWear = looks.signedIn();
		for (int i = 0; i < items.size(); i++) {
			Cosmetics.Item item = items.get(i);
			CosmeticTile tile = new CosmeticTile(item, mine != null && mine.cosmetics.contains(item.id));
			tile.enabled = canWear;
			scroll.add(host.add(tile)).bounds(left + (i % cols) * (tileW + GAP), y0 + (i / cols) * (ITEM_H + GAP), tileW, ITEM_H);
		}
		int end = y0 + (items.size() + cols - 1) / cols * (ITEM_H + GAP);
		if (items.isEmpty()) {
			scroll.add(host.add(new Label(Lang.t("looks.loading"), Label.Kind.MUTED))).bounds(left, end, listW, 12);
			end += 12 + GAP;
		}
		if (mine != null && !mine.cosmetics.isEmpty()) {
			Button off = new Button(Lang.t("looks.remove_all"),
					() -> ArcticClient.looks().wearCosmetics(Collections.<String>emptyList()));
			off.enabled = canWear;
			scroll.add(host.add(off)).bounds(left, end, 90, 18);
			end += 18 + GAP;
		}
		return end;
	}

	/** You, live, wearing what's picked (and what's pointed at). */
	@Override
	public void draw(Gfx g, Style s, int mx, int my) {
		ArcticClient.looks().menuOpen();
		if (!preview) return;
		int x1 = left + width;
		int x0 = x1 - PREVIEW;
		Skin.inset(g, s, x0, top, x1, bottom);
		if (!ArcticClient.platform().inWorld()) {
			Draw.centered(g, Draw.fitCentered(g, Lang.t("looks.in_a_world"), PREVIEW - 6, (x0 + x1) / 2, (top + bottom) / 2 - 4),
					(x0 + x1) / 2, (top + bottom) / 2 - 4, s.muted, false);
		} else {
			g.player(x0 + 2, top + 2, x1 - 2, bottom - 2, (bottom - top) / 3, mx, my);
		}
	}

	@Override
	public String state() {
		Looks looks = ArcticClient.looks();
		Look mine = looks.myLook();
		StringBuilder state = new StringBuilder();
		state.append(page).append('|').append(looks.busy()).append('|').append(looks.signedIn()).append('|').append(looks.status());
		state.append('|').append(mine == null ? null : mine.cape).append('|').append(mine == null ? null : mine.cosmetics);
		state.append('|').append(looks.presets().size()).append('|').append(looks.cosmetics().items().size());
		return state.toString();
	}

	static String slotName(String slot) {
		switch (slot == null ? "" : slot) {
			case "head":
				return Lang.t("looks.head");
			case "face":
				return Lang.t("looks.face");
			case "back":
				return Lang.t("looks.slot_back");
			case "shoulders":
				return Lang.t("looks.shoulders");
			case "arms":
				return Lang.t("looks.arms");
			default:
				return Lang.t("looks.body");
		}
	}

	/** A cape to wear (or "No cape"), showing the cape's front. */
	static final class CapeTile extends Widget {
		private final String presetId;
		private final String name;
		private final String texture;
		private final boolean worn;

		CapeTile(String presetId, String name, String texture, boolean worn) {
			this.presetId = presetId;
			this.name = name;
			this.texture = texture;
			this.worn = worn;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			Skin.button(g, s, x, y, w, h, enabled || worn, worn ? 1f : hover);
			if (worn) {
				Draw.outline(g, x, y, x + w, y + h, 2, s.accent);
			}
			int capeH = h - 18;
			int capeW = capeH * 10 / 16;
			int cx = x + (w - capeW) / 2;
			if (texture != null && ArcticClient.looks().texture(texture)) {
				// Cape front: (1,1) 10x16 of a 64x32 layout; presets are 2x.
				g.texture("look:" + ArcticClient.looks().frame(texture), cx, y + 5, capeW, capeH, 2f, 2f, 20, 32, 128, 64);
			} else if (texture == null) {
				Draw.centered(g, "-", x + w / 2, y + 5 + capeH / 2 - 4, s.muted, false);
			}
			Draw.centered(g, Draw.fitCentered(g, name, w - 4, x + w / 2, y + h - 11), x + w / 2, y + h - 11,
					worn ? s.accent : s.text, false);
		}

		@Override
		public boolean click(double mx, double my, int button) {
			if (button != Keys.MOUSE_LEFT || worn || !enabled) {
				return false;
			}
			ArcticClient.looks().wearCape(presetId);
			return true;
		}
	}

	/** One cosmetic: click to wear it (replacing the one in its slot) or take it off. */
	static final class CosmeticTile extends Widget {
		private final Cosmetics.Item item;
		private final boolean worn;

		CosmeticTile(Cosmetics.Item item, boolean worn) {
			this.item = item;
			this.worn = worn;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			if (enabled && contains(mx, my)) {
				// Try it on: you on the right wear it while it's pointed at.
				ArcticClient.looks().tryOn(after(item, worn));
			}
			Skin.button(g, s, x, y, w, h, enabled || worn, worn ? 1f : hover);
			if (worn) {
				Draw.outline(g, x, y, x + w, y + h, 2, s.accent);
			}
			g.text(Draw.fit(g, item.name, w - 8, x + 4, y + 5), x + 4, y + 5, worn ? s.accent : s.text, false);
			String slot = slotName(item.slot);
			g.text(Draw.fit(g, worn ? slot + " · " + Lang.t("looks.equipped") : slot, w - 8), x + 4, y + 17, s.muted, false);
		}

		@Override
		public boolean click(double mx, double my, int button) {
			if (!enabled || button != Keys.MOUSE_LEFT) {
				return false;
			}
			ArcticClient.looks().wearCosmetics(after(item, worn));
			return true;
		}
	}

	/** What you'd wear after clicking {@code item}: the rest, plus it in its slot (or nothing there if it's worn). */
	static List<String> after(Cosmetics.Item item, boolean worn) {
		Look mine = ArcticClient.looks().myLook();
		List<String> next = new ArrayList<String>();
		Cosmetics cosmetics = ArcticClient.looks().cosmetics();
		for (String id : mine == null ? Collections.<String>emptyList() : mine.cosmetics) {
			Cosmetics.Item other = cosmetics.item(id);
			if (other != null && !other.slot.equals(item.slot)) {
				next.add(id);
			}
		}
		if (!worn) {
			next.add(item.id);
		}
		return next;
	}
}
