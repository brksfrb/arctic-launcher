package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.Deque;
import org.junit.jupiter.api.Test;

/**
 * The smooth font's transform mirror against a reference GL matrix stack, on a frame shaped like 1.8.9's (world
 * nametags under a perspective projection set straight through OpenGL, then the HUD, chat, TAB and scoreboard),
 * and how many driver reads that frame costs before (one per string) and after.
 */
class TextTransformTest {
	/** A reference fixed-function matrix stack (what the driver holds). */
	static final class Gl {
		final Deque<float[]> model = new ArrayDeque<>();
		final Deque<float[]> projection = new ArrayDeque<>();
		float[] m = identity();
		float[] p = identity();
		int mode = TextTransform.MODELVIEW;
		int width = 1920;
		int height = 1080;

		float[] current() {
			return mode == TextTransform.MODELVIEW ? m : p;
		}

		void set(float[] value) {
			if (mode == TextTransform.MODELVIEW) {
				m = value;
			} else {
				p = value;
			}
		}

		void mul(float[] by) {
			set(times(current(), by));
		}

		float[] clip() {
			return times(p, m);
		}
	}

	/** What the game does through GlStateManager: the reference and the mirror both see it. */
	static final class Game {
		final Gl gl = new Gl();
		final TextTransform t = new TextTransform();
		int strings;
		float worst;

		void mode(int mode) {
			t.matrixMode(mode);
			gl.mode = mode;
		}

		void identity() {
			t.loadIdentity();
			gl.set(TextTransformTest.identity());
		}

		void ortho(double l, double r, double b, double top, double n, double f) {
			t.ortho();
			float[] o = new float[16];
			o[0] = (float) (2 / (r - l));
			o[5] = (float) (2 / (top - b));
			o[10] = (float) (-2 / (f - n));
			o[12] = (float) (-(r + l) / (r - l));
			o[13] = (float) (-(top + b) / (top - b));
			o[14] = (float) (-(f + n) / (f - n));
			o[15] = 1;
			gl.mul(o);
		}

		/** Project.gluPerspective: straight to OpenGL, the mirror does not see it. */
		void perspectiveDirect(float fov, float aspect, float near, float far) {
			float f = (float) (1 / Math.tan(Math.toRadians(fov) / 2));
			float[] o = new float[16];
			o[0] = f / aspect;
			o[5] = f;
			o[10] = (far + near) / (near - far);
			o[11] = -1;
			o[14] = 2 * far * near / (near - far);
			gl.mul(o);
		}

		void push() {
			t.push();
			(gl.mode == TextTransform.MODELVIEW ? gl.model : gl.projection).push(gl.current().clone());
		}

		void pop() {
			t.pop();
			gl.set((gl.mode == TextTransform.MODELVIEW ? gl.model : gl.projection).pop());
		}

		void translate(double x, double y, double z) {
			t.translate(x, y, z);
			float[] o = TextTransformTest.identity();
			o[12] = (float) x;
			o[13] = (float) y;
			o[14] = (float) z;
			gl.mul(o);
		}

		void scale(double x, double y, double z) {
			t.scale(x, y, z);
			float[] o = TextTransformTest.identity();
			o[0] = (float) x;
			o[5] = (float) y;
			o[10] = (float) z;
			gl.mul(o);
		}

		void rotate(float degrees, float x, float y, float z) {
			t.rotate(degrees, x, y, z);
			gl.mul(rotation(degrees, x, y, z));
		}

		void multiply(float[] matrix) {
			FloatBuffer b = FloatBuffer.wrap(matrix);
			t.multiply(b);
			gl.mul(matrix);
		}

		void viewport(int w, int h) {
			t.viewport(w, h);
			gl.width = w;
			gl.height = h;
		}

		/** One string drawn: what LegacySmoothFont.beginDraw does. */
		void text() {
			strings++;
			if (t.needsModel()) {
				t.setModel(FloatBuffer.wrap(gl.m.clone()));
			}
			if (t.needsProjection()) {
				t.setProjection(FloatBuffer.wrap(gl.p.clone()));
			}
			if (t.needsViewport()) {
				t.setViewport(gl.width, gl.height);
			}
			assertEquals(gl.width, t.width());
			assertEquals(gl.height, t.height());
			float[] clip = new float[16];
			t.clip(clip);
			float[] expected = gl.clip();
			for (int i = 0; i < 16; i++) {
				float scale = Math.max(1f, Math.abs(expected[i]));
				worst = Math.max(worst, Math.abs(clip[i] - expected[i]) / scale);
			}
		}
	}

