//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.legacy.LegacyOldItems;
import net.minecraft.client.render.entity.model.BiPedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * 1.7 third person, 1.8.9: the blocking arm. 1.8 turns the arm of a blocking player 30 degrees inward;
 * 1.7.10 only raised it. The sword's own 1.7 turn (OldItemPose) is made for the 1.7 arm, so with the 1.8
 * turn left in the sword ends up in front of the wrong shoulder.
 */
@Mixin(BiPedModel.class)
abstract class OldBlockingArmMixin {
	@ModifyConstant(method = "setAngles", constant = @Constant(floatValue = -0.5235988f), require = 0)
	private float arctic$blockingYaw(float inward) {
		// Only together with the 1.7 sword position: on the game's own, the 1.8 arm is the one that fits.
		return ArcticClient.config().oldThirdPerson && LegacyOldItems.placing() ? 0f : inward;
	}
}
//#endif
//#endif
