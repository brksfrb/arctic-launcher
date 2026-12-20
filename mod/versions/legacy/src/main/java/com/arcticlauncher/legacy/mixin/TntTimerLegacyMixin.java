package com.arcticlauncher.legacy.mixin;
//#if MC < 1.8
import com.arcticlauncher.legacy.LegacyPlatform;
import net.minecraft.client.render.entity.EntityRenderer;
import net.minecraft.client.render.entity.TntEntityRenderer;
import net.minecraft.entity.TntEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * TNT Timer on 1.7.10: entities other than mobs have no name tag there (1.8 names lit TNT, see
 * LegacyPlatform.tntLabels), so the seconds left are drawn over it with the game's own name tag drawing.
 */
@Mixin(TntEntityRenderer.class)
abstract class TntTimerLegacyMixin extends EntityRenderer {
	@Inject(method = "render(Lnet/minecraft/entity/TntEntity;DDDFF)V", at = @At("TAIL"))
	private void arctic$timer(TntEntity tnt, double x, double y, double z, float yaw, float tickDelta, CallbackInfo ci) {
		if (!LegacyPlatform.tntTimer) {
			return;
		}
		int fuse = tnt.fuseTimer;
		// The renderer's y is the block's middle (heightOffset); the tag goes half a block over its top, as on 1.8.
		renderLabelIfPresent(tnt, (fuse <= 20 ? "§c" : "§e") + (Math.round(fuse / 2.0) / 10.0) + "s", x, y - tnt.heightOffset, z, 64);
	}
}
//#endif
