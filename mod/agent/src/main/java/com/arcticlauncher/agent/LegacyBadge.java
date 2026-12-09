package com.arcticlauncher.agent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * 1.8.9-1.12.2: draws the badge picture where the font renderer is about to draw an Arctic player's
 * name, as the client's legacy {@code drawBadge} does: a textured square at the text's top left (name
 * tags 8 units, the player list 9 units, one unit higher), in the text's opacity, no shadow. The
 * picture is the client's master, Lanczos-downscaled to the square's size on screen in the player
 * list and mipmapped for name tags (any distance).
 *
 * <p>Plain OpenGL through LWJGL 2 by reflection (the agent links against no game code). Everything it
 * changes (bound texture, colour, blending, unpack state) is read first and put back, so the game's
 * cached GL state stays right. Any failure turns the badge off for good: names are drawn without it.
 */
class LegacyBadge {
	private static final int GL_TEXTURE_2D = 0x0DE1;
	private static final int GL_TEXTURE_BINDING_2D = 0x8069;
	private static final int GL_CURRENT_COLOR = 0x0B00;
	private static final int GL_BLEND = 0x0BE2;
	private static final int GL_BLEND_SRC_RGB = 0x80C9;
	private static final int GL_BLEND_DST_RGB = 0x80C8;
	private static final int GL_BLEND_SRC_ALPHA = 0x80CB;
	private static final int GL_BLEND_DST_ALPHA = 0x80CA;
	private static final int GL_SRC_ALPHA = 0x0302;
	private static final int GL_ONE_MINUS_SRC_ALPHA = 0x0303;
	private static final int GL_ONE = 1;
	private static final int GL_MODELVIEW_MATRIX = 0x0BA6;
	private static final int GL_PROJECTION_MATRIX = 0x0BA7;
	private static final int GL_VIEWPORT = 0x0BA2;
	private static final int GL_QUADS = 7;
	private static final int GL_RGBA = 0x1908;
	private static final int GL_UNSIGNED_BYTE = 0x1401;
	private static final int GL_TEXTURE_MIN_FILTER = 0x2801;
	private static final int GL_TEXTURE_MAG_FILTER = 0x2800;
	private static final int GL_TEXTURE_WRAP_S = 0x2802;
	private static final int GL_TEXTURE_WRAP_T = 0x2803;
	private static final int GL_TEXTURE_MAX_LEVEL = 0x813D;
	private static final int GL_CLAMP_TO_EDGE = 0x812F;
	private static final int GL_LINEAR = 0x2601;
	private static final int GL_LINEAR_MIPMAP_LINEAR = 0x2703;
	private static final int GL_UNPACK_ROW_LENGTH = 0x0CF2;
	private static final int GL_UNPACK_SKIP_ROWS = 0x0CF3;
	private static final int GL_UNPACK_SKIP_PIXELS = 0x0CF4;
	private static final int GL_UNPACK_ALIGNMENT = 0x0CF5;
	/** At most this many player list sizes are kept (GUI scales, resized windows). */
	private static final int MAX_TEXTURES = 48;

	private boolean tried;
	private volatile String off;
	private MethodHandle getFloat, getInteger, isEnabled, enable, disable, bindTexture, genTextures, texParameteri, texImage2D,
			pixelStorei, color4f, begin, end, texCoord2f, vertex3f, blendFuncSeparate;
	private final FloatBuffer matrix = direct(16);
	private final FloatBuffer projection = direct(16);
	private final FloatBuffer color = direct(16);
	private final ByteBuffer viewportBytes = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
	private final Map<Long, Integer> textures = new HashMap<Long, Integer>();

	/** Whether the badge can be drawn (true until something failed). */
	boolean usable() {
		return off == null;
	}

	String why() {
		return off;
	}

	/** Whether text is being drawn in the world (perspective: name tags) rather than on a screen. */
	boolean world() {
		if (!ready()) {
			return false;
		}
		try {
			getFloat.invokeExact(GL_PROJECTION_MATRIX, (FloatBuffer) clear(projection));
			return projection.get(11) != 0f;
		} catch (Throwable t) {
			fail("reading the projection: " + t);
			return false;
		}
	}

