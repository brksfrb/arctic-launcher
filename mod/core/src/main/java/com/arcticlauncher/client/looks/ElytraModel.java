package com.arcticlauncher.client.looks;

import java.util.ArrayList;
import java.util.List;

/**
 * Vanilla's elytra, with a little depth. The outline is vanilla's own wing silhouette (the pixels its
 * texture paints on the wing's outer face), the box, pivots and poses are vanilla's, and the wing is
 * a thin slab extruded from that outline the way skin layers are: the front and back carry the cape's
 * front and back art at native resolution, and the edges show the border pixels of the art beside them.
 */
public final class ElytraModel {
	/** The opaque pixels of the wing's outer face in vanilla's texture (10 wide, 20 tall), as in the image. */
	private static final String[] SHAPE = {
			"######....",
			"#######...",
			"########..",
			"########..",
			"########..",
			"#########.",
			"#########.",
			"#########.",
			"#########.",
			"##########",
			"##########",
			"##########",
			"##########",
			"##########",
			".#########",
			".#########",
			".#########",
			"..########",
			"..########",
			"...#######",
	};
	/** The wing box: 10 by 20 by 2 pixels grown by one on every side, as vanilla builds it. */
	private static final float X0 = -11f;
	private static final float X1 = 1f;
	private static final float Y0 = -1f;
	private static final float Y1 = 21f;
	private static final float CELL_W = (X1 - X0) / 10f;
	private static final float CELL_H = (Y1 - Y0) / 20f;
	/** The slab sits in the middle of vanilla's box. */
	private static final float Z_MID = 1f;
	private static final float THICKNESS = 1f;
	/**
	 * Where the art comes from: the cape's own front (outside) and back (inside) in the 64 by 32
	 * layout, 10 wide and 16 tall, read at one cell per art pixel (so at the texture's own resolution
	 * with nearest filtering). The wing is 20 cells tall, so the art sits in rows 2 to 17 untouched
	 * and the rows above and below repeat its first and last pixel row rather than stretching it.
	 * The wing box of the cape image (x 22 to 46) is never read: it varies from cape to cape.
	 */
	private static final int OUTSIDE_U = 1;
	private static final int INSIDE_U = 12;
	private static final int ART_V = 1;
	private static final int ART_ROWS = 16;
	private static final int ART_TOP = 2;

	private final List<Quad> quads = new ArrayList<Quad>();

	/** Built last: it reads the constants above. */
	public static final ElytraModel VANILLA = new ElytraModel();

	private ElytraModel() {
		float front = Z_MID + THICKNESS / 2;
		float back = Z_MID - THICKNESS / 2;
		boolean[][] solid = new boolean[20][10];
		for (int row = 0; row < 20; row++) {
			for (int col = 0; col < 10; col++) {
				solid[row][col] = SHAPE[row].charAt(col) == '#';
			}
		}
		for (int row = 0; row < 20; row++) {
			int start = SHAPE[row].indexOf('#');
			int end = SHAPE[row].lastIndexOf('#') + 1;
			float top = Y0 + row * CELL_H;
			float bottom = top + CELL_H;
			// Outer face: u grows toward -x on it. Inner face: the same pixels, mirrored in the texture.
			quads.add(face(front, x(start), x(end), top, bottom, OUTSIDE_U + start, OUTSIDE_U + end, vTop(row), vBottom(row), 1));
			quads.add(face(back, x(start), x(end), top, bottom, INSIDE_U + 10 - start, INSIDE_U + 10 - end, vTop(row), vBottom(row), -1));
			// Left and right edges of the row.
			edge(x(start), x(start), top, bottom, front, back, OUTSIDE_U + start + .5f, INSIDE_U + 9 - start + .5f,
					vTop(row), vBottom(row), true, -1);
			edge(x(end), x(end), top, bottom, front, back, OUTSIDE_U + end - .5f, INSIDE_U + 10 - end + .5f,
					vTop(row), vBottom(row), true, 1);
			// Top and bottom edges, where the row above or below has no pixel beside this one.
			for (int dir = -1; dir <= 1; dir += 2) {
				int neighbour = row + dir;
				int run = -1;
				for (int col = 0; col <= 10; col++) {
					boolean exposed = col < 10 && solid[row][col] && (neighbour < 0 || neighbour > 19 || !solid[neighbour][col]);
					if (exposed && run < 0) {
						run = col;
					} else if (!exposed && run >= 0) {
						float y = dir < 0 ? top : bottom;
						float v = (vTop(row) + vBottom(row)) / 2;
						edge(x(run), x(col), y, y, front, back, OUTSIDE_U + run, INSIDE_U + 10 - run, v, v, false, dir,
								OUTSIDE_U + col, INSIDE_U + 10 - col);
						run = -1;
					}
				}
			}
		}
	}

	/** The art rows a wing row covers: the whole pixel row inside the art, a pinned edge row outside it. */
	private static float vTop(int row) {
		int art = row - ART_TOP;
		return art < 0 ? ART_V + .5f : art >= ART_ROWS ? ART_V + ART_ROWS - .5f : ART_V + art;
	}

