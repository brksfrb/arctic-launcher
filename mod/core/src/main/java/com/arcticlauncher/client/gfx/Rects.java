package com.arcticlauncher.client.gfx;

/**
 * Non-overlapping rectangles (x0, y0, x1, y1, color), merging neighbours that line up,
 * drawn as one piece where the renderer can. On 26.x the game's GUI renderer compares
 * every new fill with all earlier ones, so a screen of shapes drawn as many small
 * fills was quadratic.
 */
final class Rects {
	int[] data;
	int n;

	Rects(int capacity) {
		data = new int[capacity * 5];
	}

	void add(int x0, int y0, int x1, int y1, int color) {
		if (x1 <= x0 || y1 <= y0) {
			return;
		}
		for (int i = 0; i < n; i++) {
			int k = i * 5;
			if (data[k + 4] != color) {
				continue;
			}
			if (data[k] == x0 && data[k + 2] == x1) {
				if (data[k + 3] == y0) {
					data[k + 3] = y1;
					return;
				}
				if (data[k + 1] == y1) {
					data[k + 1] = y0;
					return;
				}
			} else if (data[k + 1] == y0 && data[k + 3] == y1) {
				if (data[k + 2] == x0) {
					data[k + 2] = x1;
					return;
				}
				if (data[k] == x1) {
					data[k] = x0;
					return;
				}
			}
		}
		if ((n + 1) * 5 > data.length) {
			data = java.util.Arrays.copyOf(data, data.length * 2);
		}
		int k = n++ * 5;
		data[k] = x0;
		data[k + 1] = y0;
		data[k + 2] = x1;
		data[k + 3] = y1;
		data[k + 4] = color;
	}

	void clear() {
		n = 0;
	}

	/** One batch if the renderer takes it, otherwise rectangle by rectangle. */
	void draw(Gfx g) {
		if (n == 0 || g.fillBatch(data, n)) {
			return;
		}
		for (int i = 0; i < n; i++) {
			int k = i * 5;
			g.fill(data[k], data[k + 1], data[k + 2], data[k + 3], data[k + 4]);
		}
	}
}
