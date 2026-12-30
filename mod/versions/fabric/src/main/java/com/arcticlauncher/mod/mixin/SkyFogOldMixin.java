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
//#if MC >= 1.14
import net.minecraft.client.Camera;
//#endif
import net.minecraft.client.renderer.FogRenderer;
//#if MC < 1.15
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Smooth Skies, Smooth Sky Fog and Clear Skies on 1.13 to 1.21.1, where setupFog hands the fog distances to the GPU
 * state as two calls, start then end. The start is held back until the end is known, then both are decided together:
 * the plain sky's fog ends out of sight (Clear Skies); any other fog starts earlier on a long view (Smooth
 * Sky Fog). Runs ahead of Fog's own hook (priority 900), which stretches both distances afterwards.
 */
@Mixin(value = FogRenderer.class, priority = 900)
abstract class SkyFogOldMixin {
	/** The start the game just set, waiting for its end. NaN when there is none. */
	private static float arctic$pendingStart = Float.NaN;
	/** True while the setup being run is the sky pass's. */
	private static boolean arctic$sky;
	/** The view distance the running setup was given (the end of the plain sky fog). */
	private static float arctic$distance = Float.NaN;

	//#if MC >= 1.19
	@Inject(method = "setupFog(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/FogRenderer$FogMode;FZF)V", at = @At("HEAD"), require = 1)
	private static void arctic$enter(Camera camera, FogRenderer.FogMode mode, float distance, boolean thick, float partial, CallbackInfo ci) {
		arctic$sky = mode == FogRenderer.FogMode.FOG_SKY;
		arctic$distance = distance;
		arctic$pendingStart = Float.NaN;
	}

	@Inject(method = "setupFog(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/FogRenderer$FogMode;FZF)V", at = @At("RETURN"), require = 1)
	private static void arctic$leave(Camera camera, FogRenderer.FogMode mode, float distance, boolean thick, float partial, CallbackInfo ci) {
		arctic$reset();
	}
	//#elif MC >= 1.15
	@Inject(method = "setupFog(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/FogRenderer$FogMode;FZ)V", at = @At("HEAD"), require = 1)
	private static void arctic$enter(Camera camera, FogRenderer.FogMode mode, float distance, boolean thick, CallbackInfo ci) {
		arctic$sky = mode == FogRenderer.FogMode.FOG_SKY;
		arctic$distance = distance;
		arctic$pendingStart = Float.NaN;
	}

	@Inject(method = "setupFog(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/FogRenderer$FogMode;FZ)V", at = @At("RETURN"), require = 1)
	private static void arctic$leave(Camera camera, FogRenderer.FogMode mode, float distance, boolean thick, CallbackInfo ci) {
		arctic$reset();
	}
	//#else
	@Shadow @Final private GameRenderer renderer;

	//#if MC >= 1.14
	/** 1.13 and 1.14 pass the pass as an int: -1 is the sky's. */
	@Inject(method = "setupFog(Lnet/minecraft/client/Camera;I)V", at = @At("HEAD"), require = 1)
	private void arctic$enter(Camera camera, int mode, CallbackInfo ci) {
	//#else
	@Inject(method = "method_19054(IF)V", at = @At("HEAD"), require = 1)
	private void arctic$enter(int mode, float partial, CallbackInfo ci) {
	//#endif
		arctic$sky = mode == -1;
		arctic$distance = renderer.getRenderDistance();
		arctic$pendingStart = Float.NaN;
	}

	//#if MC >= 1.14
	@Inject(method = "setupFog(Lnet/minecraft/client/Camera;I)V", at = @At("RETURN"), require = 1)
	private void arctic$leave(Camera camera, int mode, CallbackInfo ci) {
	//#else
	@Inject(method = "method_19054(IF)V", at = @At("RETURN"), require = 1)
	private void arctic$leave(int mode, float partial, CallbackInfo ci) {
	//#endif
		arctic$reset();
	}
	//#endif

	private static void arctic$reset() {
		arctic$sky = false;
		arctic$distance = Float.NaN;
		arctic$pendingStart = Float.NaN;
	}

	//#if MC >= 1.17
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;setShaderFogStart(F)V"), require = 1)
	//#elif MC >= 1.15
	// Forge 1.16.5 moves fogStart/fogEnd into a new setupFog overload. Keep both the
	// Mojang/Forge name and Fabric's Intermediary name (method_3211 on 1.15-1.16.5):
	// a regex selector is not always rewritten by the refmap.
	@WrapOperation(method = "/setupFog|method_3211/", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;fogStart(F)V"), require = 1)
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
	@WrapOperation(method = "/setupFog|method_3211/", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;fogEnd(F)V"), require = 1)
	//#elif MC >= 1.14
	@WrapOperation(method = "setupFog", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogEnd(F)V"), require = 1)
	//#else
	@WrapOperation(method = "method_19054", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;fogEnd(F)V"), require = 1)
	//#endif
	private static void arctic$end(float end, Operation<Void> original) {
		float start = arctic$pendingStart;
		arctic$pendingStart = Float.NaN;
		if (!Float.isNaN(start) && SmoothSkies.on(ArcticClient.config())) {
			if (SmoothSkies.isPlainSkyFog(arctic$sky, start, end, arctic$distance)) {
				end = SmoothSkies.skyFogEnd(end);
			} else if (!arctic$sky) {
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
