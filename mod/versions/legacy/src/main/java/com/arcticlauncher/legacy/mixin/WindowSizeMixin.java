package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyBorderless;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.MinecraftClient;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.DisplayMode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * "Start the game maximized". LWJGL 2 can't maximize: on macOS the window opens as big as the
 * screen less the menu bar and its own title bar; on Windows it opens borderless over the whole
 * screen ({@link LegacyBorderless}). (On Linux the launcher maximizes the window itself.)
 */
@Mixin(MinecraftClient.class)
abstract class WindowSizeMixin {
	/** The menu bar and the window's title bar together. */
	private static final int MAC_BARS = 60;

	@Shadow
	public int width;

	@Shadow
	public int height;

	@Shadow
	private int tempWidth;

	@Shadow
	private int tempHeight;

	@Shadow
	private boolean fullscreen;

	@Inject(method = "setDisplayBounds", at = @At("HEAD"))
	private void arctic$fillScreen(CallbackInfo ci) {
		if (!Boolean.getBoolean("arctic.maximized")) {
			return;
		}
		if (LegacyBorderless.active()) {
			// Also when starting in fullscreen: leaving F11 comes back to the borderless window.
			arctic$borderless();
			return;
		}
		if (!System.getProperty("os.name", "").startsWith("Mac")) {
			return;
		}
		DisplayMode desktop = Display.getDesktopDisplayMode();
		width = desktop.getWidth();
		height = Math.max(240, desktop.getHeight() - MAC_BARS);
	}

	@WrapOperation(method = "setPixelFormat", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/Display;setResizable(Z)V"))
	private void arctic$fixedBorderless(boolean resizable, Operation<Void> original) {
		original.call(LegacyBorderless.resizable(resizable));
	}

	/** Leaving F11: vanilla goes back to tempWidth x tempHeight, so make that the borderless window. */
	@Inject(method = "toggleFullscreen", at = @At("HEAD"))
	private void arctic$backToBorderless(CallbackInfo ci) {
		if (fullscreen && LegacyBorderless.active()) {
			arctic$borderless();
		}
	}

	private void arctic$borderless() {
		int[] size = LegacyBorderless.prepare(width, height);
		width = tempWidth = size[0];
		height = tempHeight = size[1];
	}
}
