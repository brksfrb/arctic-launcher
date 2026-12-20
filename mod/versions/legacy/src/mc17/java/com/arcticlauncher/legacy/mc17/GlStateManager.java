package com.arcticlauncher.legacy.mc17;

import com.mojang.blaze3d.platform.GLX;
import org.lwjgl.opengl.GL11;

/**
 * 1.8's GlStateManager for 1.7.10, which has none: the shared legacy sources call these names, and on 1.7.10
 * (where the game itself calls OpenGL directly, with no state cache to keep in step) each one is the plain
 * OpenGL call. build.gradle points the GlStateManager import here for MC < 1.8.
 */
public final class GlStateManager {
	private GlStateManager() {
	}

	public static void pushMatrix() {
		GL11.glPushMatrix();
	}

	public static void popMatrix() {
		GL11.glPopMatrix();
	}

	public static void loadIdentity() {
		GL11.glLoadIdentity();
	}

	public static void matrixMode(int mode) {
		GL11.glMatrixMode(mode);
	}

	public static void ortho(double left, double right, double bottom, double top, double near, double far) {
		GL11.glOrtho(left, right, bottom, top, near, far);
	}

	public static void viewport(int x, int y, int width, int height) {
		GL11.glViewport(x, y, width, height);
	}

	public static void translate(float x, float y, float z) {
		GL11.glTranslatef(x, y, z);
	}

	public static void translate(double x, double y, double z) {
		GL11.glTranslated(x, y, z);
	}

	public static void rotate(float angle, float x, float y, float z) {
		GL11.glRotatef(angle, x, y, z);
	}

	public static void scale(float x, float y, float z) {
		GL11.glScalef(x, y, z);
	}

	public static void scale(double x, double y, double z) {
		GL11.glScaled(x, y, z);
	}

	public static void color(float red, float green, float blue, float alpha) {
		GL11.glColor4f(red, green, blue, alpha);
	}

	public static void color(float red, float green, float blue) {
		GL11.glColor4f(red, green, blue, 1f);
	}

	public static void colorMask(boolean red, boolean green, boolean blue, boolean alpha) {
		GL11.glColorMask(red, green, blue, alpha);
	}

	public static void depthMask(boolean on) {
		GL11.glDepthMask(on);
	}

	public static void bindTexture(int texture) {
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
	}

	public static void blendFunc(int src, int dst) {
		GL11.glBlendFunc(src, dst);
	}

	public static void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
		GLX.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
	}

	public static void cullFace(int mode) {
		GL11.glCullFace(mode);
	}

	public static void enableBlend() {
		GL11.glEnable(GL11.GL_BLEND);
	}

	public static void disableBlend() {
		GL11.glDisable(GL11.GL_BLEND);
	}

	public static void enableTexture() {
		GL11.glEnable(GL11.GL_TEXTURE_2D);
	}

	public static void disableTexture() {
		GL11.glDisable(GL11.GL_TEXTURE_2D);
	}

	public static void enableLighting() {
		GL11.glEnable(GL11.GL_LIGHTING);
	}

	public static void disableLighting() {
		GL11.glDisable(GL11.GL_LIGHTING);
	}

	public static void enableFog() {
		GL11.glEnable(GL11.GL_FOG);
	}

	public static void disableFog() {
		GL11.glDisable(GL11.GL_FOG);
	}

	public static void enableDepthTest() {
		GL11.glEnable(GL11.GL_DEPTH_TEST);
	}

	public static void disableDepthTest() {
		GL11.glDisable(GL11.GL_DEPTH_TEST);
	}

	public static void enableCull() {
		GL11.glEnable(GL11.GL_CULL_FACE);
	}

	public static void disableCull() {
		GL11.glDisable(GL11.GL_CULL_FACE);
	}

	public static void enableAlphaTest() {
		GL11.glEnable(GL11.GL_ALPHA_TEST);
	}

	public static void disableAlphaTest() {
		GL11.glDisable(GL11.GL_ALPHA_TEST);
	}

	public static void enableRescaleNormal() {
		GL11.glEnable(0x803A); // GL12.GL_RESCALE_NORMAL
	}

	public static void disableRescaleNormal() {
		GL11.glDisable(0x803A);
	}
}
