package com.arcticlauncher.mod;

//#if MC < 26.1
import com.arcticlauncher.client.ArcticClient;
import com.mojang.blaze3d.font.GlyphProvider;
import com.mojang.blaze3d.font.TrueTypeGlyphProvider;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryUtil;
//#if MC >= 1.20.5
import net.minecraft.client.gui.font.FontOption;
import net.minecraft.client.gui.font.providers.FreeTypeUtil;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.freetype.FT_Face;
import org.lwjgl.util.freetype.FreeType;
//#else
import org.lwjgl.stb.STBTTFontinfo;
import org.lwjgl.stb.STBTruetype;
import com.arcticlauncher.client.Lang;
//#endif

/**
 * The smooth font (Inter) before 26.1, where it isn't a resource pack: with Fancy on, the game's
 * default font gets Inter in front of Minecraft's pixel font (characters Inter lacks still come
 * from the pixel font). Inter is rasterized at the GUI scale, so each glyph texel lands on one
 * screen pixel; turning Fancy on or off, or changing the GUI scale, reloads resources.
 */
public final class SmoothFont {
	private static final String FILE = "/resourcepacks/smooth_font/assets/arctic/font/inter.ttf";
	/** Size in GUI pixels, as in the 26.1+ pack's font files. */
	private static final float SIZE = 8.5f;
	/** Inter's space is narrow for Minecraft text; the 26.1+ pack uses this too. */
	public static final float SPACE = 2.5f;

	/** {@link #SPACE} in whole screen pixels at the current GUI scale (2.5 is half a pixel off at scales 1 and 3). */
	public static float space() {
		return wholePixels(SPACE);
	}
	//#if MC < 1.20.5
	/**
	 * STB places glyphs higher than FreeType does: down by this much to sit as there (measured
	 * against 1.21, at GUI scales 3 and 4). The game applies the shift differently before 1.19.
	 */
	//#if MC >= 1.19
	private static final float STB_SHIFT_Y = 5f / 4f;
	//#else
	private static final float STB_SHIFT_Y = 5f / 6f;
	//#endif
	//#endif

	/** The GUI scale Inter was last rasterized at (0 before the first time). */
	private static volatile int loadedScale;
	private static java.util.concurrent.CompletableFuture<Void> reloading;
	//#if MC >= 1.20.5
	/** From 1.20.5 the font manager, not the font, closes providers: the last one is ours to close. */
	private static GlyphProvider last;
	//#endif

	private SmoothFont() {}

	/** The GUI scale Inter was last rasterized at (see {@link FontWeight}). */
	public static int loadedScale() {
		return loadedScale;
	}

	public static boolean on() {
		return ArcticClient.config().fancy;
	}

	/** Fancy was switched: reload so fonts are built again with (or without) Inter. */
	public static void changed() {
		Minecraft mc = Minecraft.getInstance();
		if (reloading == null || reloading.isDone()) {
			reloading = reload(mc);
		}
	}

	private static java.util.concurrent.CompletableFuture<Void> reload(Minecraft mc) {
		//#if MC >= 1.14
		return mc.reloadResourcePacks();
		//#else
		java.util.concurrent.CompletableFuture<Void> done = new java.util.concurrent.CompletableFuture<>();
		mc.reloadResourcesConcurrently().addListener(() -> done.complete(null), Runnable::run);
		return done;
		//#endif
	}

	/** Each tick: the GUI scale changed since Inter was rasterized (like maximizing): reload. */
	public static void checkScale() {
		int loaded = loadedScale;
		if (loaded == 0 || !on() || (reloading != null && !reloading.isDone())) {
			return;
		}
		if (loaded != guiScale()) {
			reloading = reload(Minecraft.getInstance());
		}
	}

	/**
	 * Shadow and bold offset for Inter: about half a GUI pixel, rounded to whole screen pixels (at
	 * least one). A whole GUI pixel makes thin anti-aliased letters look doubled.
	 */
	public static float shadowOffset() {
		int scale = Math.max(1, loadedScale);
		return Math.max(1, Math.round(scale * 0.5f)) / (float) scale;
	}

	/**
	 * A glyph advance (GUI pixels) rounded to a whole screen pixel at the scale Inter was rasterized at, for
	 * STB before 1.20.5, which has no hinter to do it. Unrounded, letters start at fractions of a screen pixel
	 * and the GPU snaps each one to the grid, leaving uneven gaps (see FontWeight.wholePixelAdvance).
	 */
	public static float wholePixels(float advance) {
		int scale = loadedScale;
		return scale <= 0 || !on() ? advance : Math.round(advance * scale) / (float) scale;
	}

	private static int guiScale() {
		return Math.max(1, (int) Math.round(Minecraft.getInstance().getWindow().getGuiScale()));
	}

	public static boolean isDefault(Identifier fontName) {
		return fontName != null && "minecraft".equals(fontName.getNamespace())
				&& "default".equals(fontName.getPath());
	}

