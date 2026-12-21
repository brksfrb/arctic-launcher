package com.arcticlauncher.legacy.mixin;

//#if MC >= 1.8
import com.arcticlauncher.client.SmoothSkies;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Smooth Skies on the projection and the fog: Fix Skybox Clipping (the sky pass's far plane, twice the render
 * distance, never ends inside the sky dome) and Smooth Sky Fog (the terrain fog starts earlier on a long view).
 * Runs before Fog's own hook in GlStateManager.fogStart, which then stretches the result (the ratio survives).
 */
@Mixin(GameRenderer.class)
abstract class SkyGameRendererLegacyMixin {
	@Shadow
	private float viewDistance;

	/** The first perspective of renderWorld is the sky pass's (the second restores the world's). */
	@ModifyArg(method = "renderWorld(IFJ)V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/glu/Project;gluPerspective(FFFF)V", ordinal = 0, remap = false), index = 3, require = 0)
	private float arctic$skyFar(float far) {
		return SmoothSkies.farPlane(far);
	}

	@ModifyArg(method = "renderFog(IF)V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogStart(F)V"), index = 0, require = 0)
	private float arctic$fogStart(float start) {
		return SmoothSkies.fogStart(start, viewDistance);
	}
}
//#endif
