package com.arcticlauncher.mod.mixin;

//#if MC >= 1.17 && MC < 26.1
import com.arcticlauncher.client.SmoothSkies;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Smooth Skies, Fix Skybox Clipping on 1.17 to 1.21.11: the projection's far plane (getDepthFar, four times the render
 * distance) ends inside the sky disc at a low render distance. It never drops below the sky's reach now.
 */
@Mixin(GameRenderer.class)
abstract class SkyDepthFarMixin {
	@Inject(method = "getDepthFar", at = @At("RETURN"), cancellable = true, require = 1)
	private void arctic$skyFar(CallbackInfoReturnable<Float> cir) {
		float vanilla = cir.getReturnValueF();
		float far = SmoothSkies.farPlane(vanilla);
		if (far != vanilla) {
			cir.setReturnValue(far);
		}
	}
}
//#endif