	private static float vBottom(int row) {
		int art = row - ART_TOP;
		return art < 0 ? ART_V + .5f : art >= ART_ROWS ? ART_V + ART_ROWS - .5f : ART_V + art + 1;
	}

	private static float x(int column) {
		return X1 - column * CELL_W;
	}

	private static Quad face(float z, float xa, float xb, float top, float bottom, float ua, float ub, float va, float vb, float side) {
		return new Quad(new float[] {xa, top, z, ua, va, xb, top, z, ub, va, xb, bottom, z, ub, vb, xa, bottom, z, ua, vb}, 0, 0, side);
	}

	/**
	 * One edge strip of the slab between two columns or rows: its outer half takes the outer face's
	 * pixel, its inner half the inner face's.
	 */
	private void edge(float xa, float xb, float ya, float yb, float front, float back, float uOut, float uIn,
			float va, float vb, boolean vertical, int normal) {
		edge(xa, xb, ya, yb, front, back, uOut, uIn, va, vb, vertical, normal, uOut, uIn);
	}

	private void edge(float xa, float xb, float ya, float yb, float front, float back, float uOut, float uIn,
			float va, float vb, boolean vertical, int normal, float uOutEnd, float uInEnd) {
		float mid = Z_MID;
		if (vertical) {
			// Normal points -x for the start edge (x grows toward the start of the row) and +x past the end.
			float nx = normal < 0 ? 1 : -1;
			quads.add(new Quad(new float[] {xa, ya, front, uOut, va, xa, ya, mid, uOut, va, xa, yb, mid, uOut, vb, xa, yb, front, uOut, vb}, nx, 0, 0));
			quads.add(new Quad(new float[] {xa, ya, mid, uIn, va, xa, ya, back, uIn, va, xa, yb, back, uIn, vb, xa, yb, mid, uIn, vb}, nx, 0, 0));
		} else {
			float ny = normal < 0 ? -1 : 1;
			quads.add(new Quad(new float[] {xa, ya, front, uOut, va, xb, ya, front, uOutEnd, va, xb, ya, mid, uOutEnd, va, xa, ya, mid, uOut, va}, 0, ny, 0));
			quads.add(new Quad(new float[] {xa, ya, mid, uIn, va, xb, ya, mid, uInEnd, va, xb, ya, back, uInEnd, va, xa, ya, back, uIn, va}, 0, ny, 0));
		}
	}

	/** Both wings in the given pose, in the elytra layer's space (pixels over sixteen). */
	public void emit(Xform xf, int light, ElytraPose pose) {
		Turn turn = new Turn(pose);
		float[] p = new float[3];
		float[] n = new float[3];
		for (int side = 1; side >= -1; side -= 2) {
			for (Quad quad : quads) {
				turn.apply(quad.nx, quad.ny, quad.nz, side, false, n);
				xf.normal(n[0], n[1], n[2]);
				float nx = xf.x;
				float ny = xf.y;
				float nz = xf.z;
				for (int i = 0; i < 4; i++) {
					int at = side > 0 ? i : 3 - i;
					turn.apply(quad.v[at * 5], quad.v[at * 5 + 1], quad.v[at * 5 + 2], side, true, p);
					xf.position(p[0] / 16f, p[1] / 16f, p[2] / 16f);
					xf.vertex(xf.x, xf.y, xf.z, 0xffffffff, quad.v[at * 5 + 3] / 64f, quad.v[at * 5 + 4] / 32f, light, nx, ny, nz);
				}
			}
		}
	}

	/** Vanilla's order: turn about x, then y, then z, hang from the shoulder, and sit 2 pixels behind the body. */
	private static final class Turn {
		final float sx, cx, sy, cy, sz, cz, pivot;

		Turn(ElytraPose pose) {
			sx = (float) Math.sin(pose.x);
			cx = (float) Math.cos(pose.x);
			sy = (float) Math.sin(pose.y);
			cy = (float) Math.cos(pose.y);
			sz = (float) Math.sin(pose.z);
			cz = (float) Math.cos(pose.z);
			pivot = pose.pivot;
		}

		void apply(float x, float y, float z, int side, boolean point, float[] out) {
			float y1 = y * cx - z * sx;
			float z1 = y * sx + z * cx;
			float x2 = x * cy + z1 * sy;
			float z2 = -x * sy + z1 * cy;
			float x3 = x2 * cz - y1 * sz;
			float y3 = x2 * sz + y1 * cz;
			if (point) {
				x3 += 5f;
				y3 += pivot;
				z2 += 2f;
			}
			out[0] = x3 * side;
			out[1] = y3;
			out[2] = z2;
		}
	}

	private static final class Quad {
		final float[] v;
		final float nx, ny, nz;

		Quad(float[] v, float nx, float ny, float nz) {
			this.v = v;
			this.nx = nx;
			this.ny = ny;
			this.nz = nz;
		}
	}
}
