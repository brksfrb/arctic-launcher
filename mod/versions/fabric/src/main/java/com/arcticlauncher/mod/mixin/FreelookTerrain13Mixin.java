package com.arcticlauncher.mod.mixin;

//#if MC < 1.14
import com.arcticlauncher.mod.Compat;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Compare and cache the rendered angles when deciding whether to rebuild the visible chunk list. */
@Mixin(LevelRenderer.class)
abstract class FreelookTerrain13Mixin {
	@ModifyExpressionValue(method = "method_9906", at =
			@At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewYRot(F)F"))
	private float arctic$lookYaw(float original) {
		return Compat.cameraYaw(original);
	}

	@ModifyExpressionValue(method = "method_9906", at =
			@At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewXRot(F)F"))
	private float arctic$lookPitch(float original) {
		return Compat.cameraPitch(original);
	}
}
//#endif
