package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.config.ClientConfig;

/**
 * Translucent filled face highlight overlay rendered over the targeted block.
 */
public final class BlockOverlay {
	public static final int[] COLORS = {
			0xFF5CE1E6,
			0xFFFFFFFF,
			0xFFFFD84D,
			0xFF86EFAC,
			0xFFA78BFA,
			0xFFFF6767
	};

	public static final int DEFAULT_COLOR = COLORS[0];
	public static final int DEFAULT_OPACITY = 35;
	public static final int MIN_OPACITY = 5;
	public static final int MAX_OPACITY = 100;
	/** Small outward expansion to prevent z-fighting with block textures. */
	public static final double EPSILON = 0.002;
	private static final long CHROMA_PERIOD_MS = 4000L;

	@FunctionalInterface
	public interface QuadSink {
		void vertex(double x, double y, double z);
	}

	private BlockOverlay() {}

	public static int clampOpacity(int raw) {
		if (raw <= 0) {
			return DEFAULT_OPACITY;
		}
		return Math.max(MIN_OPACITY, Math.min(MAX_OPACITY, raw));
	}

	/** Final packed ARGB color for the current frame, or {@code 0} when Block Overlay is off. */
	public static int effectiveArgb(ClientConfig c, long nowMs) {
		if (c == null || !c.blockOverlay) {
			return 0;
		}
		int alpha = Math.max(1, Math.min(255, Math.round(clampOpacity(c.blockOverlayOpacity) * 255f / 100f)));
		int rgb;
		if (c.blockOverlayChroma) {
			rgb = rainbowRgb(nowMs);
		} else {
			int base = c.blockOverlayColor;
			if ((base & 0xFFFFFF) == 0 && (base >>> 24) == 0) {
				base = DEFAULT_COLOR;
			}
			rgb = base & 0xFFFFFF;
		}
		return (alpha << 24) | rgb;
	}

	static int rainbowRgb(long nowMs) {
		long phase = ((nowMs % CHROMA_PERIOD_MS) + CHROMA_PERIOD_MS) % CHROMA_PERIOD_MS;
		return hsbToRgb(phase / (float) CHROMA_PERIOD_MS, 0.8f, 1.0f);
	}

	private static int hsbToRgb(float hue, float sat, float bri) {
		float h = (hue - (float) Math.floor(hue)) * 6f;
		int sector = (int) Math.floor(h);
		float f = h - sector;
		float p = bri * (1f - sat);
		float q = bri * (1f - sat * f);
		float t = bri * (1f - sat * (1f - f));
		float r;
		float g;
		float b;
		switch (sector) {
			case 0: r = bri; g = t; b = p; break;
			case 1: r = q; g = bri; b = p; break;
			case 2: r = p; g = bri; b = t; break;
			case 3: r = p; g = q; b = bri; break;
			case 4: r = t; g = p; b = bri; break;
			default: r = bri; g = p; b = q; break;
		}
		int ir = Math.round(r * 255f) & 0xFF;
		int ig = Math.round(g * 255f) & 0xFF;
		int ib = Math.round(b * 255f) & 0xFF;
		return (ir << 16) | (ig << 8) | ib;
	}

	/** Emit all 6 expanded faces (24 vertices, outward CCW quad order) for an axis-aligned box. */
	public static void emitBoxQuads(
			double minX, double minY, double minZ,
			double maxX, double maxY, double maxZ,
			QuadSink sink) {
		if (sink == null) {
			return;
		}
		double x0 = Math.min(minX, maxX) - EPSILON;
		double y0 = Math.min(minY, maxY) - EPSILON;
		double z0 = Math.min(minZ, maxZ) - EPSILON;
		double x1 = Math.max(minX, maxX) + EPSILON;
		double y1 = Math.max(minY, maxY) + EPSILON;
		double z1 = Math.max(minZ, maxZ) + EPSILON;

		// Bottom (-Y)
		sink.vertex(x0, y0, z0);
		sink.vertex(x1, y0, z0);
		sink.vertex(x1, y0, z1);
		sink.vertex(x0, y0, z1);

		// Top (+Y)
		sink.vertex(x0, y1, z0);
		sink.vertex(x0, y1, z1);
		sink.vertex(x1, y1, z1);
		sink.vertex(x1, y1, z0);

		// North (-Z)
		sink.vertex(x0, y0, z0);
		sink.vertex(x0, y1, z0);
		sink.vertex(x1, y1, z0);
		sink.vertex(x1, y0, z0);

		// South (+Z)
		sink.vertex(x0, y0, z1);
		sink.vertex(x1, y0, z1);
		sink.vertex(x1, y1, z1);
		sink.vertex(x0, y1, z1);

		// West (-X)
		sink.vertex(x0, y0, z0);
		sink.vertex(x0, y0, z1);
		sink.vertex(x0, y1, z1);
		sink.vertex(x0, y1, z0);

		// East (+X)
		sink.vertex(x1, y0, z0);
		sink.vertex(x1, y1, z0);
		sink.vertex(x1, y1, z1);
		sink.vertex(x1, y0, z1);
	}
}
