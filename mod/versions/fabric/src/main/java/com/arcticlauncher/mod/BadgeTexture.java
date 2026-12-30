package com.arcticlauncher.mod;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.Badge;
import com.arcticlauncher.client.gfx.BrandMark;
import com.arcticlauncher.mod.mixin.BadgeFontAccess;
import com.arcticlauncher.mod.mixin.BadgeGlyphBoundsAccess;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
//#if MC >= 1.20
import net.minecraft.client.gui.font.GlyphRenderTypes;
//#elif MC >= 1.15
import net.minecraft.client.renderer.RenderType;
//#endif
//#if MC >= 1.21.9
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
//#endif

/** Draws a full-texture quad at the spacer's position in the vanilla text batch. */
public final class BadgeTexture {
	/** Placeholder glyphs that keep a badge's advance on 1.13-1.15 (tab badge and tag badge). Kept here: mixin classes can't share non-private statics. */
	public static final char ARCTIC_BLANK = '\uE0C0';
	public static final char ARCTIC_BLANK_TAG = '\uE0C1';
	public static final char ARCTIC_BLANK_ZERO = '\uE0C2';

	public static final char SPACER = '\uE002';
	public static final char ZERO_SPACER = '\uE008';
	public static final char SHINE_SPACER = '\uE010';
	private static final int PLACEMENTS = 2;
	//#if MC < 1.20.5
	/** Older text quads subtract three from their vertical bounds. */
	private static final float GLYPH_Y_OFFSET = 3f;
	//#else
	private static final float GLYPH_Y_OFFSET = 0f;
	//#endif
	private static final int SLOTS = Badge.STYLES.size() * Badge.ROLES.length * PLACEMENTS;
	private static final DynamicTexture[][] TEXTURES = new DynamicTexture[SLOTS][Badge.MAX_RASTER_SIZE + 1];
	private static final Identifier[][] IDS = new Identifier[SLOTS][Badge.MAX_RASTER_SIZE + 1];
	/** Variants share a slot/resolution but keep their own geometry. */
	private static final int QUAD_VARIANTS = 8;
	private static final BakedGlyph[][][] GUI_QUADS = new BakedGlyph[SLOTS][Badge.MAX_RASTER_SIZE + 1][QUAD_VARIANTS];
	//#if MC >= 1.21.9
	private static final BakedGlyph[][][] ZERO_QUADS = new BakedGlyph[SLOTS][Badge.MAX_RASTER_SIZE + 1][QUAD_VARIANTS];
	//#endif
	private static final DynamicTexture[][] SHINE_TEXTURES = new DynamicTexture[Badge.STYLES.size()][BrandMark.SHINE_FRAMES];
	private static final Identifier[][] SHINE_IDS = new Identifier[Badge.STYLES.size()][BrandMark.SHINE_FRAMES];
	private static final BakedGlyph[][][] SHINE_QUADS = new BakedGlyph[Badge.STYLES.size()][BrandMark.SHINE_FRAMES][PLACEMENTS];
	private static final long[][][] SHINE_GEOMETRY = new long[Badge.STYLES.size()][BrandMark.SHINE_FRAMES][PLACEMENTS];
	private static final int[][][] QUAD_TEX = new int[SLOTS][Badge.MAX_RASTER_SIZE + 1][QUAD_VARIANTS];
	private static final long[][][] QUAD_GEOMETRY = new long[SLOTS][Badge.MAX_RASTER_SIZE + 1][QUAD_VARIANTS];
	private static final int[][] QUAD_COUNT = new int[SLOTS][Badge.MAX_RASTER_SIZE + 1];
	public static final int GPU_CACHE_CAP = 64;
	private static final int[] GPU_KEYS = new int[GPU_CACHE_CAP];
	private static final int[] GPU_STAMP = new int[GPU_CACHE_CAP];
	private static final int[] GPU_GEN = new int[GPU_CACHE_CAP];
	private static int gpuCount, gpuClock, gpuTick, uploadSeq;
	private static final int[] READY_SIZE = new int[1];
	private static final DynamicTexture[][] MASTER_TEXTURES =
			new DynamicTexture[Badge.STYLES.size()][Badge.ROLES.length];
	private static final Identifier[][] MASTER_IDS =
			new Identifier[Badge.STYLES.size()][Badge.ROLES.length];
	private static final java.util.Set<Object> NAMETAG_GLYPHS =
			java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
	/** Textures evicted this tick; released on the next tick so in-flight quads stay valid. */
	private static final int GRAVE_CAP = 128;
	/** Past this many evictions in one tick, an evicted texture is closed at once (never reached in practice). */
	private static final int GRAVE_MAX = 8192;
	private static Identifier[] GRAVE_IDS = new Identifier[GRAVE_CAP];
	private static DynamicTexture[] GRAVE_TEX = new DynamicTexture[GRAVE_CAP];
	private static int[] GRAVE_SLOT = new int[GRAVE_CAP];
	private static int[] GRAVE_SIZE = new int[GRAVE_CAP];
	private static int graveCount;
	private static final java.util.Set<Object> RETIRED_NAMETAG_GLYPHS =
			java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
	private static final int[][][] QUAD_STAMP = new int[SLOTS][Badge.MAX_RASTER_SIZE + 1][QUAD_VARIANTS];

