package com.arcticlauncher.mod.mixin;

//#if MC >= 26.4
import com.arcticlauncher.mod.ArcticMod;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Logs the OpenGL renderer once when RenderPearl creates its OpenGL device (also when the Vulkan
 * backend fell back to OpenGL), so a log names the GPU and driver. The Vulkan backend never gets
 * here, so no OpenGL call is made for it.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlDevice")
abstract class GlRendererLogMixin {
	private static final java.util.concurrent.atomic.AtomicBoolean arctic$logged = new java.util.concurrent.atomic.AtomicBoolean();

	@Inject(method = "<init>", at = @At("TAIL"), require = 1)
	private void arctic$logRenderer(CallbackInfo ci) {
		if (!arctic$logged.compareAndSet(false, true)) {
			return;
		}
		try {
			// GL_VENDOR, GL_RENDERER, GL_VERSION: the device's context is current at the end of its constructor.
			String vendor = org.lwjgl.opengl.GL11C.glGetString(0x1F00);
			String renderer = org.lwjgl.opengl.GL11C.glGetString(0x1F01);
			String version = org.lwjgl.opengl.GL11C.glGetString(0x1F02);
			ArcticMod.LOG.info("[Arctic] OpenGL renderer: {} ({}), version: {}", arctic$clean(renderer), arctic$clean(vendor), arctic$clean(version));
		} catch (Throwable t) {
			// A log line must never cost the game its device.
		}
	}

	private static String arctic$clean(String value) {
		return value == null || value.isBlank() ? "unknown" : value.replaceAll("[\\p{Cntrl}]", " ").trim();
	}
}
//#endif
