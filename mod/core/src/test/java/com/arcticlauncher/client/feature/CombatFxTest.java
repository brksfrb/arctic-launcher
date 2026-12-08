package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.gfx.Gfx;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CombatFxTest {
	private final List<String> sounds = new ArrayList<String>();
	private final List<String> effects = new ArrayList<String>();
	private int fills;
	private boolean dead;
	private boolean targetPlayer;
	private double[] deathPos = {10.5, 64.0, -5.25, 1.8};
	private double[] playerPos = {1.0, 65.0, 2.0};
	private float[] health = {20f, 20f};
	private float[] vitals;

	/** The tile on, which is what the older tests assumed by using the sub-options alone. */
	private static ClientConfig on() {
		ClientConfig c = new ClientConfig();
		c.combatFeedback = true;
		return c;
	}

	/** A platform that only knows what Combat Feedback asks for. */
	private Platform platform() {
		InvocationHandler handler = (proxy, method, args) -> {
			switch (method.getName()) {
				case "lastTargetDead":
					return dead;
				case "lastTargetVitals":
					return vitals;
				case "lastTargetIsPlayer":
					return targetPlayer;
				case "lastTargetDeathPos":
					return deathPos;
				case "position":
					return playerPos;
				case "health":
					return health;
				case "playSound":
					sounds.add(args[0] + "@" + args[1]);
					return null;
				case "spawnKillEffect":
					effects.add(args[0] + ":" + args[1] + ":" + args[2] + "@" + args[3] + "," + args[4] + "," + args[5]);
					return null;
				default:
					return null;
			}
		};
		return (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, handler);
	}

	private Gfx gfx() {
		InvocationHandler handler = (proxy, method, args) -> {
			if ("fill".equals(method.getName())) {
				fills++;
			}
			if ("width".equals(method.getName())) {
				return 200;
			}
			if ("height".equals(method.getName())) {
				return 100;
			}
			if ("pixelScale".equals(method.getName())) {
				return 1f;
			}
			return null;
		};
		return (Gfx) Proxy.newProxyInstance(Gfx.class.getClassLoader(), new Class<?>[] {Gfx.class}, handler);
	}

	@Test
	void aHitPlaysItsSoundOnlyWhenOneIsPicked() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		vitals = new float[] {20f, 0f, 0f};
		fx.hit(c, platform());
		vitals = new float[] {20f, 10f, 0f};
		fx.tick(c, platform());
		assertTrue(sounds.isEmpty());
		c.hitSound = 1;
		vitals = new float[] {20f, 0f, 0f};
		fx.hit(c, platform());
		vitals = new float[] {20f, 10f, 0f};
		fx.tick(c, platform());
		fx.tick(c, platform());
		assertEquals(1, sounds.size(), "once");
	}

	@Test
	void aConfirmedHitByHealthDropPlaysAndShowsTheMarker() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.hitSound = 1;
		c.hitMarker = true;
		Platform p = platform();
		vitals = new float[] {20f, 0f, 0f};
		fx.hit(c, p);
		fx.render(gfx(), c, p);
		assertEquals(0, fills, "no marker before confirmation");
		vitals = new float[] {18f, 0f, 0f};
		fx.tick(c, p);
		assertEquals(1, sounds.size());
		fx.render(gfx(), c, p);
		assertTrue(fills > 0);
	}

	@Test
	void anUnconfirmedHitStaysSilentAndIsDropped() throws Exception {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.hitSound = 1;
		c.hitMarker = true;
		Platform p = platform();
		vitals = new float[] {20f, 0f, 0f};
		fx.hit(c, p);
		fx.tick(c, p);
		Thread.sleep(CombatFx.CONFIRM_MS + 50);
		fx.tick(c, p);
		vitals = new float[] {20f, 10f, 0f}; // damage after the window is not this hit
		fx.tick(c, p);
		fx.render(gfx(), c, p);
		assertTrue(sounds.isEmpty());
		assertEquals(0, fills);
	}

	@Test
	void aHitDuringInvulnerabilityFramesStaysSilent() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.hitSound = 1;
		c.hitMarker = true;
		Platform p = platform();
		vitals = new float[] {20f, 7f, 0f}; // already flashing
		fx.hit(c, p);
		vitals = new float[] {20f, 6f, 0f};
		fx.tick(c, p);
		vitals = new float[] {20f, 5f, 0f};
		fx.tick(c, p);
		fx.render(gfx(), c, p);
		assertTrue(sounds.isEmpty());
		assertEquals(0, fills);
	}

	@Test
	void aTargetThatDiesAfterYourHitIsOneKillPlayedOnce() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.killSound = 3;
		Platform p = platform();
		fx.hit(c, p);
		fx.tick(c, p);
		assertTrue(sounds.isEmpty(), "alive: no kill");
		dead = true;
		fx.tick(c, p);
		fx.tick(c, p);
		assertEquals(1, sounds.size());
	}

	@Test
	void aTargetThatWasAlreadyDeadIsNotYourKillWithoutAHit() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.killSound = 3;
		dead = true;
		fx.tick(c, platform());
		assertTrue(sounds.isEmpty());
	}

	@Test
	void theBeepStartsAtTheChosenHeartsAndStopsAtFullHealth() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.lowHealthWarning = true;
		c.lowHealthHearts = 3;
		Platform p = platform();
		health = new float[] {7f, 20f};
		fx.tick(c, p);
		assertTrue(sounds.isEmpty(), "3.5 hearts is not low");
		health = new float[] {6f, 20f};
		fx.tick(c, p);
		assertEquals(1, sounds.size());
		health = new float[] {20f, 20f};
		fx.tick(c, p);
		assertEquals(1, sounds.size());
	}

	@Test
	void noBeepWhenTheWarningIsOffOrTheBeepIsOff() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		health = new float[] {2f, 20f};
		fx.tick(c, platform());
		c.lowHealthWarning = true;
		c.lowHealthBeep = false;
		fx.tick(c, platform());
		assertTrue(sounds.isEmpty());
	}

	@Test
	void theTileOffSilencesTheMarkerTheSoundsAndTheWarning() {
		CombatFx fx = new CombatFx();
		ClientConfig c = new ClientConfig();
		c.combatFeedback = false;
		c.hitMarker = true;
		c.hitSound = 1;
		c.killSound = 3;
		c.lowHealthWarning = true;
		c.lowHealthBeep = true;
		health = new float[] {2f, 20f};
		dead = true;
		Platform p = platform();
		Gfx g = gfx();
		fx.hit(c, p);
		fx.tick(c, p);
		fx.render(g, c, p);
		assertTrue(sounds.isEmpty());
		assertEquals(0, fills);
	}

	@Test
	void theTileOnDrawsTheMarkerAndTheWarningOnlyForTheirOwnSwitches() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.hitMarker = true;
		Platform p = platform();
		vitals = new float[] {20f, 0f, 0f};
		fx.hit(c, p);
		vitals = new float[] {20f, 10f, 0f};
		fx.tick(c, p);
		fx.render(gfx(), c, p);
		assertTrue(fills > 0, "hit marker");
		fills = 0;
		c.hitMarker = false;
		fx.hit(c, p);
		fx.render(gfx(), c, p);
		assertEquals(0, fills, "marker switch off");
		c.lowHealthWarning = true;
		health = new float[] {2f, 20f};
		fx.render(gfx(), c, p);
		assertTrue(fills > 0, "low-health edges");
	}

	@Test
	void killSpawnsDeathEffectForPlayersOnlyWhilePreservingBuiltinKillSound() {
		CombatFx fx = new CombatFx();
		ClientConfig c = on();
		c.killEffect = 5;
		c.killEffectColor = 0xFF5CE1E6;
		c.killEffectIntensity = 150;
		c.killSound = 3;
		c.killSongVolume = 25;
		c.killEffectPlayersOnly = true;
		Platform p = platform();

		// Built-in kill sound still plays at its fixed 0.8f volume for mobs even when effects target players only.
		targetPlayer = false;
		fx.hit(c, p);
		dead = true;
		fx.tick(c, p);
		assertTrue(effects.isEmpty());
		assertEquals(1, sounds.size());
		assertEquals("3@0.8", sounds.get(0));

		// Player death triggers both custom effect at death coordinates and built-in kill sound at 0.8f.
		sounds.clear();
		dead = false;
		targetPlayer = true;
		fx.hit(c, p);
		dead = true;
		fx.tick(c, p);
		assertEquals(1, effects.size());
		assertTrue(effects.get(0).startsWith("5:" + 0xFF5CE1E6 + ":150@10.5,64.0,-5.25"));
		assertEquals(1, sounds.size());
		assertEquals("3@0.8", sounds.get(0));
	}

	@Test
	void ownKillCountsForMobsAndPlayersAlike() {
		ClientConfig c = on();
		c.killSound = 3;
		for (boolean player : new boolean[] {false, true}) {
			sounds.clear();
			CombatFx fx = new CombatFx();
			Platform p = platform();
			targetPlayer = player;
			dead = false;
			fx.hit(c, p);
			vitals = new float[] {4f, 0f, 0f};
			fx.tick(c, p);
			vitals = new float[] {0f, 10f, 0f};
			dead = true;
			fx.tick(c, p);
			assertEquals(1, sounds.size(), player ? "player" : "mob");
		}
	}

	@Test
	void aKillStolenByOutsideDamageIsNotCountedForMobsOrPlayers() throws Exception {
		ClientConfig c = on();
		c.killSound = 3;
		for (boolean player : new boolean[] {false, true}) {
			sounds.clear();
			CombatFx fx = new CombatFx();
			Platform p = platform();
			targetPlayer = player;
			dead = false;
			fx.hit(c, p);
			vitals = new float[] {20f, 0f, 0f};
			fx.tick(c, p);
			vitals = new float[] {14f, 10f, 0f}; // your hit lands
			fx.tick(c, p);
			Thread.sleep(KillCredit.OWN_HIT_GRACE_MS + 50);
			vitals = new float[] {0f, 10f, 0f}; // someone else finishes it
			dead = true;
			fx.tick(c, p);
			assertTrue(sounds.isEmpty(), player ? "player" : "mob");
		}
	}

	@Test
	void previewSpawnsEffectAtPlayerPosition() {
		ClientConfig c = on();
		c.killEffect = 2;
		c.killEffectColor = 0xFFFFD84D;
		KillEffects.preview(c, platform());
		assertEquals(1, effects.size());
		assertTrue(effects.get(0).contains("@1.0,65.0,2.0"));
		assertEquals(1, sounds.size());
	}
}