	public static boolean isNametagBadge(Object glyph) {
		return glyph != null && NAMETAG_GLYPHS.contains(glyph);
	}

	//#if MC >= 1.21.11
	private static final java.util.Set<Object> LINEAR_GUI_VIEWS =
			java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

	public static boolean isBadgeView(Object view) {
		return LINEAR_GUI_VIEWS.contains(view);
	}
	//#endif

	private BadgeTexture() {}

	/** Reap textures evicted on the previous tick. Called from the client tick, on the render thread. */
	public static void onTick() {
		reapGraveyard();
		for (Object glyph : RETIRED_NAMETAG_GLYPHS) {
			NAMETAG_GLYPHS.remove(glyph);
		}
		RETIRED_NAMETAG_GLYPHS.clear();
		gpuTick++;
	}

	public static int slot(int codepoint, Identifier font) {
		//#if MC < 1.16
		return SmoothFont.isDefault(font) ? Badge.glyphSlot(codepoint) : -1;
		//#else
		int role = codepoint - SPACER;
		if (role < 0 || role >= Badge.ROLES.length) {
			role = codepoint - ZERO_SPACER;
		}
		if (role < 0 || role >= Badge.ROLES.length || font == null || !ArcticMod.ID.equals(font.getNamespace())) return -1;
		String path = font.getPath();
		boolean tab = path.endsWith("_tab");
		for (Badge.Style style : Badge.STYLES) {
			if (path.equals(style.font) || (tab && path.length() == style.font.length() + 4 && path.startsWith(style.font))) {
				return Badge.slot(style.id, role, tab);
			}
		}
		return -1;
		//#endif
	}

	public static boolean isZeroAdvance(int codepoint, Identifier font) {
		//#if MC < 1.16
		return SmoothFont.isDefault(font) && (codepoint == ARCTIC_BLANK_ZERO || Badge.isZeroGlyph(codepoint));
		//#else
		int role = codepoint - ZERO_SPACER;
		return role >= 0 && role < Badge.ROLES.length && slot(codepoint, font) >= 0;
		//#endif
	}

	public static int shineSlot(int codepoint, Identifier font) {
		//#if MC < 1.16
		return SmoothFont.isDefault(font) ? Badge.shineSlot(codepoint) : -1;
		//#else
		int frame = codepoint - SHINE_SPACER;
		if (frame < 0 || frame >= BrandMark.SHINE_FRAMES || font == null || !ArcticMod.ID.equals(font.getNamespace())) return -1;
		String path = font.getPath();
		boolean tab = path.endsWith("_tab");
		for (Badge.Style style : Badge.STYLES) {
			if (path.equals(style.font) || (tab && path.length() == style.font.length() + 4 && path.startsWith(style.font))) {
				return style.id * 24 + (tab ? BrandMark.SHINE_FRAMES : 0) + frame;
			}
		}
		return -1;
		//#endif
	}

	public static boolean shineTab(int shineSlot) {
		return (shineSlot % 24) >= BrandMark.SHINE_FRAMES;
	}

	public static boolean tab(int slot) {
		return slot % PLACEMENTS != 0;
	}

