package com.arcticlauncher.client.looks;

import com.arcticlauncher.client.gfx.BrandMark;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.util.Objects;

/**
 * Custom nametag and animated badge styling synced via {@code /v1/look} and {@code /v1/players}.
 * Badge color fields are intentionally never edited/applied visually so staff {@code badge_role}
 * colors keep their meaning across nametags and the player list.
 */
public final class NametagStyle {
	public static final String BADGE_NONE = "none";
	public static final String BADGE_SHINE = "shine";
	public static final String BADGE_PULSE = "pulse";
	public static final String BADGE_RAINBOW = "rainbow";

	public static final String NAME_DEFAULT = "default";
	public static final String NAME_SOLID = "solid";
	public static final String NAME_GRADIENT = "gradient";
	public static final String NAME_RAINBOW = "rainbow";

	public static final String ANIM_NONE = "none";
	public static final String ANIM_SHINE = "shine";
	public static final String ANIM_PULSE = "pulse";
	public static final String ANIM_RAINBOW = "rainbow";
	public static final String ANIM_WAVE = "wave";

	public static final int SPEED_SLOW = 0;
	public static final int SPEED_NORMAL = 1;
	public static final int SPEED_FAST = 2;

	/** Quantize world nametag rebuilds to ~12 Hz (every 85 ms). */
	public static final long QUANTIZE_MS = 85L;
	public static final int DEFAULT_PRIMARY_RGB = 0x2EB1EC;
	public static final int DEFAULT_SECONDARY_RGB = 0xFFFFFF;

	public static final NametagStyle DEFAULT = new NametagStyle(
			null, BADGE_NONE, NAME_DEFAULT, null, null, ANIM_NONE, SPEED_NORMAL);

	/** Parsed for wire round-trip compatibility; never set in the UI or applied over role colors. */
	public final Integer badgeColor;
	public final String badgeAnim;
	public final String nameMode;
	public final Integer nameColor;
	public final Integer nameColor2;
	public final String nameAnim;
	public final int speed;
	private final int cachedHash;

	public NametagStyle(Integer badgeColor, String badgeAnim, String nameMode,
			Integer nameColor, Integer nameColor2, String nameAnim, int speed) {
		this.badgeColor = normalizeColor(badgeColor);
		this.badgeAnim = normalizeBadgeAnim(badgeAnim);
		this.nameMode = normalizeNameMode(nameMode);
		this.nameColor = normalizeColor(nameColor);
		this.nameColor2 = normalizeColor(nameColor2);
		this.nameAnim = normalizeNameAnim(nameAnim);
		this.speed = clampSpeed(speed);
		this.cachedHash = computeHash();
	}

	/** User-configurable copy without any badge color override. */
	public static NametagStyle of(String badgeAnim, String nameMode,
			Integer nameColor, Integer nameColor2, String nameAnim, int speed) {
		return new NametagStyle(null, badgeAnim, nameMode, nameColor, nameColor2, nameAnim, speed);
	}

	public boolean isDefault() {
		return badgeColor == null
				&& BADGE_NONE.equals(badgeAnim)
				&& NAME_DEFAULT.equals(nameMode)
				&& nameColor == null
				&& nameColor2 == null
				&& ANIM_NONE.equals(nameAnim)
				&& speed == SPEED_NORMAL;
	}

	public boolean hasBadgeShine() {
		return !BADGE_NONE.equals(badgeAnim);
	}

	public boolean hasNameAnimation() {
		return NAME_RAINBOW.equals(nameMode) || !ANIM_NONE.equals(nameAnim);
	}

	public boolean isAnimated() {
		return hasBadgeShine() || hasNameAnimation();
	}

	public boolean hasCustomTextStyle() {
		return !NAME_DEFAULT.equals(nameMode) || !ANIM_NONE.equals(nameAnim);
	}

	/** Discrete bucket (~12 Hz) when animated so in-world text components aren't rebuilt every frame. */
	public long timeBucket(long timeMs) {
		return isAnimated() ? Math.floorDiv(timeMs, QUANTIZE_MS) : 0L;
	}

	/** Snap {@code timeMs} to the quantized bucket's start so animation renders consistently. */
	public long quantizedTime(long timeMs) {
		return isAnimated() ? timeBucket(timeMs) * QUANTIZE_MS : 0L;
	}

	public int styleHash() {
		return cachedHash;
	}

	public float speedMultiplier() {
		if (speed == SPEED_SLOW) return 0.55f;
		if (speed == SPEED_FAST) return 1.75f;
		return 1.0f;
	}

