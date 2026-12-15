package com.arcticlauncher.client.sky;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * One layer of a custom sky: what a {@code skyN.properties} file says (OptiFine's and MCPatcher's format), and how
 * visible and how far turned the layer is this frame. Parsed once when packs load; a frame only does arithmetic.
 */
public final class SkyLayer {
	/** A file that can't be used as a layer; the message says why (shown once in the log). */
	public static final class Invalid extends Exception {
		private static final long serialVersionUID = 1L;

		Invalid(String message) {
			super(message);
		}
	}

	/** The picture, as written (not yet resolved against the file's folder); null for the file's own name with .png. */
	public final String source;
	public final SkyBlend blend;
	/** Fade times in ticks of the day; unused when {@link #always}. */
	public final int startFadeIn;
	public final int endFadeIn;
	public final int startFadeOut;
	public final int endFadeOut;
	/** No fade times given: there all day. */
	public final boolean always;
	public final boolean rotate;
	public final float speed;
	/** The axis the layer turns about, in the sky's own frame. */
	public final float axisX;
	public final float axisY;
	public final float axisZ;
	/** Days of the loop the layer shows on, as from-to pairs; null for every day. */
	public final int[] days;
	public final int daysLoop;
	public final boolean weatherClear;
	public final boolean weatherRain;
	public final boolean weatherThunder;
	/** Biomes the layer is for (names as {@link #biomeKey} makes them); null for all. */
	public final String[] biomes;
	/** The list names the biomes it is NOT for. */
	public final boolean biomesNegated;
	/** Heights the layer is for, as from-to pairs; null for all. */
	public final int[] heights;
	/** Seconds a layer takes to come and go when the biome or height changes. */
	public final float transition;

	/** The loaded picture (whatever the game's renderer keeps), set by {@link CustomSky}. */
	public Object texture;
	/** This frame: 0 hidden to 1 full. */
	public float brightness;
	/** This frame's colour for the blend. */
	public float red;
	public float green;
	public float blue;
	public float alpha;
	/** This frame's turn: the matrix to put before the box (16 floats, column-major). */
	public final float[] model = new float[16];
	/** How far the biome/height fade has come (0-1), or -1 before the first frame. */
	float position = -1f;

	private SkyLayer(String source, SkyBlend blend, int startFadeIn, int endFadeIn, int startFadeOut, int endFadeOut, boolean always,
			boolean rotate, float speed, float[] axis, int[] days, int daysLoop, boolean clear, boolean rain, boolean thunder,
			String[] biomes, boolean biomesNegated, int[] heights, float transition) {
		this.source = source;
		this.blend = blend;
		this.startFadeIn = startFadeIn;
		this.endFadeIn = endFadeIn;
		this.startFadeOut = startFadeOut;
		this.endFadeOut = endFadeOut;
		this.always = always;
		this.rotate = rotate;
		this.speed = speed;
		this.axisX = axis[0];
		this.axisY = axis[1];
		this.axisZ = axis[2];
		this.days = days;
		this.daysLoop = daysLoop;
		this.weatherClear = clear;
		this.weatherRain = rain;
		this.weatherThunder = thunder;
		this.biomes = biomes;
		this.biomesNegated = biomesNegated;
		this.heights = heights;
		this.transition = transition;
	}

