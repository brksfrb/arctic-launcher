package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.feature.OldItemPose.Hold;
import org.junit.jupiter.api.Test;

/**
 * 1.7 Animations: the held item ends up exactly where Minecraft 1.7.10 drew it. Each test runs 1.7.10's
 * own matrix calls (copied from its ItemRenderer, RenderPlayer and RenderBiped) on 1.7's flat picture, and
 * 1.8.9's calls around OldItemPose on 1.8.9's item model, and wants every corner of the item in the same
 * place with the same part of the texture on it.
 */
class OldItemPoseTest {
	private static final double EPS = 1e-4;

	/** An OpenGL-style matrix: each step applies before the ones already there. */
	private static final class Mat implements OldItemPose.Matrix {
		private double[] m = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
		int steps;

		private void mul(double[] b) {
			double[] r = new double[16];
			for (int row = 0; row < 4; row++) {
				for (int col = 0; col < 4; col++) {
					double sum = 0;
					for (int k = 0; k < 4; k++) {
						sum += m[row * 4 + k] * b[k * 4 + col];
					}
					r[row * 4 + col] = sum;
				}
			}
			m = r;
			steps++;
		}

		@Override
		public void translate(float x, float y, float z) {
			mul(new double[] {1, 0, 0, x, 0, 1, 0, y, 0, 0, 1, z, 0, 0, 0, 1});
		}

		@Override
		public void scale(float x, float y, float z) {
			mul(new double[] {x, 0, 0, 0, 0, y, 0, 0, 0, 0, z, 0, 0, 0, 0, 1});
		}

		@Override
		public void rotate(float degrees, float x, float y, float z) {
			double a = Math.toRadians(degrees);
			double c = Math.cos(a);
			double s = Math.sin(a);
			double t = 1 - c;
			mul(new double[] {
					t * x * x + c, t * x * y - s * z, t * x * z + s * y, 0,
					t * x * y + s * z, t * y * y + c, t * y * z - s * x, 0,
					t * x * z - s * y, t * y * z + s * x, t * z * z + c, 0,
					0, 0, 0, 1});
		}

		double[] at(double x, double y, double z) {
			return new double[] {
					m[0] * x + m[1] * y + m[2] * z + m[3],
					m[4] * x + m[5] * y + m[6] * z + m[7],
					m[8] * x + m[9] * y + m[10] * z + m[11]};
		}

		/** The sign of the turn-and-size part: negative when the item is flipped over. */
		double determinant() {
			return m[0] * (m[5] * m[10] - m[6] * m[9]) - m[1] * (m[4] * m[10] - m[6] * m[8]) + m[2] * (m[4] * m[9] - m[5] * m[8]);
		}
	}

	private interface Steps {
		void run(Mat m);
	}

	// ---- Minecraft 1.7.10, as written there -------------------------------------------------------

	/** ItemRenderer.renderItem, the flat branch, up to renderItemIn2D. */
	private static void flat1710(Mat m) {
		m.translate(-0f, -0.3f, 0f);
		m.scale(1.5f, 1.5f, 1.5f);
		m.rotate(50f, 0f, 1f, 0f);
		m.rotate(335f, 0f, 0f, 1f);
		m.translate(-0.9375f, -0.0625f, 0f);
	}

	/**
	 * A corner of renderItemIn2D's picture: it runs from (0,0) to (1,1), its front at z = 0 and its back at
	 * z = -1/16, with the texture's left edge (u = 0) at x = 1 and its top (v = 0) at y = 1.
	 */
	private static double[] picture1710(Mat m, int u, int v, int back) {
		return m.at(1 - u, 1 - v, -back / 16.0);
	}

