package com.arcticlauncher.mod;

import com.arcticlauncher.client.gfx.BrandMark;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.MenuFont;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.InputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
//#if MC >= 1.21.6
import net.minecraft.client.renderer.RenderPipelines;
//#elif MC >= 1.15
import net.minecraft.client.renderer.RenderType;
//#endif
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import com.arcticlauncher.client.Lang;
/** The core's drawing primitives on 26.3's GUI renderer. */
public final class GfxImpl implements Gfx, MenuFont.DrawGlyph {
	private static final Identifier ICON = Compat.id(ArcticMod.ID, "icon");
	private static boolean iconLoaded;

	private GuiGraphicsExtractor g;
	private Font font;
	private float opacity = 1f;
	private boolean useMenuText;
	private MenuFont menuFont;
	private Identifier menuAtlas;
	private static final Identifier[] MENU_ATLASES = new Identifier[4];

	public GfxImpl(GuiGraphicsExtractor g) {
		bind(g);
	}

	public GfxImpl bind(GuiGraphicsExtractor graphics) {
		g = graphics;
		font = Minecraft.getInstance().font;
		useMenuText = false;
		opacity = 1f;
		return this;
	}

	/** The game's GUI drawing this draws through (for drawing the game's own HUD pieces). */
	public GuiGraphicsExtractor graphics() {
		return g;
	}

	//#if MC < 1.20
	/** Before 1.20: drawing goes through the screen's PoseStack. */
	public static GfxImpl of(com.mojang.blaze3d.vertex.PoseStack pose) {
		return new GfxImpl(new GuiGraphicsExtractor(pose));
	}
	//#endif

	/** The registered texture for a look texture hash. */
	public static Identifier look(String hash) {
		return Compat.id(ArcticMod.ID, "look/" + hash);
	}

	/**
	 * Without Fabric API, mod assets aren't game resources, so the icon is
	 * read from the jar and registered on first use (render thread).
	 */
	private static Identifier icon() {
		if (!iconLoaded) {
			iconLoaded = true;
			try (InputStream in = GfxImpl.class.getResourceAsStream("/assets/arctic/icon.png")) {
				NativeImage image = NativeImage.read(in);
				Minecraft.getInstance().getTextureManager().register(ICON, Compat.texture(Lang.t("platform.arctic_icon"), image));
			} catch (Exception e) {
				ArcticMod.LOG.warn("Arctic icon: {}", e.toString());
			}
		}
		return ICON;
	}

	private static final java.util.Map<String, Identifier> ASSET_KEYS = new java.util.HashMap<>();
	private static final java.util.Map<String, Identifier> ASSETS = new java.util.HashMap<String, Identifier>();

	/** A PNG from the jar's {@code assets/arctic/}, registered on first use. */
	public static Identifier asset(String name) {
		if (ASSETS.containsKey(name)) {
			return ASSETS.get(name);
		}
		Identifier id = Compat.id(ArcticMod.ID, "asset/" + name);
		try (InputStream in = GfxImpl.class.getResourceAsStream("/assets/arctic/" + name + ".png")) {
			NativeImage image = NativeImage.read(in);
			// The spinning snowflake's pictures are drawn turned, so they must filter linearly.
			DynamicTexture texture = name.startsWith("icon-") ? Compat.smoothTexture("Arctic " + name, image)
					: Compat.texture("Arctic " + name, image);
			Minecraft.getInstance().getTextureManager().register(id, texture);
		} catch (Exception e) {
			ArcticMod.LOG.warn("Arctic asset {}: {}", name, e.toString());
			// A file that failed to load draws nothing, not the purple missing texture.
			id = null;
		}
		ASSETS.put(name, id);
		return id;
	}

	private static Identifier assetKey(String key) {
		Identifier cached = ASSET_KEYS.get(key);
		if (cached != null || ASSET_KEYS.containsKey(key)) return cached;
		Identifier made = asset(key.substring(6));
		ASSET_KEYS.put(key, made);
		return made;
	}

	private static final java.util.Map<String, Identifier> BRANDS = new java.util.HashMap<String, Identifier>();

