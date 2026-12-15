package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.6 && MC < 1.21.11
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.fog.environment.AirBasedFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The same fixed sunset tint direction as {@link PanoramaFogMixin}, for 1.21.6 to 1.21.10, where the fog colour moved here. */
@Mixin(AirBasedFogEnvironment.class)
abstract class PanoramaFogEnvironmentMixin {
	@WrapOperation(method = "getBaseColor", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getLookVector()Lorg/joml/Vector3f;"))
	private static org.joml.Vector3f arctic$look(net.minecraft.client.Camera camera, Operation<org.joml.Vector3f> original) {
		return com.arcticlauncher.mod.PanoramaFog.look(original.call(camera));
	}
}
//#endif