	/** RenderPlayer.renderEquippedItems, from after the arm's own transform to the renderItem call. */
	private static void thirdPerson1710(Mat m, Hold hold, boolean turnedAround, boolean blocking, boolean skeleton) {
		if (hold == Hold.BOW) {
			m.translate(0f, 0.125f, 0.3125f);
			m.rotate(-20f, 0f, 1f, 0f);
			m.scale(0.625f, -0.625f, 0.625f);
			m.rotate(-100f, 1f, 0f, 0f);
			m.rotate(45f, 0f, 1f, 0f);
		} else if (hold == Hold.TOOL) {
			if (turnedAround) {
				m.rotate(180f, 0f, 0f, 1f);
				m.translate(0f, -0.125f, 0f);
			}
			if (blocking) {
				m.translate(0.05f, 0f, -0.1f);
				m.rotate(-50f, 0f, 1f, 0f);
				m.rotate(-10f, 1f, 0f, 0f);
				m.rotate(-60f, 0f, 0f, 1f);
			}
			if (skeleton) {
				m.translate(0.09375f, 0.1875f, 0f);   // RenderSkeleton's hand
			} else {
				m.translate(0f, 0.1875f, 0f);
			}
			m.scale(0.625f, -0.625f, 0.625f);
			m.rotate(-100f, 1f, 0f, 0f);
			m.rotate(45f, 0f, 1f, 0f);
		} else {
			m.translate(0.25f, 0.1875f, -0.1875f);
			m.scale(0.375f, 0.375f, 0.375f);
			m.rotate(60f, 0f, 0f, 1f);
			m.rotate(-90f, 1f, 0f, 0f);
			m.rotate(20f, 0f, 0f, 1f);
		}
	}

	/** ItemRenderer.renderItemInFirstPerson, the bow branch (after the hand is scaled to 0.4). */
	private static void bow1710(Mat m, float pulledTicks) {
		m.rotate(-18f, 0f, 0f, 1f);
		m.rotate(-12f, 0f, 1f, 0f);
		m.rotate(-8f, 1f, 0f, 0f);
		m.translate(-0.9f, 0.2f, 0f);
		float f11 = pulledTicks / 20f;
		f11 = (f11 * f11 + f11 * 2f) / 3f;
		if (f11 > 1f) {
			f11 = 1f;
		}
		if (f11 > 0.1f) {
			m.translate(0f, (float) Math.sin((pulledTicks - 0.1f) * 1.3f) * 0.01f * (f11 - 0.1f), 0f);
		}
		m.translate(0f, 0f, f11 * 0.1f);
		m.rotate(-335f, 0f, 0f, 1f);
		m.rotate(-50f, 0f, 1f, 0f);
		m.translate(0f, 0.5f, 0f);
		float f12 = 1f + f11 * 0.2f;
		m.scale(1f, 1f, f12);
		m.translate(0f, -0.5f, 0f);
		m.rotate(50f, 0f, 1f, 0f);
		m.rotate(335f, 0f, 0f, 1f);
	}

	// ---- Minecraft 1.8.9, as written there --------------------------------------------------------

	/**
	 * ItemRenderer.renderItem(stack, model, mode) for a flat item: the doubling, then the model's
	 * transform ({@code place}, where OldItemPose goes), then the model at half size, centered.
	 */
	private static void item189(Mat m, Steps place) {
		m.scale(2f, 2f, 2f);
		place.run(m);
		m.scale(0.5f, 0.5f, 0.5f);
		m.translate(-0.5f, -0.5f, -0.5f);
	}

	/**
	 * A corner of 1.8.9's generated item model: x 0 to 1 with the texture's left edge at x = 0, 1/16 thick
	 * around z = 0.5. The face at z = 7.5/16 is the one that lands on 1.7's front.
	 */
	private static double[] model189(Mat m, int u, int v, int back) {
		return m.at(u, 1 - v, (7.5 + back) / 16.0);
	}

	/** HeldItemRenderer.applyBowTransformation. */
	private static void bow189(Mat m, float pulledTicks) {
		m.rotate(-18f, 0f, 0f, 1f);
		m.rotate(-12f, 0f, 1f, 0f);
		m.rotate(-8f, 1f, 0f, 0f);
		m.translate(-0.9f, 0.2f, 0f);
		float g = pulledTicks / 20f;
		g = (g * g + g * 2f) / 3f;
		if (g > 1f) {
			g = 1f;
		}
		if (g > 0.1f) {
			float j = (float) Math.sin((pulledTicks - 0.1f) * 1.3f) * (g - 0.1f);
			m.translate(j * 0f, j * 0.01f, j * 0f);
		}
		m.translate(g * 0f, g * 0f, g * 0.1f);
		m.scale(1f, 1f, 1f + g * 0.2f);
	}