	private static float tabCapCenter(Minecraft mc) {
		boolean uniform = false;
		//#if MC >= 1.16
		uniform = mc.isEnforceUnicode();
		//#endif
		boolean inter = TextDrawScale.on();
		//#if MC < 1.20.5
		// Force Unicode selects a separate font set on these versions.
		inter = inter && !uniform;
		//#endif
		if (inter) {
			BadgeFontAccess font = (BadgeFontAccess) mc.font;
			//#if MC >= 1.21.9
			BakedGlyph cap = font.arctic$glyphSource(net.minecraft.network.chat.FontDescription.DEFAULT).getGlyph('H');
			//#elif MC >= 1.16
			BakedGlyph cap = font.arctic$fontSet(Minecraft.DEFAULT_FONT).getGlyph('H');
			//#else
			BakedGlyph cap = font.arctic$fontSet().getGlyph('H');
			//#endif
			if (cap instanceof BadgeGlyphBoundsAccess) {
				BadgeGlyphBoundsAccess bounds = (BadgeGlyphBoundsAccess) cap;
				// A bitmap fallback's quad covers its entire 8-pixel cell.
				if (bounds.arctic$bottom() - bounds.arctic$top() < 8f) {
					return (bounds.arctic$top() + bounds.arctic$bottom()) / 2f - GLYPH_Y_OFFSET;
				}
			}
		}
		// Both vanilla fonts put the capital baseline at y + 7. The visible
		// caps span seven rows in the default bitmap and five in Force Unicode.
		return 7f - (uniform ? 5f : 7f) / 2f;
	}

	private static int nametagBucket(int px) {
		if (px <= 16) return 16;
		if (px <= 24) return 24;
		if (px <= 32) return 32;
		if (px <= 48) return 48;
		if (px <= 64) return 64;
		if (px <= 96) return 96;
		return 128;
	}

	public static BakedGlyph quad(int slot) {
		return quad(slot, false);
	}

	public static BakedGlyph zeroQuad(int slot) {
		return quad(slot, true);
	}

	private static BakedGlyph quad(int slot, boolean zeroAdvance) {
		boolean tab = tab(slot);
		float pixelsPerUnit = TextDrawScale.framebufferPixels();
		if (pixelsPerUnit <= 0) pixelsPerUnit = (float) Minecraft.getInstance().getWindow().getGuiScale();
		int resolution = Badge.rasterSize(tab, pixelsPerUnit);
		if (!tab) resolution = nametagBucket(resolution);
		float side = Badge.quadSide(tab, pixelsPerUnit);
		int style = slot / PLACEMENTS / Badge.ROLES.length;
		int role = slot / PLACEMENTS % Badge.ROLES.length;
		BrandMark.badgeReady(resolution, style, role, READY_SIZE);
		int texSize = READY_SIZE[0];
		if (texSize < 1) texSize = BrandMark.MASTER_SIZE;
		if (texSize >= 1 && texSize <= Badge.MAX_RASTER_SIZE) {
			if (TEXTURES[slot][texSize] == null) {
				resurrect(slot, texSize);
			}
			if (TEXTURES[slot][texSize] != null) {
				gpuRemember(slot, texSize);
			}
		}
		float top = tab ? Math.round((tabCapCenter(Minecraft.getInstance()) - side / 2f) * pixelsPerUnit) / pixelsPerUnit : 0f;
		long geometry = (long) Float.floatToIntBits(side) << 32 | Integer.toUnsignedLong(Float.floatToIntBits(top));
		int count = QUAD_COUNT[slot][resolution];
		int oldest = 0, oldestStamp = Integer.MAX_VALUE;
		for (int i = 0; i < count; i++) {
			if (QUAD_STAMP[slot][resolution][i] < oldestStamp) {
				oldestStamp = QUAD_STAMP[slot][resolution][i];
				oldest = i;
			}
			if (QUAD_TEX[slot][resolution][i] == texSize && QUAD_GEOMETRY[slot][resolution][i] == geometry) {
				QUAD_STAMP[slot][resolution][i] = nextGpuStamp();
				//#if MC >= 1.21.9
				if (zeroAdvance) return ZERO_QUADS[slot][resolution][i];
				//#endif
				return GUI_QUADS[slot][resolution][i];
			}
		}
		BakedGlyph quad = bake(slot, texSize, side, top + GLYPH_Y_OFFSET, false);
		//#if MC >= 1.21.9
		BakedGlyph zero = bake(slot, texSize, side, top + GLYPH_Y_OFFSET, true);
		//#endif
		int index;
		if (count < QUAD_VARIANTS) {
			index = count;
			QUAD_COUNT[slot][resolution] = count + 1;
		} else {
			index = oldest;
			BakedGlyph evicted = GUI_QUADS[slot][resolution][index];
			if (isNametagBadge(evicted)) {
				RETIRED_NAMETAG_GLYPHS.add(evicted);
			}
			//#if MC >= 1.21.9
			BakedGlyph evictedZero = ZERO_QUADS[slot][resolution][index];
			if (isNametagBadge(evictedZero)) {
				RETIRED_NAMETAG_GLYPHS.add(evictedZero);
			}
			//#endif
		}
		GUI_QUADS[slot][resolution][index] = quad;
		//#if MC >= 1.21.9
		ZERO_QUADS[slot][resolution][index] = zero;
		//#endif
		QUAD_TEX[slot][resolution][index] = texSize;
		QUAD_GEOMETRY[slot][resolution][index] = geometry;
		QUAD_STAMP[slot][resolution][index] = nextGpuStamp();
		//#if MC >= 1.21.9
		if (zeroAdvance) return zero;
		//#endif
		return quad;
	}

