//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.legacy.LegacyOldItems;
import net.minecraft.client.render.entity.FishingBobberEntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * 1.7 item position, 1.8.9: the fishing line starts at the tip of the rod as 1.7 holds it. The game works
 * out the line's start from fixed offsets that 1.8 moved along with its rod: (-0.36, 0.03, 0.35) in first
 * person where 1.7.10 has (-0.5, 0.03, 0.8), and 0.8 in front of the body in third person where 1.7.10
 * has 0.85. Only while the rod really is at 1.7's place (LegacyOldItems.placing): the game's own
 * offsets are the ones that fit its own rod.
 */
@Mixin(FishingBobberEntityRenderer.class)
abstract class OldFishingLineMixin {
	private static final String RENDER = "render(Lnet/minecraft/entity/projectile/FishingBobberEntity;DDDFF)V";
	private static final String VEC = "Lnet/minecraft/util/math/Vec3d;<init>(DDD)V";

	@ModifyArg(method = RENDER, index = 0, require = 0, at = @At(value = "INVOKE", target = VEC, ordinal = 0))
	private double arctic$lineSide(double side) {
		return ArcticClient.config().oldItemPosition && LegacyOldItems.placing() ? -0.5 : side;
	}

	@ModifyArg(method = RENDER, index = 2, require = 0, at = @At(value = "INVOKE", target = VEC, ordinal = 0))
	private double arctic$lineAhead(double ahead) {
		return ArcticClient.config().oldItemPosition && LegacyOldItems.placing() ? 0.8 : ahead;
	}

	@ModifyConstant(method = RENDER, constant = @Constant(doubleValue = 0.8), require = 0)
	private double arctic$lineAheadThirdPerson(double ahead) {
		return ArcticClient.config().oldThirdPerson && LegacyOldItems.placing() ? 0.85 : ahead;
	}
}
//#endif
//#endif
