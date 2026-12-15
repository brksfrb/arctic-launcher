package com.arcticlauncher.client.feature;

/**
 * 1.7 Animations: where Minecraft 1.7.10 put a flat item (a tool, a sword, food, a bow) in the hand, as
 * matrix steps for 1.8.9's item renderer. The numbers are 1.7.10's own (ItemRenderer.renderItem and
 * renderItemInFirstPerson, RenderPlayer and RenderBiped.renderEquippedItems); what is added is only the
 * step between the two versions' pictures of an item:
 *
 * <ul>
 * <li>1.7 drew a flat item as a picture from (0,0) to (1,1), 1/16 thick behind z = 0, with the texture's
 * left edge at x = 1. 1.8 draws a model centered on (0.5, 0.5, 0.5) with the texture's left edge at x = 0,
 * at half size. So the model is brought to full size, turned half round and set on the picture's
 * place.</li>
 * <li>1.8 doubles every flat item before the model's own transform is applied. 1.7 had no such step, so
 * it is taken out first. Left in, every item is twice the size and twice as far from the hand.</li>
 * </ul>
 *
 * No game or OpenGL types here, so the whole chain can be checked against 1.7.10's in a unit test.
 */
public final class OldItemPose {
	private OldItemPose() {}

	/** The matrix the steps go to (OpenGL's order: each step applies before the ones already there). */
	public interface Matrix {
		void translate(float x, float y, float z);

		void rotate(float degrees, float x, float y, float z);

		void scale(float x, float y, float z);
	}

	/** How 1.7 told items apart when it set one into a hand in third person. */
	public enum Hold {
		/** The bow. */
		BOW,
		/** Tools, swords, sticks, rods ("full 3D" items). */
		TOOL,
		/** Anything else that is flat: food, potions, torches. */
		OTHER
	}

	/** 1.8.9 doubles a flat item before its model transform (ItemRenderer.preRenderGuiItemModel). */
	static final float GAME_FLAT_SCALE = 2f;
	/** 1.8.9 draws every item model at half size, centered (ItemRenderer.renderItem). */
	static final float GAME_MODEL_SCALE = 0.5f;
	/** A flat item is 1/16 thick. */
	static final float THICKNESS = 0.0625f;

	/**
	 * First person, in place of the item model's own first-person transform.
	 *
	 * @param turnedAround the item is one 1.7 turned around in the hand (fishing rod, carrot on a stick)
	 */
	public static void firstPerson(Matrix m, boolean turnedAround) {
		undoFlatScale(m);
		if (turnedAround) {
			m.rotate(180f, 0f, 1f, 0f);
		}
		flatItem(m);
	}

	/**
	 * Third person (the item a player or a mob holds), in place of the item model's own third-person
	 * transform.
	 *
	 * @param turnedAround see {@link #firstPerson}
	 * @param blocking a player blocking with the item (a sword held across the body)
	 * @param skeleton the holder is a skeleton, whose hand 1.7 set a little to the side
	 */
	public static void thirdPerson(Matrix m, Hold hold, boolean turnedAround, boolean blocking, boolean skeleton) {
		undoFlatScale(m);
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
			m.translate(skeleton ? 0.09375f : 0f, 0.1875f, 0f);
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
		flatItem(m);
	}

	/** The third-person turn flips the item over (a negative size), so its faces are culled the other way round. */
	public static boolean mirrors(Hold hold) {
		return hold != Hold.OTHER;
	}

	/**
	 * The drawn bow, right after the game's own bow transform: its stretch (straight ahead in 1.8) is
	 * swapped for 1.7's, along the bow's own length.
	 *
	 * @param pull how far the bow is drawn, 0 to 1 ({@link #bowPull})
	 */
	public static void bowStretch(Matrix m, float pull) {
		float stretch = 1f + pull * 0.2f;
		m.scale(1f, 1f, 1f / stretch);
		m.rotate(-335f, 0f, 0f, 1f);
		m.rotate(-50f, 0f, 1f, 0f);
		m.translate(0f, 0.5f, 0f);
		m.scale(1f, 1f, stretch);
		m.translate(0f, -0.5f, 0f);
		m.rotate(50f, 0f, 1f, 0f);
		m.rotate(335f, 0f, 0f, 1f);
	}

	/** How far a bow is drawn (0 to 1) after this many ticks of pulling. */
	public static float bowPull(float ticksPulled) {
		float pull = ticksPulled / 20f;
		pull = (pull * pull + pull * 2f) / 3f;
		return pull > 1f ? 1f : pull;
	}

	/**
	 * How many ticks an arm swing lasts (LivingEntity's own rule, the same in 1.7.10 and 1.8.9): 6, one
	 * less per level of Haste, or two more per level of Mining Fatigue when there is no Haste.
	 *
	 * @param haste the Haste level (amplifier + 1), 0 without it
	 * @param fatigue the Mining Fatigue level (amplifier + 1), 0 without it
	 */
	public static int swingTicks(int haste, int fatigue) {
		if (haste > 0) {
			return 6 - haste;
		}
		return fatigue > 0 ? 6 + fatigue * 2 : 6;
	}

	/**
	 * Whether a swing asked for now starts one (the game's swingItem): not while one is in its first half.
	 *
	 * @param swinging a swing is running
	 * @param ticks how far it is
	 * @param duration its length ({@link #swingTicks})
	 */
	public static boolean startsSwing(boolean swinging, int ticks, int duration) {
		return !swinging || ticks >= duration / 2 || ticks < 0;
	}

	/** Takes out the doubling 1.8.9 gives a flat item before its model transform. */
	private static void undoFlatScale(Matrix m) {
		float undo = 1f / GAME_FLAT_SCALE;
		m.scale(undo, undo, undo);
	}

	/** 1.7's flat item (ItemRenderer.renderItem), then 1.8.9's model set on that picture's place. */
	private static void flatItem(Matrix m) {
		m.translate(0f, -0.3f, 0f);
		m.scale(1.5f, 1.5f, 1.5f);
		m.rotate(50f, 0f, 1f, 0f);
		m.rotate(335f, 0f, 0f, 1f);
		m.translate(-0.9375f, -0.0625f, 0f);
		// The model's middle on the picture's middle, turned half round (its left edge is the picture's
		// right edge), at full size.
		m.translate(0.5f, 0.5f, -THICKNESS / 2f);
		m.rotate(180f, 0f, 1f, 0f);
		float full = 1f / GAME_MODEL_SCALE;
		m.scale(full, full, full);
	}
}
