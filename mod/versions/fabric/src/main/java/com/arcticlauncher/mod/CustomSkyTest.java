package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.sky.CustomSky;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;

/**
 * Offline-only visual scene for Custom Sky ({@code -Darctic.selftest=customsky}, with a resource pack that has
 * optifine/sky layers switched on); the same steps as the 1.8.9 one: the sky at noon, dusk and midnight, every
 * side of the box, the feature off and on again, rain, and a resource reload. {@code -Darctic.customsky.blends=true}
 * (with a pack of one layer per blend) looks at each blend method instead; {@code -Darctic.customsky.end=true} adds the End.
 */
final class CustomSkyTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-customsky-proof");
		t.setDaemon(true);
		return t;
	});
	private static long at;

	private CustomSkyTest() {}

	static void start() {
		TIMER.schedule(() -> run(() -> WorldTest.createTestWorld(CustomSkyTest::scene)), 10, TimeUnit.SECONDS);
	}

	private static void run(Runnable r) {
		Minecraft.getInstance().execute(r);
	}

	private static void command(String s) {
		Compat.sendChat("/" + s);
	}

	private static void step(long ms, Runnable r) {
		at += ms;
		TIMER.schedule(() -> run(r), at, TimeUnit.MILLISECONDS);
	}

	private static void view(String label, int time, int yaw, int pitch) {
		step(300, () -> {
			command("time set " + time);
			command("tp @s 0 200 0 " + yaw + " " + pitch);
		});
		step(2200, () -> {
			Minecraft mc = Minecraft.getInstance();
			ArcticMod.LOG.info("customsky-proof: {} layers={} on={} time={} rain={} {}", label, CustomSky.loadedLayers(),
					ArcticClient.config().customSky, Compat.dayTime(mc.level), mc.level.getRainLevel(1f), limits());
			WorldTest.shot(label);
		});
	}

	/** The numbers the box is fitted with (the far plane) or its pictures checked against (the device's limit). */
	private static String limits() {
		//#if MC >= 26.1
		return "maxTexture=" + CustomSkyGpu.maxTextureSize();
		//#else
		return CustomSkyGL.farPlanes();
		//#endif
	}

	private static void scene() {
		command("gamemode creative");
		// The rule's name changed over the years; the one this version doesn't know is refused, which is fine.
		command("gamerule advance_time false");
		command("gamerule doDaylightCycle false");
		command("weather clear");
		command("tp @s 0 200 0 0 0");
		ArcticClient.config().customSky = true;
		at = 0;
		step(5000, () -> {
			command("fill -3 198 -3 3 198 3 minecraft:stone");
			//#if MC >= 26.2
			if (!Compat.hudHidden()) {
				Minecraft.getInstance().gui.hud.toggle();
			}
			//#else
			Minecraft.getInstance().options.hideGui = true;
			//#endif
		});
		if (Boolean.getBoolean("arctic.customsky.blends")) {
			// A pack with one layer per blend method, each alone in its own hour from 8:00.
			String[] blends = {"add", "subtract", "multiply", "dodge", "burn", "screen", "replace", "overlay", "alpha"};
			for (int i = 0; i < blends.length; i++) {
				view("b" + (i + 1) + "-" + blends[i], (8 + i - 6) * 1000 + 500, 0, -20);
			}
			step(500, () -> {
				ArcticMod.LOG.info("customsky-proof: done");
				Minecraft.getInstance().stop();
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
		//#if MC >= 1.17 && MC < 26.1
		if (Boolean.getBoolean("arctic.customsky.walk")) {
			// Walking with view bobbing on: the bob is multiplied into the projection, the far plane stays where it is.
			step(100, () -> {
				command("fill -16 198 -3 2 198 16 minecraft:stone");
				command("tp @s 0 199 0 45 -35");
				Minecraft.getInstance().options.keyUp.setDown(true);
			});
			for (int i = 0; i < 6; i++) {
				int n = i;
				step(400, () -> {
					ArcticMod.LOG.info("customsky-proof: walking {} {}", n, limits());
					if (n == 3) {
						WorldTest.shot("09c-walking-corner");
					}
				});
			}
			step(100, () -> Minecraft.getInstance().options.keyUp.setDown(false));
		}
		//#endif
		step(100, () -> ArcticClient.config().customSky = false);
		view("10-off", 18000, 0, -40);
		step(100, () -> ArcticClient.config().customSky = true);
		view("11-on-again", 18000, 0, -40);
		step(100, () -> command("weather rain"));
		step(9000, () -> { });
		view("12-rain-noon", 6000, 0, -20);
		//#if MC >= 1.14
		step(100, () -> Minecraft.getInstance().reloadResourcePacks());
		//#else
		step(100, () -> Minecraft.getInstance().reloadResources());
		//#endif
		step(12000, () -> { });
		view("13-after-reload", 6000, 0, -20);
		if (Boolean.getBoolean("arctic.customsky.end")) {
			// The rain counts in the End too (it shares the overworld's weather), and the test layer is a clear-weather one.
			step(100, () -> command("weather clear"));
			step(9000, () -> command("execute in minecraft:the_end run tp @s 0 200 0 0 -20"));
			// While the dragon lives its boss bar fogs the whole view, sky included (newer versions).
			step(6000, () -> command("kill @e[type=minecraft:ender_dragon]"));
			step(16000, () -> { });
			step(2200, () -> {
				ArcticMod.LOG.info("customsky-proof: 14-end layers={} rain={}", CustomSky.loadedLayers(),
						Minecraft.getInstance().level.getRainLevel(1f));
				WorldTest.shot("14-end");
			});
			// A reload while in the End: the layers' pictures are let go and loaded again, and the game's own End sky
			// (whose picture a layer may share) has to come through it.
			//#if MC >= 1.14
			step(100, () -> Minecraft.getInstance().reloadResourcePacks());
			//#else
			step(100, () -> Minecraft.getInstance().reloadResources());
			//#endif
			step(12000, () -> { });
			step(2200, () -> {
				ArcticMod.LOG.info("customsky-proof: 15-end-after-reload layers={}", CustomSky.loadedLayers());
				WorldTest.shot("15-end-after-reload");
			});
			// A blinded player has no sky at all (1.18+): the layers must stay out with it.
			step(100, () -> command("effect give @s minecraft:blindness 60"));
			step(4000, () -> { });
			step(2200, () -> {
				ArcticMod.LOG.info("customsky-proof: 16-end-blind layers={}", CustomSky.loadedLayers());
				WorldTest.shot("16-end-blind");
			});
			step(100, () -> command("effect clear @s"));
		}
		step(500, () -> {
			ArcticMod.LOG.info("customsky-proof: done");
			Minecraft.getInstance().stop();
		});
	}
}
