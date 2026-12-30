package com.arcticlauncher.client.style;

/**
 * A menu style: the palette for Arctic screens and restyled vanilla
 * widgets. {@link #VANILLA} keeps Minecraft's own menus.
 */
public final class Style {
	public final String id;
	public final String name;
	public final String description;
	/** Replace the title screen and restyle vanilla widgets. */
	public final boolean restyles;
	/** True for Arctic's D4 glass menu chrome (and custom-accent variants of it). */
	public final boolean menuChrome;

	public final int accent;
	public final int onAccent;
	public final int skyTop;
	public final int skyBottom;
	public final int aurora;
	public final int mountainsBack;
	public final int mountainsFront;
	public final int panel;
	public final int border;
	public final int button;
	public final int buttonHover;
	public final int buttonOff;
	public final int field;
	public final int text;
	public final int muted;
	public final int hud;

	private Style(Builder b) {
		id = b.id;
		name = b.name;
		description = b.description;
		restyles = b.restyles;
		menuChrome = b.menuChrome;
		accent = b.accent;
		onAccent = b.onAccent;
		skyTop = b.skyTop;
		skyBottom = b.skyBottom;
		aurora = b.aurora;
		mountainsBack = b.mountainsBack;
		mountainsFront = b.mountainsFront;
		panel = b.panel;
		border = b.border;
		button = b.button;
		buttonHover = b.buttonHover;
		buttonOff = b.buttonOff;
		field = b.field;
		text = b.text;
		muted = b.muted;
		hud = b.hud;
	}

	public static final Style ARCTIC = new Builder("arctic", "Arctic", "mods.style.arctic.description") // i18n-ignore
			.accent(0xFF7DD3FC, 0xFF06223A)
			.sky(0xFF070E1C, 0xFF142845, 0x6038E1C8)
			.mountains(0xFF1B3354, 0xFF0C182B)
			.surfaces(0xA40B1525, 0x5288D8FC, 0x7A15273E, 0xAD213D60, 0x580E1828, 0x8A08111F)
			.ink(0xFFEAF4FF, 0xFF93B0CA, 0x840A1422)
			.build();

	/** Arctic frosted glass menu chrome shared by the catalog, editor and native title/pause controls. */
	public static final Style D4 = new Builder("arctic", "Arctic", "mods.style.arctic.description") // i18n-ignore
			.menuChrome(true)
			.accent(0xFF7BD0F4, 0xFF061523)
			.sky(ARCTIC.skyTop, ARCTIC.skyBottom, ARCTIC.aurora)
			.mountains(ARCTIC.mountainsBack, ARCTIC.mountainsFront)
			.surfaces(0x9C0A1322, 0x5E8AD6FA, 0x7C13233A, 0xAC1E3A5C, 0x540D1626, 0x8E08111E)
			.ink(0xFFECF6FF, 0xFF95B3CE, ARCTIC.hud)
			.build();

	public static final Style AURORA = new Builder("aurora", "Aurora", "mods.style.aurora.description") // i18n-ignore
			.accent(0xFF86EFAC, 0xFF0B2A18)
			.sky(0xFF0B0A1C, 0xFF231A45, 0x5886EFAC)
			.mountains(0xFF2A2350, 0xFF151130)
			.surfaces(0xA4100E24, 0x5286EFAC, 0x7A1E193C, 0xAA2F265C, 0x56141128, 0x8A0B091B)
			.ink(0xFFF1EEFF, 0xFFA9A0CC, 0x840E0B20)
			.build();

	public static final Style CLASSIC = new Builder("classic", "Classic", "mods.style.classic.description") // i18n-ignore
			.accent(0xFFE8E8E8, 0xFF000000)
			.sky(0xFF000000, 0xFF121212, 0x00FFFFFF)
			.mountains(0xFF1C1C1C, 0xFF0A0A0A)
			.surfaces(0xE8050505, 0x40FFFFFF, 0xB0161616, 0xD82A2A2A, 0x80101010, 0xC0000000)
			.ink(0xFFF2F2F2, 0xFF9A9A9A, 0x90000000)
			.build();

