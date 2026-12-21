package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.SmoothSkies;
//#if MC < 1.8
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//#endif
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
//#if MC < 1.8
import org.lwjgl.opengl.GL11;
//#endif

/**
 * Smooth Skies on the projection and the fog: Fix Skybox Clipping (the far plane never ends inside the sky dome),
 * Smooth Sky Fog (the terrain fog starts earlier on a long view) and, on 1.7.10, Clear Skies (the sky's fog ends out
 * of sight). Runs before Fog's own hook, which then stretches the result (the ratio survives).
 */
@Mixin(GameRenderer.class)
abstract class SkyGameRendererLegacyMixin {
	@Shadow
	private float viewDistance;

	//#if MC >= 1.8
	/** The first perspective of renderWorld is the sky pass's (the second restores the world's). */
	@ModifyArg(method = "renderWorld(IFJ)V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/glu/Project;gluPerspective(FFFF)V", ordinal = 0, remap = false), index = 3, require = 1)
	//#else
	/** 1.7.10 draws the sky with the world's projection, the one gluPerspective of setupCamera. */
	@ModifyArg(method = "setupCamera(FI)V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/glu/Project;gluPerspective(FFFF)V", ordinal = 0, remap = false), index = 3, require = 1)
	//#endif
	private float arctic$skyFar(float far) {
		return SmoothSkies.farPlane(far);
	}

	//#if MC >= 1.8
	@ModifyArg(method = "renderFog(IF)V", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogStart(F)V"), index = 0, require = 1)
	private float arctic$fogStart(float start) {
		return SmoothSkies.fogStart(start, viewDistance);
	}
	//#else
	/** The start the game last handed to GL: the sky's fog starts at 0 (everything else further out). */
	private static float arctic$lastStart = Float.NaN;

	/** 1.7.10 sets the fog with glFogf itself: the start is moved for the terrain, the end of the sky's fog out of sight. */
	@WrapOperation(method = "renderFog(IF)V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glFogf(IF)V", remap = false), require = 1)
	private void arctic$fog(int name, float value, Operation<Void> original) {
		if (name == GL11.GL_FOG_START) {
			arctic$lastStart = value;
			value = SmoothSkies.fogStart(value, viewDistance);
		} else if (name == GL11.GL_FOG_END) {
			if (arctic$lastStart == 0f) {
				value = SmoothSkies.skyFogEnd(value);
			}
			arctic$lastStart = Float.NaN;
		}
		original.call(name, value);
	}
	//#endif
}
