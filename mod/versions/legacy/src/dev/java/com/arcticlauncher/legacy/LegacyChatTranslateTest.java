package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.ChatTranslate;
import com.arcticlauncher.client.feature.ChatTranslateProof;
import com.arcticlauncher.client.menu.Menus;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.hud.ChatHudLine;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.util.Window;
import net.minecraft.text.LiteralText;
import net.minecraft.text.Text;

/** -Darctic.selftest=chattranslate on 1.8.9–1.12.2 (Fabric and Forge). */
final class LegacyChatTranslateTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread thread = new Thread(r, "arctic-chattranslate-proof");
		thread.setDaemon(true);
		return thread;
	});
	private static final String VERSION = System.getProperty("arctic.translate.version", "legacy");

	private LegacyChatTranslateTest() {}

	static void start() {
		later(8, () -> LegacyWorldTest.createTestWorld(() -> ChatTranslateProof.start(new Game(), VERSION)));
	}

	private static void later(int seconds, Runnable action) {
		TIMER.schedule(() -> LegacyHooks.onNextFrame(() -> {
			try {
				action.run();
			} catch (Throwable error) {
				ArcticLegacy.LOG.error("CHAT_TRANSLATE FAILED", error);
				Runtime.getRuntime().halt(1);
			}
		}), seconds, TimeUnit.SECONDS);
	}

	private static void add(Text text) { MinecraftClient.getInstance().inGameHud.getChatHud().addMessage(text); }

	private static final class Game implements ChatTranslateProof.Game {
		public void addSender(String name, String body) {
			// The name as its own part, coloured inline the way 1.8 servers do it.
			LegacyChatTranslateTest.add(new LiteralText("<").append(new LiteralText("§b" + name + "§r")).append(new LiteralText("> " + body)));
		}

		public void add(String text) { LegacyChatTranslateTest.add(new LiteralText(text)); }

		public void openChat() { MinecraftClient.getInstance().setScreen(new ChatScreen()); }

		public ChatTranslate.Hover hover(int x, int y) { return LegacyChatTranslate.hover(x, y, height()); }

		public void cursor(int x, int y) {
			int scale = new Window(MinecraftClient.getInstance()).getScaleFactor();
			ArcticClient.platform().setCursor(x * scale + scale / 2, y * scale + scale / 2);
		}

		public int width() { return (int) new Window(MinecraftClient.getInstance()).getScaledWidth(); }

		public int height() { return (int) new Window(MinecraftClient.getInstance()).getScaledHeight(); }

		public List<String> lines() {
			List<String> out = new ArrayList<String>();
			for (ChatHudLine line : ((com.arcticlauncher.legacy.mixin.ChatTranslateLegacyAccess) MinecraftClient.getInstance()
					.inGameHud.getChatHud()).arctic$lines()) {
				out.add(line.getText().asUnformattedString());
			}
			return out;
		}

		public void shot(String name) {
			MinecraftClient mc = MinecraftClient.getInstance();
			net.minecraft.client.util.ScreenshotUtils.saveScreenshot(mc.runDirectory, mc.width, mc.height, mc.getFramebuffer());
			try {
				java.io.File newest = java.util.Arrays.stream(new java.io.File(mc.runDirectory, "screenshots").listFiles())
						.filter(file -> file.getName().endsWith(".png")).max(java.util.Comparator.comparingLong(java.io.File::lastModified)).get();
				java.nio.file.Path dir = java.nio.file.Paths.get(System.getProperty("arctic.translate.proof", "/home/claude/chattranslate-proof"));
				java.nio.file.Files.createDirectories(dir);
				java.nio.file.Files.copy(newest.toPath(), dir.resolve(VERSION + "-" + name + ".png"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			} catch (Exception error) {
				throw new RuntimeException(error);
			}
		}

		public void later(int seconds, Runnable step) { LegacyChatTranslateTest.later(seconds, step); }

		public void openSettings() {
			Menus.select("chattranslate");
			ArcticClient.platform().openPage(Menus.selected());
		}

		public void finish(boolean ok) { LegacyChatTranslateTest.later(2, () -> Runtime.getRuntime().halt(ok ? 0 : 1)); }
	}
}
