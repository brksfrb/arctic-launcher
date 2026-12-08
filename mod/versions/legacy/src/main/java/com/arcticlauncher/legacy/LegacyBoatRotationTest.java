package com.arcticlauncher.legacy;

//#if MC >= 1.9
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.arcticlauncher.client.ArcticClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.util.math.MathHelper;

/**
 * Self-test for Boat rotation ({@code -Darctic.selftest=boatrotation}), the 1.9 to 1.12.2 twin of
 * the modern BoatRotationTest. It needs a world with commands, which 1.12.2 only gets on a local
 * server ({@code --server}): the test summons a boat, mounts it on the client, then calls the
 * mouse's own turn ({@code Entity.increaseTransforms}) over and over. Setting off: the rider's yaw
 * must stop 105 degrees from the boat's. On: it must carry on past 180. The log ends with
 * {@code boatrotation: RESULT}.
 */
final class LegacyBoatRotationTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-boatrotation");
		t.setDaemon(true);
		return t;
	});
	/** Mouse units per turn: increaseTransforms scales by 0.15, so 15 degrees. */
	private static final float MOUSE = 100;
	private static final int OFF_TURNS = 14;
	private static final int ON_TURNS = 24;
	//#if MC >= 1.11
	private static final String BOAT = "boat";
	//#else
	private static final String BOAT = "Boat";
	//#endif

	private static int step;
	private static float last;
	private static float unwrapped;
	private static float maxOff;
	private static float maxOn;

	private LegacyBoatRotationTest() {}

	static boolean requested() {
		return "boatrotation".equals(System.getProperty("arctic.selftest"));
	}

	static void start() {
		ArcticLegacy.LOG.info("boatrotation: scheduled");
		TIMER.schedule(() -> waitForWorld(0), 10, TimeUnit.SECONDS);
	}

	private static void run(Runnable r) {
		LegacyHooks.onNextFrame(r);
	}

	private static void waitForWorld(int attempt) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world != null && mc.player != null && mc.currentScreen == null) {
			TIMER.schedule(() -> run(() -> {
				mc.player.sendChatMessage("/summon " + BOAT + " ~ ~ ~");
			}), 4, TimeUnit.SECONDS);
			TIMER.schedule(() -> run(LegacyBoatRotationTest::mount), 7, TimeUnit.SECONDS);
		} else if (attempt < 120) {
			TIMER.schedule(() -> waitForWorld(attempt + 1), 1, TimeUnit.SECONDS);
		} else {
			fail("never in a world");
		}
	}

	private static void mount() {
		MinecraftClient mc = MinecraftClient.getInstance();
		BoatEntity boat = null;
		double best = Double.MAX_VALUE;
		for (Entity e : mc.world.loadedEntities) {
			if (e instanceof BoatEntity && e.squaredDistanceTo(mc.player) < best) {
				best = e.squaredDistanceTo(mc.player);
				boat = (BoatEntity) e;
			}
		}
		if (boat == null) {
			fail("no boat near the player (is the player an op on the server?)");
			return;
		}
		//#if MC >= 1.12
		mc.player.ride(boat);
		//#else
		mc.player.startRiding(boat, true);
		//#endif
		TIMER.schedule(() -> run(LegacyBoatRotationTest::begin), 1, TimeUnit.SECONDS);
	}

	private static float relative(Entity rider) {
		return MathHelper.wrapDegrees(rider.yaw - rider.getVehicle().yaw);
	}

	private static void begin() {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.player.getVehicle() == null) {
			fail("the player is not riding the boat");
			return;
		}
		ArcticLegacy.LOG.info("boatrotation: riding {} (boat yaw {}, rider yaw {})", mc.player.getVehicle(), mc.player.getVehicle().yaw, mc.player.yaw);
		ArcticClient.config().boatRotation = false;
		last = relative(mc.player);
		tick();
	}

	/** One mouse turn per call, a game tick or more apart, so the boat's per-tick clamp runs between them. */
	private static void tick() {
		TIMER.schedule(() -> run(() -> {
			MinecraftClient mc = MinecraftClient.getInstance();
			if (mc.player == null || mc.player.getVehicle() == null) {
				fail("the player left the boat");
				return;
			}
			if (step == OFF_TURNS) {
				ArcticClient.config().boatRotation = true;
				ArcticLegacy.LOG.info("boatrotation: off, rider stopped at {} from the boat", maxOff);
			}
			mc.player.increaseTransforms(MOUSE, 0);
			float now = relative(mc.player);
			unwrapped += MathHelper.wrapDegrees(now - last);
			last = now;
			if (step < OFF_TURNS) {
				maxOff = Math.max(maxOff, Math.abs(unwrapped));
			} else {
				maxOn = Math.max(maxOn, Math.abs(unwrapped));
			}
			ArcticLegacy.LOG.info("boatrotation: step {} {} rider-boat {} (unwrapped {})", step, step < OFF_TURNS ? "off" : "on", now, unwrapped);
			if (++step < OFF_TURNS + ON_TURNS) {
				tick();
			} else {
				finish();
			}
		}), 120, TimeUnit.MILLISECONDS);
	}

	private static void finish() {
		boolean ok = maxOff <= 105.5f && maxOn > 300f;
		ArcticLegacy.LOG.info("boatrotation: off max {}, on max {}", maxOff, maxOn);
		ArcticLegacy.LOG.info("boatrotation: RESULT {}", ok ? "PASS" : "FAIL");
		MinecraftClient.getInstance().scheduleStop();
	}

	private static void fail(String why) {
		ArcticLegacy.LOG.error("boatrotation: RESULT FAIL ({})", why);
		MinecraftClient.getInstance().scheduleStop();
	}
}
//#endif