	/** Shared white diagonal shine overlay quad (zero per-player or per-color textures). */
	public static BakedGlyph shineQuad(int shineSlot) {
		int style = shineSlot / 24;
		int rem = shineSlot % 24;
		boolean tab = rem >= BrandMark.SHINE_FRAMES;
		int frame = rem % BrandMark.SHINE_FRAMES;
		int placement = tab ? 1 : 0;
		ensureShine(style, frame);
		float pixelsPerUnit = TextDrawScale.framebufferPixels();
		if (pixelsPerUnit <= 0) pixelsPerUnit = (float) Minecraft.getInstance().getWindow().getGuiScale();
		float side = Badge.quadSide(tab, pixelsPerUnit);
		float top = tab ? Math.round((tabCapCenter(Minecraft.getInstance()) - side / 2f) * pixelsPerUnit) / pixelsPerUnit : 0f;
		long geometry = (long) Float.floatToIntBits(side) << 32 | Integer.toUnsignedLong(Float.floatToIntBits(top));
		BakedGlyph cached = SHINE_QUADS[style][frame][placement];
		if (cached != null && SHINE_GEOMETRY[style][frame][placement] == geometry) {
			return cached;
		}
		if (cached != null && isNametagBadge(cached)) {
			RETIRED_NAMETAG_GLYPHS.add(cached);
		}
		BakedGlyph next = bakeGlyph(SHINE_IDS[style][frame], SHINE_TEXTURES[style][frame], tab, side, top + GLYPH_Y_OFFSET, false);
		SHINE_QUADS[style][frame][placement] = next;
		SHINE_GEOMETRY[style][frame][placement] = geometry;
		return next;
	}

	private static DynamicTexture uploadPixels(int[] pixels, int size, Identifier id) {
		NativeImage image = new NativeImage(size, size, false);
		for (int y = 0; y < size; y++) {
			for (int x = 0; x < size; x++) {
				int argb = pixels[y * size + x];
				//#if MC >= 1.21.2
				image.setPixel(x, y, argb);
				//#else
				int abgr = (argb & 0xff00ff00) | ((argb & 255) << 16) | ((argb >>> 16) & 255);
				image.setPixelRGBA(x, y, abgr);
				//#endif
			}
		}
		DynamicTexture texture = Compat.smoothTexture(Lang.t("platform.arctic_badge"), image);
		Compat.registerTexture(id, texture);
		//#if MC >= 1.21.11
		LINEAR_GUI_VIEWS.add(texture.getTextureView());
		//#endif
		return texture;
	}

	private static void ensureShine(int style, int frame) {
		if (SHINE_TEXTURES[style][frame] != null) return;
		int[] pixels = BrandMark.badgeShineMaster(style, frame);
		Identifier id = Compat.id(ArcticMod.ID, "dyn/badge_shine_" + style + "_" + frame);
		SHINE_TEXTURES[style][frame] = uploadPixels(pixels, BrandMark.SHINE_SIZE, id);
		SHINE_IDS[style][frame] = id;
	}

