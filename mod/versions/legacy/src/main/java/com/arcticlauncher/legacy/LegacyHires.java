package com.arcticlauncher.legacy;

import com.arcticlauncher.client.feature.HiresScreenshot;
import com.arcticlauncher.legacy.mixin.MinecraftClientFramebufferAccess;
import com.mojang.blaze3d.platform.GLX;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.util.ScreenshotUtils;
import net.minecraft.text.LiteralText;
import net.minecraft.text.Text;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * High-res screenshots on 1.7.10 to 1.12.2: one extra frame (see HiresFrameLegacyMixin) is drawn into a framebuffer of
 * its own at the enlarged size, with the window size and GUI scale the game reads for its layout changed for that
 * frame only; the window's own framebuffer is never resized. The pixels are read back and handed to
 * {@link LegacyScreenshots}, whose PNG encoding runs off the render thread. All changed state is restored in a finally block.
 */
final class LegacyHires implements HiresScreenshot.Backend {
	static final LegacyHires INSTANCE = new LegacyHires();

	private static final int GL_OUT_OF_MEMORY = 0x0505;
	private static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;

	private LegacyHires() {}

	@Override
	public int maxTextureSize() {
		try {
			int max = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
			java.nio.IntBuffer viewport = BufferUtils.createIntBuffer(16);
			GL11.glGetInteger(GL11.GL_MAX_VIEWPORT_DIMS, viewport);
			for (int i = 0; i < 2; i++) {
				if (viewport.get(i) > 0) {
					max = Math.min(max, viewport.get(i));
				}
			}
			return max;
		} catch (Throwable e) {
			return 0;
		}
	}

	/** The vanilla screenshot writer keeps static pixel buffers as big as the largest shot ever taken: 4K stays near 130 MB, 8K would hold 260 MB. */
	@Override
	public int edgeCap() {
		return 3840;
	}

	@Override
	public int windowWidth() {
		return MinecraftClient.getInstance().width;
	}

	@Override
	public int windowHeight() {
		return MinecraftClient.getInstance().height;
	}

	/** OptiFine's shader packs keep render targets of their own, sized from the window. */
	@Override
	public boolean shaderPackActive() {
		for (String name : new String[] {"net.optifine.shaders.Shaders", "shadersmod.client.Shaders"}) {
			try {
				Object pack = Class.forName(name).getField("currentShaderName").get(null);
				return pack != null && !"OFF".equals(pack) && !"(internal)".equals(pack); // i18n-ignore: OptiFine's own names
			} catch (Throwable ignored) {
				// not this OptiFine generation, or no OptiFine
			}
		}
		return false;
	}

	@Override
	public boolean ready() {
		MinecraftClient mc = MinecraftClient.getInstance();
		return mc.world != null && mc.player != null && mc.currentScreen == null && GLX.supportsFbo() && mc.getFramebuffer() != null;
	}

	@Override
	public void chat(String message) {
		MinecraftClient.getInstance().inGameHud.getChatHud().addMessage(new LiteralText(message));
	}

	@Override
	public void capture(int width, int height, boolean hideHud, Runnable renderFrame) throws Exception {
		MinecraftClient mc = MinecraftClient.getInstance();
		int windowWidth = mc.width;
		int windowHeight = mc.height;
		boolean hud = mc.options.hudHidden;
		int guiScale = mc.options.guiScale;
		Framebuffer target = null;
		Framebuffer window = mc.getFramebuffer();
		boolean swapped = false;
		try {
			// Make the enlarged framebuffer first: when it can't be had nothing else has been touched yet.
			while (GL11.glGetError() != GL11.GL_NO_ERROR) {
				// clear errors left by others, so ours is ours
			}
			try {
				// A tiny one first, then resized: if the big allocation fails half way, the object is still here to delete.
				target = new Framebuffer(1, 1, true);
				target.resize(width, height);
				target.bind(true);
				int error = GL11.glGetError();
				if (error == GL_OUT_OF_MEMORY || !complete()) {
					throw new IllegalStateException("framebuffer incomplete (GL error " + error + ")");
				}
			} catch (Throwable e) {
				throw new HiresScreenshot.AllocationException("Could not make a " + width + "x" + height + " framebuffer", e); // i18n-ignore: log text
			}
			if (hideHud) {
				mc.options.hudHidden = true;
			}
			// A fixed GUI scale keeps the proportions it has in the window; automatic (0) fits the new size by itself.
			if (guiScale > 0) {
				mc.options.guiScale = Math.max(1, (int) Math.round(guiScale * (double) width / Math.max(1, windowWidth)));
			}
			mc.width = width;
			mc.height = height;
			// Passes that bind the game's framebuffer again mid-frame (outlines, post effects) must land in ours too.
			((MinecraftClientFramebufferAccess) mc).arctic$setFramebuffer(target);
			swapped = true;
			target.bind(true);
			renderFrame.run();
			final Framebuffer shot = target;
			final int w = width;
			final int h = height;
			// Off the render thread: the capture detaches the pixels, the writer encodes and publishes them.
			Text message = LegacyScreenshots.capture(() -> save(mc, w, h, shot));
			LegacyScreenshots.message(message, saved -> mc.submit(() -> {
				mc.inGameHud.getChatHud().addMessage(saved);
				HiresScreenshot.saved();
			}));
		} finally {
			mc.width = windowWidth;
			mc.height = windowHeight;
			try {
				mc.options.guiScale = guiScale;
				mc.options.hudHidden = hud;
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				if (swapped) {
					((MinecraftClientFramebufferAccess) mc).arctic$setFramebuffer(window);
				}
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				if (target != null) {
					target.delete();
				}
			} catch (Throwable e) {
				e.printStackTrace();
			}
			try {
				window.bind(true);
			} catch (Throwable e) {
				e.printStackTrace();
			}
		}
	}

	private static boolean complete() {
		try {
			if (org.lwjgl.opengl.GLContext.getCapabilities().OpenGL30) {
				return org.lwjgl.opengl.GL30.glCheckFramebufferStatus(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
			}
			if (org.lwjgl.opengl.GLContext.getCapabilities().GL_EXT_framebuffer_object) {
				return org.lwjgl.opengl.EXTFramebufferObject.glCheckFramebufferStatusEXT(org.lwjgl.opengl.EXTFramebufferObject.GL_FRAMEBUFFER_EXT)
						== GL_FRAMEBUFFER_COMPLETE;
			}
		} catch (Throwable ignored) {
			// treated as unknown, which the GL error check above already covered
		}
		return true;
	}

	private static Text save(MinecraftClient mc, int width, int height, Framebuffer framebuffer) {
		return ScreenshotUtils.saveScreenshot(mc.runDirectory, width, height, framebuffer);
	}
}
