package com.arcticlauncher.client.looks;

import java.util.ArrayList;
import java.util.List;

/** Two closed, cambered shells with independent hinges and UVs for the four faces and the trim. */
public final class ElytraModel {
	private final List<Quad> wing = new ArrayList<>();
	private final List<Quad> rim = new ArrayList<>();

	ElytraModel(float span, float length, float sweep, float scallop, float camber) {
		float[][] outline = {
				{0, span * .52f, 0},
				{.1f, span, length * .19f},
				{.45f, span * .94f - scallop, length * .47f},
				{.95f, span * .84f, length * .70f},
				{1.7f, span * .57f, length * .90f},
				{2.7f, Math.max(3, span * .39f + sweep * .24f), length},
		};
		Point[][] outside = new Point[outline.length][3];
		Point[][] inside = new Point[outline.length][3];
		for (int row = 0; row < outline.length; row++) {
			float v = outline[row][2] / length;
			for (int col = 0; col < 3; col++) {
				float u = col / 2f;
				float x = outline[row][0] + (outline[row][1] - outline[row][0]) * u + sweep * v * v;
				float y = outline[row][2];
				float z = camber * ((col == 1 ? .75f : 0f) + .4f * v + .22f * u);
				outside[row][col] = new Point(x, y, z + .55f, u, v);
				inside[row][col] = new Point(x, y, z - .25f, u, v);
			}
		}
		for (int row = 0; row < outline.length - 1; row++) {
			for (int col = 0; col < 2; col++) {
				wing.add(new Quad(outside[row][col], outside[row][col + 1], outside[row + 1][col + 1], outside[row + 1][col], false));
				wing.add(new Quad(inside[row][col], inside[row + 1][col], inside[row + 1][col + 1], inside[row][col + 1], true));
			}
			rim.add(new Quad(inside[row][0], outside[row][0], outside[row + 1][0], inside[row + 1][0], false));
			rim.add(new Quad(outside[row][2], inside[row][2], inside[row + 1][2], outside[row + 1][2], false));
		}
		int end = outline.length - 1;
		for (int col = 0; col < 2; col++) {
			rim.add(new Quad(inside[0][col], inside[0][col + 1], outside[0][col + 1], outside[0][col], false));
			rim.add(new Quad(outside[end][col], outside[end][col + 1], inside[end][col + 1], inside[end][col], false));
		}
	}

	/** A short opening transition follows the networked glide state for every player. */
	public static float spread(int glideTicks, float tickDelta) {
		float t = Math.max(0f, Math.min(1f, (glideTicks + tickDelta) / 8f));
		return t * t * (3 - 2 * t);
	}

	public void emit(Xform xf, int light, float spread, boolean crouching) {
		float pitch = crouching ? .51f : .14f + .31f * spread;
		float yaw = -.98f + .87f * spread;
		float roll = -.04f - .91f * spread;
		Rotation pose = new Rotation(pitch, yaw, roll, crouching);
		for (int side = -1; side <= 1; side += 2) {
			for (Quad quad : wing) {
				quad.emit(xf, pose, side, light, false);
			}
			for (Quad quad : rim) {
				quad.emit(xf, pose, side, light, true);
			}
		}
	}

	private static final class Rotation {
		final float sx, sy, sz, cx, cy, cz;
		final float drop;

		Rotation(float pitch, float yaw, float roll, boolean crouching) {
			sx = (float) Math.sin(pitch);
			sy = (float) Math.sin(yaw);
			sz = (float) Math.sin(roll);
			cx = (float) Math.cos(pitch);
			cy = (float) Math.cos(yaw);
			cz = (float) Math.cos(roll);
			drop = crouching ? 2f : 0f;
		}

		void transform(Xform xf, float x, float y, float z, int side, boolean point) {
			float pz = sx * y + cx * z;
			float py = cx * y - sx * z;
			float qx = cy * x + sy * pz;
			float qz = cy * pz - sy * x;
			float ax = (cz * qx - sz * py) * side;
			float ay = sz * qx + cz * py;
			if (point) {
				xf.position((ax + side * 1.15f) / 16f, (ay + drop) / 16f, (qz + 2.45f) / 16f);
			} else {
				xf.normal(ax, ay, qz);
			}
		}
	}

	private static final class Point {
		final float x, y, z, u, v;

		Point(float x, float y, float z, float u, float v) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.u = u;
			this.v = v;
		}
	}

	private static final class Quad {
		final Point[] corners;
		final float nx, ny, nz;
		final boolean inner;

		Quad(Point a, Point b, Point c, Point d, boolean inner) {
			this.corners = new Point[] {a, b, c, d};
			this.inner = inner;
			float x = (b.y - a.y) * (d.z - a.z) - (b.z - a.z) * (d.y - a.y);
			float y = (b.z - a.z) * (d.x - a.x) - (b.x - a.x) * (d.z - a.z);
			float z = (b.x - a.x) * (d.y - a.y) - (b.y - a.y) * (d.x - a.x);
			float length = (float) Math.sqrt(x * x + y * y + z * z);
			nx = x / length;
			ny = y / length;
			nz = z / length;
		}

		void emit(Xform xf, Rotation pose, int side, int light, boolean trim) {
			pose.transform(xf, nx, ny, nz, side, false);
			float normalX = xf.x;
			float normalY = xf.y;
			float normalZ = xf.z;
			int panel = (inner ? 2 : 0) + (side < 0 ? 0 : 1);
			for (int i = 0; i < 4; i++) {
				int index = side < 0 ? 3 - i : i;
				Point p = corners[index];
				pose.transform(xf, p.x, p.y, p.z, side, true);
				float u = trim ? (index == 0 || index == 3 ? 124.5f : 127.5f) : 32 * panel + 2.5f + 25 * p.u;
				float v = trim ? 32 : 2.5f + 59 * p.v;
				xf.vertex(xf.x, xf.y, xf.z, 0xffffffff, u / 128, v / 64, light, normalX, normalY, normalZ);
			}
		}
	}
}
