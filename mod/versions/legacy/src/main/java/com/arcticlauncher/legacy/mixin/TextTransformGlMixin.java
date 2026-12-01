package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacySmoothFont;
import com.mojang.blaze3d.platform.GlStateManager;
import java.nio.FloatBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The smooth font's transform follows the game's matrix calls (see TextTransform), so drawing a string no
 * longer reads the matrices back from the driver.
 */
@Mixin(GlStateManager.class)
abstract class TextTransformGlMixin {
	@Inject(method = "matrixMode", at = @At("HEAD"))
	private static void arctic$mode(int mode, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.matrixMode(mode);
	}

	@Inject(method = "loadIdentity", at = @At("HEAD"))
	private static void arctic$identity(CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.loadIdentity();
	}

	@Inject(method = "pushMatrix", at = @At("HEAD"))
	private static void arctic$push(CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.push();
	}

	@Inject(method = "popMatrix", at = @At("HEAD"))
	private static void arctic$pop(CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.pop();
	}

	@Inject(method = "ortho", at = @At("HEAD"))
	private static void arctic$ortho(double l, double r, double b, double t, double n, double f, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.ortho();
	}

	@Inject(method = "rotate(FFFF)V", at = @At("HEAD"))
	private static void arctic$rotate(float angle, float x, float y, float z, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.rotate(angle, x, y, z);
	}

	@Inject(method = "scale(FFF)V", at = @At("HEAD"))
	private static void arctic$scale(float x, float y, float z, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.scale(x, y, z);
	}

	@Inject(method = "scale(DDD)V", at = @At("HEAD"))
	private static void arctic$scaleD(double x, double y, double z, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.scale(x, y, z);
	}

	@Inject(method = "translate(FFF)V", at = @At("HEAD"))
	private static void arctic$translate(float x, float y, float z, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.translate(x, y, z);
	}

	@Inject(method = "translate(DDD)V", at = @At("HEAD"))
	private static void arctic$translateD(double x, double y, double z, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.translate(x, y, z);
	}

	@Inject(method = "multiMatrix", at = @At("HEAD"))
	private static void arctic$multiply(FloatBuffer matrix, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.multiply(matrix);
	}

	@Inject(method = "viewport", at = @At("HEAD"))
	private static void arctic$viewport(int x, int y, int width, int height, CallbackInfo ci) {
		LegacySmoothFont.TRANSFORM.viewport(width, height);
	}
}
