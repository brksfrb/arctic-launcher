package com.arcticlauncher.mod;
import com.arcticlauncher.client.ArcticClient;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
/** Offline-only, opt-in proof scene: -Darctic.selftest=lightoverlay (dark cave, lit area, settings page, FPS off/on). */
final class LightOverlayTest {
	private static final java.util.concurrent.ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-lightoverlay-proof"); t.setDaemon(true); return t;
	});
	private static final java.util.List<Integer> FPS = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
	private LightOverlayTest() {}
	static void start() {
		TIMER.schedule(() -> run(() -> WorldTest.createTestWorld(LightOverlayTest::scene)), 10, TimeUnit.SECONDS);
	}
	private static void run(Runnable r) { Minecraft.getInstance().execute(r); }
	private static void command(String s) { Compat.sendChat("/" + s); }
	private static void at(int seconds, Runnable r) { TIMER.schedule(() -> run(r), seconds, TimeUnit.SECONDS); }
	private static void hud(boolean hidden) {
		//#if MC >= 26.2
		if (Minecraft.getInstance().gui.hud.isHidden() != hidden) Minecraft.getInstance().gui.hud.toggle();
		//#else
		Minecraft.getInstance().options.hideGui = hidden;
		//#endif
	}
	private static void scene() {
		command("tp @s 0.5 220 -7 0 0");
		TIMER.schedule(() -> run(LightOverlayTest::build), 7, TimeUnit.SECONDS);
	}
	private static void build() {
		command("gamemode creative");
		command("fill -14 219 -14 14 219 44 minecraft:stone");
		command("fill -14 220 -14 14 232 44 minecraft:air");
		command("fill -14 224 4 14 224 44 minecraft:stone");
		command("setblock 8 220 6 minecraft:torch");
		command("fill 80 219 -14 110 228 14 minecraft:stone");
		command("fill 82 220 -12 108 223 12 minecraft:air");
		command("fill 90 220 -4 94 221 -2 minecraft:stone");
		command("setblock 84 220 10 minecraft:torch");
		command("time set 6000"); command("weather clear");
		final com.arcticlauncher.client.config.ClientConfig c = ArcticClient.config();
		c.dynamicFps = false;
		c.lightOverlay = true;
		c.lightRange = 16;
		c.lightVertical = 12;
		c.lightStyle = 0;
		c.lightCarpetAlpha = 40;
		c.lightShowSafe = true;
		c.lightOnlySpawnable = false;
		command("tp @s -2.5 220 20 180 28");
		hud(true);
		// Every style over the lit area (orange in daylight, red under the roof, green by the torch).
		at(10, () -> WorldTest.shot("lit-squares"));
		at(11, () -> c.lightStyle = 3);
		at(13, () -> WorldTest.shot("lit-carpet"));
		at(14, () -> c.lightCarpetAlpha = 80);
		at(16, () -> WorldTest.shot("lit-carpet-80"));
		at(17, () -> { c.lightCarpetAlpha = 40; c.lightStyle = 4; });
		at(19, () -> WorldTest.shot("lit-dots"));
		at(20, () -> c.lightStyle = 1);
		at(22, () -> WorldTest.shot("lit-crosses"));
		at(23, () -> c.lightStyle = 2);
		at(25, () -> WorldTest.shot("lit-numbers"));
		at(26, () -> { c.lightStyle = 3; c.lightOnlySpawnable = true; });
		at(28, () -> WorldTest.shot("lit-only-spawnable"));
		at(29, () -> { c.lightOnlySpawnable = false; c.lightStyle = 0; command("tp @s 92.5 220 -10 22 25"); });
		at(37, () -> WorldTest.shot("cave-squares"));
		at(38, () -> c.lightStyle = 3);
		at(40, () -> WorldTest.shot("cave-carpet"));
		at(41, () -> c.lightStyle = 2);
		at(43, () -> WorldTest.shot("cave-numbers"));
		// Numbers read from any side: the lit area seen from the east (looking west).
		at(44, () -> command("tp @s 12.5 220 20 90 28"));
		at(48, () -> WorldTest.shot("lit-numbers-east"));
		// A torch placed in the dark cave flips the markers around it to green within a moment.
		at(49, () -> { c.lightStyle = 0; command("tp @s 92.5 220 -10 22 25"); });
		at(54, () -> WorldTest.shot("cave-before-torch"));
		at(55, () -> command("setblock 88 220 2 minecraft:torch"));
		at(56, () -> WorldTest.shot("cave-torch-1s"));
		// The toggle (what the key does): off, then on; the cached mesh is drawn on the next frame.
		for (int i = 0; i < 5; i++) {
			at(57 + i * 2, () -> ArcticClient.lightOverlay().toggle(c));
			at(58 + i * 2, () -> {
				ArcticClient.lightOverlay().toggle(c);
				TIMER.schedule(() -> ArcticMod.LOG.info("lightoverlay-toggle on->drawn ms={} status={}", ArcticClient.lightOverlay().lastToggleNanos() / 1e6,
						ArcticClient.lightOverlay().status()), 500, TimeUnit.MILLISECONDS);
			});
		}
		// The largest range: 64 around, 32 up and down, filled in nearest first.
		// A floor 129 x 129 at night under the open sky (all red), seen from above.
		at(65, () -> command("tp @s 0.5 221 -60 0 22"));
		at(67, () -> { for (int z = -64; z <= 64; z += 26) command("fill -64 219 " + z + " 64 219 " + Math.min(64, z + 25) + " minecraft:stone");
			command("time set 18000"); });
		at(68, () -> { c.lightStyle = 3; c.lightRange = 64; c.lightVertical = 32; command("tp @s 0.5 221 -60 0 22"); });
		at(78, () -> { ArcticMod.LOG.info("lightoverlay-range64 status={} vertices={}", ArcticClient.lightOverlay().status(), ArcticClient.lightOverlay().mesh().vertices); WorldTest.shot("range-64"); });
		at(79, () -> { command("time set 6000"); c.lightRange = 16; c.lightVertical = 12; c.lightStyle = 3; hud(false); com.arcticlauncher.client.menu.Menus.open("lightoverlay"); });
		at(83, () -> WorldTest.shot("settings"));
		at(84, () -> { Compat.setScreen(null); c.lightStyle = 0; command("tp @s -2.5 220 20 180 28"); hud(true); });
		if (Boolean.getBoolean("arctic.lo.fps")) {
			at(90, () -> c.lightOverlay = false);
			for (int i = 0; i < 12; i++) {
				at(92 + i, () -> FPS.add(-Compat.fps()));
			}
			at(105, () -> c.lightOverlay = true);
			for (int i = 0; i < 12; i++) {
				at(108 + i, () -> FPS.add(Compat.fps()));
			}
			at(122, () -> {
				double off = 0, on = 0; int no = 0, nn = 0;
				for (int f : FPS) { if (f < 0) { off += -f; no++; } else { on += f; nn++; } }
				ArcticMod.LOG.info("lightoverlay-fps off={} on={} (samples {}/{}) raw={} status={} vertices={}", no == 0 ? 0 : off / no, nn == 0 ? 0 : on / nn, no, nn, FPS, ArcticClient.lightOverlay().status(), ArcticClient.lightOverlay().mesh().vertices);
			});
			at(124, () -> Minecraft.getInstance().stop());
		} else {
			at(87, () -> Minecraft.getInstance().stop());
		}
	}
}
