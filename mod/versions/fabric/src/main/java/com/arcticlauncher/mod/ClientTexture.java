//#if MC >= 26.4
package com.arcticlauncher.mod;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

/** 26.4 external textures survive resource reloads. The provider leaves their lifetime to us. */
class ClientTexture implements AutoCloseable {
	private static final Map<Identifier, ClientTexture> LIVE = new HashMap<>();
	private final TextureResources resources;
	private NativeImage image;

	ClientTexture(Supplier<String> name, NativeImage image) {
		this(name, image, false);
	}

	ClientTexture(Supplier<String> name, NativeImage image, boolean smooth) {
		this.image = image;
		resources = smooth ? TextureResources.from2dImage(name, image, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR))
				: TextureResources.from2dImage(name, image);
	}

	void register(TextureManager manager, Identifier id) {
		manager.registerProvider(id, new ExternalTextureProvider(resources));
		ClientTexture old = LIVE.put(id, this);
		if (old != null && old != this) old.close();
	}

	static void release(Identifier id) {
		ClientTexture old = LIVE.remove(id);
		if (old != null) old.close();
	}

	NativeImage getPixels() {
		return image;
	}

	GpuTextureView getTextureView() {
		return resources.textureView();
	}

	com.mojang.renderpearl.api.textures.GpuSampler getSampler() {
		return resources.sampler();
	}

	void upload() {
		image.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), resources.texture());
	}

	@Override
	public void close() {
		if (image == null) return;
		image.close();
		image = null;
		resources.close();
	}
}
//#endif
