package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.HiresScreenshot;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;

/**
 * High-res screenshots: renders one extra frame (see HiresFrameMixin) into the main render target made bigger for the
 * duration, then reads it back with the game's own screenshot writer (PNG encoding on its I/O worker, saved
 * atomically by ScreenshotMixin; the usual clickable chat line and Arctic's clipboard copy follow). Everything that is
 * changed (window and target size, GUI scale, HUD) is put back in a finally block, each step on its own.
 */
final class HiresRender implements HiresScreenshot.Backend {
	static final HiresRender INSTANCE = new HiresRender();

	private HiresRender() {}

	@Override
	public int maxTextureSize() {
		int max = 0;
		try {
			//#if MC >= 26.2
			max = com.mojang.blaze3d.systems.RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSize();
			//#elif MC >= 26.1
			max = com.mojang.blaze3d.systems.RenderSystem.getDevice().getMaxTextureSize();
			//#else
			max = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_MAX_TEXTURE_SIZE);
			//#endif
		} catch (Throwable e) {
			// unknown: 0
		}
		// The viewport and renderbuffer limits bound the picture as well (GL only; a missing context just skips them).
		try {
			int[] viewport = new int[2];
			org.lwjgl.opengl.GL11.glGetIntegerv(org.lwjgl.opengl.GL11.GL_MAX_VIEWPORT_DIMS, viewport);
			max = limit(max, viewport[0]);
			max = limit(max, viewport[1]);
			max = limit(max, org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_MAX_RENDERBUFFER_SIZE));
		} catch (Throwable e) {
			// not an OpenGL context
		}
		return max;
	}

	/** The smaller of two limits, where 0 or less means unknown. */
	private static int limit(int a, int b) {
		return a <= 0 ? Math.max(0, b) : b <= 0 ? a : Math.min(a, b);
	}

	private static final int GL_OUT_OF_MEMORY = 0x0505;
	private static final int GL_FRAMEBUFFER = 0x8D40;
	private static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;

	/** Clears the GL error flags, so the next one read is the resize's own. */
	private static void drainGlErrors() {
		try {
			for (int i = 0; i < 64 && org.lwjgl.opengl.GL11.glGetError() != org.lwjgl.opengl.GL11.GL_NO_ERROR; i++) {
				// each read clears one flag
			}
		} catch (Throwable ignored) {
			// not an OpenGL context
		}
	}

	/** A failed texture allocation raises no Java exception from 1.21.2 on: out of memory shows only as a GL error (or an incomplete framebuffer). */
	private static void checkAllocation(boolean checkFramebuffer) {
		int error;
		try {
			error = org.lwjgl.opengl.GL11.glGetError();
			if (error == GL_OUT_OF_MEMORY) {
				throw new IllegalStateException("GL_OUT_OF_MEMORY");
			}
			if (checkFramebuffer) {
				int status = org.lwjgl.opengl.GL30.glCheckFramebufferStatus(GL_FRAMEBUFFER);
				if (status != GL_FRAMEBUFFER_COMPLETE) {
					throw new IllegalStateException("framebuffer incomplete (status " + status + ")");
				}
			}
		} catch (IllegalStateException e) {
			throw e;
		} catch (Throwable ignored) {
			// not an OpenGL context (or no such call): nothing to check
		}
	}

	@Override
	public int windowWidth() {
		return Minecraft.getInstance().getWindow().getWidth();
	}

	@Override
	public int windowHeight() {
		return Minecraft.getInstance().getWindow().getHeight();
	}

	@Override
	public boolean shaderPackActive() {
		return PanoramaRender.shaderPack() != null;
	}

	@Override
	public boolean ready() {
		Minecraft mc = Minecraft.getInstance();
		return mc.level != null && mc.player != null && Compat.screen() == null;
	}

	@Override
	public void chat(String message) {
		PanoramaHost.chat(Compat.literal(message));
	}

	private static RenderTarget mainTarget(Minecraft mc) {
		//#if MC >= 26.2
		return mc.gameRenderer.mainRenderTarget();
		//#else
		return mc.getMainRenderTarget();
		//#endif
	}

	private static void resizeTarget(RenderTarget target, int width, int height) {
		//#if MC >= 1.21.2
		target.resize(width, height);
		//#elif MC >= 1.14
		target.resize(width, height, Minecraft.ON_OSX);
		//#else
		target.resize(width, height);
		//#endif
	}

	/** The game's own post-chain sizes follow the window (not on 1.13, where the call is named differently). */
	private static void resizeRenderer(Minecraft mc, int width, int height) {
		//#if MC >= 1.14
		mc.gameRenderer.resize(width, height);
		//#endif
	}

	/** The window's GUI scale and the scaled size that follows from it (the window's pixel size is already set). */
	private static void setGuiScale(Window window, int scale) {
		//#if MC >= 1.14
		window.setGuiScale(scale);
		//#else
		com.arcticlauncher.mod.mixin.WindowSizeAccess access = (com.arcticlauncher.mod.mixin.WindowSizeAccess) (Object) window;
		double wide = (double) window.getWidth() / scale;
		double high = (double) window.getHeight() / scale;
		access.arctic$guiScale(scale);
		access.arctic$guiScaledWidth(wide > (int) wide ? (int) wide + 1 : (int) wide);
		access.arctic$guiScaledHeight(high > (int) high ? (int) high + 1 : (int) high);
		//#endif
	}

	private static int guiScale(Window window) {
		return (int) Math.round((double) window.getGuiScale());
	}

	@Override
	public void capture(int width, int height, boolean hideHud, Runnable renderFrame) throws Exception {
		Minecraft mc = Minecraft.getInstance();
		Window window = mc.getWindow();
		RenderTarget target = mainTarget(mc);
		int windowWidth = window.getWidth();
		int windowHeight = window.getHeight();
		int targetWidth = target.width;
		int targetHeight = target.height;
		int scale = guiScale(window);
		boolean hud = Compat.hudHidden();
		try {
			if (hideHud) {
				Compat.setHudHidden(true);
			}
			try {
				drainGlErrors();
				PanoramaRender.resizeWindow(mc, width, height);
				resizeTarget(target, width, height);
				resizeRenderer(mc, width, height);
				//#if MC < 1.21.2
				target.bindWrite(true);
				checkAllocation(true);
				//#else
				checkAllocation(false);
				//#endif
			} catch (Throwable e) {
				throw new HiresScreenshot.AllocationException("Could not make a " + width + "x" + height + " framebuffer", e); // i18n-ignore: log text
			}
			// The HUD keeps the proportions it has in the window.
			setGuiScale(window, Math.max(1, (int) Math.round(scale * (double) width / Math.max(1, windowWidth))));
			//#if MC < 1.21.2
			target.bindWrite(true);
			//#endif
			renderFrame.run();
			grab(mc, target, width, height);
		} finally {
			try {
				Compat.setHudHidden(hud);
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				PanoramaRender.resizeWindow(mc, windowWidth, windowHeight);
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				setGuiScale(window, scale);
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				resizeTarget(target, targetWidth, targetHeight);
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				resizeRenderer(mc, windowWidth, windowHeight);
			} catch (Throwable e) {
				e.printStackTrace();
			}
			//#if MC < 1.21.2
			try {
				target.bindWrite(true);
			} catch (Throwable e) {
				e.printStackTrace();
			}
			//#endif
		}
	}

	/** Reads the target back; the game writes the PNG on its I/O worker and reports with a chat line. */
	private static void grab(Minecraft mc, RenderTarget target, int width, int height) {
		java.util.function.Consumer<net.minecraft.network.chat.Component> done = message -> mc.execute(() -> {
			PanoramaHost.chat(message);
			HiresScreenshot.saved();
		});
		//#if MC >= 1.21.6
		net.minecraft.client.Screenshot.grab(mc.gameDirectory, null, target, 1, done);
		//#elif MC >= 1.17
		net.minecraft.client.Screenshot.grab(mc.gameDirectory, null, target, done);
		//#else
		net.minecraft.client.Screenshot.grab(mc.gameDirectory, null, width, height, target, done);
		//#endif
	}
}
