package com.arcticlauncher.agent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.io.IOException;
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
	private static final int GL_BLEND = 0x0BE2;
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
	private static final int GL_CURRENT_BIT = 0x1;
	private static final int GL_ENABLE_BIT = 0x2000;
	private static final int GL_COLOR_BUFFER_BIT = 0x4000;
	private static final int GL_UNPACK_ROW_LENGTH = 0x0CF2;
	private static final int GL_UNPACK_SKIP_ROWS = 0x0CF3;
	private static final int GL_UNPACK_SKIP_PIXELS = 0x0CF4;
	private static final int GL_UNPACK_ALIGNMENT = 0x0CF5;
	/** At most this many player list sizes are kept (GUI scales, resized windows). */
	private static final int MAX_TEXTURES = 48;

	private boolean tried;
	private volatile String off;
	private MethodHandle getFloat, getInteger, isEnabled, enable, disable, bindTexture, genTextures, texParameteri, texImage2D,
			pixelStorei, color4f, begin, end, texCoord2f, vertex3f, blendFuncSeparate, pushAttrib, popAttrib;
	private final FloatBuffer matrix = direct(16);
	private final FloatBuffer projection = direct(16);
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
		boolean pushed = false;
		int texture = 0;
		try {
			if (!(boolean) isEnabled.invokeExact(GL_TEXTURE_2D)) {
				return;
			}
			int size = BadgeArt.size(tab);
			float top = tab ? y - 1 : y;
			int pixels = tab ? Math.max(1, Math.min(128, Math.round(size * pixelsPerUnit(x, y)))) : 0;
			texture = (int) getInteger.invokeExact(GL_TEXTURE_BINDING_2D);
			bound = true;
			int id = texture(variant, pixels);
			// Colour, current texture coordinate, blending and every enable flag come back with one pop.
			pushAttrib.invokeExact(GL_CURRENT_BIT | GL_COLOR_BUFFER_BIT | GL_ENABLE_BIT);
			pushed = true;
			bindTexture.invokeExact(GL_TEXTURE_2D, id);
			enable.invokeExact(GL_BLEND);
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
			try {
				if (pushed) {
					popAttrib.invokeExact();
				}
				if (bound) {
					bindTexture.invokeExact(GL_TEXTURE_2D, texture);
				}
			} catch (Throwable t) {
				fail("restoring GL state: " + t);
			}
		}
	}

	private final float[] mv = new float[16];
	private final float[] proj = new float[16];
	private final float[] clipMatrix = new float[16];

	/** Screen pixels per text unit at the text origin (model-view, projection and viewport). */
	private float pixelsPerUnit(float x, float y) throws Throwable {
		getFloat.invokeExact(GL_MODELVIEW_MATRIX, (FloatBuffer) clear(matrix));
		getFloat.invokeExact(GL_PROJECTION_MATRIX, (FloatBuffer) clear(projection));
		viewportBytes.clear();
		getInteger4(viewportBytes);
		for (int i = 0; i < 16; i++) {
			mv[i] = matrix.get(i);
			proj[i] = projection.get(i);
		}
		mult(proj, mv, clipMatrix);
		return projected(clipMatrix, x, y, viewportBytes.getInt(8), viewportBytes.getInt(12));
	}

	/** Column-major 4x4 product a * b. */
	static float[] mult(float[] a, float[] b) {
		float[] out = new float[16];
		mult(a, b, out);
		return out;
	}

	static void mult(float[] a, float[] b, float[] out) {
		for (int c = 0; c < 4; c++) {
			for (int r = 0; r < 4; r++) {
				float s = 0;
				for (int k = 0; k < 4; k++) {
					s += a[k * 4 + r] * b[c * 4 + k];
				}
				out[c * 4 + r] = s;
			}
		}
	}

	/** How many viewport pixels one unit right of {@code (x, y)} spans under the clip transform {@code m}. */
	static float projected(float[] m, float x, float y, int width, int height) {
		float aw = m[3] * x + m[7] * y + m[15];
		float bw = m[3] * (x + 1) + m[7] * y + m[15];
		if (aw == 0 || bw == 0) {
			return 1;
		}
		float ax = (m[0] * x + m[4] * y + m[12]) / aw;
		float ay = (m[1] * x + m[5] * y + m[13]) / aw;
		float bx = (m[0] * (x + 1) + m[4] * y + m[12]) / bw;
		float by = (m[1] * (x + 1) + m[5] * y + m[13]) / bw;
		float dx = (bx - ax) * width / 2f;
		float dy = (by - ay) * height / 2f;
		float px = (float) Math.sqrt(dx * dx + dy * dy);
		return px > 0 && !Float.isInfinite(px) ? px : 1;
	}

	private static final Map<Integer, int[][]> CHAINS = new java.util.concurrent.ConcurrentHashMap<Integer, int[][]>();
	private static final java.util.Set<Integer> WARMING = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Integer, Boolean>());

	/** The mipmap pictures of a variant, from 256 down to 1 (computed once, usually by {@link #warm} off the render thread). */
	private static int[][] chain(int variant) throws IOException {
		int[][] known = CHAINS.get(variant);
		if (known == null) {
			int[] master = BadgeArt.master(variant);
			int levels = 0;
			for (int side = BadgeArt.MASTER; side >= 1; side /= 2) {
				levels++;
			}
			known = new int[levels][];
			int level = 0;
			for (int side = BadgeArt.MASTER; side >= 1; side /= 2) {
				known[level++] = BadgeArt.downscale(master, BadgeArt.MASTER, side);
			}
			CHAINS.put(variant, known);
		}
		return known;
	}

	/** Decodes the picture and builds the name tag mipmaps of a variant on a background thread, once, so the first draw doesn't. */
	void warm(final int variant) {
		if (off != null || !WARMING.add(variant)) {
			return;
		}
		Thread t = new Thread("ArcticAgent badge warm-up") {
			@Override
			public void run() {
				try {
					chain(variant);
				} catch (Throwable e) {
					// The render thread finds out (and turns the badge off) when it draws.
				}
			}
		};
		t.setDaemon(true);
		t.start();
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
				for (int[] picture : chain(variant)) {
					upload(level, picture, BadgeArt.MASTER >> level);
					level++;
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
			pushAttrib = l.findStatic(gl11, "glPushAttrib", MethodType.methodType(void.class, int.class));
			popAttrib = l.findStatic(gl11, "glPopAttrib", MethodType.methodType(void.class));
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
