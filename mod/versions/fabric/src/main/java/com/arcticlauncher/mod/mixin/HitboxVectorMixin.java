//#if MC >= 1.21.5 && MC < 1.21.11
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.HitboxStyle;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
//#if MC >= 1.21.9
import net.minecraft.client.renderer.feature.HitboxFeatureRenderer;
//#else
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
//#endif

/**
 * The Hitboxes mod's look direction line, 1.21.5 to 1.21.10: the game draws the blue line from the hitboxes it
 * has collected for the frame, so a line that is switched off is left out of that drawing. (The boxes' colors and
 * the eye height are in {@code HitboxExtractMixin}.)
 */
//#if MC >= 1.21.9
@Mixin(HitboxFeatureRenderer.class)
//#else
@Mixin(EntityRenderDispatcher.class)
//#endif
abstract class HitboxVectorMixin {
	@Redirect(method = "renderHitboxesAndViewVector", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/ShapeRenderer;renderVector"
			+ "(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;Lorg/joml/Vector3f;Lnet/minecraft/world/phys/Vec3;I)V"),
			require = 1)
	private static void arctic$look(PoseStack pose, VertexConsumer consumer, Vector3f from, Vec3 to, int color) {
		ClientConfig c = ArcticClient.config();
		if (!HitboxStyle.active(c) || c.hitboxLookLine) {
			ShapeRenderer.renderVector(pose, consumer, from, to, color);
		}
	}
}
//#endif
