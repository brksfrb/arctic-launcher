package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.sky.CustomSky;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.MinecraftClient;

/**
 * Offline-only visual scene for Custom Sky ({@code -Darctic.selftest=customsky}, with a resource pack that has
 * optifine/sky layers switched on): the sky at noon, dusk and midnight, every side of the box, the feature off and
 * on again, and rain; a screenshot and the number of loaded layers at each step. {@code -Darctic.customsky.blends=true}
 * (with a pack of one layer per blend) looks at each blend method instead.
 */
final class LegacyCustomSkyTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-customsky-proof");
		t.setDaemon(true);
		return t;
	});
	private static long at;

	private LegacyCustomSkyTest() {}

	static boolean requested() {
		return "customsky".equals(System.getProperty("arctic.selftest"));
	}

	static void start() {
		TIMER.schedule(() -> LegacyHooks.onNextFrame(() -> LegacyWorldTest.createTestWorld(LegacyCustomSkyTest::scene, 4242L)), 10, TimeUnit.SECONDS);
	}

	private static void command(String s) {
		LegacyWorldTest.command(s);
	}

	private static void step(long ms, Runnable r) {
		at += ms;
		TIMER.schedule(() -> LegacyHooks.onNextFrame(r), at, TimeUnit.MILLISECONDS);
	}

	/** Looks one way at one time of day, then takes the picture. */
	private static void view(String label, int time, int yaw, int pitch) {
		step(300, () -> {
			command("time set " + time);
			command("tp @p 0 200 0 " + yaw + " " + pitch);
		});
		step(2200, () -> {
			MinecraftClient mc = MinecraftClient.getInstance();
			ArcticLegacy.LOG.info("customsky-proof: {} layers={} on={} time={} rain={} {}", label, CustomSky.loadedLayers(),
					ArcticClient.config().customSky, mc.world.getTimeOfDay(), mc.world.getRainGradient(1f),
					LegacyCustomSky.farPlanes());
			LegacyWorldTest.shot(label);
		});
	}

	private static void scene() {
		command("gamemode creative");
		command("gamerule doDaylightCycle false");
		command("weather clear");
		command("tp @p 0 200 0 0 0");
		MinecraftClient mc = MinecraftClient.getInstance();
		mc.options.hudHidden = true;
		mc.focused = true;
		ArcticClient.config().customSky = true;
		at = 0;
		step(5000, () -> command("fill -3 198 -3 3 198 3 minecraft:stone"));
		if (Boolean.getBoolean("arctic.customsky.blends")) {
			// A pack with one layer per blend method, each alone in its own hour from 8:00.
			String[] blends = {"add", "subtract", "multiply", "dodge", "burn", "screen", "replace", "overlay", "alpha"};
			for (int i = 0; i < blends.length; i++) {
				view("b" + (i + 1) + "-" + blends[i], (8 + i - 6) * 1000 + 500, 0, -20);
			}
			step(500, () -> {
				ArcticLegacy.LOG.info("customsky-proof: done");
				mc.scheduleStop();
			});
			return;
		}
		view("01-noon-south", 6000, 0, -20);
		view("02-noon-west", 6000, 90, -20);
		view("03-noon-north", 6000, 180, -20);
		view("04-noon-east", 6000, 270, -20);
		view("05-noon-up", 6000, 0, -90);
		view("06-noon-down", 6000, 0, 60);
		view("07-dusk", 12500, 90, -20);
		view("08-midnight", 18000, 0, -40);
		view("09-midnight-up", 18000, 0, -90);
		// Towards a corner of the box: the farthest point of it, the first to be cut off by a near far plane.
		view("09b-noon-corner", 6000, 45, -35);
		step(100, () -> ArcticClient.config().customSky = false);
		view("10-off", 18000, 0, -40);
		step(100, () -> ArcticClient.config().customSky = true);
		view("11-on-again", 18000, 0, -40);
		step(100, () -> command("weather rain"));
		step(9000, () -> { });
		view("12-rain-noon", 6000, 0, -20);
		step(100, () -> mc.reloadResources());
		step(6000, () -> { });
		view("13-after-reload", 6000, 0, -20);
		step(500, () -> {
			ArcticLegacy.LOG.info("customsky-proof: done");
			mc.scheduleStop();
		});
	}
}
