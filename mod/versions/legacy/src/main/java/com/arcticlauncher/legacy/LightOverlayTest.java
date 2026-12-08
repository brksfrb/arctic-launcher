package com.arcticlauncher.legacy;
import com.arcticlauncher.client.ArcticClient;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.MinecraftClient;
/** Offline-only, opt-in proof scene: -Darctic.selftest=lightoverlay (dark cave, lit area, settings page, FPS off/on). */
final class LightOverlayTest {
	private static final java.util.concurrent.ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-lightoverlay-proof"); t.setDaemon(true); return t;
	});
	private static final java.util.List<Integer> FPS = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
	private LightOverlayTest() {}
	static void start() {
		if (Boolean.getBoolean("arctic.lo.server")) {
			// On a local server (you're op there): the same scene once you're in its world.
			TIMER.schedule(() -> run(LightOverlayTest::awaitWorld), 10, TimeUnit.SECONDS);
			return;
		}
		TIMER.schedule(() -> run(() -> LegacyWorldTest.createTestWorld(LightOverlayTest::scene)), 10, TimeUnit.SECONDS);
	}
	private static void run(Runnable r) { LegacyHooks.onNextFrame(r); }
	private static void command(String s) { LegacyWorldTest.command(s); }
	private static void at(int seconds, Runnable r) { TIMER.schedule(() -> run(r), seconds, TimeUnit.SECONDS); }
	private static void awaitWorld() {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world != null && mc.player != null && mc.currentScreen == null) {
			TIMER.schedule(() -> run(LightOverlayTest::scene), 6, TimeUnit.SECONDS);
		} else {
			TIMER.schedule(() -> run(LightOverlayTest::awaitWorld), 1, TimeUnit.SECONDS);
		}
	}
	private static void scene() {
		command("tp @p 0.5 220 -7 0 0");
		TIMER.schedule(() -> run(LightOverlayTest::build), 7, TimeUnit.SECONDS);
	}
	private static void build() {
		command("gamemode creative");
		// Lit area: open ground in daylight (yellow), under a roof away from torches (red), by torches (green).
		command("fill -14 219 -14 14 219 44 minecraft:stone");
		command("fill -14 220 -14 14 232 44 minecraft:air");
		command("fill -14 224 4 14 224 44 minecraft:stone");
		command("setblock 8 220 6 minecraft:torch");
		// Dark cave: sealed stone, one torch in a corner.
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
		command("tp @p -2.5 220 20 180 28");
		MinecraftClient.getInstance().options.hudHidden = true;
		// Every style over the lit area (orange in daylight, red under the roof, green by the torch).
		at(10, () -> LegacyWorldTest.shot("lit-squares"));
		at(11, () -> c.lightStyle = 3);
		at(13, () -> LegacyWorldTest.shot("lit-carpet"));
		at(14, () -> c.lightCarpetAlpha = 80);
		at(16, () -> LegacyWorldTest.shot("lit-carpet-80"));
		at(17, () -> { c.lightCarpetAlpha = 40; c.lightStyle = 4; });
		at(19, () -> LegacyWorldTest.shot("lit-dots"));
		at(20, () -> c.lightStyle = 1);
		at(22, () -> LegacyWorldTest.shot("lit-crosses"));
		at(23, () -> c.lightStyle = 2);
		at(25, () -> LegacyWorldTest.shot("lit-numbers"));
		at(26, () -> { c.lightStyle = 3; c.lightOnlySpawnable = true; });
		at(28, () -> LegacyWorldTest.shot("lit-only-spawnable"));
		at(29, () -> { c.lightOnlySpawnable = false; c.lightStyle = 0; command("tp @p 92.5 220 -10 22 25"); });
		at(37, () -> LegacyWorldTest.shot("cave-squares"));
		at(38, () -> c.lightStyle = 3);
		at(40, () -> LegacyWorldTest.shot("cave-carpet"));
		at(41, () -> c.lightStyle = 2);
		at(43, () -> LegacyWorldTest.shot("cave-numbers"));
		// Numbers read from any side: the lit area seen from the east (looking west).
		at(44, () -> command("tp @p 12.5 220 20 90 28"));
		at(48, () -> LegacyWorldTest.shot("lit-numbers-east"));
		// A torch placed in the dark cave flips the markers around it to green within a moment.
		at(49, () -> { c.lightStyle = 0; command("tp @p 92.5 220 -10 22 25"); });
		at(54, () -> LegacyWorldTest.shot("cave-before-torch"));
		at(55, () -> command("setblock 88 220 2 minecraft:torch"));
		at(56, () -> LegacyWorldTest.shot("cave-torch-1s"));
		// The toggle (what the key does): off, then on; the cached mesh is drawn on the next frame.
		for (int i = 0; i < 5; i++) {
			at(57 + i * 2, () -> ArcticClient.lightOverlay().toggle(c));
			at(58 + i * 2, () -> {
				ArcticClient.lightOverlay().toggle(c);
				TIMER.schedule(() -> ArcticLegacy.LOG.info("lightoverlay-toggle on->drawn ms={} status={}", ArcticClient.lightOverlay().lastToggleNanos() / 1e6,
						ArcticClient.lightOverlay().status()), 500, TimeUnit.MILLISECONDS);
			});
		}
		// The largest range: 64 around, 32 up and down, filled in nearest first.
		// A floor 129 x 129 at night under the open sky (all red), seen from above.
		at(65, () -> command("tp @p 0.5 221 -60 0 22"));
		// The 1.8.9 server takes about a minute to relight a floor this big, so the shot waits for it.
		at(67, () -> { command("time set 18000"); for (int z = -64; z <= 64; z += 26) command("fill -64 219 " + z + " 64 219 " + Math.min(64, z + 25) + " minecraft:stone"); });
		at(130, () -> { c.lightStyle = 3; c.lightRange = 64; c.lightVertical = 32; command("tp @p 0.5 221 -60 0 22"); });
		at(140, () -> { ArcticLegacy.LOG.info("lightoverlay-range64 status={} vertices={}", ArcticClient.lightOverlay().status(), ArcticClient.lightOverlay().mesh().vertices); LegacyWorldTest.shot("range-64"); });
		at(141, () -> { command("time set 6000"); c.lightRange = 16; c.lightVertical = 12; c.lightStyle = 3; MinecraftClient.getInstance().options.hudHidden = false; com.arcticlauncher.client.menu.Menus.open("lightoverlay"); });
		at(145, () -> LegacyWorldTest.shot("settings"));
		at(146, () -> { MinecraftClient.getInstance().setScreen(null); c.lightStyle = 0; command("tp @p -2.5 220 20 180 28"); MinecraftClient.getInstance().options.hudHidden = true; });
		if (Boolean.getBoolean("arctic.lo.fps")) {
			at(152, () -> c.lightOverlay = false);
			for (int i = 0; i < 12; i++) {
				at(154 + i, () -> FPS.add(-MinecraftClient.getCurrentFps()));
			}
			at(167, () -> c.lightOverlay = true);
			for (int i = 0; i < 12; i++) {
				at(170 + i, () -> FPS.add(MinecraftClient.getCurrentFps()));
			}
			at(184, () -> {
				double off = 0, on = 0; int no = 0, nn = 0;
				for (int f : FPS) { if (f < 0) { off += -f; no++; } else { on += f; nn++; } }
				ArcticLegacy.LOG.info("lightoverlay-fps off={} on={} (samples {}/{}) raw={} status={} vertices={}", no == 0 ? 0 : off / no, nn == 0 ? 0 : on / nn, no, nn, FPS, ArcticClient.lightOverlay().status(), ArcticClient.lightOverlay().mesh().vertices);
			});
			at(186, () -> MinecraftClient.getInstance().scheduleStop());
		} else {
			at(149, () -> MinecraftClient.getInstance().scheduleStop());
		}
	}
}
