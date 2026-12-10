package com.arcticlauncher.mod;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;

/**
 * Pictures the core draws itself (the Cosmetics screen's player and the items on its cards), shown as
 * textures: one per name, replaced in place while its size stays the same. Render thread.
 */
final class DynPixels {
	private static final java.util.Map<String, DynamicTexture> TEXTURES = new java.util.HashMap<>();

	private DynPixels() {}

	/** Show {@code argb} (w×h, row by row) as the texture {@code dyn:<name>}; null if it couldn't be made. */
	static String upload(String name, int[] argb, int w, int h) {
		if (w <= 0 || h <= 0 || argb.length < w * h) {
			return null;
		}
		DynamicTexture texture = TEXTURES.get(name);
		NativeImage image = texture == null ? null : texture.getPixels();
		if (image == null || image.getWidth() != w || image.getHeight() != h) {
			if (texture != null) {
				texture.close();
			}
			texture = Compat.texture("Arctic " + name, new NativeImage(w, h, false));
			TEXTURES.put(name, texture);
			Minecraft.getInstance().getTextureManager().register(Compat.id(ArcticMod.ID, "dyn/" + name), texture);
			image = texture.getPixels();
			if (image == null) {
				return null;
			}
		}
		for (int y = 0; y < h; y++) {
			int row = y * w;
			for (int x = 0; x < w; x++) {
				int c = argb[row + x];
				//#if MC >= 1.21.2
				image.setPixel(x, y, c);
				//#else
				// The image holds ABGR before 1.21.2.
				image.setPixelRGBA(x, y, (c & 0xFF00FF00) | (c & 0xFF) << 16 | (c >> 16) & 0xFF);
				//#endif
			}
		}
		texture.upload();
		return "dyn:" + name;
	}
}
