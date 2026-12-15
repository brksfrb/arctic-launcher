package com.arcticlauncher.client.looks;

import java.util.Arrays;

/**
 * A small depth-buffered triangle renderer: textured (nearest texel, as the game draws skins),
 * tinted per vertex, into an ARGB picture with a see-through background. The Cosmetics screen's
 * player and the item pictures on its cards are drawn with it, so they need no world, no entity and
 * no game renderer, and come out the same on every Minecraft version.
 *
 * <p>Points are given in view space: x right, y up, z toward the viewer. The view is orthographic
 * ({@link #centerX}, {@link #centerY}, {@link #scale} place it on the picture).
 */
public final class Raster {
	/** Texels at least this opaque cover what's behind them. */
	private static final int OPAQUE = 250;
	/** Texels below this aren't drawn (a skin's empty outer layer). */
	private static final int CUTOUT = 8;
	/** Drawn again on the same surface (a glow over its base) this close counts as the same depth. */
	private static final float SAME_DEPTH = 1e-3f;

	public final int width;
	public final int height;
	public final int[] color;
	private final float[] depth;

	public float centerX;
	public float centerY;
	/** Picture pixels per view-space unit. */
	public float scale = 1f;

	/** What the next triangles are painted with. */
	public Pixels texture = Pixels.WHITE;
	/** The part of the texture used, for one frame of an animated cape: v = vStart + v * vSpan. */
	public float vStart;
	public float vSpan = 1f;

	/** When set, nothing is drawn: the triangles' extent on the picture is added to {@link #bounds}. */
	public boolean measuring;
	/** {minX, minY, maxX, maxY} seen while {@link #measuring}, at scale 1 around (0, 0). */
	public final float[] bounds = {Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};

	private int drawn;
	/** The box of pixels triangles may have painted since {@link #clear} (empty: x1 < x0). */
	private int dirtyX0;
	private int dirtyY0;
	private int dirtyX1 = -1;
	private int dirtyY1 = -1;

	public Raster(int width, int height) {
		this.width = width;
		this.height = height;
		this.color = new int[width * height];
		this.depth = new float[width * height];
		Arrays.fill(depth, Float.NEGATIVE_INFINITY);
		clear();
	}

	/** Empty the picture. Only the part triangles have touched since the last time is gone over. */
	public void clear() {
		if (dirtyX1 >= dirtyX0 && dirtyY1 >= dirtyY0) {
			for (int y = dirtyY0; y <= dirtyY1; y++) {
				int row = y * width;
				Arrays.fill(color, row + dirtyX0, row + dirtyX1 + 1, 0);
				Arrays.fill(depth, row + dirtyX0, row + dirtyX1 + 1, Float.NEGATIVE_INFINITY);
			}
		}
		dirtyX0 = width;
		dirtyY0 = height;
		dirtyX1 = -1;
		dirtyY1 = -1;
		drawn = 0;
	}

	public void resetBounds() {
		bounds[0] = Float.MAX_VALUE;
		bounds[1] = Float.MAX_VALUE;
		bounds[2] = -Float.MAX_VALUE;
		bounds[3] = -Float.MAX_VALUE;
	}

	/** Pixels painted since {@link #clear} (0: the picture is empty). */
	public int drawn() {
		return drawn;
	}