	/** The layer a properties file describes. */
	public static SkyLayer parse(Properties p) throws Invalid {
		String source = trim(p.getProperty("source"));
		String blendName = p.getProperty("blend");
		SkyBlend blend = SkyBlend.parse(blendName);
		if (blend == null) {
			throw new Invalid("unknown blend \"" + blendName.trim() + "\"");
		}
		int startFadeIn = time(p, "startFadeIn");
		int endFadeIn = time(p, "endFadeIn");
		int startFadeOut = time(p, "startFadeOut");
		int endFadeOut = time(p, "endFadeOut");
		boolean always = startFadeIn < 0 && endFadeIn < 0 && startFadeOut < 0 && endFadeOut < 0;
		if (!always) {
			if (startFadeIn < 0 || endFadeIn < 0 || endFadeOut < 0) {
				throw new Invalid("startFadeIn, endFadeIn and endFadeOut are all needed");
			}
			int fadeIn = SkyMath.normalizeTime(endFadeIn - startFadeIn);
			if (startFadeOut < 0) {
				startFadeOut = SkyMath.normalizeTime(endFadeOut - fadeIn);
				if (SkyMath.timeBetween(startFadeOut, startFadeIn, endFadeIn)) {
					startFadeOut = endFadeIn;
				}
			}
			int on = SkyMath.normalizeTime(startFadeOut - endFadeIn);
			int fadeOut = SkyMath.normalizeTime(endFadeOut - startFadeOut);
			int off = SkyMath.normalizeTime(startFadeIn - endFadeOut);
			if (fadeIn + on + fadeOut + off != SkyMath.DAY) {
				throw new Invalid("the fade times are out of order (they don't add up to one day)");
			}
		}
		boolean rotate = bool(p, "rotate", true);
		float speed = number(p, "speed", 1f);
		if (speed < 0f) {
			throw new Invalid("speed is negative");
		}
		float[] axis = axis(p.getProperty("axis"));
		int[] days = ranges(p.getProperty("days"), "days", false);
		int daysLoop = 8;
		String loop = trim(p.getProperty("daysLoop"));
		if (loop != null) {
			daysLoop = SkyMath.parseInt(loop, -1);
			if (daysLoop <= 0) {
				throw new Invalid("daysLoop \"" + loop + "\" is not a number above 0");
			}
		}
		boolean clear = true;
		boolean rain = false;
		boolean thunder = false;
		String weather = trim(p.getProperty("weather"));
		if (weather != null) {
			clear = false;
			for (String w : weather.toLowerCase(Locale.ROOT).split("[\\s,]+")) {
				if (w.equals("clear")) {
					clear = true;
				} else if (w.equals("rain")) {
					rain = true;
				} else if (w.equals("thunder")) {
					thunder = true;
				} else if (!w.isEmpty()) {
					throw new Invalid("unknown weather \"" + w + "\"");
				}
			}
			if (!clear && !rain && !thunder) {
				clear = true;
			}
		}
		String[] biomes = null;
		boolean negated = false;
		String biomeList = trim(p.getProperty("biomes"));
		if (biomeList != null) {
			if (biomeList.startsWith("!")) {
				negated = true;
				biomeList = biomeList.substring(1).trim();
			}
			List<String> names = new ArrayList<String>();
			for (String b : biomeList.split("[\\s,]+")) {
				String key = biomeKey(b);
				if (!key.isEmpty()) {
					names.add(key);
				}
			}
			if (!names.isEmpty()) {
				biomes = names.toArray(new String[0]);
			}
		}
		int[] heights = ranges(p.getProperty("heights"), "heights", true);
		if (heights == null) {
			String min = trim(p.getProperty("minHeight"));
			String max = trim(p.getProperty("maxHeight"));
			if (min != null || max != null) {
				int lo = min == null ? Integer.MIN_VALUE : integer(min, "minHeight");
				int hi = max == null ? Integer.MAX_VALUE : integer(max, "maxHeight");
				if (lo > hi) {
					throw new Invalid("minHeight is above maxHeight");
				}
				heights = new int[] {lo, hi};
			}
		}
		float transition = number(p, "transition", 1f);
		if (transition < 0f) {
			throw new Invalid("transition is negative");
		}
		return new SkyLayer(source, blend, startFadeIn, endFadeIn, startFadeOut, endFadeOut, always, rotate, speed, axis, days, daysLoop,
				clear, rain, thunder, biomes, negated, heights, transition);
	}