	private static void upload(int slot, int resolution) {
		int style = slot / PLACEMENTS / Badge.ROLES.length;
		int role = slot / PLACEMENTS % Badge.ROLES.length;
		int[] pixels = BrandMark.badgeReady(resolution, style, role, READY_SIZE);
		if (READY_SIZE[0] != resolution) {
			return;
		}
		Identifier id = Compat.id(ArcticMod.ID, "dyn/badge_" + slot + "_" + resolution + "_" + (++uploadSeq));
		TEXTURES[slot][resolution] = uploadPixels(pixels, resolution, id);
		IDS[slot][resolution] = id;
		gpuRemember(slot, resolution);
	}

	private static int gpuKey(int slot, int resolution) {
		return slot << 8 | resolution;
	}

	private static int nextGpuStamp() {
		if (gpuClock == Integer.MAX_VALUE) {
			int min = gpuClock;
			for (int i = 0; i < gpuCount; i++) {
				if (GPU_STAMP[i] < min) min = GPU_STAMP[i];
			}
			for (int i = 0; i < gpuCount; i++) {
				GPU_STAMP[i] -= min;
			}
			gpuClock -= min;
		}
		return ++gpuClock;
	}

	private static void gpuRemember(int slot, int resolution) {
		int key = gpuKey(slot, resolution);
		for (int i = 0; i < gpuCount; i++) {
			if (GPU_KEYS[i] == key) {
				GPU_STAMP[i] = nextGpuStamp();
				GPU_GEN[i] = gpuTick;
				return;
			}
		}
		if (gpuCount == GPU_CACHE_CAP) {
			int evict = 0, oldest = GPU_STAMP[0];
			for (int i = 1; i < gpuCount; i++) {
				// Prefer textures not drawn this tick; otherwise evict the oldest into the graveyard
				// (freed next tick, or resurrected if this slot/size is requested again).
				boolean older = GPU_STAMP[i] < oldest;
				boolean safer = GPU_GEN[evict] == gpuTick && GPU_GEN[i] != gpuTick;
				if (safer || (older && GPU_GEN[i] == GPU_GEN[evict])) {
					oldest = GPU_STAMP[i];
					evict = i;
				}
			}
			int old = GPU_KEYS[evict];
			gpuDrop(old >>> 8, old & 255);
			GPU_KEYS[evict] = key;
			GPU_STAMP[evict] = nextGpuStamp();
			GPU_GEN[evict] = gpuTick;
			return;
		}
		GPU_KEYS[gpuCount] = key;
		GPU_STAMP[gpuCount] = nextGpuStamp();
		GPU_GEN[gpuCount] = gpuTick;
		gpuCount++;
	}

	private static void gpuDrop(int slot, int resolution) {
		if (slot < 0 || slot >= SLOTS || resolution < 0 || resolution > Badge.MAX_RASTER_SIZE) return;
		Identifier id = IDS[slot][resolution];
		DynamicTexture texture = TEXTURES[slot][resolution];
		TEXTURES[slot][resolution] = null;
		IDS[slot][resolution] = null;
		for (int r = 0; r <= Badge.MAX_RASTER_SIZE; r++) {
			int n = QUAD_COUNT[slot][r];
			int w = 0;
			for (int i = 0; i < n; i++) {
				if (QUAD_TEX[slot][r][i] == resolution || r == resolution) {
					BakedGlyph evicted = GUI_QUADS[slot][r][i];
					if (isNametagBadge(evicted)) {
						RETIRED_NAMETAG_GLYPHS.add(evicted);
					}
					//#if MC >= 1.21.9
					BakedGlyph evictedZero = ZERO_QUADS[slot][r][i];
					if (isNametagBadge(evictedZero)) {
						RETIRED_NAMETAG_GLYPHS.add(evictedZero);
					}
					//#endif
					continue;
				}
				GUI_QUADS[slot][r][w] = GUI_QUADS[slot][r][i];
				//#if MC >= 1.21.9
				ZERO_QUADS[slot][r][w] = ZERO_QUADS[slot][r][i];
				//#endif
				QUAD_TEX[slot][r][w] = QUAD_TEX[slot][r][i];
				QUAD_GEOMETRY[slot][r][w] = QUAD_GEOMETRY[slot][r][i];
				QUAD_STAMP[slot][r][w] = QUAD_STAMP[slot][r][i];
				w++;
			}
			for (int i = w; i < n; i++) {
				GUI_QUADS[slot][r][i] = null;
				//#if MC >= 1.21.9
				ZERO_QUADS[slot][r][i] = null;
				//#endif
				QUAD_TEX[slot][r][i] = 0;
				QUAD_GEOMETRY[slot][r][i] = 0;
				QUAD_STAMP[slot][r][i] = 0;
			}
			QUAD_COUNT[slot][r] = w;
		}
		bury(id, texture, slot, resolution);
	}