	// ---- The checks -------------------------------------------------------------------------------

	/** Every corner of the item, on both faces, is where 1.7.10 has it, with the same texture corner. */
	private static void assertSameItem(Steps reference, Steps ours, String what) {
		Mat a = new Mat();
		reference.run(a);
		Mat b = new Mat();
		ours.run(b);
		for (int back = 0; back <= 1; back++) {
			for (int u = 0; u <= 1; u++) {
				for (int v = 0; v <= 1; v++) {
					double[] want = picture1710(a, u, v, back);
					double[] got = model189(b, u, v, back);
					for (int i = 0; i < 3; i++) {
						assertEquals(want[i], got[i], EPS, what + ": texture corner (" + u + "," + v + ") " + (back == 0 ? "front" : "back")
								+ " axis " + i);
					}
				}
			}
		}
		assertEquals(Math.signum(a.determinant()), Math.signum(b.determinant()), what + ": same handedness (not mirrored)");
	}

	@Test
	void first_person_flat_item_is_where_1_7_10_draws_it() {
		assertSameItem(OldItemPoseTest::flat1710, m -> item189(m, p -> OldItemPose.firstPerson(p, false)), "sword");
	}

	@Test
	void first_person_fishing_rod_is_turned_around_as_in_1_7_10() {
		assertSameItem(m -> {
			m.rotate(180f, 0f, 1f, 0f);
			flat1710(m);
		}, m -> item189(m, p -> OldItemPose.firstPerson(p, true)), "fishing rod");
	}

	@Test
	void third_person_items_are_where_1_7_10_draws_them() {
		for (Hold hold : Hold.values()) {
			for (int bits = 0; bits < 8; bits++) {
				boolean turned = (bits & 1) != 0;
				boolean blocking = (bits & 2) != 0;
				boolean skeleton = (bits & 4) != 0;
				assertSameItem(m -> {
					thirdPerson1710(m, hold, turned, blocking, skeleton);
					flat1710(m);
				}, m -> item189(m, p -> OldItemPose.thirdPerson(p, hold, turned, blocking, skeleton)),
						hold + " turned=" + turned + " blocking=" + blocking + " skeleton=" + skeleton);
			}
		}
	}

	/** The reported bug: 1.8.9's doubling of flat items was left in, so every item was twice the size. */
	@Test
	void item_is_not_doubled() {
		Mat m = new Mat();
		item189(m, p -> OldItemPose.firstPerson(p, false));
		double[] left = model189(m, 0, 1, 0);
		double[] right = model189(m, 1, 1, 0);
		double edge = Math.sqrt(sq(left[0] - right[0]) + sq(left[1] - right[1]) + sq(left[2] - right[2]));
		assertEquals(1.5, edge, EPS, "1.7.10 draws the item's edge 1.5 long in the hand's frame (3.0 is the doubled bug)");

		Mat third = new Mat();
		item189(third, p -> OldItemPose.thirdPerson(p, Hold.TOOL, false, false, false));
		left = model189(third, 0, 1, 0);
		right = model189(third, 1, 1, 0);
		edge = Math.sqrt(sq(left[0] - right[0]) + sq(left[1] - right[1]) + sq(left[2] - right[2]));
		assertEquals(0.625 * 1.5, edge, EPS, "third person: 0.625 of the first-person size");
	}

	/** The other half of the bug: the model sat on 1.7's picture unturned, so the handle was at the far end. */
	@Test
	void handle_is_in_the_hand() {
		Mat m = new Mat();
		item189(m, p -> OldItemPose.firstPerson(p, false));
		// A sword's handle is the texture's bottom left corner, its tip the top right one.
		double[] handle = model189(m, 0, 1, 0);
		double[] tip = model189(m, 1, 0, 0);
		double handleFar = Math.sqrt(sq(handle[0]) + sq(handle[1] + 0.3) + sq(handle[2]));
		double tipFar = Math.sqrt(sq(tip[0]) + sq(tip[1] + 0.3) + sq(tip[2]));
		assertTrue(handleFar < 0.2, "the handle is at the hand: " + handleFar);
		assertTrue(tipFar > 1.5, "the tip is a blade's length away: " + tipFar);
	}

