package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class KillCreditTest {
	private static float[] v(float health, int hurtTime, boolean burning) {
		return new float[] {health, hurtTime, burning ? 1f : 0f};
	}

	@Test
	void yourLethalHitIsYourKill() {
		KillCredit k = new KillCredit();
		k.hit(0);
		assertFalse(k.tick(50, v(6, 0, false), false));
		// The server answers: hurt flash and health to zero, then the death a tick later.
		assertFalse(k.tick(200, v(0, 10, false), false));
		assertTrue(k.tick(250, v(0, 9, false), true));
		assertFalse(k.tick(300, v(0, 8, false), true), "one kill, counted once");
	}

	@Test
	void hurtFlashAndHealthDropOfOneHitArriveApartAndStillCountOnce() {
		KillCredit k = new KillCredit();
		k.hit(0);
		k.tick(50, v(6, 0, false), false);
		k.tick(200, v(6, 10, false), false);
		k.tick(250, v(0, 9, false), false);
		assertTrue(k.tick(300, v(0, 8, false), true));
	}

	@Test
	void someoneElseFinishingYourTargetIsNotYourKill() {
		KillCredit k = new KillCredit();
		k.hit(0);
		k.tick(50, v(20, 0, false), false);
		k.tick(200, v(14, 10, false), false); // your hit
		k.tick(700, v(14, 0, false), false);
		// Another player's sword 1.5 s later kills it.
		assertFalse(k.tick(1500, v(0, 10, false), true));
	}

	@Test
	void outsideDamageBeforeYourFinalHitDoesNotTakeYourKill() {
		KillCredit k = new KillCredit();
		k.hit(0);
		k.tick(50, v(20, 0, false), false);
		k.tick(200, v(14, 10, false), false);
		k.tick(1200, v(8, 10, false), false); // someone else
		k.hit(2000); // you hit last
		k.tick(2050, v(8, 0, false), false);
		assertTrue(k.tick(2200, v(0, 10, false), true));
	}

	@Test
	void outsideDamageRightBeforeTheDeathStealsTheKill() {
		KillCredit k = new KillCredit();
		k.hit(0);
		k.tick(50, v(20, 0, false), false);
		k.tick(200, v(4, 10, false), false); // your hit
		k.tick(1000, v(1, 10, false), false); // an arrow from someone else
		assertFalse(k.tick(1100, v(0, 8, false), true), "it died with someone else's damage last");
	}

	@Test
	void burningToDeathAfterYourHitIsYourKill() {
		KillCredit k = new KillCredit();
		k.hit(0);
		k.tick(50, v(8, 0, false), false);
		k.tick(200, v(4, 10, true), false); // Fire Aspect hit
		k.tick(1200, v(3, 10, true), false);
		k.tick(2200, v(2, 10, true), false);
		k.tick(3200, v(1, 10, true), false);
		assertTrue(k.tick(4200, v(0, 10, true), true));
	}

	@Test
	void aDeathLongAfterYourHitIsNotYours() {
		KillCredit k = new KillCredit();
		k.hit(0);
		k.tick(50, v(20, 0, false), false);
		assertFalse(k.tick(KillCredit.WINDOW_MS + 100, v(0, 0, false), true));
	}

	@Test
	void withoutVitalsADeathSoonAfterYourHitStillCounts() {
		KillCredit k = new KillCredit();
		assertFalse(k.tick(0, null, true), "no hit, no kill");
		k.hit(10);
		assertTrue(k.tick(500, null, true));
	}

	@Test
	void slowRegenIsNotDamage() {
		KillCredit k = new KillCredit();
		k.hit(0);
		k.tick(50, v(10, 0, false), false);
		k.tick(200, v(4, 10, false), false);
		k.tick(1500, v(5, 0, false), false);
		assertTrue(k.tick(1600, v(5, 0, false), true), "regen is not damage; a death with no damage seen still counts");
	}
}