	private static boolean resurrect(int slot, int resolution) {
		for (int i = 0; i < graveCount; i++) {
			if (GRAVE_SLOT[i] != slot || GRAVE_SIZE[i] != resolution) {
				continue;
			}
			TEXTURES[slot][resolution] = GRAVE_TEX[i];
			IDS[slot][resolution] = GRAVE_IDS[i];
			graveCount--;
			GRAVE_IDS[i] = GRAVE_IDS[graveCount];
			GRAVE_TEX[i] = GRAVE_TEX[graveCount];
			GRAVE_SLOT[i] = GRAVE_SLOT[graveCount];
			GRAVE_SIZE[i] = GRAVE_SIZE[graveCount];
			GRAVE_IDS[graveCount] = null;
			GRAVE_TEX[graveCount] = null;
			return TEXTURES[slot][resolution] != null;
		}
		return false;
	}

	private static void bury(Identifier id, DynamicTexture texture, int slot, int resolution) {
		if (id == null && texture == null) return;
		// A texture evicted now may already be in a quad queued this frame: it must wait for the next tick.
		// A crowd at many distances can evict more than GRAVE_CAP in one tick (high FPS, many frames per
		// tick), so the graveyard grows instead of closing a texture the GPU is still to draw.
		if (graveCount == GRAVE_IDS.length && GRAVE_IDS.length < GRAVE_MAX) {
			int size = Math.min(GRAVE_MAX, GRAVE_IDS.length * 2);
			GRAVE_IDS = java.util.Arrays.copyOf(GRAVE_IDS, size);
			GRAVE_TEX = java.util.Arrays.copyOf(GRAVE_TEX, size);
			GRAVE_SLOT = java.util.Arrays.copyOf(GRAVE_SLOT, size);
			GRAVE_SIZE = java.util.Arrays.copyOf(GRAVE_SIZE, size);
		}
		if (graveCount < GRAVE_IDS.length) {
			GRAVE_IDS[graveCount] = id;
			GRAVE_TEX[graveCount] = texture;
			GRAVE_SLOT[graveCount] = slot;
			GRAVE_SIZE[graveCount] = resolution;
			graveCount++;
			return;
		}
		freeTexture(id, texture);
	}

	private static void reapGraveyard() {
		for (int i = 0; i < graveCount; i++) {
			freeTexture(GRAVE_IDS[i], GRAVE_TEX[i]);
			GRAVE_IDS[i] = null;
			GRAVE_TEX[i] = null;
		}
		graveCount = 0;
	}

	private static void freeTexture(Identifier id, DynamicTexture texture) {
		//#if MC >= 1.21.11
		if (texture != null) LINEAR_GUI_VIEWS.remove(texture.getTextureView());
		//#endif
		if (id != null) {
			Minecraft.getInstance().getTextureManager().release(id);
			//#if MC >= 26.4
			ClientTexture.release(id);
			//#endif
			return;
		}
		Compat.closeQuietly(texture);
	}

