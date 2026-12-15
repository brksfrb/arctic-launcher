package com.arcticlauncher.mod.mixin;

//#if MC < 1.14
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.Features;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.render.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Particle facing on 1.13. Its mappings name yaw xRot and pitch yRotO. */
@Mixin(Camera.class)
abstract class FreelookParticles13Mixin {
	@ModifyExpressionValue(method = "method_18134", at =
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/player/Player;xRot:F"))
	private static float arctic$lookYaw(float original) {
		Features f = ArcticClient.features();
		return f != null && f.freelook() ? f.lookYaw() : original;
	}

	@ModifyExpressionValue(method = "method_18134", at =
			@At(value = "FIELD", target = "Lnet/minecraft/world/entity/player/Player;yRotO:F"))
	private static float arctic$lookPitch(float original) {
		Features f = ArcticClient.features();
		return f != null && f.freelook() ? f.lookPitch() : original;
	}
}
//#endif
