package com.arcticlauncher.mod.mixin;

//#if MC < 1.14
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.Features;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Camera alignment and third-person collision checks on 1.13. Its mappings name yaw xRot and pitch yRotO. */
@Mixin(GameRenderer.class)
abstract class FreelookCamera13Mixin {
	@ModifyExpressionValue(method = "method_19084", at = {
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/Entity;xRot:F"),
			@At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewYRot(F)F")})
	private float arctic$lookYaw(float original) {
		Features f = ArcticClient.features();
		return f != null && f.freelook() ? f.lookYaw() : original;
	}

	@ModifyExpressionValue(method = "method_19084", at = {
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/Entity;yRotO:F"),
			@At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewXRot(F)F")})
	private float arctic$lookPitch(float original) {
		Features f = ArcticClient.features();
		return f != null && f.freelook() ? f.lookPitch() : original;
	}
}
//#endif
