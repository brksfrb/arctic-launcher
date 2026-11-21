package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.looks.Fit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.MinecraftClient;

/** {@code -Darctic.selftest=fit}: glasses and a shoulder pet, as made and then moved (see the Fabric FitTest). */
final class LegacyFitTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-fittest");
		t.setDaemon(true);
		return t;
	});

	private static volatile Map<String, Fit> fits;
	private static volatile String pet = "aurora_fox";

	private LegacyFitTest() {}

	static boolean requested() {
		return "fit".equals(System.getProperty("arctic.selftest"))
				|| "thirdperson".equals(System.getProperty("arctic.selftest"));
	}

	static void start() {
		ArcticLegacy.LOG.info("fittest: scheduled");
		TIMER.schedule(() -> LegacyHooks.onNextFrame(() -> LegacyWorldTest.createTestWorld(LegacyFitTest::script)), 10, TimeUnit.SECONDS);
	}

	private static void script() {
		if ("thirdperson".equals(System.getProperty("arctic.selftest"))) {
			thirdPersonItems();
			return;
		}
		TIMER.scheduleAtFixedRate(() -> ArcticClient.looks().tryOn(Arrays.asList("glasses_3d", pet), fits), 0, 200, TimeUnit.MILLISECONDS);
		at(1, () -> {
			MinecraftClient mc = MinecraftClient.getInstance();
			mc.player.yaw = 0;
			mc.player.pitch = 10;
			mc.options.perspective = 2;
		});
		at(4, () -> LegacyWorldTest.shot("fit-none"));
		at(5, () -> {
			Map<String, Fit> moved = new HashMap<String, Fit>();
			moved.put("glasses_3d", Fit.of(6, 4, false));
			moved.put("aurora_fox", Fit.of(0, 0, true));
			moved.put("tiny_fox", Fit.of(0, 0, true));
			fits = moved;
		});
		at(7, () -> LegacyWorldTest.shot("fit-moved"));
		at(8, () -> pet = "tiny_fox");
		at(10, () -> LegacyWorldTest.shot("fit-moved-cuboid-pet"));
		at(11, () -> {
			ArcticLegacy.LOG.info("fittest: done");
			MinecraftClient.getInstance().scheduleStop();
		});
	}

	/** Run each revision with -Darctic.selftest=thirdperson -Darctic.thirdperson.revision=before|after. */
	private static void thirdPersonItems() {
		MinecraftClient mc = MinecraftClient.getInstance();
		ArcticClient.config().oldThirdPerson = true;
		mc.options.perspective = 2;
		mc.player.inventory.selectedSlot = 0;
		LegacyWorldTest.command("tp @p 0 250 0 0 0");
		LegacyWorldTest.command("setblock 0 249 0 stone");
		LegacyWorldTest.command("time set 6000");
		String[] items = {"bow", "diamond_sword", "stone", "diamond_pickaxe", "apple"};
		for (int i = 0; i < items.length; i++) {
			final String item = items[i];
			at(2 + i * 4, () -> LegacyWorldTest.command("replaceitem entity @p slot.hotbar.0 " + item));
			at(4 + i * 4, () -> thirdPersonShot(item));
		}
		at(23, () -> mc.scheduleStop());
	}

	private static void thirdPersonShot(String item) {
		MinecraftClient mc = MinecraftClient.getInstance();
		String name = System.getProperty("arctic.thirdperson.revision", "after") + "-" + item + ".png";
		net.minecraft.client.util.ScreenshotUtils.saveScreenshot(mc.runDirectory, name, mc.width, mc.height, mc.getFramebuffer());
		java.nio.file.Path output = java.nio.file.Paths.get(System.getProperty("arctic.thirdperson.output", "/home/claude/legacy-3p-test"));
		try {
			java.nio.file.Files.createDirectories(output);
			java.nio.file.Files.move(new java.io.File(new java.io.File(mc.runDirectory, "screenshots"), name).toPath(),
					output.resolve(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			ArcticLegacy.LOG.info("thirdperson: screenshot {}", output.resolve(name));
		} catch (java.io.IOException e) {
			ArcticLegacy.LOG.error("thirdperson: could not save screenshot " + name, e);
		}
	}

	private static void at(int seconds, Runnable r) {
		TIMER.schedule(() -> LegacyHooks.onNextFrame(r), seconds, TimeUnit.SECONDS);
	}
}
