package com.arcticlauncher.mod.mixin;

//#if MC >= 1.13 && MC < 1.17
import com.arcticlauncher.client.SmoothSkies;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Smooth Skies, Fix Skybox Clipping on 1.13 to 1.16: the far plane of the projection the sky is drawn with ends
 * inside the sky disc at a low render distance. 1.13 and 1.14 set up a projection of their own for the sky pass (the
 * first perspective of render, twice the render distance); 1.15 and 1.16 draw it with the world's one projection (the
 * only perspective of getProjectionMatrix, four times the render distance).
 */
@Mixin(GameRenderer.class)
abstract class SkyProjectionOldMixin {
	//#if MC < 1.15
	@ModifyArg(method = "render(FJ)V", at = @At(value = "INVOKE", target = "Lcom/mojang/math/Matrix4f;perspective(DFFF)Lcom/mojang/math/Matrix4f;", ordinal = 0), index = 3, require = 1)
	//#else
	@ModifyArg(method = "getProjectionMatrix", at = @At(value = "INVOKE", target = "Lcom/mojang/math/Matrix4f;perspective(DFFF)Lcom/mojang/math/Matrix4f;", ordinal = 0), index = 3, require = 1)
	//#endif
	private float arctic$skyFar(float far) {
		return SmoothSkies.farPlane(far);
	}
}
//#endif
