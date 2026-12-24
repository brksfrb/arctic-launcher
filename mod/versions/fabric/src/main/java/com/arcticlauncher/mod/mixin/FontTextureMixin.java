package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.5
//#if MC >= 26.1
import com.arcticlauncher.mod.ArcticPacks;
//#endif
//#if MC >= 1.21.9
import com.arcticlauncher.mod.ScaledInter;
//#else
import com.arcticlauncher.mod.ScaledFont;
//#endif
import com.mojang.blaze3d.systems.RenderSystem;
//#if MC >= 26.3
import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.nio.ByteBuffer;
//#elif MC >= 1.21.11
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
//#else
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
//#endif
import net.minecraft.client.gui.font.FontTexture;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * With the smooth font on (26.1+), glyph textures scale smoothly (linear) instead
 * of pixel-sharp (nearest), so the oversampled TrueType glyphs look clean
 * at any GUI scale. Font textures are rebuilt when resources reload. The
 * smooth font's size buckets (see {@link com.arcticlauncher.mod.TextDrawScale}), which are always
 * drawn shrunk, filter linearly on every version from 1.21.5.
 *
 * <p>Vanilla {@link FontTexture} allocates its 256x256 GPU texture without zero-clearing it and
 * uses a repeating sampler. Under {@code NEAREST} filtering the 1px gutter between packed glyphs
 * is never sampled, but under {@code LINEAR} filtering sampling at {@code x + 0.01f} blends 49%
 * from that uninitialized 1px gutter (and wraps at {@code x = 0}), producing visible boxes around
 * glowing sign text and 3D nametags. Zero-clearing the atlas on creation and clamping to edge
 * eliminates the artifact completely without clipping small glyphs.
 */
@Mixin(FontTexture.class)
abstract class FontTextureMixin {
	@Shadow
	@Final
	private boolean colored;

	//#if MC >= 26.4
	@Shadow
	@Final
	private net.minecraft.client.renderer.texture.TextureResources texture;
	//#endif

	@Unique
	private boolean arctic$linear;

	//#if MC >= 1.21.11
	//#if MC >= 26.3
	private static final String GET_REPEAT = "Lcom/mojang/blaze3d/systems/SamplerCache;getRepeat(Lcom/mojang/renderpearl/api/textures/FilterMode;)Lcom/mojang/renderpearl/api/textures/GpuSampler;";
	//#else
	private static final String GET_REPEAT = "Lcom/mojang/blaze3d/systems/SamplerCache;getRepeat(Lcom/mojang/blaze3d/textures/FilterMode;)Lcom/mojang/blaze3d/textures/GpuSampler;";
	//#endif

	@Redirect(method = "<init>", at = @At(value = "INVOKE", target = GET_REPEAT))
	private GpuSampler arctic$sampler(SamplerCache cache, FilterMode original) {
		//#if MC >= 26.1
		boolean linear = ScaledInter.baking() || ArcticPacks.smoothFontOn();
		//#else
		boolean linear = ScaledInter.baking();
		//#endif
		this.arctic$linear = linear;
		return linear ? cache.getClampToEdge(FilterMode.LINEAR) : cache.getRepeat(original);
	}
	//#else
	private static final String NEAREST = "Lcom/mojang/blaze3d/textures/FilterMode;NEAREST:Lcom/mojang/blaze3d/textures/FilterMode;";

	@Redirect(method = "<init>", at = @At(value = "FIELD", target = NEAREST))
	private FilterMode arctic$filter() {
		//#if MC >= 1.21.9
		boolean linear = ScaledInter.baking();
		//#else
		boolean linear = ScaledFont.baking();
		//#endif
		this.arctic$linear = linear;
		return linear ? FilterMode.LINEAR : FilterMode.NEAREST;
	}
	//#endif

	@Inject(method = "<init>", at = @At("TAIL"))
	private void arctic$clearAtlas(CallbackInfo ci) {
		if (!this.arctic$linear) {
			return;
		}
		//#if MC >= 26.4
		GpuTexture tex = this.texture.texture();
		//#else
		GpuTexture tex = ((net.minecraft.client.renderer.texture.AbstractTexture) (Object) this).getTexture();
		//#endif
		if (tex == null) {
			return;
		}
		int w = tex.getWidth(0);
		int h = tex.getHeight(0);
		if (w <= 0 || h <= 0) {
			return;
		}
		try {
			//#if MC >= 26.3
			ByteBuffer zeros = ByteBuffer.allocateDirect(this.colored ? w * h * 4 : w * h);
			RenderSystem.getDevice().createCommandEncoder().writeToTexture(tex, zeros, 0, 0, 0, 0, w, h);
			//#else
			try (NativeImage blank = new NativeImage(this.colored ? NativeImage.Format.RGBA : NativeImage.Format.LUMINANCE, w, h, true)) {
				RenderSystem.getDevice().createCommandEncoder().writeToTexture(tex, blank);
			}
			//#endif
		} catch (RuntimeException ignored) {
		}
	}
}
//#endif
