//#if MC >= 1.21.5 && MC < 1.21.11
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.HitboxStyle;
import com.arcticlauncher.mod.HitboxHooks;
import com.google.common.collect.ImmutableList;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.HitboxRenderState;
import net.minecraft.client.renderer.entity.state.HitboxesRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The Hitboxes mod's colors and parts, 1.21.5 to 1.21.10: the game collects an entity's boxes with their colors
 * before it draws them: white for the entity's own box, red at eye height. While the options differ from that,
 * the list the game made is changed (the entity's box takes its color, a part that is switched off is dropped)
 * and the game draws it as it always does.
 */
@Mixin(EntityRenderer.class)
abstract class HitboxExtractMixin {
	// The game has a second extractHitboxes (it fills a render state): the one that makes the list is picked by its descriptor.
	@Inject(method = "extractHitboxes(Lnet/minecraft/world/entity/Entity;FZ)Lnet/minecraft/client/renderer/entity/state/HitboxesRenderState;", at = @At("RETURN"), cancellable = true, require = 1)
	private void arctic$colors(Entity entity, float partial, boolean serverSide, CallbackInfoReturnable<HitboxesRenderState> cir) {
		ClientConfig c = ArcticClient.config();
		HitboxesRenderState state = cir.getReturnValue();
		if (state == null || !HitboxStyle.active(c)) {
			return;
		}
		int color = HitboxHooks.color(c, entity);
		ImmutableList.Builder<HitboxRenderState> out = ImmutableList.builder();
		for (HitboxRenderState box : state.hitboxes()) {
			if (HitboxStyle.isWhite(box.red(), box.green(), box.blue())) {
				if (c.hitboxBox) {
					out.add(new HitboxRenderState(box.x0(), box.y0(), box.z0(), box.x1(), box.y1(), box.z1(),
							box.offsetX(), box.offsetY(), box.offsetZ(),
							(color >> 16 & 0xFF) / 255f, (color >> 8 & 0xFF) / 255f, (color & 0xFF) / 255f));
				}
			} else if (!HitboxStyle.isRed(box.red(), box.green(), box.blue()) || c.hitboxEyeLine) {
				out.add(box);
			}
		}
		cir.setReturnValue(new HitboxesRenderState(state.viewX(), state.viewY(), state.viewZ(), out.build()));
	}
}
//#endif
