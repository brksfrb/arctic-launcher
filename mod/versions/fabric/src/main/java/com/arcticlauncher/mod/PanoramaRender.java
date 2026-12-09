package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.PanoramaCapture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

/**
 * Renders the six panorama faces in one go, between two frames, so the player's own view never moves on screen:
 * the camera is turned (and put back) only inside this call. It follows Minecraft#grabPanoramixScreenshot step
 * by step (same faces, same square 90 degree projection, no hand, no block outline, no HUD, since only the world is
 * drawn), with three differences: the eye view is forced to first person, each face renders again until the chunk
 * sections it needs are built, and the PNGs go to the capture folder (and are written off the render thread by
 * {@link com.arcticlauncher.client.feature.ScreenshotFiles}, see ScreenshotMixin).
 */
final class PanoramaRender {
	/** True while the faces render; the fog mixins use one fixed sky tint for all of them. */
	static volatile boolean capturing;

	//#if MC >= 1.21.6
	/** 4096 and shrunk by 4, as vanilla does since 1.21.6: smoother edges. */
	private static final int RENDER = PanoramaCapture.SIZE * 4;
	private static final int DOWNSCALE = 4;
	//#else
	private static final int RENDER = PanoramaCapture.SIZE;
	//#endif
	/** Before 1.21 each render gets this long to start building chunk sections (vanilla's own panorama gives none, and builds nothing). */
	private static final long CHUNK_BUDGET_NANOS = 30_000_000L;
	/** Most a face waits for the chunk sections it needs. */
	private static final long SETTLE_NANOS = 2_000_000_000L;

	private PanoramaRender() {}

