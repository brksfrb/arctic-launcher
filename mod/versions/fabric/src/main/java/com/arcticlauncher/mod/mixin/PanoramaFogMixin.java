package com.arcticlauncher.mod.mixin;

//#if MC < 1.21.6
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla tints the fog colour toward the sunrise/sunset colour by dot(look direction, sun direction), so at
 * dusk every cube face of a panorama gets a different horizon colour and the faces don't join. While a panorama
 * renders (and only then) the look direction is one fixed direction, at a right angle to the sun's path, so the
 * tint is the same on all six faces. Otherwise the game's own look direction passes through unchanged.
 * (1.21.6 to 1.21.10 do this in {@link PanoramaFogEnvironmentMixin}; 1.21.11 and later already use a fixed
 * panorama direction themselves.)
 */
@Mixin(FogRenderer.class)
abstract class PanoramaFogMixin {
	//#if MC >= 1.21.3
	@WrapOperation(method = "computeFogColor", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getLookVector()Lorg/joml/Vector3f;"))
	private static org.joml.Vector3f arctic$look(net.minecraft.client.Camera camera, Operation<org.joml.Vector3f> original) {
		return com.arcticlauncher.mod.PanoramaFog.look(original.call(camera));
	}
	//#elif MC >= 1.19.3
	@WrapOperation(method = "setupColor", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getLookVector()Lorg/joml/Vector3f;"))
	private static org.joml.Vector3f arctic$look(net.minecraft.client.Camera camera, Operation<org.joml.Vector3f> original) {
		return com.arcticlauncher.mod.PanoramaFog.look(original.call(camera));
	}
	//#elif MC >= 1.15
	@WrapOperation(method = "setupColor", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getLookVector()Lcom/mojang/math/Vector3f;"))
	private static com.mojang.math.Vector3f arctic$look(net.minecraft.client.Camera camera, Operation<com.mojang.math.Vector3f> original) {
		return com.arcticlauncher.mod.PanoramaFog.look(original.call(camera));
	}
	//#elif MC >= 1.14
	@WrapOperation(method = "setLandFogColor", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getLookVector()Lnet/minecraft/world/phys/Vec3;"))
	private static net.minecraft.world.phys.Vec3 arctic$look(net.minecraft.client.Camera camera, Operation<net.minecraft.world.phys.Vec3> original) {
		return com.arcticlauncher.mod.PanoramaFog.look(original.call(camera));
	}
	//#else
	@WrapOperation(method = "method_19055", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewVector(F)Lnet/minecraft/world/phys/Vec3;"))
	private static net.minecraft.world.phys.Vec3 arctic$look(net.minecraft.world.entity.Entity entity, float partialTick, Operation<net.minecraft.world.phys.Vec3> original) {
		return com.arcticlauncher.mod.PanoramaFog.look(original.call(entity, partialTick));
	}
	//#endif
}
//#endif
