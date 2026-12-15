//#if MC >= 26.4
package com.arcticlauncher.mod.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep the overlay writable for Hit Color until the view is disposed. */
@Mixin(OverlayTexture.class)
abstract class OverlayTextureAccess {
	@WrapWithCondition(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/textures/GpuTexture;close()V"))
	private boolean arctic$keepOverlay(GpuTexture texture) {
		return false;
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void arctic$releaseOverlay(CallbackInfo ci) {
		((OverlayTexture) (Object) this).getTextureView().texture().close();
	}
}
//#elif MC >= 1.15
package com.arcticlauncher.mod.mixin;

import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The hurt-tint texture, recolored for Hit color. */
@Mixin(OverlayTexture.class)
public interface OverlayTextureAccess {
	@Accessor("texture")
	DynamicTexture arctic$texture();
}
//#endif
