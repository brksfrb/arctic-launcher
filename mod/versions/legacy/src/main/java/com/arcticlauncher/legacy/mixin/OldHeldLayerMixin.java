//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.legacy.LegacyHooks;
import com.arcticlauncher.legacy.LegacyOldItems;
import net.minecraft.client.render.entity.feature.HeldItemRenderer;
import net.minecraft.client.render.model.json.ModelTransformation;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks the held-item layer that people and mobs wear (not a witch's potion, which sets its own turn): 1.7's
 * way of holding an item in third person (OldItemPositionMixin) is only for what this layer draws.
 */
@Mixin(HeldItemRenderer.class)
abstract class OldHeldLayerMixin {
	@Inject(method = "render", at = @At("HEAD"), require = 0)
	private void arctic$begin(LivingEntity entity, float a, float b, float c, float d, float e, float f, float g, CallbackInfo ci) {
		LegacyHooks.heldLayerActive = true;
	}

	@Inject(method = "render", at = @At("RETURN"), require = 0)
	private void arctic$end(LivingEntity entity, float a, float b, float c, float d, float e, float f, float g, CallbackInfo ci) {
		LegacyHooks.heldLayerActive = false;
	}

	/** 1.7 showed a stick while the fishing line is out. */
	@ModifyArg(method = "render", index = 1, require = 0, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/render/item/HeldItemRenderer;renderItem(Lnet/minecraft/entity/LivingEntity;"
					+ "Lnet/minecraft/item/ItemStack;Lnet/minecraft/client/render/model/json/ModelTransformation$Mode;)V"))
	private ItemStack arctic$stick(LivingEntity entity, ItemStack stack, ModelTransformation.Mode mode) {
		return LegacyOldItems.heldInThirdPerson(entity, stack);
	}
}
//#endif
//#endif