	static void render(PanoramaCapture.Job job) throws Exception {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) {
			throw new IllegalStateException("not in a world");
		}
		float yaw = yaw(player);
		float pitch = pitch(player);
		float yawOld = player.yRotO;
		float pitchOld = player.xRotO;
		int camera = Compat.camera();
		int windowWidth = mc.getWindow().getWidth();
		int windowHeight = mc.getWindow().getHeight();
		//#if MC >= 1.21.2
		RenderTarget target = mainTarget(mc);
		//#elif MC >= 1.17
		RenderTarget target = new com.mojang.blaze3d.pipeline.TextureTarget(RENDER, RENDER, true, Minecraft.ON_OSX);
		//#elif MC >= 1.14
		RenderTarget target = new RenderTarget(RENDER, RENDER, true, Minecraft.ON_OSX);
		//#else
		RenderTarget target = new RenderTarget(RENDER, RENDER, true);
		//#endif
		capturing = true;
		try {
			Compat.setCamera(0);
			blockOutline(mc, false);
			panoramic(mc, true);
			resizeWindow(mc, RENDER, RENDER);
			//#if MC >= 1.21.2
			target.resize(RENDER, RENDER);
			//#endif
			// Two rounds over the faces: the first only gets every chunk section any face shows built (what the
			// player never looked at was never built); the second takes the pictures.
			for (int round = 0; round < 2; round++) {
				for (int face = 0; face < PanoramaCapture.FACES; face++) {
					look(player, PanoramaCapture.yaw(yaw, face), PanoramaCapture.pitch(face));
					player.yRotO = yawOf(player);
					player.xRotO = pitchOf(player);
					settle(mc, target);
					if (round == 1) {
						grab(job, face, target);
					}
				}
			}
		} finally {
			capturing = false;
			look(player, yaw, pitch);
			player.yRotO = yawOld;
			player.xRotO = pitchOld;
			Compat.setCamera(camera);
			blockOutline(mc, true);
			panoramic(mc, false);
			resizeWindow(mc, windowWidth, windowHeight);
			//#if MC >= 1.21.2
			target.resize(windowWidth, windowHeight);
			//#else
			target.destroyBuffers();
			mc.getMainRenderTarget().bindWrite(true);
			//#endif
		}
	}

	/** Renders the face until the chunk sections it shows are built (two quiet renders in a row), or the time is up. */
	private static void settle(Minecraft mc, RenderTarget target) throws InterruptedException {
		long end = System.nanoTime() + SETTLE_NANOS;
		int quiet = 0;
		while (true) {
			//#if MC < 1.21.2
			target.bindWrite(true);
			//#endif
			renderLevel(mc);
			quiet = sectionsBuilt(mc) ? quiet + 1 : 0;
			if (quiet >= 2 || System.nanoTime() > end) {
				return;
			}
			Thread.sleep(20L);
		}
	}

	/** No chunk section is waiting to be built or uploaded (the game's own "rendered all" check). */
	private static boolean sectionsBuilt(Minecraft mc) {
		//#if MC >= 1.20.2
		return mc.levelRenderer.hasRenderedAllSections();
		//#else
		return mc.levelRenderer.hasRenderedAllChunks();
		//#endif
	}

	private static void grab(PanoramaCapture.Job job, int face, RenderTarget target) {
		java.util.function.Consumer<net.minecraft.network.chat.Component> ignore = message -> {};
		java.io.File folder = job.folder();
		String name = PanoramaCapture.writerName(face);
		//#if MC >= 1.21.6
		net.minecraft.client.Screenshot.grab(folder, name, target, DOWNSCALE, ignore);
		//#elif MC >= 1.17
		net.minecraft.client.Screenshot.grab(folder, name, target, ignore);
		//#else
		net.minecraft.client.Screenshot.grab(folder, name, RENDER, RENDER, target, ignore);
		//#endif
	}

	private static void renderLevel(Minecraft mc) {
		//#if MC >= 26.3
		mc.gameRenderer.update(net.minecraft.client.DeltaTracker.ONE);
		mc.gameRenderer.extract(net.minecraft.client.DeltaTracker.ONE, true);
		mc.gameRenderer.renderLevel();
		//#elif MC >= 26.2
		mc.gameRenderer.update(net.minecraft.client.DeltaTracker.ONE);
		mc.gameRenderer.extract(net.minecraft.client.DeltaTracker.ONE, true);
		mc.gameRenderer.renderLevel(net.minecraft.client.DeltaTracker.ONE);
		//#elif MC >= 26.1
		mc.gameRenderer.update(net.minecraft.client.DeltaTracker.ONE, true);
		mc.gameRenderer.extract(net.minecraft.client.DeltaTracker.ONE, true);
		mc.gameRenderer.renderLevel(net.minecraft.client.DeltaTracker.ONE);
		//#elif MC >= 1.21.11
		mc.gameRenderer.updateCamera(net.minecraft.client.DeltaTracker.ONE);
		mc.gameRenderer.renderLevel(net.minecraft.client.DeltaTracker.ONE);
		//#elif MC >= 1.21
		mc.gameRenderer.renderLevel(net.minecraft.client.DeltaTracker.ONE);
		//#elif MC >= 1.20.6
		mc.gameRenderer.renderLevel(1.0F, System.nanoTime() + CHUNK_BUDGET_NANOS);
		//#elif MC >= 1.15
		mc.gameRenderer.renderLevel(1.0F, System.nanoTime() + CHUNK_BUDGET_NANOS, new com.mojang.blaze3d.vertex.PoseStack());
		//#else
		mc.gameRenderer.renderLevel(1.0F, System.nanoTime() + CHUNK_BUDGET_NANOS);
		//#endif
	}

	private static RenderTarget mainTarget(Minecraft mc) {
		//#if MC >= 26.2
		return mc.gameRenderer.mainRenderTarget();
		//#else
		return mc.getMainRenderTarget();
		//#endif
	}

	/** 90 degree field of view and no hand. */
	private static void panoramic(Minecraft mc, boolean on) {
		//#if MC >= 26.1
		net.minecraft.client.Camera camera = mainCamera(mc);
		if (on) {
			camera.enablePanoramicMode();
		} else {
			camera.disablePanoramicMode();
		}
		//#elif MC >= 1.21.11
		mc.gameRenderer.setPanoramicScreenshotParameters(on
				? new net.minecraft.client.renderer.PanoramicScreenshotParameters(new org.joml.Vector3f(mc.gameRenderer.getMainCamera().forwardVector()))
				: null);
		//#elif MC >= 1.17
		mc.gameRenderer.setPanoramicMode(on);
		//#else
		((com.arcticlauncher.mod.mixin.GameRendererPanoramaAccess) mc.gameRenderer).arctic$panoramic(on);
		//#endif
	}

	//#if MC >= 26.1
	private static net.minecraft.client.Camera mainCamera(Minecraft mc) {
		//#if MC >= 26.2
		return mc.gameRenderer.mainCamera();
		//#else
		return mc.gameRenderer.getMainCamera();
		//#endif
	}
	//#endif

	private static void blockOutline(Minecraft mc, boolean on) {
		//#if MC >= 1.17
		mc.gameRenderer.setRenderBlockOutline(on);
		//#else
		((com.arcticlauncher.mod.mixin.GameRendererPanoramaAccess) mc.gameRenderer).arctic$blockOutline(on);
		//#endif
	}

	private static void resizeWindow(Minecraft mc, int width, int height) {
		//#if MC >= 1.17
		mc.getWindow().setWidth(width);
		mc.getWindow().setHeight(height);
		//#else
		com.arcticlauncher.mod.mixin.WindowSizeAccess window = (com.arcticlauncher.mod.mixin.WindowSizeAccess) (Object) mc.getWindow();
		window.arctic$width(width);
		window.arctic$height(height);
		//#endif
	}

	private static float yaw(LocalPlayer player) {
		return yawOf(player);
	}

	private static float pitch(LocalPlayer player) {
		return pitchOf(player);
	}

	private static float yawOf(LocalPlayer player) {
		//#if MC >= 1.17
		return player.getYRot();
		//#else
		return player.yRot;
		//#endif
	}

	private static float pitchOf(LocalPlayer player) {
		//#if MC >= 1.17
		return player.getXRot();
		//#else
		return player.xRot;
		//#endif
	}

	private static void look(LocalPlayer player, float yaw, float pitch) {
		//#if MC >= 1.17
		player.setYRot(yaw);
		player.setXRot(pitch);
		//#else
		player.yRot = yaw;
		player.xRot = pitch;
		//#endif
	}
}
