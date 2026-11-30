package com.arcticlauncher.client.config;

/**
 * Where a HUD widget sits. Widgets the player hasn't moved stack neatly on
 * their own; once moved, a widget is pinned to the nearest screen edge
 * ({@link #ax}, {@link #ay}) at an offset, so it stays put across window
 * sizes and GUI scales.
 */
public final class HudSlot {
	public static final int START = 0;
	public static final int CENTER = 1;
	public static final int END = 2;

	public boolean enabled;
	/** Moved by the player (otherwise laid out automatically). */
	public boolean placed;
	/** Horizontal anchor: {@link #START} (left), {@link #CENTER} or {@link #END} (right). */
	public int ax;
	/** Vertical anchor: {@link #START} (top), {@link #CENTER} or {@link #END} (bottom). */
	public int ay;
	/** Offset from the anchor, in GUI pixels, toward the middle of the screen. */
	public int dx;
	public int dy;
	public float scale = 1f;
	/** Draw the widget's backdrop panel. */
	public boolean background = true;

	// ---- How it looks (Lunar-like by default: flat black box, white shadowed text) ----

	/** Label formats: "FPS: 144", "144 FPS", just "144". */
	public static final int LABEL_BEFORE = 0;
	public static final int LABEL_AFTER = 1;
	public static final int LABEL_NONE = 2;
	/** An icon in place of the label (widgets that have one). */
	public static final int LABEL_ICON = 3;

	public int textColor = 0xFFFFFFFF;
	/** The label's own color; 0 = the text color. */
	public int labelColor;
	public int backgroundColor = 0x6F000000;
	public boolean border;
	public int borderColor = 0xA0FFFFFF;
	public boolean shadow = true;
	/** Text cycles through the rainbow. */
	public boolean chroma;
	/** "[FPS: 144]". */
	public boolean brackets;
	public int labelMode = LABEL_BEFORE;
	/** Rounded box corners (0 = square). */
	public int radius;
	/** Where the text sits in its box: {@link #START} (left, the default, also for configs saved before this existed), {@link #CENTER} or {@link #END} (right). */
	public int align = START;
	/** The HUD style has been applied to it (or it was checked and kept as the player left it). */
	public boolean styled;
	/** Hidden while the player list (Tab) is held. */
	public boolean hideOnTab;

	public HudSlot() {}

	/** Still the look a widget starts with: never styled or changed by the player. */
	public boolean looksPlain() {
		HudSlot plain = new HudSlot();
		return textColor == plain.textColor && labelColor == plain.labelColor && backgroundColor == plain.backgroundColor
				&& border == plain.border && shadow == plain.shadow && chroma == plain.chroma && brackets == plain.brackets
				&& radius == plain.radius && background == plain.background;
	}

	public HudSlot(boolean enabled) {
		this.enabled = enabled;
	}

	public HudSlot copy() {
		HudSlot c = new HudSlot(enabled);
		c.placed = placed;
		c.ax = ax;
		c.ay = ay;
		c.dx = dx;
		c.dy = dy;
		c.scale = scale;
		c.background = background;
		c.textColor = textColor;
		c.labelColor = labelColor;
		c.backgroundColor = backgroundColor;
		c.border = border;
		c.borderColor = borderColor;
		c.shadow = shadow;
		c.chroma = chroma;
		c.brackets = brackets;
		c.labelMode = labelMode;
		c.radius = radius;
		c.align = align;
		c.styled = styled;
		c.hideOnTab = hideOnTab;
		return c;
	}

	/** Everything about how the widget looks and sits, in one number: a drawing is reused only while it's unchanged. */
	public long look() {
		long h = 17;
		h = h * 31 + (enabled ? 1 : 0);
		h = h * 31 + (placed ? 1 : 0);
		h = h * 31 + ax;
		h = h * 31 + ay;
		h = h * 31 + dx;
		h = h * 31 + dy;
		h = h * 31 + Float.floatToIntBits(scale);
		h = h * 31 + (background ? 1 : 0);
		h = h * 31 + textColor;
		h = h * 31 + labelColor;
		h = h * 31 + backgroundColor;
		h = h * 31 + (border ? 1 : 0);
		h = h * 31 + borderColor;
		h = h * 31 + (shadow ? 1 : 0);
		h = h * 31 + (chroma ? 1 : 0);
		h = h * 31 + (brackets ? 1 : 0);
		h = h * 31 + labelMode;
		h = h * 31 + radius;
		h = h * 31 + align;
		h = h * 31 + (hideOnTab ? 1 : 0);
		return h;
	}
}
