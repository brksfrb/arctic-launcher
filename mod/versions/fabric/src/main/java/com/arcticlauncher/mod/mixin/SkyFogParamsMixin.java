package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.2 && MC < 1.21.6
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.SmoothSkies;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.FogParameters;
import net.minecraft.client.renderer.FogRenderer;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Smooth Skies, Smooth Sky Fog and Clear Skies on 1.21.2 to 1.21.5, where setupFog returns the finished
 * FogParameters: the sky's fog ends out of sight (Clear Skies), any other fog starts earlier on a long view (Smooth
 * Sky Fog). Runs ahead of Fog's own hook (priority 900), which then stretches the result; the start/end ratio survives.
 */
@Mixin(value = FogRenderer.class, priority = 900)
abstract class SkyFogParamsMixin {
	@Inject(method = "setupFog", at = @At("RETURN"), cancellable = true, require = 1)
	private static void arctic$smoothSky(Camera camera, FogRenderer.FogMode mode, Vector4f color, float distance, boolean thick, float partial, CallbackInfoReturnable<FogParameters> cir) {
		FogParameters fog = cir.getReturnValue();
		if (fog == null || !SmoothSkies.on(ArcticClient.config())) {
			return;
		}
		float start = fog.start();
		float end = fog.end();
		boolean sky = mode == FogRenderer.FogMode.FOG_SKY;
		if (SmoothSkies.isPlainSkyFog(sky, start, end, distance)) {
			// only the open air's sky fog (it ends at the view distance): lava, powder snow, blindness and darkness
			// also come back in the sky pass, start at 0 and end a few blocks out, and stay as they are
			end = SmoothSkies.skyFogEnd(end);
		} else if (!sky) {
			start = SmoothSkies.fogStart(start, end);
		}
		if (start != fog.start() || end != fog.end()) {
			cir.setReturnValue(new FogParameters(start, end, fog.shape(), fog.red(), fog.green(), fog.blue(), fog.alpha()));
		}
	}
}
//#endif