	/**
	 * One triangle. Each corner: view-space x, y, z, texture u, v (0..1) and its ARGB tint (already
	 * shaded). {@code overlay}: a second pass over a surface already drawn (a glow), which doesn't
	 * hide anything behind it.
	 */
	public void triangle(float x0, float y0, float z0, float u0, float v0, int c0,
			float x1, float y1, float z1, float u1, float v1, int c1,
			float x2, float y2, float z2, float u2, float v2, int c2, boolean overlay) {
		if (measuring) {
			grow(x0, y0);
			grow(x1, y1);
			grow(x2, y2);
			return;
		}
		float ax = centerX + x0 * scale;
		float ay = centerY - y0 * scale;
		float bx = centerX + x1 * scale;
		float by = centerY - y1 * scale;
		float cx = centerX + x2 * scale;
		float cy = centerY - y2 * scale;
		float area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
		if (area == 0f || area != area) {
			return;
		}
		int minX = Math.max(0, (int) Math.floor(Math.min(ax, Math.min(bx, cx))));
		int maxX = Math.min(width - 1, (int) Math.ceil(Math.max(ax, Math.max(bx, cx))));
		int minY = Math.max(0, (int) Math.floor(Math.min(ay, Math.min(by, cy))));
		int maxY = Math.min(height - 1, (int) Math.ceil(Math.max(ay, Math.max(by, cy))));
		if (minX > maxX || minY > maxY) {
			return;
		}
		dirtyX0 = Math.min(dirtyX0, minX);
		dirtyY0 = Math.min(dirtyY0, minY);
		dirtyX1 = Math.max(dirtyX1, maxX);
		dirtyY1 = Math.max(dirtyY1, maxY);
		float inv = 1f / area;
		boolean flat = c0 == c1 && c1 == c2;
		int[] texels = texture.argb;
		int tw = texture.width;
		int th = texture.height;
		// Each corner's weight is linear across the picture: w = wx * x + wy * y + wc, and a pixel is
		// inside where all three are at least 0. Per row, that is one stretch of pixels.
		float w0x = (by - cy) * inv;
		float w0y = (cx - bx) * inv;
		float w0c = (bx * cy - cx * by) * inv;
		float w1x = (cy - ay) * inv;
		float w1y = (ax - cx) * inv;
		float w1c = (cx * ay - ax * cy) * inv;
		float w2x = -w0x - w1x;
		float w2y = -w0y - w1y;
		float w2c = 1f - w0c - w1c;
		for (int py = minY; py <= maxY; py++) {
			float sy = py + 0.5f;
			float r0 = w0y * sy + w0c;
			float r1 = w1y * sy + w1c;
			float r2 = w2y * sy + w2c;
			float from = minX + 0.5f;
			float to = maxX + 0.5f;
			// Narrow [from, to] to where each weight is >= 0.
			if (w0x > 0f) {
				from = Math.max(from, -r0 / w0x);
			} else if (w0x < 0f) {
				to = Math.min(to, -r0 / w0x);
			} else if (r0 < 0f) {
				continue;
			}
			if (w1x > 0f) {
				from = Math.max(from, -r1 / w1x);
			} else if (w1x < 0f) {
				to = Math.min(to, -r1 / w1x);
			} else if (r1 < 0f) {
				continue;
			}
			if (w2x > 0f) {
				from = Math.max(from, -r2 / w2x);
			} else if (w2x < 0f) {
				to = Math.min(to, -r2 / w2x);
			} else if (r2 < 0f) {
				continue;
			}
			int first = Math.max(minX, (int) Math.ceil(from - 0.5f));
			int last = Math.min(maxX, (int) Math.floor(to - 0.5f));
			int row = py * width;
			for (int px = first; px <= last; px++) {
				float sx = px + 0.5f;
				float w0 = w0x * sx + r0;
				float w1 = w1x * sx + r1;
				float w2 = 1f - w0 - w1;
				float z = w0 * z0 + w1 * z1 + w2 * z2;
				int at = row + px;
				float behind = depth[at];
				if (overlay ? z < behind - SAME_DEPTH : z <= behind) {
					continue;
				}
				float u = w0 * u0 + w1 * u1 + w2 * u2;
				float v = vStart + (w0 * v0 + w1 * v1 + w2 * v2) * vSpan;
				int tx = (int) (u * tw);
				int ty = (int) (v * th);
				tx = tx < 0 ? 0 : tx >= tw ? tw - 1 : tx;
				ty = ty < 0 ? 0 : ty >= th ? th - 1 : ty;
				int texel = texels[ty * tw + tx];
				int tint = flat ? c0 : mix(c0, c1, c2, w0, w1, w2);
				int a = (texel >>> 24) * (tint >>> 24) / 255;
				if (a < CUTOUT) {
					continue;
				}
				int r;
				int g;
				int b;
				if (tint == -1) {
					r = texel >> 16 & 255;
					g = texel >> 8 & 255;
					b = texel & 255;
				} else {
					r = (texel >> 16 & 255) * (tint >> 16 & 255) / 255;
					g = (texel >> 8 & 255) * (tint >> 8 & 255) / 255;
					b = (texel & 255) * (tint & 255) / 255;
				}
				drawn++;
				if (a >= OPAQUE && !overlay) {
					color[at] = 0xFF000000 | r << 16 | g << 8 | b;
					depth[at] = z;
				} else {
					color[at] = over(color[at], a, r, g, b);
				}
			}
		}
	}

