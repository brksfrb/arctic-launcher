package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.PotionSwirl;
import org.junit.jupiter.api.Test;

class PotionSwirlTest {
	private static final int SPEED = PotionSwirl.bitOf("speed");
	private static final int POISON = PotionSwirl.bitOf("poison");
	private static final int REGEN = PotionSwirl.bitOf("regeneration");

	private static long hide(int... bits) {
		long mask = 0;
		for (int bit : bits) {
			mask = PotionSwirl.with(mask, bit, true);
		}
		return mask;
	}

	@Test
	void tablesLineUp() {
		assertEquals(PotionSwirl.IDS.length, PotionSwirl.OTHER);
		assertEquals(PotionSwirl.OTHER, PotionSwirl.bitOf("some_mod_effect"));
		for (int bit = 0; bit < PotionSwirl.IDS.length; bit++) {
			assertEquals(bit, PotionSwirl.bitOf(PotionSwirl.IDS[bit]));
		}
		// Numeric ids of 1.8.9-1.13.2: 1 speed, 19 poison, 10 regeneration, 28 slow falling; instant health (6) is not listed.
		assertEquals(SPEED, PotionSwirl.bitOfLegacyId(1));
		assertEquals(POISON, PotionSwirl.bitOfLegacyId(19));
		assertEquals(REGEN, PotionSwirl.bitOfLegacyId(10));
		assertEquals(PotionSwirl.bitOf("slow_falling"), PotionSwirl.bitOfLegacyId(28));
		assertEquals(PotionSwirl.OTHER, PotionSwirl.bitOfLegacyId(6));
		assertEquals("Mining Fatigue", PotionSwirl.plainName(PotionSwirl.bitOf("mining_fatigue")));
		assertEquals("effect.moveSpeed", PotionSwirl.legacyKey(SPEED));
		assertEquals(null, PotionSwirl.legacyKey(PotionSwirl.bitOf("darkness")));
	}

	@Test
	void oldConfigHidesEverythingAsBefore() {
		// A config written before the choice has no such field: Gson leaves the default, which is every effect.
		ClientConfig config = new com.google.gson.Gson().fromJson("{\"hideOwnPotionParticles\":true}", ClientConfig.class);
		assertTrue(config.hideOwnPotionParticles);
		assertEquals(PotionSwirl.ALL, config.hideOwnPotionEffects);
		assertEquals(PotionSwirl.ALL, config.hideOtherPlayersPotionEffects);
		assertTrue(PotionSwirl.recompute(config.hideOwnPotionEffects, 0x123456, false, new int[0], new int[0], new int[0], new boolean[0]).hidden);
	}

	@Test
	void maskBits() {
		long mask = PotionSwirl.ALL;
		mask = PotionSwirl.with(mask, SPEED, false);
		assertFalse(PotionSwirl.hides(mask, SPEED));
		assertTrue(PotionSwirl.hides(mask, POISON));
		assertTrue(PotionSwirl.hides(mask, PotionSwirl.OTHER));
		assertEquals(PotionSwirl.ALL, PotionSwirl.with(mask, SPEED, true));
		assertEquals(0, PotionSwirl.clean(-1L << (PotionSwirl.OTHER + 1)));
		// A particle two effects could have made is hidden only when both are; one nobody owns follows "other".
		assertTrue(PotionSwirl.hidesAll(hide(SPEED, POISON), new int[] {SPEED, POISON}));
		assertFalse(PotionSwirl.hidesAll(hide(SPEED), new int[] {SPEED, POISON}));
		assertTrue(PotionSwirl.hidesAll(hide(PotionSwirl.OTHER), null));
		assertFalse(PotionSwirl.hidesAll(hide(SPEED), new int[0]));
	}