	/** Drops every uploaded badge texture (resource reload or leaving a world). */
	public static void releaseAll() {
		for (int slot = 0; slot < SLOTS; slot++) {
			for (int size = 0; size <= Badge.MAX_RASTER_SIZE; size++) {
				if (TEXTURES[slot][size] != null || IDS[slot][size] != null) {
					gpuDrop(slot, size);
				}
			}
		}
		gpuCount = 0;
		gpuClock = 0;
		for (int style = 0; style < MASTER_TEXTURES.length; style++) {
			for (int role = 0; role < MASTER_TEXTURES[style].length; role++) {
				if (MASTER_TEXTURES[style][role] != null || MASTER_IDS[style][role] != null) {
					dropMaster(style, role);
				}
			}
		}
		for (int style = 0; style < SHINE_TEXTURES.length; style++) {
			for (int frame = 0; frame < SHINE_TEXTURES[style].length; frame++) {
				if (SHINE_TEXTURES[style][frame] != null || SHINE_IDS[style][frame] != null) {
					Identifier sid = SHINE_IDS[style][frame];
					DynamicTexture stex = SHINE_TEXTURES[style][frame];
					SHINE_IDS[style][frame] = null;
					SHINE_TEXTURES[style][frame] = null;
					bury(sid, stex, -1, -1);
				}
				for (int p = 0; p < PLACEMENTS; p++) {
					SHINE_QUADS[style][frame][p] = null;
					SHINE_GEOMETRY[style][frame][p] = 0;
				}
			}
		}
		reapGraveyard();
		NAMETAG_GLYPHS.clear();
		RETIRED_NAMETAG_GLYPHS.clear();
		for (int slot = 0; slot < SLOTS; slot++) {
			for (int r = 0; r <= Badge.MAX_RASTER_SIZE; r++) {
				QUAD_COUNT[slot][r] = 0;
				for (int i = 0; i < QUAD_VARIANTS; i++) {
					GUI_QUADS[slot][r][i] = null;
					//#if MC >= 1.21.9
					ZERO_QUADS[slot][r][i] = null;
					//#endif
					QUAD_TEX[slot][r][i] = 0;
					QUAD_GEOMETRY[slot][r][i] = 0;
					QUAD_STAMP[slot][r][i] = 0;
				}
			}
		}
	}

	private static void ensureMaster(int style, int role) {
		if (MASTER_TEXTURES[style][role] != null) return;
		int[] pixels = BrandMark.badgeMaster(style, role);
		Identifier id = Compat.id(ArcticMod.ID, "dyn/badge_master_" + style + "_" + role);
		MASTER_TEXTURES[style][role] = uploadPixels(pixels, BrandMark.MASTER_SIZE, id);
		MASTER_IDS[style][role] = id;
	}

	private static void dropMaster(int style, int role) {
		Identifier id = MASTER_IDS[style][role];
		DynamicTexture texture = MASTER_TEXTURES[style][role];
		MASTER_TEXTURES[style][role] = null;
		MASTER_IDS[style][role] = null;
		bury(id, texture, -1, -1);
	}

	private static BakedGlyph bake(int slot, int texSize, float side, float top, boolean zeroAdvance) {
		DynamicTexture texture;
		Identifier id;
		if (texSize > Badge.MAX_RASTER_SIZE) {
			int style = slot / PLACEMENTS / Badge.ROLES.length;
			int role = slot / PLACEMENTS % Badge.ROLES.length;
			ensureMaster(style, role);
			texture = MASTER_TEXTURES[style][role];
			id = MASTER_IDS[style][role];
		} else {
			if (TEXTURES[slot][texSize] == null) upload(slot, texSize);
			texture = TEXTURES[slot][texSize];
			id = IDS[slot][texSize];
			if (texture == null || id == null) {
				int style = slot / PLACEMENTS / Badge.ROLES.length;
				int role = slot / PLACEMENTS % Badge.ROLES.length;
				ensureMaster(style, role);
				texture = MASTER_TEXTURES[style][role];
				id = MASTER_IDS[style][role];
			}
		}
		return bakeGlyph(id, texture, tab(slot), side, top, zeroAdvance);
	}

	private static BakedGlyph bakeGlyph(Identifier id, DynamicTexture texture, boolean tab, float side, float top, boolean zeroAdvance) {
		BakedGlyph quad = new
				//#if MC >= 1.21.9
				BakedSheetGlyph(() -> zeroAdvance ? 0f : Badge.advance(tab),
				//#else
				BakedGlyph(
				//#endif
				//#if MC >= 1.20
				GlyphRenderTypes.createForColorTexture(id),
				//#elif MC >= 1.17
				RenderType.text(id), RenderType.textSeeThrough(id), RenderType.textPolygonOffset(id),
				//#elif MC >= 1.15
				RenderType.text(id), RenderType.textSeeThrough(id),
				//#else
				id,
				//#endif
				//#if MC >= 1.21.6
				texture.getTextureView(),
				//#endif
				0, 1, 0, 1, 0, side, top, top + side);
		if (!tab) NAMETAG_GLYPHS.add(quad);
		return quad;
	}
}
