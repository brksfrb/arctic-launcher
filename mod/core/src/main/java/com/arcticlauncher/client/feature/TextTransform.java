package com.arcticlauncher.client.feature;

import java.nio.FloatBuffer;

/**
 * The text renderer's view of the GL transform (projection, modelview, viewport size) without asking the driver for
 * every string. A glGet makes a threaded driver (NVIDIA's "threaded optimization") wait for its GL thread to finish
 * everything queued so far; reading the two matrices and the viewport for every string drawn was about a third of
 * the render thread's samples in a 1.8.9 profile (HUD, chat, TAB, nametags).
 *
 * <p>The game changes its matrices through one class (GlStateManager on 1.8.9 - 1.12.2), which reports each call
 * here. The modelview matrix is followed in software from an identity load (translations, scales, rotations,
 * multiplications, and a stack for push and pop). The projection is not: the game sets its perspective with GLU,
 * straight through OpenGL, so after any projection call the next text draw reads the projection once. The viewport
 * is followed too. Whatever is not known (also at the start of every frame) is read from the driver at the next
 * text draw, then followed again. Matrix calls made straight to OpenGL in modelview mode are not seen; the game's
 * own code makes none, and text under such a call would use the transform from before it until the next reported
 * identity load or frame.
 *
 * <p>Matrices are column major, as OpenGL stores them. One instance, used on the render thread only.
 */
public final class TextTransform {
	public static final int MODELVIEW = 0x1700;
	public static final int PROJECTION = 0x1701;
	/** GL's minimum modelview stack depth; deeper pushes are counted but not kept (their pop makes the modelview unknown). */
	private static final int DEPTH = 32;

	private final float[] model = new float[16];
	private final float[] projection = new float[16];
	private final float[] clip = new float[16];
	private boolean modelKnown;
	private boolean projectionKnown;
	private boolean viewportKnown;
	/** {@link #clip} is projection times modelview as they are now. */
	private boolean clipFresh;
	private int width;
	private int height;
	private int mode = MODELVIEW;

	private final float[][] stack = new float[DEPTH][16];
	private final boolean[] stackKnown = new boolean[DEPTH];
	private int depth;
	/** Pushes beyond {@link #DEPTH} (their pops leave the modelview unknown). */
	private int lost;

	private final float[] scratch = new float[16];
	private final float[] row = new float[4];

	/** Driver reads so far (each one glGet), for tests and logs. */
	public long reads;

	/** A new frame: everything is read again at the next text draw, and the stack is followed from scratch. */
	public void frame() {
		modelKnown = false;
		projectionKnown = false;
		viewportKnown = false;
		clipFresh = false;
		depth = 0;
		lost = 0;
		mode = MODELVIEW;
	}

	public void matrixMode(int mode) {
		this.mode = mode;
	}

	public void loadIdentity() {
		if (mode == MODELVIEW) {
			java.util.Arrays.fill(model, 0f);
			model[0] = model[5] = model[10] = model[15] = 1f;
			modelKnown = true;
			clipFresh = false;
		} else {
			projectionChanged();
		}
	}

	public void ortho() {
		if (mode == MODELVIEW) {
			modelKnown = false;
			clipFresh = false;
		} else {
			projectionChanged();
		}
	}

	public void push() {
		if (mode != MODELVIEW) {
			return;
		}
		if (depth < DEPTH) {
			System.arraycopy(model, 0, stack[depth], 0, 16);
			stackKnown[depth] = modelKnown;
			depth++;
		} else {
			lost++;
		}
	}

	public void pop() {
		if (mode != MODELVIEW) {
			projectionChanged();
			return;
		}
		clipFresh = false;
		if (lost > 0) {
			lost--;
			modelKnown = false;
		} else if (depth == 0) {
			// a push from before this frame's tracking started: nothing to go back to
			modelKnown = false;
		} else {
			depth--;
			modelKnown = stackKnown[depth];
			System.arraycopy(stack[depth], 0, model, 0, 16);
		}
	}

	public void translate(double x, double y, double z) {
		if (!modelOp()) {
			return;
		}
		float fx = (float) x;
		float fy = (float) y;
		float fz = (float) z;
		for (int r = 0; r < 4; r++) {
			model[12 + r] = model[r] * fx + model[4 + r] * fy + model[8 + r] * fz + model[12 + r];
		}
	}