	private static Identifier dynamic(String name) {
		Identifier id = Compat.id(ArcticMod.ID, "dyn/" + name);
		if (!name.startsWith("brand-")) return id;
		if (BRANDS.containsKey(name)) return BRANDS.get(name);
		boolean smooth = name.startsWith("brand-smooth-");
		int size = BrandMark.clampSize(Integer.parseInt(name.substring(smooth ? 13 : 6)));
		int[] pixels = BrandMark.raster(size);
		NativeImage image = new NativeImage(size, size, false);
		for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
			int color = pixels[y * size + x];
			//#if MC >= 1.21.2
			image.setPixel(x, y, color);
			//#else
			color = (color & 0xff00ff00) | ((color & 255) << 16) | ((color >>> 16) & 255);
			image.setPixelRGBA(x, y, color);
			//#endif
		}
		Minecraft.getInstance().getTextureManager().register(id, smooth
				? Compat.smoothTexture("Arctic " + name, image) : Compat.texture("Arctic " + name, image));
		BRANDS.put(name, id);
		return id;
	}

	@Override
	public boolean menuText(boolean on) {
		boolean before = useMenuText;
		useMenuText = on;
		return before;
	}

	@Override
	public float opacity(float value) {
		float before = opacity;
		opacity = value;
		return before;
	}

	private int tinted(int color) {
		return opacity == 1f ? color : Draw.alpha(color, opacity);
	}

	private MenuFont menuFont() {
		MenuFont ready = MenuFont.at(pixelScale());
		if (ready == null || menuFont == ready) return menuFont;
		int index = ready.scale() - 1;
		Identifier id = MENU_ATLASES[index];
		if (id == null) {
			java.awt.image.BufferedImage source = ready.image();
			NativeImage image = new NativeImage(source.getWidth(), source.getHeight(), false);
			for (int y = 0; y < source.getHeight(); y++) {
				for (int x = 0; x < source.getWidth(); x++) {
					int pixel = source.getRGB(x, y);
					//#if MC >= 1.21.2
					image.setPixel(x, y, pixel);
					//#else
					// The atlas is white, so ARGB and ABGR contain identical channels.
					image.setPixelRGBA(x, y, pixel);
					//#endif
				}
			}
			id = Compat.id(ArcticMod.ID, "menu_font/" + ready.scale());
			Minecraft.getInstance().getTextureManager().register(id, Compat.smoothTexture("Arctic Menu", image)); // i18n-ignore
			MENU_ATLASES[index] = id;
		}
		menuAtlas = id;
		menuFont = ready;
		return ready;
	}

	@Override
	public void glyph(int x, int y, int w, int h, int u, int v, int scale, int imageW, int imageH, int color) {
		blitTinted(menuAtlas, x, y, w, h, u, v, w * scale, h * scale, imageW, imageH, color);
	}

	@Override
	public float pixelScale() {
		return (float) Minecraft.getInstance().getWindow().getGuiScale();
	}

	@Override
	public int width() {
		return g.guiWidth();
	}

	@Override
	public int height() {
		return g.guiHeight();
	}

	@Override
	public void fill(int x0, int y0, int x1, int y1, int color) {
		g.fill(x0, y0, x1, y1, tinted(color));
	}

	//#if MC >= 26.1
	@Override
	public boolean fillBatch(int[] rects, int n) {
		if (opacity != 1f) {
			rects = java.util.Arrays.copyOf(rects, n * 5);
			for (int k = 4; k < n * 5; k += 5) rects[k] = tinted(rects[k]);
		}
		return FillBatch.add(g, rects, n);
	}
	//#endif

	//#if MC >= 1.21.6
	@Override
	public void newLayer() {
		g.nextStratum();
	}
	//#endif

	//#if MC >= 26.1
	@Override
	public boolean startRecording() {
		return GuiRecording.start();
	}

	@Override
	public Object stopRecording() {
		return GuiRecording.stop();
	}

	@Override
	public boolean replay(Object recorded) {
		return GuiRecording.replay(((com.arcticlauncher.mod.mixin.GuiGraphicsStateAccess) g).arctic$guiRenderState(), (java.util.List<?>) recorded);
	}
	//#endif

	//#if MC >= 26.1
	@Override
	public boolean roundedFill(int x0, int y0, int x1, int y1, int r, int color) {
		color = tinted(color);
		if (RoundedPanel.add(g, x0, y0, x1, y1, r, color)) {
			return true;
		}
		Identifier corners = r < 1 ? null : RoundedCorners.texture(r);
		if (corners == null) {
			return false;
		}
		int size = 2 * r;
		g.fill(x0 + r, y0, x1 - r, y1, color);
		if (y1 - r > y0 + r) {
			g.fill(x0, y0 + r, x0 + r, y1 - r, color);
			g.fill(x1 - r, y0 + r, x1, y1 - r, color);
		}
		g.blit(RenderPipelines.GUI_TEXTURED, corners, x0, y0, 0, 0, r, r, r, r, size, size, color);
		g.blit(RenderPipelines.GUI_TEXTURED, corners, x1 - r, y0, r, 0, r, r, r, r, size, size, color);
		g.blit(RenderPipelines.GUI_TEXTURED, corners, x0, y1 - r, 0, r, r, r, r, r, size, size, color);
		g.blit(RenderPipelines.GUI_TEXTURED, corners, x1 - r, y1 - r, r, r, r, r, r, r, size, size, color);
		return true;
	}
	//#endif

	@Override
	public void gradient(int x0, int y0, int x1, int y1, int top, int bottom) {
		g.fillGradient(x0, y0, x1, y1, tinted(top), tinted(bottom));
	}

	@Override
	public void text(String text, int x, int y, int color, boolean shadow) {
		color = tinted(color);
		// The game's font draws a colour with alpha 1-3 fully opaque (before 1.21.6 alpha 0 too): the last frame of
		// every fade would flash. Nothing visible is lost by skipping it.
		if ((color >>> 24) < 4) {
			return;
		}
		MenuFont menu = useMenuText ? menuFont() : null;
		if (menu != null && menu.width(text) >= 0) {
			menu.draw(this, text, x, y, color, shadow);
			return;
		}
		//#if MC >= 26.1
		g.text(font, text, x, y, color, shadow);
		//#else
		//#if MC < 1.21.6
		if (shadow && SmoothFont.on() && text.indexOf('\u00a7') < 0) {
			softShadowText(text, x, y, color);
			return;
		}
		//#endif
		g.drawString(font, text, x, y, color, shadow);
		//#endif
	}

	//#if MC < 1.21.6
	/**
	 * Text with the smooth font and a shadow: a solid shadow behind thin anti-aliased letters shows through
	 * their edges as gray, so the shadow is the same tint at half the opacity, half a GUI pixel behind.
	 */
	private void softShadowText(String text, int x, int y, int color) {
		int alpha = (color >>> 24) == 0 ? 255 : color >>> 24;
		// Never below 4: the game's font draws a colour with alpha 0 to 3 fully opaque (a fading chat line's shadow
		// came out solid black for one frame).
		int shadowColor = (Math.max(4, Math.round(alpha * 0.5f)) << 24) | ((color & 0xFCFCFC) >> 2);
		float offset = SmoothFont.shadowOffset();
		translate(offset, offset);
		g.drawString(font, text, x, y, shadowColor, false);
		translate(-offset, -offset);
		g.drawString(font, text, x, y, (alpha << 24) | (color & 0xFFFFFF), false);
	}
	//#endif

	@Override
	public int textWidth(String text) {
		MenuFont menu = useMenuText ? menuFont() : null;
		int menuWidth = menu == null ? -1 : menu.width(text);
		if (menuWidth >= 0) return menuWidth;
		long now = System.nanoTime();
		if (widthsFont != font || WIDTHS.size() > MAX_WIDTHS || now - widthsSince > WIDTHS_NANOS) {
			WIDTHS.clear();
			widthsFont = font;
			widthsSince = now;
		}
		Integer width = WIDTHS.get(text);
		if (width == null) {
			width = font.width(text);
			WIDTHS.put(text, width);
		}
		return width;
	}

	/**
	 * Text widths already measured: the HUD measures the same strings every
	 * frame, and the game works each one out glyph by glyph (with bidi
	 * reordering). Render thread only; forgotten now and then, so a reloaded
	 * font's widths come through.
	 */
	private static final java.util.HashMap<String, Integer> WIDTHS = new java.util.HashMap<String, Integer>();
	private static final int MAX_WIDTHS = 1024;
	private static final long WIDTHS_NANOS = 5_000_000_000L;
	private static Object widthsFont;
	private static long widthsSince;

	//#if MC >= 26.1
	static void clearTextWidths() {
		WIDTHS.clear();
		widthsFont = null;
		widthsSince = 0;
	}
	//#endif

	@Override
	public void texture(String key, int x, int y, int w, int h, float u, float v, int regionW, int regionH, int texW, int texH) {
		textureTinted(key, x, y, w, h, u, v, regionW, regionH, texW, texH, 0xFFFFFFFF);
	}

	@Override
	public void textureTinted(String key, int x, int y, int w, int h, float u, float v, int regionW, int regionH, int texW, int texH, int color) {
		Identifier id = key.startsWith("look:") ? look(key.substring(5))
				: key.startsWith("asset:") ? assetKey(key)
				: key.startsWith("dyn:") ? dynamic(key.substring(4)) : icon();
		if (id == null) {
			return;
		}
		blitTinted(id, x, y, w, h, u, v, regionW, regionH, texW, texH, tinted(color));
	}

	private void blitTinted(Identifier id, int x, int y, int w, int h, float u, float v, int regionW,
			int regionH, int texW, int texH, int color) {
		//#if MC >= 1.21.6
		g.blit(RenderPipelines.GUI_TEXTURED, id, x, y, u, v, w, h, regionW, regionH, texW, texH, color);
		//#elif MC >= 1.21.2
		g.blit(RenderType::guiTextured, id, x, y, u, v, w, h, regionW, regionH, texW, texH, color);
		//#else
		if (color != 0xFFFFFFFF) tintTexture(color);
		try {
			g.blit(id, x, y, w, h, u, v, regionW, regionH, texW, texH);
		} finally {
			if (color != 0xFFFFFFFF) tintTexture(0xFFFFFFFF);
		}
		//#endif
	}

	//#if MC < 1.21.2
	private void tintTexture(int color) {
		float r = (color >>> 16 & 255) / 255f;
		float green = (color >>> 8 & 255) / 255f;
		float b = (color & 255) / 255f;
		float a = (color >>> 24) / 255f;
		//#if MC >= 1.20
		g.setColor(r, green, b, a);
		//#elif MC >= 1.17
		com.mojang.blaze3d.systems.RenderSystem.setShaderColor(r, green, b, a);
		//#elif MC >= 1.15
		com.mojang.blaze3d.systems.RenderSystem.color4f(r, green, b, a);
		//#else
		com.mojang.blaze3d.platform.GlStateManager.color4f(r, green, b, a);
		//#endif
	}
	//#endif

	@Override
	public void item(Object stack, int x, int y) {
		net.minecraft.world.item.ItemStack item = (net.minecraft.world.item.ItemStack) stack;
		//#if MC >= 26.1
		g.item(item, x, y);
		g.itemDecorations(font, item, x, y);
		//#else
		g.renderItem(item, x, y);
		g.renderItemDecorations(font, item, x, y);
		//#endif
	}

	@Override
	public void itemIcon(Object stack, int x, int y) {
		net.minecraft.world.item.ItemStack item = (net.minecraft.world.item.ItemStack) stack;
		//#if MC >= 26.1
		g.item(item, x, y);
		//#else
		g.renderItem(item, x, y);
		//#endif
	}

	@Override
	public void player(int x0, int y0, int x1, int y1, int scale, int mouseX, int mouseY) {
		net.minecraft.client.player.LocalPlayer player = net.minecraft.client.Minecraft.getInstance().player;
		if (player == null) {
			return;
		}
		//#if MC >= 26.1
		net.minecraft.client.gui.screens.inventory.InventoryScreen.extractEntityInInventoryFollowsMouse(g, x0, y0, x1, y1, scale,
				0.0625f, mouseX, mouseY, player);
		//#elif MC >= 1.20.2
		net.minecraft.client.gui.screens.inventory.InventoryScreen.renderEntityInInventoryFollowsMouse(g, x0, y0, x1, y1, scale,
				0.0625f, mouseX, mouseY, player);
		//#else
		// Before 1.20.2 the preview is centered on one point, not a bounding box.
		int cx = (x0 + x1) / 2;
		int cy = (y0 + y1) / 2;
		//#if MC >= 1.20
		net.minecraft.client.gui.screens.inventory.InventoryScreen.renderEntityInInventoryFollowsMouse(g, cx, cy, scale,
				cx - mouseX, cy - mouseY, player);
		//#elif MC >= 1.19.4
		net.minecraft.client.gui.screens.inventory.InventoryScreen.renderEntityInInventoryFollowsMouse(g.pose(), cx, cy, scale,
				cx - mouseX, cy - mouseY, player);
		//#elif MC >= 1.15
		net.minecraft.client.gui.screens.inventory.InventoryScreen.renderEntityInInventory(cx, cy, scale,
				cx - mouseX, cy - mouseY, player);
		//#else
		net.minecraft.client.gui.screens.inventory.InventoryScreen.renderPlayerModel(cx, cy, scale,
				cx - mouseX, cy - mouseY, player);
		//#endif
		//#endif
	}

	@Override
	public void sprite(Object sprite, int x, int y, int w, int h) {
		//#if MC >= 1.21.6
		// 1.21.6+: Gui/Hud.getMobEffectSprite (and friends) hand back an id
		// straight into the GUI sprite atlas.
		g.blitSprite(RenderPipelines.GUI_TEXTURED, (Identifier) sprite, x, y, w, h);
		//#elif MC >= 1.21.2
		g.blitSprite(net.minecraft.client.renderer.RenderType::guiTextured,
				(net.minecraft.client.renderer.texture.TextureAtlasSprite) sprite, x, y, w, h);
		//#elif MC >= 1.14
		// Before 1.21.2 there's no GUI sprite atlas lookup for arbitrary sprites:
		// GameInfo hands back the actual TextureAtlasSprite (see effectSprite()).
		g.blit(x, y, w, h, 0, (net.minecraft.client.renderer.texture.TextureAtlasSprite) sprite);
		//#else
		// 1.13 has no effect sprites: the icons are cells of the inventory texture (18 px, 8 a row from y = 198).
		if (sprite instanceof Integer) {
			int cell = (Integer) sprite;
			g.blit(Compat.id("minecraft", "textures/gui/container/inventory.png"), x, y, w, h,
					cell % 8 * 18, 198 + cell / 8 * 18, 18, 18, 256, 256);
		}
		//#endif
	}

	@Override
	public void push() {
		//#if MC >= 1.21.6
		g.pose().pushMatrix();
		//#else
		g.pose().pushPose();
		//#endif
	}

	@Override
	public void pop() {
		//#if MC >= 1.21.6
		g.pose().popMatrix();
		//#else
		g.pose().popPose();
		//#endif
	}

	@Override
	public void translate(float x, float y) {
		//#if MC >= 1.21.6
		g.pose().translate(x, y);
		//#else
		g.pose().translate(x, y, 0);
		//#endif
	}

	@Override
	public void scale(float s) {
		//#if MC >= 1.21.6
		g.pose().scale(s, s);
		//#else
		g.pose().scale(s, s, 1);
		//#endif
	}

	@Override
	public void rotate(float degrees) {
		Compat.turnZ(g.pose(), (float) Math.toRadians(degrees));
	}

	@Override
	public void scissor(int x0, int y0, int x1, int y1) {
		g.enableScissor(x0, y0, x1, y1);
	}

	@Override
	public void endScissor() {
		g.disableScissor();
	}
}
