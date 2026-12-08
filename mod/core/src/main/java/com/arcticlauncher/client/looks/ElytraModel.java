package com.arcticlauncher.client.looks;

import java.util.ArrayList;
import java.util.List;

/**
 * Vanilla's elytra, with a little depth. The outline is vanilla's own wing silhouette (the pixels its
 * texture paints on the wing's outer face), the box, pivots and poses are vanilla's, and the wing is
 * a thin slab extruded from that outline the way skin layers are: the front and back carry the cape image's own
 * drawn wing at native resolution (one drawing for both wings, the right mirrored), and the edges show the border
 * pixels of the art beside them.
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
	 * Where the art comes from: the cape image's own drawn wing, the left face of the elytra box
	 * (x 24 to 34, y 2 to 22 in the 64 by 32 layout: 10 by 20, exactly the wing's cells), read at one
	 * cell per art pixel scaled by the image's width (so at the texture's own resolution; the UVs are
	 * fractions of the image, never of 64 by 32 pixels). Both faces of both wings use this one drawing,
	 * the right wing mirrored; the face at x 36 is never read. CapeFormat fills the box from the cape's
	 * front when a cape has no wing art.
	 */
	private static final int ART_U = 24;
	private static final int ART_V = 2;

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
			// Register the paint through the slab. Viewing the back already mirrors it;
			// flipping U again would sample the transparent side of a stepped row.
			quads.add(face(front, x(start), x(end), top, bottom, ART_U + start, ART_U + end, vTop(row), vBottom(row), 1));
			quads.add(face(back, x(start), x(end), top, bottom, ART_U + start, ART_U + end, vTop(row), vBottom(row), -1));
			// Left and right edges of the row.
			edge(x(start), x(start), top, bottom, front, back, ART_U + start + .5f, ART_U + start + .5f,
					vTop(row), vBottom(row), true, -1);
			edge(x(end), x(end), top, bottom, front, back, ART_U + end - .5f, ART_U + end - .5f,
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
						edge(x(run), x(col), y, y, front, back, ART_U + run, ART_U + col, v, v, false, dir);
						run = -1;
					}
				}
			}
		}
	}

	/** The art rows a wing row covers: one pixel row of the 20 in the wing's box. */
	private static float vTop(int row) {
		return ART_V + row;
	}

	private static float vBottom(int row) {
		return ART_V + row + 1;
	}

	private static float x(int column) {
		return X1 - column * CELL_W;
	}

	private static Quad face(float z, float xa, float xb, float top, float bottom, float ua, float ub, float va, float vb, float side) {
		return new Quad(new float[] {xa, top, z, ua, va, xb, top, z, ub, va, xb, bottom, z, ub, vb, xa, bottom, z, ua, vb}, 0, 0, side);
	}

	/** Sample the adjacent painted row or column across the thickness of the slab. */
	private void edge(float xa, float xb, float ya, float yb, float front, float back, float uStart, float uEnd,
			float va, float vb, boolean vertical, int normal) {
		float mid = Z_MID;
		if (vertical) {
			// Normal points -x for the start edge (x grows toward the start of the row) and +x past the end.
			float nx = normal < 0 ? 1 : -1;
			quads.add(new Quad(new float[] {xa, ya, front, uStart, va, xa, ya, mid, uStart, va, xa, yb, mid, uStart, vb, xa, yb, front, uStart, vb}, nx, 0, 0));
			quads.add(new Quad(new float[] {xa, ya, mid, uStart, va, xa, ya, back, uStart, va, xa, yb, back, uStart, vb, xa, yb, mid, uStart, vb}, nx, 0, 0));
		} else {
			float ny = normal < 0 ? -1 : 1;
			quads.add(new Quad(new float[] {xa, ya, front, uStart, va, xb, ya, front, uEnd, va, xb, ya, mid, uEnd, va, xa, ya, mid, uStart, va}, 0, ny, 0));
			quads.add(new Quad(new float[] {xa, ya, mid, uStart, va, xb, ya, mid, uEnd, va, xb, ya, back, uEnd, va, xa, ya, back, uStart, va}, 0, ny, 0));
		}
	}

	/** Both wings in the given pose, in the elytra layer's space (pixels over sixteen). */
	public void emit(Xform xf, int light, ElytraPose pose) {
		Turn turn = new Turn(pose);
		float[] p = new float[3];
		for (int side = 1; side >= -1; side -= 2) {
			for (Quad quad : quads) {
				// Lit like vanilla's elytra: the face normal turns with the wing, then by the pose.
				turn.apply(quad.nx, quad.ny, quad.nz, side, false, p);
				xf.normal(p[0], p[1], p[2]);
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
			// Wind the corners counter-clockwise seen from the side the normal points to, as vanilla's boxes
			// are. Two-sided lighting (the games' entity shaders, fixed-function GL) lights a clockwise face by
			// the flipped normal, which left the painted side dark whenever it turned up, as when gliding.
			float ax = v[5] - v[0], ay = v[6] - v[1], az = v[7] - v[2];
			float bx = v[10] - v[5], by = v[11] - v[6], bz = v[12] - v[7];
			float gx = ay * bz - az * by, gy = az * bx - ax * bz, gz = ax * by - ay * bx;
			if (gx * nx + gy * ny + gz * nz < 0) {
				float[] r = new float[20];
				for (int i = 0; i < 4; i++) {
					System.arraycopy(v, (3 - i) * 5, r, i * 5, 5);
				}
				v = r;
			}
			this.v = v;
			this.nx = nx;
			this.ny = ny;
			this.nz = nz;
		}
	}
}
