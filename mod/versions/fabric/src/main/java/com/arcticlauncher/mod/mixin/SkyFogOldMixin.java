package com.arcticlauncher.mod.mixin;

//#if MC >= 1.13 && MC < 1.21.2
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.SmoothSkies;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//#if MC >= 1.15
import com.mojang.blaze3d.systems.RenderSystem;
//#else
import com.mojang.blaze3d.platform.GlStateManager;
//#endif
import net.minecraft.client.renderer.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Smooth Skies, Smooth Sky Fog and Clear Skies on 1.13 to 1.21.1, where setupFog hands the fog distances to the GPU
 * state as two calls, start then end. The start is held back until the end is known, then both are decided together:
 * the sky's fog (it starts at 0) ends out of sight (Clear Skies); any other fog starts earlier on a long view (Smooth
 * Sky Fog). Runs ahead of Fog's own hook (priority 900), which stretches both distances afterwards.
 */
@Mixin(value = FogRenderer.class, priority = 900)
abstract class SkyFogOldMixin {
	/** The start the game just set, waiting for its end. NaN when there is none. */
	private static float arctic$pendingStart = Float.NaN;

	//#if MC >= 1.17
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;setShaderFogStart(F)V"), require = 1)
	//#elif MC >= 1.15
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;fogStart(F)V"), require = 1)
	//#elif MC >= 1.14
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogStart(F)V"), require = 1)
	//#else
	@WrapOperation(method = "method_19054", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogStart(F)V"), require = 1)
	//#endif
	private static void arctic$start(float start, Operation<Void> original) {
		arctic$pendingStart = start;
		original.call(start);
	}

	//#if MC >= 1.17
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;setShaderFogEnd(F)V"), require = 1)
	//#elif MC >= 1.15
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;fogEnd(F)V"), require = 1)
	//#elif MC >= 1.14
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogEnd(F)V"), require = 1)
	//#else
	@WrapOperation(method = "method_19054", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogEnd(F)V"), require = 1)
	//#endif
	private static void arctic$end(float end, Operation<Void> original) {
		float start = arctic$pendingStart;
		arctic$pendingStart = Float.NaN;
		if (!Float.isNaN(start) && SmoothSkies.on(ArcticClient.config())) {
			if (start == 0f) {
				end = SmoothSkies.skyFogEnd(end);
			} else {
				float moved = SmoothSkies.fogStart(start, end);
				if (moved != start) {
					//#if MC >= 1.17
					RenderSystem.setShaderFogStart(moved);
					//#elif MC >= 1.15
					RenderSystem.fogStart(moved);
					//#else
					GlStateManager.fogStart(moved);
					//#endif
				}
			}
		}
		original.call(end);
	}
}
//#endif
