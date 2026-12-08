package com.arcticlauncher.mod;

//#if MC >= 1.19.4
import com.arcticlauncher.client.ArcticClient;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;

/**
 * Self-test for Boat rotation ({@code -Darctic.selftest=boatrotation}): a fresh world, a boat,
 * the player riding it, then the mouse's own turn call ({@code Entity.turn}) over and over. With
 * the setting off the rider's yaw must stop 105 degrees from the boat's (vanilla); with it on the
 * yaw must carry on past 180 and keep following. The log ends with {@code boatrotation: RESULT}.
 */
final class BoatRotationTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-boatrotation");
		t.setDaemon(true);
		return t;
	});
	/** Mouse units per turn: Entity.turn scales by 0.15, so 15 degrees. */
	private static final double MOUSE = 100;
	private static final int OFF_TURNS = 14;
	private static final int ON_TURNS = 24;

	private static int step;
	private static float last;
	private static float unwrapped;
	private static float maxOff;
	private static float maxOn;

	private BoatRotationTest() {}

	static boolean requested() {
		return "boatrotation".equals(System.getProperty("arctic.selftest"));
	}

	static void start() {
		ArcticMod.LOG.info("boatrotation: scheduled");
		TIMER.schedule(() -> run(() -> WorldTest.createTestWorld(BoatRotationTest::mount)), 10, TimeUnit.SECONDS);
	}

	private static void run(Runnable r) {
		Minecraft.getInstance().execute(() -> {
			if (Compat.screen() instanceof net.minecraft.client.gui.screens.PauseScreen) {
				Compat.setScreen(null);
			}
			r.run();
		});
	}

	private static void mount() {
		//#if MC >= 1.21.2
		String boat = "oak_boat";
		//#else
		String boat = "boat";
		//#endif
		Compat.sendChat("/summon " + boat + " ~ ~ ~");
		TIMER.schedule(() -> run(() -> Compat.sendChat("/ride @s mount @e[type=" + boat + ",limit=1,sort=nearest]")), 2, TimeUnit.SECONDS);
		TIMER.schedule(() -> run(BoatRotationTest::begin), 5, TimeUnit.SECONDS);
	}

	private static float relative(Entity rider) {
		return Mth.wrapDegrees(Compat.yRot(rider) - Compat.yRot(rider.getVehicle()));
	}

	private static void begin() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null || p.getVehicle() == null) {
			fail("the player is not riding a boat");
			return;
		}
		ArcticMod.LOG.info("boatrotation: riding {} (boat yaw {}, rider yaw {})", p.getVehicle().getType(),
				Compat.yRot(p.getVehicle()), Compat.yRot(p));
		ArcticClient.config().boatRotation = false;
		last = relative(p);
		tick();
	}

	/** One mouse turn per call, a game tick or more apart, so the boat's per-tick clamp runs between them. */
	private static void tick() {
		TIMER.schedule(() -> run(() -> {
			LocalPlayer p = Minecraft.getInstance().player;
			if (p == null || p.getVehicle() == null) {
				fail("the player left the boat");
				return;
			}
			if (step == OFF_TURNS) {
				ArcticClient.config().boatRotation = true;
				ArcticMod.LOG.info("boatrotation: off, rider stopped at {} from the boat", maxOff);
			}
			p.turn(MOUSE, 0);
			float now = relative(p);
			unwrapped += Mth.wrapDegrees(now - last);
			last = now;
			if (step < OFF_TURNS) {
				maxOff = Math.max(maxOff, Math.abs(unwrapped));
			} else {
				maxOn = Math.max(maxOn, Math.abs(unwrapped));
			}
			ArcticMod.LOG.info("boatrotation: step {} {} rider-boat {} (unwrapped {})", step, step < OFF_TURNS ? "off" : "on", now, unwrapped);
			if (++step < OFF_TURNS + ON_TURNS) {
				tick();
			} else {
				finish();
			}
		}), 120, TimeUnit.MILLISECONDS);
	}

	private static void finish() {
		boolean ok = maxOff <= 105.5f && maxOn > 180f && maxOn > 300f;
		ArcticMod.LOG.info("boatrotation: off max {}, on max {}", maxOff, maxOn);
		ArcticMod.LOG.info("boatrotation: RESULT {}", ok ? "PASS" : "FAIL");
		Minecraft.getInstance().stop();
	}

	private static void fail(String why) {
		ArcticMod.LOG.error("boatrotation: RESULT FAIL ({})", why);
		Minecraft.getInstance().stop();
	}
}
//#endif
