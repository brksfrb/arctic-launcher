package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.TitlePanoramaTextures;
import net.minecraft.client.renderer.CubeMap;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * The title panorama's cube map binds a captured panorama's faces instead of the resource pack's while one is
 * chosen (see {@code TitlePanorama}); vanilla's spin, view and overlay are untouched. Optional (require = 0):
 * a mod that rewrites the cube map just leaves the usual panorama.
 */
@Mixin(CubeMap.class)
abstract class CubeMapMixin {
	//#if MC >= 1.21.5
	@ModifyArg(method = "render", require = 0, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/texture/TextureManager;getTexture(Lnet/minecraft/resources/Identifier;)Lnet/minecraft/client/renderer/texture/AbstractTexture;"))
	//#elif MC >= 1.17
	@ModifyArg(method = "render", require = 0, index = 1, at = @At(value = "INVOKE",
			target = "Lcom/mojang/blaze3d/systems/RenderSystem;setShaderTexture(ILnet/minecraft/resources/Identifier;)V"))
	//#elif MC >= 1.14
	@ModifyArg(method = "render", require = 0, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/texture/TextureManager;bind(Lnet/minecraft/resources/Identifier;)V"))
	//#else
	@ModifyArg(method = "method_19048", require = 0, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/texture/TextureManager;bind(Lnet/minecraft/resources/Identifier;)V"))
	//#endif
	private Identifier arctic$titlePanorama(Identifier id) {
		return TitlePanoramaTextures.remap(id);
	}
}
