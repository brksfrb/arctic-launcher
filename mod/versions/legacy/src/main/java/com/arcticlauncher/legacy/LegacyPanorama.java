package com.arcticlauncher.legacy;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.PanoramaCapture;
import java.io.File;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.util.ScreenshotUtils;
import net.minecraft.entity.player.ClientPlayerEntity;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.LiteralText;
import net.minecraft.text.Text;

/**
 * The "Capture panorama" key on 1.7.10 to 1.12.2, which have no panorama screenshot of their own: the six faces are
 * rendered in one go between two frames into a square off-screen framebuffer (90 degree field of view, no hand, no
 * HUD, first person; the player's own view is turned only inside this call and put back), then handed to the
 * ordinary screenshot writer, whose PNG encoding runs off the render thread (see {@link LegacyScreenshots}).
 */
public final class LegacyPanorama {
	/** True while the faces render: field of view 90, no hand, one fixed fog tint direction (see the mixins). */
	public static volatile boolean capturing;

	private static final PanoramaCapture.Controller CONTROLLER = new PanoramaCapture.Controller();
	/** Most a face waits for the chunks it shows to be built. */
	private static final long FACE_NANOS = 500_000_000L;
	/** Most the whole capture holds the render thread. */
	private static final long TOTAL_NANOS = 3_500_000_000L;

	private static final PanoramaCapture.Notifier NOTIFIER = new PanoramaCapture.Notifier() {
		@Override
		public void saved(File folder) {
			LiteralText link = new LiteralText(PanoramaCapture.shownPath(folder));
			link.getStyle().setUnderline(true);
			//#if MC >= 1.8
			link.getStyle().setClickEvent(new ClickEvent(ClickEvent.Action.OPEN_FILE, folder.getAbsolutePath()));
			//#else
			link.getStyle().setClickEvent(new ClickEvent(net.minecraft.text.ClickEventAction.OPEN_FILE, folder.getAbsolutePath()));
			//#endif
			chat(new LiteralText(Lang.t("platform.panorama_saved")).append(link));
		}

		@Override
		public void failed() {
			chat(new LiteralText(Lang.t("platform.panorama_failed")));
		}
	};

	private LegacyPanorama() {}

	/** Before each client tick. */
	public static void tick(boolean screenOpen) {
		MinecraftClient mc = MinecraftClient.getInstance();
		boolean pressed = false;
		while (LegacyKeys.panoramaBinding().wasPressed()) {
			pressed = true;
		}
		if (!pressed && !CONTROLLER.busy()) {
			return;
		}
		CONTROLLER.tick(pressed, LegacyKeys.panoramaBinding().isPressed(), mc.world != null && mc.player != null, screenOpen || mc.currentScreen != null, mc.runDirectory,
				System.nanoTime(), LegacyPanorama::render, NOTIFIER);
	}

	private static void chat(Text message) {
		MinecraftClient.getInstance().inGameHud.getChatHud().addMessage(message);
	}

	private static void render(PanoramaCapture.Job job) throws Exception {
		MinecraftClient mc = MinecraftClient.getInstance();
		ClientPlayerEntity player = mc.player;
		if (player == null) {
			throw new IllegalStateException("not in a world");
		}
		float yaw = player.yaw;
		float pitch = player.pitch;
		float prevYaw = player.prevYaw;
		float prevPitch = player.prevPitch;
		int width = mc.width;
		int height = mc.height;
		boolean hudHidden = mc.options.hudHidden;
		int perspective = mc.options.perspective;
		int size = PanoramaCapture.SIZE;
		Framebuffer target = new Framebuffer(size, size, true);
		long deadline = System.nanoTime() + TOTAL_NANOS;
		capturing = true;
		try {
			mc.options.hudHidden = true;
			mc.options.perspective = 0;
			mc.width = size;
			mc.height = size;
			// Two rounds over the faces: the first only gets every chunk any face shows built (what the player
			// never looked at was never built); the second takes the pictures.
			for (int round = 0; round < 2; round++) {
				for (int face = 0; face < PanoramaCapture.FACES; face++) {
					player.yaw = PanoramaCapture.yaw(yaw, face);
					player.pitch = PanoramaCapture.pitch(face);
					player.prevYaw = player.yaw;
					player.prevPitch = player.pitch;
					settle(mc, target, deadline);
					if (round == 1) {
						final int index = face;
						final Framebuffer shot = target;
						// Off the render thread: the capture detaches the pixels, the writer encodes and publishes them.
						LegacyScreenshots.capture(() -> save(job.folder(), PanoramaCapture.writerName(index), size, shot));
						LegacyScreenshots.discardMessage();
					}
				}
			}
		} finally {
			capturing = false;
			try {
				player.yaw = yaw;
				player.pitch = pitch;
				player.prevYaw = prevYaw;
				player.prevPitch = prevPitch;
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				mc.options.hudHidden = hudHidden;
				mc.options.perspective = perspective;
			} catch (Throwable e) {
				e.printStackTrace();
			}
			mc.width = width;
			mc.height = height;
			try {
				target.delete();
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				mc.getFramebuffer().bind(true);
			} catch (Throwable e) {
				e.printStackTrace();
			}
		}
	}

	private static Text save(File folder, String name, int size, Framebuffer framebuffer) {
		//#if MC >= 1.9
		return ScreenshotUtils.method_12154(folder, name, size, size, framebuffer);
		//#else
		return ScreenshotUtils.saveScreenshot(folder, name, size, size, framebuffer);
		//#endif
	}

	/**
	 * Renders the face until the chunks it shows are built (three quiet renders in a row), the face's time is up or
	 * the whole capture's is. Always renders at least once. Never sleeps: chunk building runs on worker threads.
	 */
	private static void settle(MinecraftClient mc, Framebuffer target, long deadline) {
		long end = Math.min(System.nanoTime() + FACE_NANOS, deadline);
		int quiet = 0;
		while (true) {
			target.bind(true);
			mc.gameRenderer.renderWorld(1.0F, System.nanoTime() + 30_000_000L);
			//#if MC >= 1.8
			quiet = LegacyHooks.terrainIdle() ? quiet + 1 : 0;
			//#else
			quiet = terrainIdle(mc) ? quiet + 1 : 0;
			//#endif
			if (quiet >= 3 || System.nanoTime() > end) {
				return;
			}
		}
	}

	//#if MC < 1.8
	/** No chunk renderer waits to be rebuilt (1.7.10 builds them on this thread, inside renderWorld). */
	private static boolean terrainIdle(MinecraftClient mc) {
		return mc.worldRenderer == null
				|| ((com.arcticlauncher.legacy.mixin.PanoramaTerrainLegacyAccess) mc.worldRenderer).arctic$chunksToUpdate().isEmpty();
	}
	//#endif
}
