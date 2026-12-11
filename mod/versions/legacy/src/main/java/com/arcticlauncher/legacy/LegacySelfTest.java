package com.arcticlauncher.legacy;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.menu.Menus;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.ScreenshotUtils;

/**
 * Development check, only with {@code -Darctic.selftest=true}: walks through
 * the Arctic screens taking a screenshot of each, then quits.
 */
final class LegacySelfTest {
	private static final int STEP_SECONDS = 4;
	private static final String[] TABS = {"mods", "hud.fps", "hud.keystrokes", "crosshair", "packs", "settings"};
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-selftest");
		t.setDaemon(true);
		return t;
	});

	private LegacySelfTest() {}

	static void maybeStart() {

		//#if DEV
		if ("hudcard".equals(System.getProperty("arctic.selftest"))) {
			LegacyHudCardTest.start();
			return;
		}
		if ("nametagfont".equals(System.getProperty("arctic.selftest"))) {
			LegacyNametagFontTest.start();
			return;
		}
		//#endif

		if ("nametagproof".equals(System.getProperty("arctic.selftest"))) {
			LegacyNametagProof.start();
			return;
		}
		String mode = System.getProperty("arctic.selftest");
		if ("panorama".equals(mode)) {
			// A captured panorama behind the title screen (config titlePanorama), the Panorama card, then the usual background.
			later(5, () -> {
				ArcticLegacy.LOG.info("panoramatest: chosen {} showing {}", com.arcticlauncher.client.feature.TitlePanorama.chosen(),
						com.arcticlauncher.client.feature.TitlePanorama.showing());
				shot("panorama-title-a");
			});
			later(7, () -> shot("panorama-title-b"));
			later(8, () -> {
				com.arcticlauncher.client.menu.Menus.select("panorama");
				ArcticClient.platform().openPage(com.arcticlauncher.client.menu.Menus.selected());
			});
			later(10, () -> shot("panorama-card"));
			later(11, () -> {
				// The card's "Export" (only shown when the game came from the launcher): asks the launcher's bridge.
				if (com.arcticlauncher.client.feature.TitlePanorama.launcherReachable()) {
					ArcticLegacy.LOG.info("panoramatest: asking the launcher to export {}", com.arcticlauncher.client.feature.TitlePanorama.chosen());
					com.arcticlauncher.client.feature.TitlePanorama.exportInLauncher(com.arcticlauncher.client.feature.TitlePanorama.chosen());
				}
				com.arcticlauncher.client.feature.TitlePanorama.reset();
				MinecraftClient.getInstance().setScreen(new net.minecraft.client.gui.screen.TitleScreen());
			});
			later(13, () -> {
				ArcticLegacy.LOG.info("panoramatest: after reset showing {}", com.arcticlauncher.client.feature.TitlePanorama.showing());
				shot("panorama-title-reset");
			});
			later(14, () -> {
				ArcticLegacy.LOG.info("panoramatest: done");
				MinecraftClient.getInstance().scheduleStop();
			});
			return;
		}
		if ("cosmetics".equals(mode)) {
			// The Cosmetics screen from the title screen (no world): each tab, then with things worn.
			final String[] tabs = System.getProperty("arctic.selftest.tabs", "skins,capes,head,back,legacy").split(",");
			int step = 4;
			for (final String tab : tabs) {
				later(step++, () -> {
					com.arcticlauncher.client.menu.Menus.selectCosmetics(tab);
					ArcticClient.platform().openPage(com.arcticlauncher.client.menu.Menus.selected());
					ArcticLegacy.LOG.info("cosmeticstest: tab {}", tab);
				});
				later(step++, () -> shot("cosmetics-" + tab));
			}
			later(step++, () -> {
				String wear = System.getProperty("arctic.selftest.wear", "");
				ArcticLegacy.LOG.info("cosmeticstest: in world {}, signed in {}, wearing {}", ArcticClient.platform().inWorld(), ArcticClient.looks().signedIn(), wear);
				if (!wear.isEmpty()) {
					ArcticClient.looks().apply(com.arcticlauncher.client.looks.LookEdit.cosmetics(java.util.Arrays.asList(wear.split(","))));
				}
				String cape = System.getProperty("arctic.selftest.cape");
				if (cape != null) {
					ArcticClient.looks().wearCape(cape);
				}
			});
			later(step++, () -> {
				com.arcticlauncher.client.looks.Looks.Failure failure = ArcticClient.looks().failure();
				ArcticLegacy.LOG.info("cosmeticstest: look {} failure {}", ArcticClient.looks().myLook() == null ? null : ArcticClient.looks().myLook().cosmetics,
						failure == null ? null : failure.message);
				shot("cosmetics-worn");
			});
			later(step, () -> {
				ArcticLegacy.LOG.info("cosmeticstest: done");
				MinecraftClient.getInstance().scheduleStop();
			});
			return;
		}
		//#if DEV
		if ("chat-history".equals(System.getProperty("arctic.selftest"))) {
			LegacyChatHistoryProof.start();
			return;
		}
		if ("persistent-chat".equals(System.getProperty("arctic.selftest"))) {
			LegacyPersistentChatProof.start();
			return;
		}
		if ("stampwidth".equals(mode)) {
			LegacyStampWidthTest.start();
			return;
		}
		if ("friendsvc".equals(mode)) {
			LegacyFriendsVcTest.start();
			return;
		}
		if ("freezechat".equals(mode)) {
			LegacyFreezeChatTest.start();
			return;
		}
		if ("chatcopy".equals(mode)) {
			LegacyChatCopyTest.start();
			return;
		}
		if ("chattranslate".equals(mode)) {
			LegacyChatTranslateTest.start();
			return;
		}

		//#endif
		if (mode == null) {
			return;
		}
		if (LegacyReplayTest.requested()) {
			LegacyReplayTest.start();
			return;
		}
		if (LegacyKeysTest.requested()) {
			LegacyKeysTest.start();
			return;
		}
		//#if DEV_SCENES
		if ("hostban".equals(mode)) {
			HostBanTest.start();
			return;
		}
		//#if MC < 1.9
		if ("ctmborders".equals(System.getProperty("arctic.selftest"))) {
			GlassBordersTest.start();
			return;
		}
		//#endif
		if ("ctmframes".equals(System.getProperty("arctic.selftest"))) {
			GlassFramesTest.start();
			return;
		}
		if ("ctmlines".equals(System.getProperty("arctic.selftest"))) {
			GlassFramesTest.startLines();
			return;
		}
		//#endif
		if ("ctm".equals(System.getProperty("arctic.selftest"))) {
			//#if DEV_SCENES
			GlassCtmTest.start();
			//#endif
			return;
		}
		if ("lightoverlay".equals(System.getProperty("arctic.selftest"))) {
			//#if DEV_SCENES
			LightOverlayTest.start();
			//#endif
			return;
		}
		if (LegacyFogTest.requested()) {
			//#if DEV_SCENES
			LegacyFogTest.start();
			//#endif
			return;
		}
		//#if MC >= 1.9
		if (LegacyBoatRotationTest.requested()) {
			LegacyBoatRotationTest.start();
			return;
		}
		//#endif
		if (LegacyWorldTest.requested()) {
			LegacyWorldTest.start();
			return;
		}
		if (LegacyFitTest.requested()) {
			LegacyFitTest.start();
			return;
		}
		//#if DEV
		if (LegacyBadgeTest.requested()) {
			LegacyBadgeTest.start();
			return;
		}
		//#endif
		if (LegacyVisualsTest.requested()) {
			LegacyVisualsTest.start();
			return;
		}
		if (LegacyHotbarScrollCheck.requested()) {
			LegacyHotbarScrollCheck.start();
			return;
		}
		if (LegacyChatHitTest.requested()) {
			LegacyChatHitTest.start();
			return;
		}
		ArcticLegacy.LOG.info("selftest: scheduled ({})", mode);
		int step = 3;
		// Loads the player class (its mixins apply now) and looks up a tested player's tiers.
		final java.util.UUID tested = java.util.UUID.fromString("06ec3577-3299-45fa-bbdf-613b1f86c8ab");
		later(step, () -> {
			ArcticLegacy.LOG.info("selftest: player class {}", net.minecraft.entity.player.PlayerEntity.class.getName());
			ArcticClient.tiers().tag(tested, "ItzRealMe");
		});
		later(step++, () -> shot("title"));
		for (final String tab : TABS) {
			later(step++, () -> {
				Menus.select(tab);
				ArcticClient.platform().openPage(Menus.selected());
			});
			later(step++, () -> shot("menu-" + tab));
		}
		// The game's multiplayer list opens Arctic's in its place.
		later(step++, () -> MinecraftClient.getInstance().setScreen(
				new net.minecraft.client.gui.screen.multiplayer.MultiplayerScreen(new net.minecraft.client.gui.screen.TitleScreen())));
		later(step++, () -> {
			ArcticLegacy.LOG.info("selftest: multiplayer screen is {}", MinecraftClient.getInstance().currentScreen.getClass().getSimpleName());
			shot("servers");
		});
		later(step++, () -> ArcticClient.platform().openPage(new com.arcticlauncher.client.servers.DisconnectedPage("Connection Lost", "Timed out")));
		later(step++, () -> shot("disconnected"));
		// A scripted controller: the pointer onto the pause menu's "Back to Game", then A.
		final com.arcticlauncher.client.controller.Gamepad pad = new com.arcticlauncher.client.controller.Gamepad();
		later(step++, () -> MinecraftClient.getInstance().setScreen(new net.minecraft.client.gui.screen.GameMenuScreen()));
		later(step++, () -> {
			net.minecraft.client.gui.screen.Screen screen = MinecraftClient.getInstance().currentScreen;
			double scale = (double) org.lwjgl.opengl.Display.getWidth() / screen.width;
			com.arcticlauncher.client.controller.Controller.scripted = pad;
			ArcticClient.platform().setCursor(screen.width / 2.0 * scale, (screen.height / 4.0 + 18) * scale);
		});
		// A frame later: a press only counts once the pad is connected.
		later(step++, () -> pad.buttons[com.arcticlauncher.client.controller.Gamepad.A] = true);
		later(step++, () -> {
			pad.buttons[com.arcticlauncher.client.controller.Gamepad.A] = false;
			net.minecraft.client.gui.screen.Screen screen = MinecraftClient.getInstance().currentScreen;
			ArcticLegacy.LOG.info("selftest: after clicking Back to Game {}", screen == null ? "none" : screen.getClass().getSimpleName());
			com.arcticlauncher.client.controller.Controller.scripted = null;
		});
		later(step, () -> {
			com.arcticlauncher.client.tiers.Tiers.Tag tag = ArcticClient.tiers().tag(tested, "ItzRealMe");
			ArcticLegacy.LOG.info("selftest: tier tag {}", tag == null ? "none" : tag.formatted());
			ArcticLegacy.LOG.info("selftest: done");
			MinecraftClient.getInstance().scheduleStop();
		});
	}

	private static void later(int step, Runnable r) {
		TIMER.schedule(() -> MinecraftClient.getInstance().submit(r), (long) step * STEP_SECONDS, TimeUnit.SECONDS);
	}

	private static void shot(String name) {
		MinecraftClient mc = MinecraftClient.getInstance();
		ScreenshotUtils.saveScreenshot(mc.runDirectory, mc.width, mc.height, mc.getFramebuffer());
		ArcticLegacy.LOG.info("selftest: screenshot {}", name);
	}
}