	/**
	 * A biome's name or id as the lists compare it: "minecraft:snowy_plains" and "Snowy Plains" are both
	 * "snowyplains". A mod's biome keeps its namespace ("terralith:alps" is not "alps"): a name without one is the
	 * game's own.
	 */
	public static String biomeKey(String name) {
		if (name == null) {
			return "";
		}
		String n = name.trim().toLowerCase(Locale.ROOT);
		String namespace = "";
		int colon = n.indexOf(':');
		if (colon >= 0) {
			namespace = n.substring(0, colon).trim();
			n = n.substring(colon + 1);
		}
		StringBuilder out = new StringBuilder(n.length() + namespace.length() + 1);
		if (!namespace.isEmpty() && !namespace.equals("minecraft")) {
			out.append(namespace).append(':');
		}
		for (int i = 0; i < n.length(); i++) {
			char c = n.charAt(i);
			if (c != ' ' && c != '_' && c != '-') {
				out.append(c);
			}
		}
		return out.toString();
	}

	/** Whether the layer has anything to show at this moment (before weather, biome and fade strength). */
	public boolean activeAt(long worldTime) {
		int time = SkyMath.normalizeTime((int) (worldTime % SkyMath.DAY));
		if (!always && endFadeOut != startFadeIn && SkyMath.timeBetween(time, endFadeOut, startFadeIn)
				&& time != endFadeOut && time != startFadeIn) {
			return false;
		}
		if (days != null) {
			long loop = (long) SkyMath.DAY * daysLoop;
			long shifted = worldTime - (always ? 0 : startFadeIn);
			shifted %= loop;
			if (shifted < 0) {
				shifted += loop;
			}
			int day = (int) (shifted / SkyMath.DAY);
			if (!inRanges(days, day)) {
				return false;
			}
		}
		return true;
	}

	/** How visible the time of day makes the layer (0-1). */
	public float fadeAt(long worldTime) {
		if (always) {
			return 1f;
		}
		return SkyMath.fade(SkyMath.normalizeTime((int) (worldTime % SkyMath.DAY)), startFadeIn, endFadeIn, startFadeOut, endFadeOut);
	}

	/** Whether the layer is for this place: {@code biome} as {@link #biomeKey} makes it (null: unknown, counts as a match). */
	public boolean matchesPlace(String biome, int y) {
		return matchesPlace(biome, null, y);
	}

	/**
	 * The same for a biome known two ways: by its id and by the name old versions show ({@code name}, null when
	 * there is none). A list matches either.
	 */
	public boolean matchesPlace(String biome, String name, int y) {
		if (heights != null && !inRanges(heights, y)) {
			return false;
		}
		if (biomes != null && biome != null) {
			boolean listed = false;
			for (String b : biomes) {
				if (b.equals(biome) || b.equals(name)) {
					listed = true;
					break;
				}
			}
			return listed != biomesNegated;
		}
		return true;
	}

	/** Whether the place matters at all. */
	public boolean placed() {
		return biomes != null || heights != null;
	}

	static boolean inRanges(int[] ranges, int value) {
		for (int i = 0; i + 1 < ranges.length; i += 2) {
			if (value >= ranges[i] && value <= ranges[i + 1]) {
				return true;
			}
		}
		return false;
	}

	private static String trim(String s) {
		if (s == null) {
			return null;
		}
		String t = s.trim();
		return t.isEmpty() ? null : t;
	}

	private static int time(Properties p, String key) throws Invalid {
		String text = trim(p.getProperty(key));
		if (text == null) {
			return -1;
		}
		int t = SkyMath.parseTime(text);
		if (t < 0) {
			throw new Invalid(key + " \"" + text + "\" is not a time (hh:mm)");
		}
		return t;
	}

	private static boolean bool(Properties p, String key, boolean fallback) throws Invalid {
		String text = trim(p.getProperty(key));
		if (text == null) {
			return fallback;
		}
		if (text.equalsIgnoreCase("true")) {
			return true;
		}
		if (text.equalsIgnoreCase("false")) {
			return false;
		}
		throw new Invalid(key + " \"" + text + "\" is neither true nor false");
	}

