package com.arcticlauncher.mod;

//#if MC >= 1.20.5
import org.lwjgl.util.freetype.FT_Face;
import org.lwjgl.util.freetype.FT_GlyphSlot;
import org.lwjgl.util.freetype.FreeType;

/**
 * The smooth font's weight on FreeType (1.20.5+): at GUI sizes Inter's regular stems are about 1.5
 * pixels, one bright and one grey column, which reads thin. Glyphs are loaded with a slightly
 * heavier outline, the same for measuring and drawing so sizes agree (FontHintingMixin,
 * FontBitmapHintingMixin).
 */
public final class FontWeight {
	private static final int FT_LOAD_RENDER = 1 << 2;
	private static final int FT_LOAD_NO_BITMAP = 1 << 3;
	private static final int FT_LOAD_BITMAP_METRICS_ONLY = 1 << 22;
	private static final int FT_RENDER_MODE_NORMAL = 0;
	/** Extra stem weight in 1/64 pixel: sideways a little over a third of a pixel, a little upward. */
	private static final long EMBOLDEN_X = 24;
	private static final long EMBOLDEN_Y = 8;
	/** The smooth font's size in GUI pixels (its em). */
	private static final float FONT_SIZE = 8.5f;

	/** FT_Load_Glyph, as the game calls it. */
	public interface GlyphLoader {
		int load(FT_Face face, int glyph, int flags);
	}

	private FontWeight() {}

	/**
	 * What a face was loaded with, fixed at its first glyph. Glyphs are measured when the font is
	 * built and drawn later (and a reload builds a new font while the old one is still drawn), so
	 * a setting that changed in between (smooth edges, the GUI scale, the pack) must not change a
	 * glyph's size: the game refuses a bitmap whose size differs from the one it measured.
	 */
	private record Mode(boolean on, int scale, boolean sharp, long ppem) {}

	private static final int MAX_MODES = 64;
	private static final java.util.Map<Long, Mode> MODES = new java.util.concurrent.ConcurrentHashMap<>();

	private static Mode modeOf(FT_Face face) {
		long ppem = face.size() == null ? 0 : face.size().metrics().x_ppem();
		Mode known = MODES.get(face.address());
		if (known != null && known.ppem() == ppem) {
			return known;
		}
		//#if MC >= 26.1
		boolean on = ArcticPacks.smoothFontOn();
		int scale = ArcticPacks.loadedOversample();
		//#else
		boolean on = SmoothFont.on();
		int scale = SmoothFont.loadedScale();
		//#endif
		boolean sharp = !com.arcticlauncher.client.ArcticClient.config().fontAntialias;
		Mode now = new Mode(on, scale, sharp, ppem);
		if (MODES.size() >= MAX_MODES) {
			MODES.clear();
		}
		MODES.put(face.address(), now);
		return now;
	}

	public static int loadGlyph(FT_Face face, int glyph, int flags, GlyphLoader original) {
		Mode mode = modeOf(face);
		return loadGlyph(face, glyph, flags, original, mode.on(), mode.scale(), mode.sharp());
	}

	static int loadGlyph(FT_Face face, int glyph, int flags, GlyphLoader original, boolean smooth, int scale, boolean sharp) {
		if (smooth) {
			flags = (flags & ~FT_LOAD_RENDER & ~FT_LOAD_BITMAP_METRICS_ONLY) | FT_LOAD_NO_BITMAP;
		}
		// FreeType can ignore NO_HINTING on faces marked tricky unless NO_AUTOHINT is set too.
		int load = (flags & ~FreeType.FT_LOAD_FORCE_AUTOHINT) | FreeType.FT_LOAD_NO_HINTING | FreeType.FT_LOAD_NO_AUTOHINT;
		int error = original.load(face, glyph, load);
		if (error == 0) {
			wholePixelAdvance(face.glyph());
		}
		if (error != 0 || !smooth) {
			return error;
		}
		FT_GlyphSlot slot = face.glyph();
		if (slot == null) {
			return error;
		}
		// The same weight at every size: titles are rasterized several times larger.
		float size = emboldenScale(face, scale);
		boolean threshold = sharp && size <= 1.01f;
		if (!threshold) {
			FreeType.FT_Outline_EmboldenXY(slot.outline(), Math.round(EMBOLDEN_X * size), Math.round(EMBOLDEN_Y * size));
		}
		int rendered = FreeType.FT_Render_Glyph(slot, FT_RENDER_MODE_NORMAL);
		// Chat-sized text is pixel-sharp unless anti-aliasing is asked for; titles (rasterized larger) stay smooth.
		if (rendered == 0 && threshold) {
			sharpen(slot);
		}
		return rendered;
	}

	/**
	 * The advance, rounded to a whole pixel of the face's raster: what the TrueType hinter used to do before it was
	 * switched off (#216: hinting runs the font's bytecode, which a server's font pack could abuse). Unhinted, the
	 * advance is a fraction of a pixel and the game adds it up along the line, so every letter starts at a
	 * different fraction of a screen pixel; the GPU snaps each letter's quad to the pixel grid, so some letters sit
	 * a whole pixel too close or too far from their neighbours. With whole-pixel advances, and the face rasterized at
	 * the GUI scale (see {@link ArcticPacks#fontOversample}), every letter starts on a whole screen pixel.
	 */
	static void wholePixelAdvance(FT_GlyphSlot slot) {
		if (slot != null) {
			org.lwjgl.util.freetype.FT_Vector advance = slot.advance();
			advance.x(roundToPixel(advance.x()));
		}
	}

	/** FreeType's FT_PIX_ROUND: a 26.6 fixed-point length to the nearest whole pixel. */
	static long roundToPixel(long value) {
		return (value + 32) & ~63L;
	}

	/** Every pixel of the glyph fully on or off: no in-between shades. Below this much coverage a pixel is off. */
	private static final int SHARP_AT = 128;

	private static void sharpen(FT_GlyphSlot slot) {
		org.lwjgl.util.freetype.FT_Bitmap bitmap = slot.bitmap();
		int rows = bitmap.rows();
		int pitch = Math.abs(bitmap.pitch());
		if (rows == 0 || pitch == 0 || bitmap.pixel_mode() != FreeType.FT_PIXEL_MODE_GRAY) {
			return;
		}
		java.nio.ByteBuffer pixels = bitmap.buffer(rows * pitch);
		if (pixels == null) {
			return;
		}
		for (int i = 0; i < rows * pitch; i++) {
			pixels.put(i, (byte) ((pixels.get(i) & 0xFF) >= SHARP_AT ? 0xFF : 0));
		}
	}

	/** How much larger than chat text this face is rasterized (1 for chat, 4 for titles). */
	private static float emboldenScale(FT_Face face, int loadedScale) {
		org.lwjgl.util.freetype.FT_Size size = face.size();
		if (size == null) {
			return 1;
		}
		return Math.max(1, size.metrics().x_ppem() / (FONT_SIZE * Math.max(1, loadedScale)));
	}
}
//#endif
