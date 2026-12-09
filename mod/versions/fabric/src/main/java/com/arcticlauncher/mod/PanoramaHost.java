package com.arcticlauncher.mod;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.PanoramaCapture;
import java.io.File;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** The "Capture panorama" key: once per client tick it feeds the shared state machine and shows the result in chat. */
public final class PanoramaHost {
	private static final PanoramaCapture.Controller CONTROLLER = new PanoramaCapture.Controller();

	private static final PanoramaCapture.Notifier NOTIFIER = new PanoramaCapture.Notifier() {
		@Override
		public void saved(File folder) {
			net.minecraft.network.chat.MutableComponent link = Compat.literal(PanoramaCapture.shownPath(folder));
			String path = folder.getAbsolutePath();
			//#if MC >= 1.21.5
			net.minecraft.network.chat.ClickEvent click = new net.minecraft.network.chat.ClickEvent.OpenFile(path);
			//#else
			net.minecraft.network.chat.ClickEvent click = new net.minecraft.network.chat.ClickEvent(net.minecraft.network.chat.ClickEvent.Action.OPEN_FILE, path);
			//#endif
			//#if MC >= 1.16
			link.withStyle(style -> style.withUnderlined(true).withClickEvent(click));
			//#else
			link.getStyle().setUnderlined(true).setClickEvent(click);
			//#endif
			chat(Compat.literal(Lang.t("platform.panorama_saved")).append(link));
			if (PanoramaRender.shaderPack() != null) {
				chat(Compat.literal(Lang.t("platform.panorama_shader_hint")));
			}
		}

		@Override
		public void failed() {
			chat(Compat.literal(Lang.t("platform.panorama_failed")));
		}
	};

	private PanoramaHost() {}

	/** Before each client tick. */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		KeyMapping key = MenuKeyMapping.panoramaKey();
		boolean pressed = false;
		while (key.consumeClick()) {
			pressed = true;
		}
		if (!pressed && !CONTROLLER.busy()) {
			return;
		}
		CONTROLLER.tick(pressed, key.isDown(), mc.level != null && mc.player != null, Compat.screen() != null, mc.gameDirectory,
				System.nanoTime(), PanoramaRender::render, NOTIFIER);
	}

	/** A client-side-only chat line. */
	private static void chat(Component message) {
		net.minecraft.client.player.LocalPlayer player = Minecraft.getInstance().player;
		if (player == null) {
			return;
		}
		//#if MC >= 1.20.4 && MC < 26.1
		player.displayClientMessage(message, false);
		//#elif MC >= 1.19
		player.sendSystemMessage(message);
		//#else
		player.displayClientMessage(message, false);
		//#endif
	}
}