	public void scale(double x, double y, double z) {
		if (!modelOp()) {
			return;
		}
		float fx = (float) x;
		float fy = (float) y;
		float fz = (float) z;
		for (int r = 0; r < 4; r++) {
			model[r] *= fx;
			model[4 + r] *= fy;
			model[8 + r] *= fz;
		}
	}

	/** glRotatef: degrees about an axis (normalized here as GL does). */
	public void rotate(float degrees, float x, float y, float z) {
		if (!modelOp()) {
			return;
		}
		double length = Math.sqrt((double) x * x + (double) y * y + (double) z * z);
		if (length == 0) {
			return;
		}
		double ax = x / length;
		double ay = y / length;
		double az = z / length;
		double radians = Math.toRadians(degrees);
		double c = Math.cos(radians);
		double s = Math.sin(radians);
		double t = 1 - c;
		float[] m = scratch;
		m[0] = (float) (ax * ax * t + c);
		m[1] = (float) (ay * ax * t + az * s);
		m[2] = (float) (ax * az * t - ay * s);
		m[3] = 0;
		m[4] = (float) (ax * ay * t - az * s);
		m[5] = (float) (ay * ay * t + c);
		m[6] = (float) (ay * az * t + ax * s);
		m[7] = 0;
		m[8] = (float) (ax * az * t + ay * s);
		m[9] = (float) (ay * az * t - ax * s);
		m[10] = (float) (az * az * t + c);
		m[11] = 0;
		m[12] = 0;
		m[13] = 0;
		m[14] = 0;
		m[15] = 1;
		times(model, m);
	}

	/** glMultMatrix with a column-major matrix (16 values from the buffer's position). */
	public void multiply(FloatBuffer matrix) {
		if (!modelOp()) {
			return;
		}
		int at = matrix.position();
		for (int i = 0; i < 16; i++) {
			scratch[i] = matrix.get(at + i);
		}
		times(model, scratch);
	}

	public void viewport(int width, int height) {
		this.width = width;
		this.height = height;
		this.viewportKnown = true;
	}

	public boolean needsModel() {
		return !modelKnown;
	}

	public boolean needsProjection() {
		return !projectionKnown;
	}

	public boolean needsViewport() {
		return !viewportKnown;
	}

	/** The driver's modelview matrix, just read. */
	public void setModel(FloatBuffer matrix) {
		copy(matrix, model);
		modelKnown = true;
		clipFresh = false;
		reads++;
	}

	/** The driver's projection matrix, just read. */
	public void setProjection(FloatBuffer matrix) {
		copy(matrix, projection);
		projectionKnown = true;
		clipFresh = false;
		reads++;
	}

	/** The driver's viewport size, just read. */
	public void setViewport(int width, int height) {
		viewport(width, height);
		reads++;
	}

	/** Projection times modelview (both must be known: read what {@code needs…} asks for first). */
	public void clip(float[] out) {
		if (!clipFresh) {
			for (int col = 0; col < 4; col++) {
				for (int r = 0; r < 4; r++) {
					float sum = 0;
					for (int k = 0; k < 4; k++) {
						sum += projection[k * 4 + r] * model[col * 4 + k];
					}
					clip[col * 4 + r] = sum;
				}
			}
			clipFresh = true;
		}
		System.arraycopy(clip, 0, out, 0, 16);
	}

	public int width() {
		return width;
	}

	public int height() {
		return height;
	}

	/** A modelview change: followed when the modelview is known and modelview is the current mode. */
	private boolean modelOp() {
		if (mode != MODELVIEW) {
			projectionChanged();
			return false;
		}
		clipFresh = false;
		return modelKnown;
	}

	private void projectionChanged() {
		projectionKnown = false;
		clipFresh = false;
	}

	private static void copy(FloatBuffer from, float[] to) {
		int at = from.position();
		for (int i = 0; i < 16; i++) {
			to[i] = from.get(at + i);
		}
	}

	/** a = a * m (both column major). */
	private void times(float[] a, float[] m) {
		for (int r = 0; r < 4; r++) {
			float a0 = a[r];
			float a1 = a[4 + r];
			float a2 = a[8 + r];
			float a3 = a[12 + r];
			for (int col = 0; col < 4; col++) {
				int o = col * 4;
				row[col] = a0 * m[o] + a1 * m[o + 1] + a2 * m[o + 2] + a3 * m[o + 3];
			}
			a[r] = row[0];
			a[4 + r] = row[1];
			a[8 + r] = row[2];
			a[12 + r] = row[3];
		}
	}
}