	private static float number(Properties p, String key, float fallback) throws Invalid {
		String text = trim(p.getProperty(key));
		if (text == null) {
			return fallback;
		}
		try {
			float v = Float.parseFloat(text);
			if (Float.isNaN(v) || Float.isInfinite(v)) {
				throw new NumberFormatException();
			}
			return v;
		} catch (NumberFormatException e) {
			throw new Invalid(key + " \"" + text + "\" is not a number");
		}
	}

	private static int integer(String text, String key) throws Invalid {
		try {
			return Integer.parseInt(text.trim());
		} catch (NumberFormatException e) {
			throw new Invalid(key + " \"" + text + "\" is not a whole number");
		}
	}

	/** "x y z" as the sky's frame has it (OptiFine swaps the axes: z x-wards, x backwards). */
	private static float[] axis(String text) throws Invalid {
		String t = trim(text);
		if (t == null) {
			return new float[] {1f, 0f, 0f};
		}
		String[] parts = t.split("[\\s,]+");
		if (parts.length != 3) {
			throw new Invalid("axis \"" + t + "\" is not three numbers");
		}
		float[] v = new float[3];
		for (int i = 0; i < 3; i++) {
			try {
				v[i] = Float.parseFloat(parts[i]);
			} catch (NumberFormatException e) {
				throw new Invalid("axis \"" + t + "\" is not three numbers");
			}
			if (Float.isNaN(v[i]) || Float.isInfinite(v[i])) {
				throw new Invalid("axis \"" + t + "\" is not three numbers");
			}
		}
		if (v[0] * v[0] + v[1] * v[1] + v[2] * v[2] < 1e-5f) {
			throw new Invalid("axis \"" + t + "\" has no direction");
		}
		return new float[] {v[2], v[1], -v[0]};
	}

	/**
	 * "0-2 5 7-" as from-to pairs, in OptiFine's way of writing them; null when the property isn't there. Where
	 * numbers may be negative (heights) one is written in brackets, "(-64)-20" or "(-3)-(-1)", and a bare "-64-20"
	 * is read the same; where they can't be (days) "-5" is everything up to 5.
	 */
	private static int[] ranges(String text, String key, boolean negatives) throws Invalid {
		String t = trim(text);
		if (t == null) {
			return null;
		}
		String[] parts = t.split("[\\s,]+");
		int[] out = new int[parts.length * 2];
		int[] at = new int[1];
		for (int i = 0; i < parts.length; i++) {
			String part = parts[i];
			try {
				if (!negatives && part.startsWith("-")) {
					at[0] = 1;
					out[i * 2] = 0;
					out[i * 2 + 1] = number(part, at, false);
				} else {
					at[0] = 0;
					out[i * 2] = out[i * 2 + 1] = number(part, at, negatives);
					if (at[0] < part.length()) {
						if (part.charAt(at[0]) != '-') {
							throw new NumberFormatException();
						}
						at[0]++;
						out[i * 2 + 1] = at[0] == part.length() ? Integer.MAX_VALUE : number(part, at, negatives);
					}
				}
				if (at[0] != part.length()) {
					throw new NumberFormatException();
				}
			} catch (NumberFormatException e) {
				throw new Invalid(key + " \"" + t + "\" is not a list of numbers and ranges");
			}
			if (out[i * 2] > out[i * 2 + 1]) {
				throw new Invalid(key + " \"" + part + "\" runs backwards");
			}
		}
		return out;
	}

	/** One number of a range from {@code at[0]} on, plain or in brackets; {@code at[0]} is moved past it. */
	private static int number(String s, int[] at, boolean negatives) {
		int i = at[0];
		boolean bracket = i < s.length() && s.charAt(i) == '(';
		if (bracket) {
			i++;
		}
		int start = i;
		if (negatives && i < s.length() && s.charAt(i) == '-') {
			i++;
		}
		int digits = i;
		while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
			i++;
		}
		if (i == digits) {
			throw new NumberFormatException();
		}
		int value = Integer.parseInt(s.substring(start, i));
		if (bracket) {
			if (i >= s.length() || s.charAt(i) != ')') {
				throw new NumberFormatException();
			}
			i++;
		}
		at[0] = i;
		return value;
	}
}