	@Test
	void mixWeighsByAmplifier() {
		assertEquals(0, PotionSwirl.mix(new int[0], new int[0], null));
		assertEquals(0x336699, PotionSwirl.mix(new int[] {0x336699}, new int[] {3}, null));
		// Amplifier 1 counts twice: (0x00 + 2 * 0xFF) / 3 = 0xAA.
		assertEquals(0xAA << 16, PotionSwirl.mix(new int[] {0x000000, 0xFF0000}, new int[] {0, 1}, null));
		assertEquals(0xFF0000, PotionSwirl.mix(new int[] {0x000000, 0xFF0000}, new int[] {0, 1}, new boolean[] {false, true}));
		assertEquals(0, PotionSwirl.mix(new int[] {0xFF0000}, new int[] {0}, new boolean[] {false}));
	}

	private static final int[] BITS = {SPEED, POISON};
	private static final int[] RGB = {0x33EBFF, 0x4E9331};
	private static final int[] AMP = {1, 0};
	private static final boolean[] AMBIENT = {true, false};
	private static final int BLEND = PotionSwirl.mix(RGB, AMP, null);

	@Test
	void hidingOneEffectKeepsTheOthersBlend() {
		PotionSwirl.Swirl swirl = PotionSwirl.recompute(hide(SPEED), BLEND, false, BITS, RGB, AMP, AMBIENT);
		assertFalse(swirl.hidden);
		assertTrue(swirl.changed);
		assertEquals(0x4E9331, swirl.rgb);
		assertFalse(swirl.ambient);
		assertFalse(swirl.thin);
		// Poison goes: speed alone is ambient, which the game draws a fifth as often as the mixed swirl.
		swirl = PotionSwirl.recompute(hide(POISON), BLEND, false, BITS, RGB, AMP, AMBIENT);
		assertEquals(0x33EBFF, swirl.rgb);
		assertTrue(swirl.ambient);
		assertTrue(swirl.thin);
	}

	@Test
	void nothingLeftHidesAndNothingHiddenKeeps() {
		assertTrue(PotionSwirl.recompute(hide(SPEED, POISON), BLEND, false, BITS, RGB, AMP, AMBIENT).hidden);
		assertTrue(PotionSwirl.recompute(PotionSwirl.ALL, BLEND, false, BITS, RGB, AMP, AMBIENT).hidden);
		PotionSwirl.Swirl keep = PotionSwirl.recompute(hide(PotionSwirl.bitOf("wither")), BLEND, false, BITS, RGB, AMP, AMBIENT);
		assertFalse(keep.hidden);
		assertFalse(keep.changed);
		assertFalse(PotionSwirl.recompute(0, BLEND, false, BITS, RGB, AMP, AMBIENT).changed);
	}

	@Test
	void unknownEffectsLeaveTheGamesSwirl() {
		// The client knows only speed, but the swirl on screen has a third colour in it: hiding speed can't be done right.
		int third = PotionSwirl.mix(new int[] {0x33EBFF, 0xFF00FF}, new int[] {0, 0}, null);
		PotionSwirl.Swirl swirl = PotionSwirl.recompute(hide(SPEED), third, false, new int[] {SPEED}, new int[] {0x33EBFF}, new int[] {0}, new boolean[] {false});
		assertFalse(swirl.hidden);
		assertFalse(swirl.changed);
		// No effects known at all: same, unless everything is hidden.
		assertFalse(PotionSwirl.recompute(hide(SPEED), third, false, new int[0], new int[0], new int[0], new boolean[0]).hidden);
	}

	@Test
	void modEffectsFollowTheOtherSwitch() {
		int[] bits = {SPEED, PotionSwirl.OTHER};
		int[] rgb = {0x33EBFF, 0x808080};
		int[] amp = {0, 0};
		boolean[] ambient = {false, false};
		int blend = PotionSwirl.mix(rgb, amp, null);
		assertEquals(0x808080, PotionSwirl.recompute(hide(SPEED), blend, false, bits, rgb, amp, ambient).rgb);
		assertEquals(0x33EBFF, PotionSwirl.recompute(hide(PotionSwirl.OTHER), blend, false, bits, rgb, amp, ambient).rgb);
	}
}