	/** Nothing carries over from one frame to the next: the same steps, the same place, every time. */
	@Test
	void every_frame_is_the_same() {
		Mat first = new Mat();
		item189(first, p -> OldItemPose.firstPerson(p, false));
		double[] want = model189(first, 1, 0, 0);
		int steps = first.steps;
		for (int frame = 0; frame < 1000; frame++) {
			Mat m = new Mat();
			item189(m, p -> OldItemPose.firstPerson(p, false));
			double[] got = model189(m, 1, 0, 0);
			assertEquals(want[0], got[0], 0.0);
			assertEquals(want[1], got[1], 0.0);
			assertEquals(want[2], got[2], 0.0);
			assertEquals(steps, m.steps, "the same number of steps");
		}
	}

	@Test
	void mirrors_says_when_the_third_person_turn_flips_the_item() {
		for (Hold hold : Hold.values()) {
			Mat m = new Mat();
			OldItemPose.thirdPerson(m, hold, false, false, false);
			assertEquals(m.determinant() < 0, OldItemPose.mirrors(hold), hold.toString());
		}
		Mat m = new Mat();
		OldItemPose.firstPerson(m, false);
		assertTrue(m.determinant() > 0, "first person never flips");
	}

	@Test
	void drawn_bow_stretches_as_in_1_7_10() {
		for (float ticks : new float[] {0f, 0.5f, 3f, 7.25f, 13f, 18f, 20f, 40f, 71999f}) {
			assertSameItem(m -> {
				bow1710(m, ticks);
				flat1710(m);
			}, m -> {
				bow189(m, ticks);
				OldItemPose.bowStretch(m, OldItemPose.bowPull(ticks));
				item189(m, p -> OldItemPose.firstPerson(p, false));
			}, "bow pulled " + ticks + " ticks");
		}
	}

	@Test
	void bow_pull_is_1_7_10s_curve() {
		assertEquals(0f, OldItemPose.bowPull(0f));
		assertEquals((0.25f + 1f) / 3f, OldItemPose.bowPull(10f), 1e-6f);
		assertEquals(1f, OldItemPose.bowPull(20f));
		assertEquals(1f, OldItemPose.bowPull(500f), "never past full");
	}

	/** 1.7.10 and 1.8.9, LivingEntity: the swing's length, and swingItem's rule for starting one. */
	@Test
	void swing_length_follows_haste_and_mining_fatigue() {
		assertEquals(6, OldItemPose.swingTicks(0, 0));
		assertEquals(5, OldItemPose.swingTicks(1, 0), "Haste I");
		assertEquals(4, OldItemPose.swingTicks(2, 0), "Haste II");
		assertEquals(8, OldItemPose.swingTicks(0, 1), "Mining Fatigue I");
		assertEquals(12, OldItemPose.swingTicks(0, 3), "Mining Fatigue III");
		assertEquals(4, OldItemPose.swingTicks(2, 3), "Haste wins over Mining Fatigue");
	}

	@Test
	void a_held_attack_restarts_the_swing_at_half_its_length() {
		assertTrue(OldItemPose.startsSwing(false, 0, 6), "no swing running");
		assertTrue(OldItemPose.startsSwing(true, -1, 6));
		for (int ticks = 0; ticks < 3; ticks++) {
			assertTrue(!OldItemPose.startsSwing(true, ticks, 6), "first half at normal speed, tick " + ticks);
		}
		assertTrue(OldItemPose.startsSwing(true, 3, 6));
		// Mining Fatigue III: 12 ticks, so tick 3 to 5 is still the first half (3 was the old fixed threshold).
		int slow = OldItemPose.swingTicks(0, 3);
		assertTrue(!OldItemPose.startsSwing(true, 3, slow));
		assertTrue(!OldItemPose.startsSwing(true, 5, slow));
		assertTrue(OldItemPose.startsSwing(true, 6, slow));
		// Haste II: 4 ticks, restarts from tick 2.
		int fast = OldItemPose.swingTicks(2, 0);
		assertTrue(!OldItemPose.startsSwing(true, 1, fast));
		assertTrue(OldItemPose.startsSwing(true, 2, fast));
	}

	private static double sq(double v) {
		return v * v;
	}
}
