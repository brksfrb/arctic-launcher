package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.Badge;
import com.arcticlauncher.client.gfx.BrandMark;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.looks.Look;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.looks.NametagStyle;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Widget;

/**
 * Custom nametag & badge animation editor: pick gradient/solid/rainbow name colors, name animations,
 * speed presets, and non-role badge shine while keeping server/role badge colors intact.
 */
final class NametagTab implements MenuTab {
	private static final int PREVIEW_H = 44;
	private static final int ERROR_COLOR = 0xFFFF7A85;
	private static final int[] NAME_PALETTE = {
		0xFF2EB1EC, 0xFF38BDF8, 0xFF60A5FA, 0xFFA78BFA,
		0xFFF472B6, 0xFFFB7185, 0xFFFBBF24, 0xFF34D399,
		0xFFFFFFFF
	};
	private static final String[] BADGE_ANIMS = {
		NametagStyle.BADGE_NONE, NametagStyle.BADGE_SHINE, NametagStyle.BADGE_PULSE
	};
	private static final String[] NAME_MODES = {
		NametagStyle.NAME_DEFAULT, NametagStyle.NAME_SOLID, NametagStyle.NAME_GRADIENT, NametagStyle.NAME_RAINBOW
	};
	private static final String[] NAME_ANIMS = {
		NametagStyle.ANIM_NONE, NametagStyle.ANIM_SHINE, NametagStyle.ANIM_PULSE, NametagStyle.ANIM_RAINBOW, NametagStyle.ANIM_WAVE
	};

	private NametagStyle draft;
	private int seenFailure = -1;
	private boolean initialized;

	@Override
	public String title() {
		return Lang.t("mods.custom_nametag");
	}

	@Override
	public String hint() {
		return Lang.t("mods.custom_nametag_hint");
	}

	@Override
	public void build(final Host host, int x, int top, int w, int bottom) {
		final Looks looks = ArcticClient.looks();
		final ClientConfig c = ArcticClient.config();
		if (!initialized) {
			initialized = true;
			if (looks != null) {
				looks.refreshOwn();
				Look mine = looks.myLook();
				draft = mine != null ? mine.nametag : NametagStyle.DEFAULT;
				seenFailure = looks.failure() == null ? 0 : looks.failure().serial;
			} else {
				draft = NametagStyle.DEFAULT;
			}
		}
		if (draft == null) {
			draft = NametagStyle.DEFAULT;
		}

		Form f = new Form(host, x, top, w, bottom);

		f.section(Lang.t("mods.nametag_preview"));
		int py = f.row(PREVIEW_H + 6);
		f.put(new PreviewCard(() -> draft, looks), x, py + 2, w, PREVIEW_H);

		f.badgeStyles();

		String[] badgeAnimLabels = {
			Lang.t("mods.nametag_anim_none"),
			Lang.t("mods.nametag_anim_shine"),
			Lang.t("mods.nametag_anim_pulse")
		};
		f.choice(Lang.t("mods.badge_animation"), badgeAnimLabels,
				() -> indexOf(BADGE_ANIMS, draft.badgeAnim),
				i -> draft = NametagStyle.of(BADGE_ANIMS[i], draft.nameMode, draft.nameColor, draft.nameColor2, draft.nameAnim, draft.speed));

		f.section(Lang.t("mods.nametag_text"));
		String[] modeLabels = {
			Lang.t("mods.nametag_mode_default"),
			Lang.t("mods.nametag_mode_solid"),
			Lang.t("mods.nametag_mode_gradient"),
			Lang.t("mods.nametag_mode_rainbow")
		};
		f.choice(Lang.t("mods.nametag_color_mode"), modeLabels,
				() -> indexOf(NAME_MODES, draft.nameMode),
				i -> draft = NametagStyle.of(draft.badgeAnim, NAME_MODES[i],
						draft.nameColor == null && !NametagStyle.NAME_DEFAULT.equals(NAME_MODES[i]) ? NametagStyle.DEFAULT_PRIMARY_RGB : draft.nameColor,
						draft.nameColor2 == null && NametagStyle.NAME_GRADIENT.equals(NAME_MODES[i]) ? NametagStyle.DEFAULT_SECONDARY_RGB : draft.nameColor2,
						draft.nameAnim, draft.speed));

		if (NametagStyle.NAME_SOLID.equals(draft.nameMode) || NametagStyle.NAME_GRADIENT.equals(draft.nameMode)) {
			f.swatches(Lang.t("mods.primary_color"), NAME_PALETTE,
					() -> 0xFF000000 | draft.primaryRgb(),
					argb -> draft = NametagStyle.of(draft.badgeAnim, draft.nameMode, argb & 0xFFFFFF, draft.nameColor2, draft.nameAnim, draft.speed));
		}
		if (NametagStyle.NAME_GRADIENT.equals(draft.nameMode)) {
			f.swatches(Lang.t("mods.secondary_color"), NAME_PALETTE,
					() -> 0xFF000000 | draft.secondaryRgb(),
					argb -> draft = NametagStyle.of(draft.badgeAnim, draft.nameMode, draft.nameColor, argb & 0xFFFFFF, draft.nameAnim, draft.speed));
		}

		String[] animLabels = {
			Lang.t("mods.nametag_anim_none"),
			Lang.t("mods.nametag_anim_shine"),
			Lang.t("mods.nametag_anim_pulse"),
			Lang.t("mods.nametag_anim_rainbow"),
			Lang.t("mods.nametag_anim_wave")
		};
		f.choice(Lang.t("mods.nametag_animation"), animLabels,
				() -> indexOf(NAME_ANIMS, draft.nameAnim),
				i -> draft = NametagStyle.of(draft.badgeAnim, draft.nameMode, draft.nameColor, draft.nameColor2, NAME_ANIMS[i], draft.speed));

		String[] speedLabels = {
			Lang.t("mods.nametag_speed_slow"),
			Lang.t("mods.nametag_speed_normal"),
			Lang.t("mods.nametag_speed_fast")
		};
		f.choice(Lang.t("mods.nametag_speed"), speedLabels,
				() -> draft.speed,
				i -> draft = NametagStyle.of(draft.badgeAnim, draft.nameMode, draft.nameColor, draft.nameColor2, draft.nameAnim, i));

		int actionY = f.row(24);
		int gap = 6;
		int half = (w - gap) / 2;
		Button save = new Button(Lang.t("mods.save_nametag"), () -> {
			if (looks != null && looks.signedIn() && !looks.busy()) {
				seenFailure = looks.failure() == null ? 0 : looks.failure().serial;
				looks.wearNametag(draft);
				host.rebuild();
			}
		}).primary();
		save.enabled(looks != null && looks.signedIn() && !looks.busy());
		f.put(save, x, actionY + 2, half, 20);
		Button reset = new Button(Lang.t("mods.reset_nametag"), () -> {
			draft = NametagStyle.DEFAULT;
			if (looks != null && looks.signedIn() && !looks.busy()) {
				seenFailure = looks.failure() == null ? 0 : looks.failure().serial;
				looks.wearNametag(NametagStyle.DEFAULT);
			}
			host.rebuild();
		});
		f.put(reset, x + half + gap, actionY + 2, w - half - gap, 20);

		f.put(new Widget() {
			@Override
			protected void draw(Gfx g, Style s, int mx, int my, float dt) {
				String msg;
				int col = s.muted;
				if (looks == null || !looks.signedIn()) {
					msg = Lang.t("mods.launch_with_your_arctic_account_to_choose_a");
				} else {
					Looks.Failure fail = looks.failure();
					if (fail != null && fail.serial > seenFailure) {
						col = ERROR_COLOR;
						msg = fail.message;
					} else {
						msg = looks.status().isEmpty() ? Lang.t("mods.everyone_sees_your_nametag") : looks.status();
					}
				}
				g.text(Draw.fit(g, msg, w), x, y + (h - 8) / 2, col, false);
			}
		}, x + 4, f.row(16), w - 4, 16);

		f.section(Lang.t("mods.nametag_viewer_settings"));
		f.toggle(Lang.t("mods.show_custom_nametags"), Lang.t("mods.show_custom_nametags_hint"),
				() -> c.customNametags, on -> c.customNametags = on);
		f.toggle(Lang.t("mods.show_nametag_animations"), Lang.t("mods.show_nametag_animations_hint"),
				() -> c.customNametagAnimations, on -> c.customNametagAnimations = on);
		f.toggle(Lang.t("mods.keep_team_nametag_colors"), Lang.t("mods.keep_team_nametag_colors_hint"),
				() -> c.keepTeamNametagColors, on -> c.keepTeamNametagColors = on);

		f.done();
	}