	public static final Style VANILLA = new Builder("vanilla", "Vanilla", "mods.style.vanilla.description") // i18n-ignore
			.restyles(false)
			.accent(0xFFFFFFFF, 0xFF202020)
			.sky(0xFF101010, 0xFF2A2A2A, 0x00FFFFFF)
			.mountains(0xFF303030, 0xFF1C1C1C)
			.surfaces(0xE0181818, 0x40FFFFFF, 0xB0303030, 0xD8484848, 0x80202020, 0xC0101010)
			.ink(0xFFFFFFFF, 0xFFA0A0A0, 0x90000000)
			.build();

	public static final Style[] ALL = {ARCTIC, AURORA, CLASSIC, VANILLA};

	/** Whether this style belongs to the Arctic family (supports glass menu chrome). */
	public boolean isArctic() {
		return "arctic".equals(id);
	}

	/** Derive a copy of this style with a custom accent color (0 restores default). */
	public Style withAccent(int rgb) {
		if ((rgb & 0x00FFFFFF) == 0) {
			return this;
		}
		int solid = 0xFF000000 | (rgb & 0x00FFFFFF);
		int tintedBorder = restyles ? (border & 0xFF000000) | (solid & 0x00FFFFFF) : border;
		int tintedAurora = (aurora & 0xFF000000) | (solid & 0x00FFFFFF);
		return new Builder(id, name, description)
				.restyles(restyles)
				.menuChrome(menuChrome)
				.accent(solid, contrastInk(solid))
				.sky(skyTop, skyBottom, tintedAurora)
				.mountains(mountainsBack, mountainsFront)
				.surfaces(panel, tintedBorder, button, buttonHover, buttonOff, field)
				.ink(text, muted, hud)
				.build();
	}

	private static int contrastInk(int argb) {
		int r = (argb >> 16) & 0xFF;
		int g = (argb >> 8) & 0xFF;
		int b = argb & 0xFF;
		double luminance = 0.299 * r + 0.587 * g + 0.114 * b;
		return luminance >= 145.0 ? 0xFF061523 : 0xFFF5FAFF;
	}

	public static Style byId(String id) {
		for (Style s : ALL) {
			if (s.id.equals(id)) {
				return s;
			}
		}
		return ARCTIC;
	}

	private static final class Builder {
		final String id;
		final String name;
		final String description;
		boolean restyles = true;
		boolean menuChrome = false;
		int accent;
		int onAccent;
		int skyTop;
		int skyBottom;
		int aurora;
		int mountainsBack;
		int mountainsFront;
		int panel;
		int border;
		int button;
		int buttonHover;
		int buttonOff;
		int field;
		int text;
		int muted;
		int hud;

		Builder(String id, String name, String description) {
			this.id = id;
			this.name = name;
			this.description = description;
		}

		Builder restyles(boolean on) {
			restyles = on;
			return this;
		}

		Builder menuChrome(boolean on) {
			menuChrome = on;
			return this;
		}

		Builder accent(int accent, int onAccent) {
			this.accent = accent;
			this.onAccent = onAccent;
			return this;
		}

		Builder sky(int top, int bottom, int aurora) {
			skyTop = top;
			skyBottom = bottom;
			this.aurora = aurora;
			return this;
		}

		Builder mountains(int back, int front) {
			mountainsBack = back;
			mountainsFront = front;
			return this;
		}

		Builder surfaces(int panel, int border, int button, int buttonHover, int buttonOff, int field) {
			this.panel = panel;
			this.border = border;
			this.button = button;
			this.buttonHover = buttonHover;
			this.buttonOff = buttonOff;
			this.field = field;
			return this;
		}

		Builder ink(int text, int muted, int hud) {
			this.text = text;
			this.muted = muted;
			this.hud = hud;
			return this;
		}

		Style build() {
			return new Style(this);
		}
	}
}
