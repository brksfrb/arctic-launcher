package com.arcticlauncher.mod.mixin;

//#if MC < 1.14
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.Features;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Name tags and other billboards on 1.13. Its mappings name yaw xRot and pitch yRotO. */
@Mixin(EntityRenderDispatcher.class)
abstract class FreelookDispatcher13Mixin {
	@ModifyExpressionValue(method = "updateCamera", at = {
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/Entity;xRot:F"),
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/Entity;xRotO:F")})
	private float arctic$lookYaw(float original) {
		Features f = ArcticClient.features();
		return f != null && f.freelook() ? f.lookYaw() : original;
	}

	@ModifyExpressionValue(method = "updateCamera", at = {
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/Entity;yRotO:F"),
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/Entity;yRot:F")})
	private float arctic$lookPitch(float original) {
		Features f = ArcticClient.features();
		return f != null && f.freelook() ? f.lookPitch() : original;
	}
}
//#endif
