package com.arcticlauncher.client.sky;

/**
 * The box a sky layer's picture is wrapped on: six squares 100 away, each showing one tile of the picture's 3x2
 * grid (top row: bottom, top, a side; bottom row: the other three sides), laid out exactly as OptiFine turns them.
 */
public final class SkyBox {
	/** Corners in the box: 6 faces of 4. */
	public static final int VERTICES = 24;
	/** x, y, z of every corner, face after face (each face a quad). */
	public static final float[] POSITIONS = new float[VERTICES * 3];
	/** u, v of every corner. */
	public static final float[] UVS = new float[VERTICES * 2];
	/** The same faces as 12 triangles: x, y, z, u, v of 36 corners. */
	public static final float[] TRIANGLES = new float[36 * 5];

	static {
		float[] m = new float[16];
		float[] keep = new float[16];
		float[] tmp = new float[32];
		SkyMath.identity(m);
		SkyMath.rotate(m, 90f, 1f, 0f, 0f, tmp);
		SkyMath.rotate(m, -90f, 0f, 0f, 1f, tmp);
		face(0, m, 4);
		System.arraycopy(m, 0, keep, 0, 16);
		SkyMath.rotate(m, 90f, 1f, 0f, 0f, tmp);
		face(1, m, 1);
		System.arraycopy(keep, 0, m, 0, 16);
		SkyMath.rotate(m, -90f, 1f, 0f, 0f, tmp);
		face(2, m, 0);
		System.arraycopy(keep, 0, m, 0, 16);
		SkyMath.rotate(m, 90f, 0f, 0f, 1f, tmp);
		face(3, m, 5);
		SkyMath.rotate(m, 90f, 0f, 0f, 1f, tmp);
		face(4, m, 2);
		SkyMath.rotate(m, 90f, 0f, 0f, 1f, tmp);
		face(5, m, 3);
		int[] order = {0, 1, 2, 0, 2, 3};
		for (int f = 0; f < 6; f++) {
			for (int k = 0; k < 6; k++) {
				int v = f * 4 + order[k];
				int o = (f * 6 + k) * 5;
				TRIANGLES[o] = POSITIONS[v * 3];
				TRIANGLES[o + 1] = POSITIONS[v * 3 + 1];
				TRIANGLES[o + 2] = POSITIONS[v * 3 + 2];
				TRIANGLES[o + 3] = UVS[v * 2];
				TRIANGLES[o + 4] = UVS[v * 2 + 1];
			}
		}
	}

	private SkyBox() {}

	private static void face(int index, float[] m, int tile) {
		float tx = (tile % 3) / 3f;
		float ty = (tile / 3) / 2f;
		float[][] corners = {
				{-100f, -100f, -100f, tx, ty},
				{-100f, -100f, 100f, tx, ty + 0.5f},
				{100f, -100f, 100f, tx + 1f / 3f, ty + 0.5f},
				{100f, -100f, -100f, tx + 1f / 3f, ty},
		};
		for (int i = 0; i < 4; i++) {
			float[] c = corners[i];
			int v = index * 4 + i;
			POSITIONS[v * 3] = Math.round(m[0] * c[0] + m[4] * c[1] + m[8] * c[2]);
			POSITIONS[v * 3 + 1] = Math.round(m[1] * c[0] + m[5] * c[1] + m[9] * c[2]);
			POSITIONS[v * 3 + 2] = Math.round(m[2] * c[0] + m[6] * c[1] + m[10] * c[2]);
			UVS[v * 2] = c[3];
			UVS[v * 2 + 1] = c[4];
		}
	}
}
