//#if MC >= 1.18
package com.arcticlauncher.mod;

import com.arcticlauncher.client.loading.LoadingTextures;
import com.mojang.blaze3d.platform.NativeImage;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/** The loading screen's textures: linearly filtered, made from pixels and never touched by a resource reload. */
final class LoadingPixels implements LoadingTextures {
	static final LoadingPixels INSTANCE = new LoadingPixels();
	/** What {@code Gfx.texture} calls these: "load:" and the name. */
	static final String PREFIX = "load:";

	private static final class Entry {
		final Identifier id;
		final DynamicTexture texture;

		Entry(Identifier id, DynamicTexture texture) {
			this.id = id;
			this.texture = texture;
		}
	}

	private static final class Staged {
		final String name;
		final NativeImage image;

		Staged(String name, NativeImage image) {
			this.name = name;
			this.image = image;
		}
	}

	/** By key, so drawing looks a texture up without building a name. Render thread. */
	private final Map<String, Entry> live = new HashMap<>();

	private LoadingPixels() {}

	/** The texture behind a key, or null. */
	Identifier id(String key) {
		Entry entry = live.get(key);
		return entry == null ? null : entry.id;
	}

	@Override
	public Object stage(String name, int[] argb, int w, int h) {
		NativeImage image = new NativeImage(w, h, false);
		copy(argb, image, w, h);
		return new Staged(name, image);
	}

	@Override
	public String publish(Object staged) {
		Staged s = (Staged) staged;
		String key = PREFIX + s.name;
		release(key);
		Identifier id = Compat.id(ArcticMod.ID, "loading/" + s.name);
		DynamicTexture texture = Compat.smoothTexture("Arctic loading " + s.name, s.image); // i18n-ignore: debug label
		Compat.registerTexture(id, texture);
		live.put(key, new Entry(id, texture));
		return key;
	}

	@Override
	public void discard(Object staged) {
		((Staged) staged).image.close();
	}

	@Override
	public String stream(String name, int[] argb, int w, int h) {
		Entry entry = live.get(PREFIX + name);
		NativeImage image = entry == null ? null : entry.texture.getPixels();
		if (image == null || image.getWidth() != w || image.getHeight() != h) {
			return publish(stage(name, argb, w, h));
		}
		copy(argb, image, w, h);
		entry.texture.upload();
		//#if MC < 1.21.5
		// Uploading puts the texture back to unfiltered.
		entry.texture.setFilter(true, false);
		//#endif
		return PREFIX + name;
	}

	@Override
	public void release(String key) {
		Entry entry = key == null ? null : live.remove(key);
		if (entry == null) {
			return;
		}
		Minecraft.getInstance().getTextureManager().release(entry.id);
		//#if MC >= 26.4
		ClientTexture.release(entry.id);
		//#else
		// The manager frees the texture, not always the pixels behind it.
		entry.texture.close();
		//#endif
	}

	private static void copy(int[] argb, NativeImage image, int w, int h) {
		for (int y = 0, i = 0; y < h; y++) {
			for (int x = 0; x < w; x++, i++) {
				int c = argb[i];
				//#if MC >= 1.21.2
				image.setPixel(x, y, c);
				//#else
				// The image holds ABGR before 1.21.2.
				image.setPixelRGBA(x, y, (c & 0xFF00FF00) | (c & 0xFF) << 16 | (c >> 16) & 0xFF);
				//#endif
			}
		}
	}
}
//#endif
