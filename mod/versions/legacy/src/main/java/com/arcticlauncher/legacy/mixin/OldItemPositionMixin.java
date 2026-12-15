//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyHooks;
import com.arcticlauncher.legacy.LegacyOldItems;
import net.minecraft.client.render.item.ItemRenderer;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.json.ModelTransformation;
import net.minecraft.client.render.model.json.Transformation;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 1.7 item position, 1.8.9: flat items (tools, swords, food, bows) are held the way 1.7 held them, in
 * first person and in third person. 1.7 drew an item as a flat picture with one fixed turn and offset, and
 * set it into the hand with a few more per kind of item; 1.8 gave each item model its own. 1.7.10's are
 * swapped in for the model's own here; the steps themselves, and how the model is fitted to 1.7's
 * picture, are in OldItemPose (core), and which draws get them in LegacyOldItems.
 */
@Mixin(ItemRenderer.class)
abstract class OldItemPositionMixin {
	private static final String WITH_MODEL = "renderItem(Lnet/minecraft/item/ItemStack;Lnet/minecraft/client/render/model/BakedModel;"
			+ "Lnet/minecraft/client/render/model/json/ModelTransformation$Mode;)V";

	/** What is being drawn (this frame's draw call on this thread). */
	@Unique
	private static ItemStack arctic$stack;
	@Unique
	private static BakedModel arctic$model;
	@Unique
	private static LivingEntity arctic$entity;
	/** The item's turn mirrors it (a negative size), so its faces must be culled the other way round. */
	@Unique
	private static boolean arctic$mirrored;

	@Shadow
	private boolean isNegativeScale(Transformation transformation) {
		return false;
	}

	@Inject(method = "renderItem(Lnet/minecraft/item/ItemStack;Lnet/minecraft/entity/LivingEntity;"
			+ "Lnet/minecraft/client/render/model/json/ModelTransformation$Mode;)V", at = @At("HEAD"))
	private void arctic$entity(ItemStack stack, LivingEntity entity, ModelTransformation.Mode mode, CallbackInfo ci) {
		arctic$entity = entity;
	}

	@Inject(method = WITH_MODEL, at = @At("HEAD"))
	private void arctic$model(ItemStack stack, BakedModel model, ModelTransformation.Mode mode, CallbackInfo ci) {
		arctic$stack = stack;
		arctic$model = model;
		arctic$mirrored = false;
	}

	@Redirect(method = WITH_MODEL, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/render/item/ItemRenderer;isNegativeScale(Lnet/minecraft/client/render/model/json/Transformation;)Z"))
	private boolean arctic$culling(ItemRenderer self, Transformation transformation) {
		return isNegativeScale(transformation) ^ arctic$mirrored;
	}

	@Redirect(method = WITH_MODEL, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/render/model/json/ModelTransformation;apply(Lnet/minecraft/client/render/model/json/ModelTransformation$Mode;)V"))
	private void arctic$place(ModelTransformation transformation, ModelTransformation.Mode mode) {
		int placed = LegacyOldItems.place(arctic$stack, arctic$model, arctic$entity, mode, LegacyHooks.heldLayerActive);
		if (placed == LegacyOldItems.VANILLA) {
			transformation.apply(mode);
			return;
		}
		arctic$mirrored = placed == LegacyOldItems.PLACED_MIRRORED;
	}
}
//#endif
