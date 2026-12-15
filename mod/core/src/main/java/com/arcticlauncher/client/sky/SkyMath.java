package com.arcticlauncher.client.sky;

/**
 * The numbers behind custom skies: times of day, fades, and the 4x4 matrices (column-major, as OpenGL keeps them)
 * that turn a layer. Nothing here allocates; callers bring their own arrays.
 */
public final class SkyMath {
	/** Ticks in a Minecraft day. */
	public static final int DAY = 24000;

	private SkyMath() {}

	/** A time wrapped into one day, 0-23999. */
	public static int normalizeTime(int ticks) {
		int t = ticks % DAY;
		return t < 0 ? t + DAY : t;
	}

	/** Whether {@code time} lies from {@code start} to {@code end} (both included), going round midnight when end is before start. */
	public static boolean timeBetween(int time, int start, int end) {
		return start <= end ? time >= start && time <= end : time >= start || time <= end;
	}

	/**
	 * "hh:mm" as ticks of the day (6:00 is 0, like the game's clock), or -1 when it isn't a time.
	 * Hours are 0-23 and minutes 0-59.
	 */
	public static int parseTime(String text) {
		if (text == null) {
			return -1;
		}
		String[] parts = text.trim().split(":");
		if (parts.length != 2) {
			return -1;
		}
		int hour = parseInt(parts[0], -1);
		int minute = parseInt(parts[1], -1);
		if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
			return -1;
		}
		hour -= 6;
		if (hour < 0) {
			hour += 24;
		}
		return hour * 1000 + (int) (minute / 60.0 * 1000.0);
	}

	static int parseInt(String text, int fallback) {
		try {
			return Integer.parseInt(text.trim());
		} catch (RuntimeException e) {
			return fallback;
		}
	}

	/** How visible a layer is at this time of day (0-1) from its four fade times. */
	public static float fade(int time, int startFadeIn, int endFadeIn, int startFadeOut, int endFadeOut) {
		if (timeBetween(time, startFadeIn, endFadeIn)) {
			int length = normalizeTime(endFadeIn - startFadeIn);
			return length <= 0 ? 1f : (float) normalizeTime(time - startFadeIn) / length;
		}
		if (timeBetween(time, endFadeIn, startFadeOut)) {
			return 1f;
		}
		if (timeBetween(time, startFadeOut, endFadeOut)) {
			int length = normalizeTime(endFadeOut - startFadeOut);
			return length <= 0 ? 0f : 1f - (float) normalizeTime(time - startFadeOut) / length;
		}
		return 0f;
	}

	/**
	 * How much of a layer the weather lets through. {@code rain} is the rain strength (0-1) and {@code thunder}
	 * the storm's share of it (0-rain), both as the game fades them.
	 */
	public static float weather(boolean clear, boolean rainy, boolean stormy, float rain, float thunder) {
		float r = clamp(rain);
		float t = Math.min(clamp(thunder), r);
		float sum = 0f;
		if (clear) {
			sum += 1f - r;
		}
		if (rainy) {
			sum += r - t;
		}
		if (stormy) {
			sum += t;
		}
		return clamp(sum);
	}

	/** The turn (in degrees) of a rotating layer: the sun's angle times its speed, plus what earlier days added up to. */
	public static float angle(long worldTime, float celestial, float speed) {
		float start = 0f;
		if (speed != Math.round(speed)) {
			long day = (worldTime + 18000L) / DAY;
			double perDay = speed % 1f;
			start = (float) ((day * perDay) % 1.0);
		}
		return 360f * (start + celestial * speed);
	}

	/** The sun's angle (0-1, 0 at noon) at a day time, as the game works it out: a little slower around noon and midnight. */
	public static float celestial(long worldTime, float partialTick) {
		double d = ((worldTime % DAY) + partialTick) / (double) DAY - 0.25;
		d -= Math.floor(d);
		double e = 0.5 - Math.cos(d * Math.PI) / 2.0;
		return (float) (d * 2.0 + e) / 3f;
	}

	public static float clamp(float v) {
		return v != v || v < 0f ? 0f : Math.min(v, 1f);
	}

	/** One step of a value sliding to its target, the whole way taking {@code seconds}. */
	public static float approach(float value, float target, float dtSeconds, float seconds) {
		if (seconds <= 0f) {
			return target;
		}
		float step = dtSeconds / seconds;
		return value < target ? Math.min(target, value + step) : Math.max(target, value - step);
	}

	public static void identity(float[] m) {
		for (int i = 0; i < 16; i++) {
			m[i] = (i % 5 == 0) ? 1f : 0f;
		}
	}

	/** m = m × (a turn of {@code degrees} about the axis), as glRotatef does. {@code tmp} is 32 floats of scratch. */
	public static void rotate(float[] m, float degrees, float x, float y, float z, float[] tmp) {
		float len = (float) Math.sqrt(x * x + y * y + z * z);
		if (len < 1e-6f) {
			return;
		}
		x /= len;
		y /= len;
		z /= len;
		double rad = Math.toRadians(degrees);
		float c = (float) Math.cos(rad);
		float s = (float) Math.sin(rad);
		float t = 1f - c;
		tmp[0] = t * x * x + c;
		tmp[1] = t * x * y + s * z;
		tmp[2] = t * x * z - s * y;
		tmp[3] = 0f;
		tmp[4] = t * x * y - s * z;
		tmp[5] = t * y * y + c;
		tmp[6] = t * y * z + s * x;
		tmp[7] = 0f;
		tmp[8] = t * x * z + s * y;
		tmp[9] = t * y * z - s * x;
		tmp[10] = t * z * z + c;
		tmp[11] = 0f;
		tmp[12] = 0f;
		tmp[13] = 0f;
		tmp[14] = 0f;
		tmp[15] = 1f;
		multiply(m, 0, tmp, 0, tmp, 16);
		System.arraycopy(tmp, 16, m, 0, 16);
	}

	/** out = a × b (each 16 floats at its offset; out may not overlap a or b). */
	public static void multiply(float[] a, int ao, float[] b, int bo, float[] out, int oo) {
		for (int col = 0; col < 4; col++) {
			for (int row = 0; row < 4; row++) {
				float v = 0f;
				for (int k = 0; k < 4; k++) {
					v += a[ao + k * 4 + row] * b[bo + col * 4 + k];
				}
				out[oo + col * 4 + row] = v;
			}
		}
	}

	/**
	 * How far the far plane of a projection (16 floats, column-major, as OpenGL has it) is from the point the
	 * camera stands on. It is the plane's own distance, so whatever the game multiplied into the matrix after the
	 * perspective (view bobbing, the hurt tilt, nausea's wobble) is taken as it is: reading the distance from two
	 * of the matrix's numbers, as for a bare perspective, is off by several blocks as soon as the view bobs. Not a
	 * sensible distance (negative, infinite or NaN) for a matrix without a far plane ahead.
	 */
	public static float farPlane(float[] projection) {
		// Clip space keeps what has z <= w: the far plane is (row 3 - row 2) . (x, y, z, 1) = 0.
		float a = projection[3] - projection[2];
		float b = projection[7] - projection[6];
		float c = projection[11] - projection[10];
		float d = projection[15] - projection[14];
		return d / (float) Math.sqrt(a * a + b * b + c * c);
	}

	/** Makes what the matrix draws {@code scale} times the size, about its own middle (16 floats, column-major). */
	public static void scale(float[] m, float scale) {
		for (int i = 0; i < 12; i++) {
			m[i] *= scale;
		}
	}
}