	/** Shared shine frame index (0..11) for the badge, or -1 when badge animation is off. */
	public int badgeShineFrame(long timeMs) {
		if (BADGE_NONE.equals(badgeAnim)) {
			return -1;
		}
		double cycleMs = 1900.0 / speedMultiplier();
		double phase = ((timeMs % (long) Math.max(1.0, cycleMs)) + cycleMs) % cycleMs / cycleMs;
		if (BADGE_PULSE.equals(badgeAnim)) {
			// Map smooth pulse into shine intensity frames while staying on the shared overlay strip.
			double wave = 0.5 - 0.5 * Math.cos(phase * Math.PI * 2.0);
			int idx = (int) Math.round(wave * (BrandMark.SHINE_FRAMES - 1));
			return Math.max(0, Math.min(BrandMark.SHINE_FRAMES - 1, idx));
		}
		int idx = (int) Math.floor(phase * BrandMark.SHINE_FRAMES) % BrandMark.SHINE_FRAMES;
		return Math.max(0, Math.min(BrandMark.SHINE_FRAMES - 1, idx));
	}

	/** Sample 24-bit RGB for character {@code index} of {@code length}. */
	public int sampleNameRgb(int fallbackRgb, int index, int length, long timeMs, boolean overrideColor) {
		double cycleMs = 1900.0 / speedMultiplier();
		double phase = (timeMs / cycleMs) % 1.0;
		if (phase < 0.0) phase += 1.0;
		float pos = length <= 1 ? 0f : (float) index / (float) (length - 1);

		int c;
		if (!overrideColor) {
			c = fallbackRgb & 0xFFFFFF;
		} else if (NAME_RAINBOW.equals(nameMode)) {
			c = hsvToRgb((float) (((pos * 0.7f - phase) % 1.0 + 1.0) % 1.0) * 360f, 0.85f, 1.0f);
		} else if (NAME_GRADIENT.equals(nameMode)) {
			c = mixRgb(primaryRgb(), secondaryRgb(), pos);
		} else if (NAME_SOLID.equals(nameMode)) {
			c = primaryRgb();
		} else {
			c = fallbackRgb & 0xFFFFFF;
		}

		if (ANIM_RAINBOW.equals(nameAnim)) {
			if (overrideColor) {
				c = hsvToRgb((float) (((pos * 0.7f - phase) % 1.0 + 1.0) % 1.0) * 360f, 0.85f, 1.0f);
			}
		} else if (ANIM_SHINE.equals(nameAnim)) {
			float band = (float) (phase * 1.6) - 0.3f;
			float dist = Math.abs(pos - band) / 0.24f;
			if (dist < 1f) {
				float t = 1f - dist;
				float smooth = t * t * (3f - 2f * t);
				c = mixRgb(c, 0xFFFFFF, 0.82f * smooth);
			}
		} else if (ANIM_PULSE.equals(nameAnim)) {
			float pulse = (float) (0.5 - 0.5 * Math.cos(phase * Math.PI * 2.0));
			if (overrideColor && NAME_GRADIENT.equals(nameMode)) {
				int alt = mixRgb(secondaryRgb(), primaryRgb(), pos);
				c = mixRgb(c, alt, pulse);
			} else {
				c = mixRgb(c, 0xFFFFFF, 0.42f * pulse);
			}
		} else if (ANIM_WAVE.equals(nameAnim)) {
			double w = 0.5 + 0.5 * Math.sin(phase * Math.PI * 2.0 - index * 0.65);
			c = mixRgb(c, 0xFFFFFF, (float) (0.35 * w));
		}
		return c & 0xFFFFFF;
	}

	/** Vertical bob in GUI pixels for wave animation renderers (menu preview / custom glyph draws). */
	public float charOffsetY(int index, long timeMs) {
		if (!ANIM_WAVE.equals(nameAnim)) {
			return 0f;
		}
		double cycleMs = 1900.0 / speedMultiplier();
		double phase = (timeMs / cycleMs) % 1.0;
		return (float) (Math.sin(phase * Math.PI * 2.0 - index * 0.65) * 1.15);
	}

	public int primaryRgb() {
		return nameColor != null ? nameColor : DEFAULT_PRIMARY_RGB;
	}

	public int secondaryRgb() {
		return nameColor2 != null ? nameColor2 : DEFAULT_SECONDARY_RGB;
	}

	public JsonObject toJson() {
		JsonObject o = new JsonObject();
		// Never emit badge_color from the UI; badge role colors remain server-authoritative.
		o.addProperty("badge_anim", badgeAnim);
		o.addProperty("name_mode", nameMode);
		if (nameColor != null) {
			o.addProperty("name_color", nameColor);
		}
		if (nameColor2 != null) {
			o.addProperty("name_color2", nameColor2);
		}
		o.addProperty("name_anim", nameAnim);
		o.addProperty("speed", speed);
		return o;
	}