	/** The default font's providers, with Inter first when Fancy is on. */
	public static <T> List<T> withInter(List<T> providers, java.util.function.Function<GlyphProvider, T> wrap) {
		providers = EmoteFont.prepend(providers, wrap);
		if (!on()) {
			return providers;
		}
		GlyphProvider inter = create();
		if (inter == null) {
			return providers;
		}
		List<T> out = new ArrayList<>(providers.size() + 1);
		out.add(wrap.apply(inter));
		out.addAll(providers);
		return out;
	}

	//#if MC >= 1.20.5
	public static List<GlyphProvider.Conditional> withInter(List<GlyphProvider.Conditional> providers) {
		return withInter(providers, p -> new GlyphProvider.Conditional(p, FontOption.Filter.ALWAYS_PASS));
	}
	//#else
	public static List<GlyphProvider> withInter(List<GlyphProvider> providers) {
		return withInter(providers, p -> p);
	}
	//#endif

	private static GlyphProvider create() {
		int scale = guiScale();
		ByteBuffer font = read();
		if (font == null) {
			return null;
		}
		try {
			//#if MC < 1.21.9
			ScaledFont.clear();
			//#else
			ScaledInter.clear();
			//#endif
			GlyphProvider made = open(font, scale);
			//#if MC < 1.15
			if (heldFont != null) MemoryUtil.memFree(heldFont);
			heldFont = font;
			//#endif
			loadedScale = scale;
			//#if MC >= 1.20.5
			if (last != null) {
				last.close();
			}
			last = made;
			//#endif
			return made;
		} catch (Exception e) {
			MemoryUtil.memFree(font);
			ArcticMod.LOG.warn("smooth font: {}", e.toString());
			return null;
		}
	}

	//#if MC >= 1.20.5
	static GlyphProvider open(ByteBuffer font, int scale) throws IOException {
		FT_Face face;
		synchronized (FreeTypeUtil.LIBRARY_LOCK) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				PointerBuffer handle = stack.mallocPointer(1);
				FreeTypeUtil.assertError(FreeType.FT_New_Memory_Face(FreeTypeUtil.getLibrary(), font, 0L, handle), "Initializing font face"); // i18n-ignore
				face = FT_Face.create(handle.get());
			}
			if (FreeType.FT_Select_Charmap(face, FreeType.FT_ENCODING_UNICODE) != 0) {
				FreeType.FT_Done_Face(face);
				throw new IOException("no unicode charmap in Inter");
			}
		}
		return new TrueTypeGlyphProvider(font, face, SIZE, scale, 0f, 0f, "");
	}
	//#else
	static GlyphProvider open(ByteBuffer font, int scale) throws IOException {
		STBTTFontinfo info = STBTTFontinfo.malloc();
		if (!STBTruetype.stbtt_InitFont(info, font)) {
			info.free();
			throw new IOException("Inter isn't a font STB can read");
		}
		// STB sizes a font by its line height (ascent to descent), FreeType (1.20.5+) by its em:
		// the same em as there, so the text is the same size everywhere.
		float size = SIZE * STBTruetype.stbtt_ScaleForMappingEmToPixels(info, 1f) / STBTruetype.stbtt_ScaleForPixelHeight(info, 1f);
		//#if MC >= 1.15
		return new TrueTypeGlyphProvider(font, info, size, scale, 0f, STB_SHIFT_Y, "");
		//#else
		// Before 1.15 the caller, rather than the provider, owns the font bytes.
		//#if MC >= 1.14
		return new TrueTypeGlyphProvider(info, size, scale, 0f, STB_SHIFT_Y, "");
		//#else
		return new Inter13(info, size, scale, 0f, STB_SHIFT_Y, "");
		//#endif
		//#endif
	}

	//#if MC < 1.14
	/** 1.13's provider has a protected constructor. */
	private static final class Inter13 extends TrueTypeGlyphProvider {
		Inter13(STBTTFontinfo info, float size, float oversample, float shiftX, float shiftY, String skip) {
			super(info, size, oversample, shiftX, shiftY, skip);
		}
	}
	//#endif

	//#if MC < 1.15
	private static ByteBuffer heldFont;
	//#endif
	//#endif

	/** Inter from the mod jar, in native memory (the provider frees it when closed). */
	static ByteBuffer read() {
		try (InputStream in = SmoothFont.class.getResourceAsStream(FILE)) {
			if (in == null) {
				ArcticMod.LOG.warn("smooth font: {} is missing from the mod", FILE);
				return null;
			}
			// Java 8 (1.15-1.16) has no readAllBytes.
			java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
			byte[] chunk = new byte[64 * 1024];
			for (int n; (n = in.read(chunk)) > 0; ) {
				bytes.write(chunk, 0, n);
			}
			ByteBuffer buffer = MemoryUtil.memAlloc(bytes.size());
			buffer.put(bytes.toByteArray()).flip();
			return buffer;
		} catch (IOException e) {
			ArcticMod.LOG.warn("smooth font: {}", e.toString());
			return null;
		}
	}
}
//#endif