	/** Draws a badge variant with its top left at the text origin {@code (x, y)}; the caller moves the text by {@link BadgeArt#advance}. */
	void draw(int variant, float x, float y, int argb, boolean tab) {
		if (!ready()) {
			return;
		}
		boolean bound = false;
		int texture = 0;
		float[] was = null;
		boolean blend = false;
		int[] blendFunc = null;
		try {
			if (!(boolean) isEnabled.invokeExact(GL_TEXTURE_2D)) {
				return;
			}
			int size = BadgeArt.size(tab);
			float top = tab ? y - 1 : y;
			int pixels = tab ? Math.max(1, Math.min(128, Math.round(size * pixelsPerUnit(x, y)))) : 0;
			texture = (int) getInteger.invokeExact(GL_TEXTURE_BINDING_2D);
			getFloat.invokeExact(GL_CURRENT_COLOR, (FloatBuffer) clear(color));
			was = new float[] {color.get(0), color.get(1), color.get(2), color.get(3)};
			blend = (boolean) isEnabled.invokeExact(GL_BLEND);
			blendFunc = new int[] {(int) getInteger.invokeExact(GL_BLEND_SRC_RGB), (int) getInteger.invokeExact(GL_BLEND_DST_RGB),
					(int) getInteger.invokeExact(GL_BLEND_SRC_ALPHA), (int) getInteger.invokeExact(GL_BLEND_DST_ALPHA)};
			bound = true;
			int id = texture(variant, pixels);
			bindTexture.invokeExact(GL_TEXTURE_2D, id);
			if (!blend) {
				enable.invokeExact(GL_BLEND);
			}
			blendFuncSeparate.invokeExact(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
			int alpha = argb >>> 24;
			// The font renderer draws text with almost no alpha opaque.
			color4f.invokeExact(1f, 1f, 1f, (argb & 0xFC000000) == 0 ? 1f : alpha / 255f);
			begin.invokeExact(GL_QUADS);
			texCoord2f.invokeExact(0f, 0f);
			vertex3f.invokeExact(x, top, 0f);
			texCoord2f.invokeExact(0f, 1f);
			vertex3f.invokeExact(x, top + size, 0f);
			texCoord2f.invokeExact(1f, 1f);
			vertex3f.invokeExact(x + size, top + size, 0f);
			texCoord2f.invokeExact(1f, 0f);
			vertex3f.invokeExact(x + size, top, 0f);
			end.invokeExact();
		} catch (Throwable t) {
			fail("drawing: " + t);
		} finally {
			if (bound) {
				try {
					bindTexture.invokeExact(GL_TEXTURE_2D, texture);
					color4f.invokeExact(was[0], was[1], was[2], was[3]);
					blendFuncSeparate.invokeExact(blendFunc[0], blendFunc[1], blendFunc[2], blendFunc[3]);
					if (!blend) {
						disable.invokeExact(GL_BLEND);
					}
				} catch (Throwable t) {
					fail("restoring GL state: " + t);
				}
			}
		}
	}

	/** Screen pixels per text unit at the text origin (model-view, projection and viewport). */
	private float pixelsPerUnit(float x, float y) throws Throwable {
		getFloat.invokeExact(GL_MODELVIEW_MATRIX, (FloatBuffer) clear(matrix));
		getFloat.invokeExact(GL_PROJECTION_MATRIX, (FloatBuffer) clear(projection));
		viewportBytes.clear();
		getInteger4(viewportBytes);
		float[] mv = new float[16];
		float[] p = new float[16];
		for (int i = 0; i < 16; i++) {
			mv[i] = matrix.get(i);
			p[i] = projection.get(i);
		}
		return projected(mult(p, mv), x, y, viewportBytes.getInt(8), viewportBytes.getInt(12));
	}

	/** Column-major 4x4 product a * b. */
	static float[] mult(float[] a, float[] b) {
		float[] out = new float[16];
		for (int c = 0; c < 4; c++) {
			for (int r = 0; r < 4; r++) {
				float s = 0;
				for (int k = 0; k < 4; k++) {
					s += a[k * 4 + r] * b[c * 4 + k];
				}
				out[c * 4 + r] = s;
			}
		}
		return out;
	}

	/** How many viewport pixels one unit right of {@code (x, y)} spans under the clip transform {@code m}. */
	static float projected(float[] m, float x, float y, int width, int height) {
		float[] a = clip(m, x, y);
		float[] b = clip(m, x + 1, y);
		if (a[3] == 0 || b[3] == 0) {
			return 1;
		}
		float dx = (b[0] / b[3] - a[0] / a[3]) * width / 2f;
		float dy = (b[1] / b[3] - a[1] / a[3]) * height / 2f;
		float px = (float) Math.sqrt(dx * dx + dy * dy);
		return px > 0 && !Float.isInfinite(px) ? px : 1;
	}

	private static float[] clip(float[] m, float x, float y) {
		return new float[] {m[0] * x + m[4] * y + m[12], m[1] * x + m[5] * y + m[13], m[2] * x + m[6] * y + m[14], m[3] * x + m[7] * y + m[15]};
	}

	/** The texture of a variant: {@code pixels} square (player list), or mipmapped (0, name tags). */
	private int texture(int variant, int pixels) throws Throwable {
		long key = (long) variant << 32 | pixels;
		Integer known = textures.get(key);
		if (known != null) {
			return known;
		}
		if (textures.size() >= MAX_TEXTURES && pixels != 0) {
			// Unusual numbers of sizes: the mipmapped picture serves them all.
			return texture(variant, 0);
		}
		int id = (int) genTextures.invokeExact();
		bindTexture.invokeExact(GL_TEXTURE_2D, id);
		int[] unpack = {(int) getInteger.invokeExact(GL_UNPACK_ROW_LENGTH), (int) getInteger.invokeExact(GL_UNPACK_SKIP_ROWS),
				(int) getInteger.invokeExact(GL_UNPACK_SKIP_PIXELS), (int) getInteger.invokeExact(GL_UNPACK_ALIGNMENT)};
		pixelStorei.invokeExact(GL_UNPACK_ROW_LENGTH, 0);
		pixelStorei.invokeExact(GL_UNPACK_SKIP_ROWS, 0);
		pixelStorei.invokeExact(GL_UNPACK_SKIP_PIXELS, 0);
		pixelStorei.invokeExact(GL_UNPACK_ALIGNMENT, 4);
		try {
			int[] master = BadgeArt.master(variant);
			if (pixels > 0) {
				upload(0, BadgeArt.downscale(master, BadgeArt.MASTER, pixels), pixels);
				texParameteri.invokeExact(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
				texParameteri.invokeExact(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
			} else {
				int level = 0;
				for (int side = BadgeArt.MASTER; side >= 1; side /= 2) {
					upload(level++, BadgeArt.downscale(master, BadgeArt.MASTER, side), side);
				}
				texParameteri.invokeExact(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, level - 1);
				texParameteri.invokeExact(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
			}
			texParameteri.invokeExact(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
			texParameteri.invokeExact(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
			texParameteri.invokeExact(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
		} finally {
			pixelStorei.invokeExact(GL_UNPACK_ROW_LENGTH, unpack[0]);
			pixelStorei.invokeExact(GL_UNPACK_SKIP_ROWS, unpack[1]);
			pixelStorei.invokeExact(GL_UNPACK_SKIP_PIXELS, unpack[2]);
			pixelStorei.invokeExact(GL_UNPACK_ALIGNMENT, unpack[3]);
		}
		textures.put(key, id);
		return id;
	}

	private void upload(int level, int[] argb, int side) throws Throwable {
		ByteBuffer rgba = ByteBuffer.allocateDirect(side * side * 4).order(ByteOrder.nativeOrder());
		for (int p : argb) {
			rgba.put((byte) (p >>> 16)).put((byte) (p >>> 8)).put((byte) p).put((byte) (p >>> 24));
		}
		rgba.flip();
		texImage2D.invokeExact(GL_TEXTURE_2D, level, GL_RGBA, side, side, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
	}

	private void getInteger4(ByteBuffer out) throws Throwable {
		getIntegerBuffer.invokeExact(GL_VIEWPORT, out.asIntBuffer());
	}

	private MethodHandle getIntegerBuffer;

	/** Finds LWJGL 2's GL classes the game uses, once; false (and off) when they aren't there. */
	private boolean ready() {
		if (off != null) {
			return false;
		}
		if (tried) {
			return true;
		}
		tried = true;
		try {
			ClassLoader loader = Thread.currentThread().getContextClassLoader();
			Class<?> gl11 = gl("org.lwjgl.opengl.GL11", loader);
			Class<?> gl14 = gl("org.lwjgl.opengl.GL14", loader);
			MethodHandles.Lookup l = MethodHandles.publicLookup();
			getFloat = l.findStatic(gl11, "glGetFloat", MethodType.methodType(void.class, int.class, FloatBuffer.class));
			getInteger = l.findStatic(gl11, "glGetInteger", MethodType.methodType(int.class, int.class));
			getIntegerBuffer = l.findStatic(gl11, "glGetInteger", MethodType.methodType(void.class, int.class, java.nio.IntBuffer.class));
			isEnabled = l.findStatic(gl11, "glIsEnabled", MethodType.methodType(boolean.class, int.class));
			enable = l.findStatic(gl11, "glEnable", MethodType.methodType(void.class, int.class));
			disable = l.findStatic(gl11, "glDisable", MethodType.methodType(void.class, int.class));
			bindTexture = l.findStatic(gl11, "glBindTexture", MethodType.methodType(void.class, int.class, int.class));
			genTextures = l.findStatic(gl11, "glGenTextures", MethodType.methodType(int.class));
			texParameteri = l.findStatic(gl11, "glTexParameteri", MethodType.methodType(void.class, int.class, int.class, int.class));
			texImage2D = l.findStatic(gl11, "glTexImage2D", MethodType.methodType(void.class, int.class, int.class, int.class, int.class,
					int.class, int.class, int.class, int.class, ByteBuffer.class));
			pixelStorei = l.findStatic(gl11, "glPixelStorei", MethodType.methodType(void.class, int.class, int.class));
			color4f = l.findStatic(gl11, "glColor4f", MethodType.methodType(void.class, float.class, float.class, float.class, float.class));
			begin = l.findStatic(gl11, "glBegin", MethodType.methodType(void.class, int.class));
			end = l.findStatic(gl11, "glEnd", MethodType.methodType(void.class));
			texCoord2f = l.findStatic(gl11, "glTexCoord2f", MethodType.methodType(void.class, float.class, float.class));
			vertex3f = l.findStatic(gl11, "glVertex3f", MethodType.methodType(void.class, float.class, float.class, float.class));
			blendFuncSeparate = l.findStatic(gl14, "glBlendFuncSeparate",
					MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
			BadgeArt.master(0);
			return true;
		} catch (Throwable t) {
			fail("no LWJGL 2 OpenGL or badge picture (" + t + ")");
			return false;
		}
	}

	private static Class<?> gl(String name, ClassLoader loader) throws ClassNotFoundException {
		if (loader != null) {
			try {
				return Class.forName(name, false, loader);
			} catch (ClassNotFoundException e) {
				// The system class path, where vanilla and LaunchWrapper have LWJGL.
			}
		}
		return Class.forName(name, false, ClassLoader.getSystemClassLoader());
	}

	private static FloatBuffer direct(int floats) {
		return ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
	}

	private static java.nio.Buffer clear(FloatBuffer b) {
		b.clear();
		return b;
	}

	private void fail(String why) {
		if (off == null) {
			off = why;
			Log.info("badge off: " + why + "; names show without it");
		}
	}
}
