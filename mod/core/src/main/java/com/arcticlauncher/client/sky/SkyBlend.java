package com.arcticlauncher.client.sky;

/**
 * How a custom sky layer is mixed into the sky behind it (the {@code blend} property). The factors are OpenGL's
 * numbers and the colour rule is OptiFine's: some methods fade through the alpha, the others by darkening the colour.
 */
public enum SkyBlend {
	ALPHA(0x302, 0x303, true, Fade.ALPHA),
	ADD(0x302, 1, true, Fade.ALPHA),
	SUBTRACT(0x307, 0, true, Fade.COLOR),
	MULTIPLY(0x306, 0x303, true, Fade.BOTH),
	DODGE(1, 1, true, Fade.COLOR),
	BURN(0, 0x301, true, Fade.COLOR),
	SCREEN(1, 0x301, true, Fade.COLOR),
	OVERLAY(0x306, 0x300, true, Fade.COLOR),
	/** No blending: the layer covers the sky, see-through only where its picture is. */
	REPLACE(1, 0, false, Fade.ALPHA);

	enum Fade { ALPHA, COLOR, BOTH }

	/** glBlendFunc's source and destination factor. */
	public final int src;
	public final int dst;
	/** Whether blending is on at all (off: the alpha test is on instead). */
	public final boolean blend;
	private final Fade fade;

	SkyBlend(int src, int dst, boolean blend, Fade fade) {
		this.src = src;
		this.dst = dst;
		this.blend = blend;
		this.fade = fade;
	}

	/** The colour's red, green and blue for a layer this bright (0-1). */
	public float rgb(float brightness) {
		return fade == Fade.ALPHA ? 1f : brightness;
	}

	/** The colour's alpha for a layer this bright (0-1). */
	public float alpha(float brightness) {
		return fade == Fade.COLOR ? 1f : brightness;
	}

	/** The blend of this name ("add", "Screen"), or null when there is none. */
	public static SkyBlend parse(String name) {
		if (name == null) {
			return ADD;
		}
		String n = name.trim().toLowerCase(java.util.Locale.ROOT);
		if (n.isEmpty()) {
			return ADD;
		}
		for (SkyBlend b : values()) {
			if (b.name().toLowerCase(java.util.Locale.ROOT).equals(n)) {
				return b;
			}
		}
		return null;
	}
}
