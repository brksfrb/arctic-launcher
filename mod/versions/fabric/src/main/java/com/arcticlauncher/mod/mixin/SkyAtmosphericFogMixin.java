package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.6
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.SmoothSkies;
import com.arcticlauncher.client.config.ClientConfig;
//#if MC >= 1.21.11
import net.minecraft.client.Camera;
//#else
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
//#endif
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Clear Skies on 1.21.6 and later: the sky's fog is pushed out of sight, but only the open air's own (atmospheric)
 * fog. Lava, powder snow, water, blindness and darkness each set their own sky end in their own environment, so they
 * are never reached from here. Runs at the same point as Fog's FogBufferMixin would see it, before Fog's stretch.
 */
@Mixin(value = AtmosphericFogEnvironment.class, priority = 900)
abstract class SkyAtmosphericFogMixin {
	//#if MC >= 1.21.11
	@Inject(method = "setupFog(Lnet/minecraft/client/renderer/fog/FogData;Lnet/minecraft/client/Camera;Lnet/minecraft/client/multiplayer/ClientLevel;FLnet/minecraft/client/DeltaTracker;)V", at = @At("RETURN"), require = 1)
	private void arctic$clearSky(FogData data, Camera camera, ClientLevel level, float renderDistance, DeltaTracker tracker, CallbackInfo ci) {
	//#else
	@Inject(method = "setupFog(Lnet/minecraft/client/renderer/fog/FogData;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/multiplayer/ClientLevel;FLnet/minecraft/client/DeltaTracker;)V", at = @At("RETURN"), require = 1)
	private void arctic$clearSky(FogData data, Entity entity, BlockPos pos, ClientLevel level, float renderDistance, DeltaTracker tracker, CallbackInfo ci) {
	//#endif
		ClientConfig c = ArcticClient.config();
		if (data != null && SmoothSkies.on(c)) {
			data.skyEnd = SmoothSkies.skyFogEnd(data.skyEnd, c);
		}
	}
}
//#endif
