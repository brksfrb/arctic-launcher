package com.arcticlauncher.legacy;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImageBackedTexture;

/**
 * Pictures the core draws itself (the Cosmetics screen's player and the items on its cards), shown as
 * textures: one per name, replaced in place while its size stays the same. Render thread.
 */
final class LegacyPixels {
	private static final java.util.Map<String, NativeImageBackedTexture> TEXTURES = new java.util.HashMap<String, NativeImageBackedTexture>();
	private static final java.util.Map<String, int[]> SIZES = new java.util.HashMap<String, int[]>();

	private LegacyPixels() {}

	/** Show {@code argb} (w×h, row by row) as the texture {@code dyn:<name>}; null if it couldn't be made. */
	static String upload(String name, int[] argb, int w, int h) {
		if (w <= 0 || h <= 0 || argb.length < w * h) {
			return null;
		}
		NativeImageBackedTexture texture = TEXTURES.get(name);
		int[] size = SIZES.get(name);
		if (texture == null || size[0] != w || size[1] != h) {
			if (texture != null) {
				texture.clearGlId();
			}
			texture = new NativeImageBackedTexture(w, h);
			TEXTURES.put(name, texture);
			SIZES.put(name, new int[] {w, h});
			MinecraftClient.getInstance().getTextureManager().loadTexture(LegacyTextures.dyn(name), texture);
		}
		System.arraycopy(argb, 0, texture.getPixels(), 0, w * h);
		texture.upload();
		return "dyn:" + name;
	}
}