	/** A frame: nametags in the world, then the HUD (widgets, chat, scoreboard, TAB). */
	static void frame(Game g, int nametags, int chatLines) {
		g.t.frame();
		// GameRenderer.setupCamera: projection through GLU (not seen), camera through GlStateManager
		g.mode(TextTransform.PROJECTION);
		g.identity();
		g.perspectiveDirect(70, 16f / 9f, 0.05f, 256);
		g.mode(TextTransform.MODELVIEW);
		g.identity();
		g.rotate(12.5f, 1, 0, 0);
		g.rotate(200.25f, 0, 1, 0);
		g.translate(0, -1.62, 0);
		for (int e = 0; e < nametags; e++) {
			g.push();
			g.translate(e * 1.5 - 7, 2.3, 4 + e % 5);
			g.rotate(-200.25f, 0, 1, 0);
			g.rotate(12.5f, 1, 0, 0);
			g.scale(-0.026666668, -0.026666668, 0.026666668);
			g.text();
			g.pop();
		}
		// GameRenderer.setupHudMatrix
		g.mode(TextTransform.PROJECTION);
		g.identity();
		g.ortho(0, 960, 540, 0, 1000, 3000);
		g.mode(TextTransform.MODELVIEW);
		g.identity();
		g.translate(0, 0, -2000);
		// HUD widgets: each one moved and scaled, a few lines of text
		for (int w = 0; w < 12; w++) {
			g.push();
			g.translate(4 + w * 30, 4 + w * 12, 0);
			g.scale(w % 3 == 0 ? 1.0 : 0.75, w % 3 == 0 ? 1.0 : 0.75, 1);
			for (int line = 0; line < 3; line++) {
				g.text();
			}
			g.pop();
		}
		// chat
		g.push();
		g.translate(2, 500, 0);
		g.scale(1, 1, 1);
		for (int line = 0; line < chatLines; line++) {
			g.push();
			g.translate(0, -line * 9, 0);
			g.text();
			g.pop();
		}
		g.pop();
		// scoreboard and TAB: plain HUD space
		for (int line = 0; line < 15 + 40; line++) {
			g.text();
		}
		// a held item's name, rotated (an item frame's or a sign's text in the world works the same way)
		g.push();
		float[] m = rotation(30, 0, 0, 1);
		m[12] = 400;
		m[13] = 300;
		g.multiply(m);
		g.text();
		g.pop();
	}

	@Test
	void followsTheReferenceStackAndReadsAFewTimesAFrameInsteadOfPerString() {
		Game g = new Game();
		for (int f = 0; f < 10; f++) {
			frame(g, 8, 20);
		}
		long before = 3L * g.strings; // the old code: two matrices and the viewport read for every string
		long after = g.t.reads;
		assertTrue(g.worst < 1e-5f, "worst relative difference " + g.worst);
		assertEquals(10L * (8 + 36 + 20 + 55 + 1), g.strings);
		// per frame: the viewport once, the projection after the world's perspective and after the HUD's ortho
		assertEquals(3 * 10, after, "glGet calls in 10 frames");
		System.out.printf("text transform: %d strings in 10 frames, glGet calls %d before, %d after%n", g.strings, before, after);
	}

	@Test
	void aViewportChangeIsFollowedAndAProjectionChangeIsReadOnce() {
		Game g = new Game();
		g.t.frame();
		g.mode(TextTransform.MODELVIEW);
		g.text();
		assertEquals(3, g.t.reads);
		g.viewport(1280, 720);
		g.text();
		assertEquals(3, g.t.reads, "a reported viewport is not read again");
		g.push();
		g.translate(5, 6, 0);
		g.mode(TextTransform.PROJECTION);
		g.identity();
		g.perspectiveDirect(60, 1.5f, 0.1f, 100);
		g.mode(TextTransform.MODELVIEW);
		assertTrue(g.t.needsProjection());
		assertFalse(g.t.needsModel());
		g.text();
		g.pop();
		g.text();
		assertEquals(4, g.t.reads, "only the projection is read again");
		assertTrue(g.worst < 1e-5f);
	}

	@Test
	void deepStacksAndPopsFromBeforeTheFrameAreReadAgain() {
		Game g = new Game();
		g.t.frame();
		g.mode(TextTransform.MODELVIEW);
		g.text();
		for (int i = 0; i < 40; i++) {
			g.push();
			g.translate(1, 0, 0);
		}
		g.text();
		assertEquals(3, g.t.reads);
		for (int i = 0; i < 40; i++) {
			g.pop();
			g.text();
		}
		assertTrue(g.worst < 1e-5f);
		// the 8 pushes past the kept depth: their pops read the modelview again
		assertEquals(3 + 8, g.t.reads);
	}

	static float[] identity() {
		float[] m = new float[16];
		m[0] = m[5] = m[10] = m[15] = 1;
		return m;
	}

	static float[] times(float[] a, float[] b) {
		float[] out = new float[16];
		for (int col = 0; col < 4; col++) {
			for (int row = 0; row < 4; row++) {
				double sum = 0;
				for (int k = 0; k < 4; k++) {
					sum += (double) a[k * 4 + row] * b[col * 4 + k];
				}
				out[col * 4 + row] = (float) sum;
			}
		}
		return out;
	}

	static float[] rotation(float degrees, float x, float y, float z) {
		double l = Math.sqrt(x * x + y * y + z * z);
		double ax = x / l;
		double ay = y / l;
		double az = z / l;
		double c = Math.cos(Math.toRadians(degrees));
		double s = Math.sin(Math.toRadians(degrees));
		double t = 1 - c;
		return new float[] {
				(float) (ax * ax * t + c), (float) (ay * ax * t + az * s), (float) (ax * az * t - ay * s), 0,
				(float) (ax * ay * t - az * s), (float) (ay * ay * t + c), (float) (ay * az * t + ax * s), 0,
				(float) (ax * az * t + ay * s), (float) (ay * az * t - ax * s), (float) (az * az * t + c), 0,
				0, 0, 0, 1};
	}
}
