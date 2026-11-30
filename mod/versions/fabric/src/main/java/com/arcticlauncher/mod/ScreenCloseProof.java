package com.arcticlauncher.mod;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;

/**
 * {@code -Darctic.selftest=screenclose} (development scenes only, 26.3): what a server's container-close
 * packet does to the player's own chat and pause screens, and that ScreenCloseDebug logs it. In a world:
 * chat is opened and the client handles ContainerClose for a container that isn't open; then the pause
 * menu, held open past the one-second window, gets the same; then chat is closed by code 200 ms after it
 * opened. The log is the result ("screenclose: ..." lines next to "Arctic screen-close debug" lines).
 */
final class ScreenCloseProof {
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-screenclose");
		t.setDaemon(true);
		return t;
	});

	private ScreenCloseProof() {}

	static boolean requested() {
		return "screenclose".equals(System.getProperty("arctic.selftest"));
	}

	static void start() {
		ArcticMod.LOG.info("screenclose: scheduled");
		TIMER.schedule(() -> Minecraft.getInstance().execute(() -> WorldTest.createTestWorld(ScreenCloseProof::inWorld)), 10, TimeUnit.SECONDS);
	}

	private static void later(long ms, Runnable step) {
		TIMER.schedule(() -> Minecraft.getInstance().execute(step), ms, TimeUnit.MILLISECONDS);
	}

	private static void inWorld() {
		//#if MC >= 26.3
		// Let the world settle (an unfocused window may open the pause menu on its own).
		later(3000, () -> {
			Compat.setScreen(new net.minecraft.client.gui.screens.ChatScreen("", false));
			later(300, () -> {
				String before = name();
				packetClose(42);
				ArcticMod.LOG.info("screenclose: chat open, ContainerClose id=42 (open container id={}) -> screen {} -> {}",
						ScreenCloseDebug.openContainerId(), before, name());
				Compat.setScreen(new net.minecraft.client.gui.screens.PauseScreen(true));
				later(1500, () -> {
					String pause = name();
					packetClose(42);
					ArcticMod.LOG.info("screenclose: pause open 1.5 s, ContainerClose id=42 -> screen {} -> {}", pause, name());
					Compat.setScreen(new net.minecraft.client.gui.screens.ChatScreen("", false));
					later(200, () -> {
						String chat = name();
						Compat.setScreen(null);
						ArcticMod.LOG.info("screenclose: chat closed by code after 200 ms -> screen {} -> {}", chat, name());
						ArcticMod.LOG.info("screenclose: DONE");
						Minecraft.getInstance().stop();
					});
				});
			});
		});
		//#else
		ArcticMod.LOG.info("screenclose: only written for 26.3");
		Minecraft.getInstance().stop();
		//#endif
	}

	/** The client handling the server's close packet, as the network would hand it over. */
	private static void packetClose(int id) {
		Minecraft.getInstance().getConnection().handleContainerClose(
				new net.minecraft.network.protocol.game.ClientboundContainerClosePacket(id));
	}

	private static String name() {
		return Compat.screen() == null ? "none" : Compat.screen().getClass().getSimpleName();
	}
}
