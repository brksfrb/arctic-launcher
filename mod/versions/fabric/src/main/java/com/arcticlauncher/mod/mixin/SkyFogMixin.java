package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.6
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.SmoothSkies;
import com.arcticlauncher.client.config.ClientConfig;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Smooth Skies, Smooth Sky Fog (the terrain fog starts earlier on a long view, so it no longer ends in a hard
 * edge) and Clear Skies (the sky's own fog is pushed out of sight). Runs at the same point as Fog's FogBufferMixin,
 * first: both only scale or move distances of the same FogData, and Fog's stretch keeps the start/end ratio.
 */
@Mixin(value = FogRenderer.class, priority = 900)
abstract class SkyFogMixin {
	@ModifyVariable(method = "setupFog", at = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/fog/FogData;renderDistanceEnd:F", opcode = 181, shift = At.Shift.AFTER), ordinal = 0, require = 1)
	private FogData arctic$smoothSky(FogData data) {
		ClientConfig c = ArcticClient.config();
		if (data != null && SmoothSkies.on(c)) {
			data.renderDistanceStart = SmoothSkies.fogStart(data.renderDistanceStart, data.renderDistanceEnd, c);
			data.environmentalStart = SmoothSkies.fogStart(data.environmentalStart, data.environmentalEnd, c);
			data.skyEnd = SmoothSkies.skyFogEnd(data.skyEnd, c);
		}
		return data;
	}
}
//#endif
