package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.2 && MC < 26.1
import com.arcticlauncher.mod.CustomSkyGL;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SkyRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Custom Sky from 1.21.2 to 1.21.11 (the sky has a renderer of its own): resource packs' sky layers go in where
 * OptiFine puts them, after the sky's colour and the sunrise and before the sun, moon and stars. The End's go over
 * its own sky. The camera's turn is in the model-view stack here; the projection is the frame's.
 */
@Mixin(SkyRenderer.class)
abstract class CustomSkyMixin {
	@Inject(method = "renderSunMoonAndStars", at = @At("HEAD"), require = 0)
	private void arctic$customSky(CallbackInfo ci) {
		//#if MC >= 1.21.4 && MC < 1.21.9
		// The sunrise waits in the buffer source until the sun and moon are done: draw it now, so it stays under the layers.
		Minecraft.getInstance().renderBuffers().bufferSource().endBatch();
		//#endif
		arctic$draw(true);
	}

	@Inject(method = "renderEndSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(CallbackInfo ci) {
		arctic$draw(false);
	}

	private static void arctic$draw(boolean inSky) {
		//#if MC >= 1.21.6
		org.joml.Matrix4fc projection = com.arcticlauncher.mod.TextProjection.current();
		if (projection == null) {
			return;
		}
		CustomSkyGL.projection(projection);
		//#else
		CustomSkyGL.projection(RenderSystem.getProjectionMatrix());
		//#endif
		CustomSkyGL.view(RenderSystem.getModelViewStack());
		//#if MC >= 1.21.5
		float partialTick = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
		//#else
		float partialTick = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
		//#endif
		CustomSkyGL.draw(partialTick, inSky);
	}
}
//#endif
