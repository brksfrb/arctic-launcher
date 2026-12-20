//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import java.nio.FloatBuffer;

import com.arcticlauncher.legacy.LegacyHooks;
import com.arcticlauncher.legacy.LegacyOldItems;
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.render.item.ItemRenderer;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.json.ModelTransformation;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 1.7 item position, 1.8.9: flat items (tools, swords, food, bows) are held the way 1.7 held them, in
 * first person and in third person. 1.7 drew an item as a flat picture with one fixed turn and offset, and
 * set it into the hand with a few more per kind of item; 1.8 gave each item model its own. 1.7.10's are
 * swapped in for the model's own here; the steps themselves, and how the model is fitted to 1.7's
 * picture, are in OldItemPose (core), and which draws get them in LegacyOldItems.
 *
 * <p>The game applies the model's own transform differently under each loader: vanilla calls
 * ModelTransformation.apply, Forge calls ForgeHooksClient.handleCameraTransforms, and OptiFine's copy of
 * this class calls Forge's by reflection. A hook on any one of those calls is missing under the others
 * (the Forge one crashed the game at startup with OptiFine installed). So none of them is touched: the
 * matrix is saved before the transform, whatever applies it, and put back before the model is drawn, with
 * 1.7's steps on it. Both places are calls every variant of this method has. Every hook is optional: if
 * one finds no place, items keep the game's own position and the game starts.
 */
@Mixin(ItemRenderer.class)
abstract class OldItemPositionMixin {
	private static final String WITH_ENTITY = "renderItem(Lnet/minecraft/item/ItemStack;Lnet/minecraft/entity/LivingEntity;"
			+ "Lnet/minecraft/client/render/model/json/ModelTransformation$Mode;)V";
	private static final String WITH_MODEL = "renderItem(Lnet/minecraft/item/ItemStack;Lnet/minecraft/client/render/model/BakedModel;"
			+ "Lnet/minecraft/client/render/model/json/ModelTransformation$Mode;)V";
	/** The last step before the model's transform: flat items are doubled here. */
	private static final String BEFORE_TRANSFORM = "Lnet/minecraft/client/render/item/ItemRenderer;preRenderGuiItemModel(Lnet/minecraft/item/ItemStack;)V";
	/** The first step after it: the model is drawn. */
	private static final String DRAW = "Lnet/minecraft/client/render/item/ItemRenderer;renderItem(Lnet/minecraft/item/ItemStack;"
			+ "Lnet/minecraft/client/render/model/BakedModel;)V";
	private static final int GL_FRONT = 1028;
	private static final int GL_BACK = 1029;

	/** Who holds what is being drawn (this frame's draw call on this thread). */
	@Unique
	private static LivingEntity arctic$entity;
	/** The matrix before the model's own transform, and whether this draw saved one. */
	@Unique
	private static final FloatBuffer arctic$before = BufferUtils.createFloatBuffer(16);
	@Unique
	private static boolean arctic$saved;

	@Inject(method = WITH_ENTITY, at = @At("HEAD"), require = 0)
	private void arctic$entity(ItemStack stack, LivingEntity entity, ModelTransformation.Mode mode, CallbackInfo ci) {
		arctic$entity = entity;
	}

	@Inject(method = WITH_ENTITY, at = @At("RETURN"), require = 0)
	private void arctic$entityDone(ItemStack stack, LivingEntity entity, ModelTransformation.Mode mode, CallbackInfo ci) {
		arctic$entity = null;
	}

	@Inject(method = WITH_MODEL, at = @At(value = "INVOKE", target = BEFORE_TRANSFORM, shift = At.Shift.AFTER), require = 0)
	private void arctic$save(ItemStack stack, BakedModel model, ModelTransformation.Mode mode, CallbackInfo ci) {
		LegacyOldItems.sawSave();
		arctic$saved = LegacyOldItems.wanted(stack, model, mode, LegacyHooks.heldLayerActive);
		if (arctic$saved) {
			arctic$before.clear();
			GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, arctic$before);
		}
	}

	@Inject(method = WITH_MODEL, at = @At(value = "INVOKE", target = DRAW), require = 0)
	private void arctic$place(ItemStack stack, BakedModel model, ModelTransformation.Mode mode, CallbackInfo ci) {
		LegacyOldItems.sawPlace();
		if (!arctic$saved) {
			return;
		}
		arctic$saved = false;
		// Still inside the game's own pushMatrix for this item: its popMatrix undoes this as it would its own.
		arctic$before.clear();
		GL11.glLoadMatrix(arctic$before);
		boolean mirrored = LegacyOldItems.place(stack, arctic$entity, mode);
		// The game picked the culling side for its own transform; the game puts GL_BACK back after the draw.
		GlStateManager.cullFace(mirrored ? GL_FRONT : GL_BACK);
	}
}
//#endif
//#endif