	private static int indexOf(String[] list, String value) {
		for (int i = 0; i < list.length; i++) {
			if (list[i].equals(value)) return i;
		}
		return 0;
	}

	/** Live nametag & animated snowflake preview drawn over a miniature world sky pill. */
	private static final class PreviewCard extends Widget {
		private final java.util.function.Supplier<NametagStyle> styleSupplier;
		private final Looks looks;

		PreviewCard(java.util.function.Supplier<NametagStyle> styleSupplier, Looks looks) {
			this.styleSupplier = styleSupplier;
			this.looks = looks;
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			Skin.card(g, s, x, y, w, h, 0f, false);
			NametagStyle style = styleSupplier.get();
			String name = ArcticClient.platform().playerName();
			if (name == null || name.isEmpty()) name = "Steve"; // i18n-ignore: fallback preview name
			long now = System.currentTimeMillis();

			Look mine = looks == null ? null : looks.myLook();
			int badgeStyleId = mine == null ? 0 : mine.badgeStyle;
			Badge.Style badgeDef = Badge.definition(badgeStyleId);
			int iconSize = 10;
			int textW = g.textWidth(name);
			int pillPadX = 8;
			int pillW = iconSize + 4 + textW + pillPadX * 2;
			int pillH = 18;
			int px = x + (w - pillW) / 2;
			int py = y + (h - pillH) / 2;
			g.fill(px, py, px + pillW, py + pillH, 0x70080C12);
			int ix = px + pillPadX;
			int iy = py + (pillH - iconSize) / 2;

			g.texture("asset:" + badgeDef.texture, ix, iy, iconSize, iconSize,
					0, 0, Badge.TEXTURE_SIZE, Badge.TEXTURE_SIZE, Badge.TEXTURE_SIZE, Badge.TEXTURE_SIZE);
			int shine = style.badgeShineFrame(now);
			if (shine >= 0) {
				// Simple live diagonal shine sweep highlight right over the icon in the menu preview.
				float frac = shine / (float) (BrandMark.SHINE_FRAMES - 1);
				int sx = ix + Math.round(frac * (iconSize - 3));
				g.fill(sx, iy + 1, sx + 2, iy + iconSize - 1, 0x99FFFFFF);
			}

			float cx = ix + iconSize + 4;
			float baseTy = py + (pillH - 8) / 2f;
			int len = name.length();
			for (int i = 0; i < len; i++) {
				String ch = name.substring(i, i + 1);
				int rgb = style.sampleNameRgb(0xFFFFFF, i, len, now, true);
				int oy = Math.round(style.charOffsetY(i, now));
				g.text(ch, Math.round(cx), Math.round(baseTy) + oy, 0xFF000000 | rgb, true);
				cx += g.textWidth(ch);
			}
		}
	}
}