	private void grow(float x, float y) {
		bounds[0] = Math.min(bounds[0], x);
		bounds[1] = Math.min(bounds[1], -y);
		bounds[2] = Math.max(bounds[2], x);
		bounds[3] = Math.max(bounds[3], -y);
	}

	private static int mix(int c0, int c1, int c2, float w0, float w1, float w2) {
		int a = (int) ((c0 >>> 24) * w0 + (c1 >>> 24) * w1 + (c2 >>> 24) * w2);
		int r = (int) ((c0 >> 16 & 255) * w0 + (c1 >> 16 & 255) * w1 + (c2 >> 16 & 255) * w2);
		int g = (int) ((c0 >> 8 & 255) * w0 + (c1 >> 8 & 255) * w1 + (c2 >> 8 & 255) * w2);
		int b = (int) ((c0 & 255) * w0 + (c1 & 255) * w1 + (c2 & 255) * w2);
		return clamp(a) << 24 | clamp(r) << 16 | clamp(g) << 8 | clamp(b);
	}

	private static int clamp(int v) {
		return v < 0 ? 0 : v > 255 ? 255 : v;
	}

	/** A color of alpha {@code a} laid over {@code under} (which may itself be see-through). */
	static int over(int under, int a, int r, int g, int b) {
		int ua = under >>> 24;
		if (ua == 0) {
			return a << 24 | r << 16 | g << 8 | b;
		}
		int keep = ua * (255 - a) / 255;
		int outA = a + keep;
		int ur = under >> 16 & 255;
		int ug = under >> 8 & 255;
		int ub = under & 255;
		return outA << 24 | (r * a + ur * keep) / outA << 16 | (g * a + ug * keep) / outA << 8 | (b * a + ub * keep) / outA;
	}

	/**
	 * This picture shrunk by {@code factor} in each direction into {@code out} (width/factor ×
	 * height/factor), averaging the pixels of each block: smooth edges from a picture drawn larger.
	 */
	public void shrinkInto(int[] out, int factor) {
		shrinkInto(out, factor, 0, 0, width / factor - 1, height / factor - 1);
	}

	/**
	 * {@link #shrinkInto(int[], int)} for a picture drawn with triangles alone: everything outside the box
	 * they touched is empty, so only that box is averaged (the rest of {@code out} is set see-through).
	 */
	public void shrinkDrawnInto(int[] out, int factor) {
		Arrays.fill(out, 0, (width / factor) * (height / factor), 0);
		if (dirtyX1 >= dirtyX0 && dirtyY1 >= dirtyY0) {
			shrinkInto(out, factor, dirtyX0 / factor, dirtyY0 / factor, Math.min(width / factor - 1, dirtyX1 / factor),
					Math.min(height / factor - 1, dirtyY1 / factor));
		}
	}

	private void shrinkInto(int[] out, int factor, int x0, int y0, int x1, int y1) {
		int ow = width / factor;
		int n = factor * factor;
		for (int y = y0; y <= y1; y++) {
			for (int x = x0; x <= x1; x++) {
				int a = 0;
				int r = 0;
				int g = 0;
				int b = 0;
				for (int dy = 0; dy < factor; dy++) {
					int row = (y * factor + dy) * width + x * factor;
					for (int dx = 0; dx < factor; dx++) {
						int c = color[row + dx];
						int ca = c >>> 24;
						a += ca;
						r += (c >> 16 & 255) * ca;
						g += (c >> 8 & 255) * ca;
						b += (c & 255) * ca;
					}
				}
				out[y * ow + x] = a == 0 ? 0 : (a / n) << 24 | (r / a) << 16 | (g / a) << 8 | (b / a);
			}
		}
	}
}
