package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.ChatTranslate;
import com.arcticlauncher.client.feature.ChatTranslateProof;
import com.arcticlauncher.client.menu.Menus;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;

/** -Darctic.selftest=chattranslate: the chat translator's button and translations in a real game. */
final class ChatTranslateTest {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread thread = new Thread(r, "arctic-chattranslate-proof");
		thread.setDaemon(true);
		return thread;
	});
	private static final String VERSION = System.getProperty("arctic.translate.version", "fabric");

	private ChatTranslateTest() {}

	static void start() {
		// A fractional scale exposes both origin changes even when the test game runs at 100%.
		//#if MC >= 1.19.3
		if (ChatTranslateInput.baseline(301, 0.625) != 260.625 || ChatTranslateInput.x(0.625, 20) != 15) {
			throw new AssertionError("Incorrect scaled chat origin");
		}
		//#elif MC >= 1.17
		if (ChatTranslateInput.baseline(301, 0.625) != 261 || ChatTranslateInput.x(0.625, 20) != 16.5) {
			throw new AssertionError("Incorrect unscaled chat origin");
		}
		//#endif
		later(8, () -> WorldTest.createTestWorld(() -> ChatTranslateProof.start(new Game(), VERSION)));
	}

	private static void later(int seconds, Runnable action) {
		TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
			try {
				action.run();
			} catch (Throwable error) {
				ArcticMod.LOG.error("CHAT_TRANSLATE FAILED", error);
				Runtime.getRuntime().halt(1);
			}
		}), seconds, TimeUnit.SECONDS);
	}

	private static ChatComponent chat() {
		//#if MC >= 26.2
		return Minecraft.getInstance().gui.hud.getChat();
		//#else
		return Minecraft.getInstance().gui.getChat();
		//#endif
	}

	private static void add(Component text) {
		//#if MC >= 26.1
		chat().addClientSystemMessage(text);
		//#else
		chat().addMessage(text);
		//#endif
	}

	private static final class Game implements ChatTranslateProof.Game {
		public void addSender(String name, String body) {
			ChatTranslateTest.add(Compat.empty().append(Compat.literal("<")).append(Compat.literal(name).withStyle(ChatFormatting.AQUA))
					.append(Compat.literal("> " + body)));
		}

		public void add(String text) { ChatTranslateTest.add(Compat.literal(text)); }

		public void openChat() {
			//#if MC >= 1.21.9
			Compat.setScreen(new ChatScreen("", false));
			//#else
			Compat.setScreen(new ChatScreen(""));
			//#endif
		}

		public ChatTranslate.Hover hover(int x, int y) {
			ChatTranslate.Hover h = ChatTranslateInput.hover(x, y);
			//#if MC < 1.16
			if (h != null && ChatTranslateProof.WRAP_PLAIN.equals(h.text)) {
				com.arcticlauncher.mod.mixin.ChatTranslateChatAccess access = (com.arcticlauncher.mod.mixin.ChatTranslateChatAccess) chat();
				double scale = access.arctic$scale();
				int row = (int) ((height() - 40 - (h.top + h.bottom) / 2.0) / (scale * 9));
				Object line = access.arctic$lines().get(row + access.arctic$scroll());
				ChatStampLegacyLine stamped = (ChatStampLegacyLine) ((net.minecraft.client.GuiMessage) line).getMessage();
				int body = Minecraft.getInstance().font.width(stamped.body.getColoredString());
				if (h.endX != (int) Math.ceil(2 + scale * (stamped.slot + body))) {
					throw new AssertionError("Wrapped button overlaps the timestamp column");
				}
			}
			//#endif
			return h;
		}

		public void cursor(int x, int y) {
			Minecraft mc = Minecraft.getInstance();
			double scale = mc.getWindow().getGuiScale();
			ArcticClient.platform().setCursor((x + 0.5) * scale, (y + 0.5) * scale);
			ArcticClient.platform().setCursor((x + 0.5) * scale, (y + 0.5) * scale);
		}

		public int width() { return Minecraft.getInstance().getWindow().getGuiScaledWidth(); }

		public int height() { return Minecraft.getInstance().getWindow().getGuiScaledHeight(); }

		public List<String> lines() {
			List<String> out = new ArrayList<String>();
			for (Object line : ((com.arcticlauncher.mod.mixin.ChatTranslateChatAccess) chat()).arctic$lines()) {
				//#if MC >= 1.16
				//#if MC >= 26.1
				net.minecraft.util.FormattedCharSequence seq = ((net.minecraft.client.multiplayer.chat.GuiMessage.Line) line).content();
				//#elif MC >= 1.19
				net.minecraft.util.FormattedCharSequence seq = ((net.minecraft.client.GuiMessage.Line) line).content();
				//#else
				net.minecraft.util.FormattedCharSequence seq = (net.minecraft.util.FormattedCharSequence) ((net.minecraft.client.GuiMessage<?>) line).getMessage();
				//#endif
				StringBuilder b = new StringBuilder();
				seq.accept((i, style, cp) -> {
					b.appendCodePoint(cp);
					return true;
				});
				out.add(b.toString());
				//#else
				out.add(((net.minecraft.client.GuiMessage) line).getMessage().getString());
				//#endif
			}
			return out;
		}

		public void shot(String name) {
			WorldTest.shot(name);
			later(1, () -> {
				try {
					java.nio.file.Path newest;
					try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(
							Minecraft.getInstance().gameDirectory.toPath().resolve("screenshots"))) {
						newest = files.filter(path -> path.toString().endsWith(".png"))
								.max(java.util.Comparator.comparingLong(path -> path.toFile().lastModified())).get();
					}
					java.nio.file.Path dir = java.nio.file.Paths.get(System.getProperty("arctic.translate.proof", "/home/claude/chattranslate-proof"));
					java.nio.file.Files.createDirectories(dir);
					java.nio.file.Files.copy(newest, dir.resolve(VERSION + "-" + name + ".png"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				} catch (Exception error) {
					throw new RuntimeException(error);
				}
			});
		}

		public void later(int seconds, Runnable step) { ChatTranslateTest.later(seconds, step); }

		public void openSettings() {
			Menus.select("chattranslate");
			ArcticClient.platform().openPage(Menus.selected());
		}

		public void finish(boolean ok) { ChatTranslateTest.later(2, () -> Runtime.getRuntime().halt(ok ? 0 : 1)); }
	}
}