	public static NametagStyle parse(JsonElement e) {
		if (e == null || !e.isJsonObject()) {
			return DEFAULT;
		}
		JsonObject o = e.getAsJsonObject();
		NametagStyle parsed = new NametagStyle(
				parseColor(o.get("badge_color")),
				stringField(o, "badge_anim"),
				stringField(o, "name_mode"),
				parseColor(o.get("name_color")),
				parseColor(o.get("name_color2")),
				stringField(o, "name_anim"),
				parseSpeed(o.get("speed")));
		return parsed.isDefault() ? DEFAULT : parsed;
	}

	private static String stringField(JsonObject o, String key) {
		JsonElement e = o.get(key);
		return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
	}

	private static Integer parseColor(JsonElement e) {
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
			return null;
		}
		try {
			int value = new BigDecimal(e.getAsString()).intValueExact();
			return value >= 0 && value <= 0xFFFFFF ? value : null;
		} catch (RuntimeException invalid) {
			return null;
		}
	}

	private static int parseSpeed(JsonElement e) {
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
			return SPEED_NORMAL;
		}
		try {
			int value = new BigDecimal(e.getAsString()).intValueExact();
			return value >= SPEED_SLOW && value <= SPEED_FAST ? value : SPEED_NORMAL;
		} catch (RuntimeException invalid) {
			return SPEED_NORMAL;
		}
	}

	private static Integer normalizeColor(Integer rgb) {
		return rgb == null ? null : rgb & 0xFFFFFF;
	}

	public static String normalizeBadgeAnim(String s) {
		if (BADGE_SHINE.equals(s) || BADGE_PULSE.equals(s) || BADGE_RAINBOW.equals(s)) {
			return s;
		}
		return BADGE_NONE;
	}

	public static String normalizeNameMode(String s) {
		if (NAME_SOLID.equals(s) || NAME_GRADIENT.equals(s) || NAME_RAINBOW.equals(s)) {
			return s;
		}
		return NAME_DEFAULT;
	}

	public static String normalizeNameAnim(String s) {
		if (ANIM_SHINE.equals(s) || ANIM_PULSE.equals(s) || ANIM_RAINBOW.equals(s) || ANIM_WAVE.equals(s)) {
			return s;
		}
		return ANIM_NONE;
	}

	public static int clampSpeed(int s) {
		return s < SPEED_SLOW ? SPEED_SLOW : s > SPEED_FAST ? SPEED_FAST : s;
	}

	public static int mixRgb(int a, int b, float t) {
		float f = t <= 0f ? 0f : t >= 1f ? 1f : t;
		int ar = (a >>> 16) & 255, ag = (a >>> 8) & 255, ab = a & 255;
		int br = (b >>> 16) & 255, bg = (b >>> 8) & 255, bb = b & 255;
		int r = Math.round(ar + (br - ar) * f);
		int g = Math.round(ag + (bg - ag) * f);
		int bl = Math.round(ab + (bb - ab) * f);
		return (r << 16) | (g << 8) | bl;
	}

	public static int hsvToRgb(float h, float s, float v) {
		float hue = ((h % 360f) + 360f) % 360f;
		float c = v * s;
		float x = c * (1f - Math.abs((hue / 60f) % 2f - 1f));
		float m = v - c;
		float r, g, b;
		if (hue < 60f) { r = c; g = x; b = 0; }
		else if (hue < 120f) { r = x; g = c; b = 0; }
		else if (hue < 180f) { r = 0; g = c; b = x; }
		else if (hue < 240f) { r = 0; g = x; b = c; }
		else if (hue < 300f) { r = x; g = 0; b = c; }
		else { r = c; g = 0; b = x; }
		int ir = Math.max(0, Math.min(255, Math.round((r + m) * 255f)));
		int ig = Math.max(0, Math.min(255, Math.round((g + m) * 255f)));
		int ib = Math.max(0, Math.min(255, Math.round((b + m) * 255f)));
		return (ir << 16) | (ig << 8) | ib;
	}

	private int computeHash() {
		return Objects.hash(badgeColor, badgeAnim, nameMode, nameColor, nameColor2, nameAnim, speed);
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof NametagStyle)) return false;
		NametagStyle that = (NametagStyle) o;
		return speed == that.speed
				&& Objects.equals(badgeColor, that.badgeColor)
				&& badgeAnim.equals(that.badgeAnim)
				&& nameMode.equals(that.nameMode)
				&& Objects.equals(nameColor, that.nameColor)
				&& Objects.equals(nameColor2, that.nameColor2)
				&& nameAnim.equals(that.nameAnim);
	}

	@Override
	public int hashCode() {
		return cachedHash;
	}
}
