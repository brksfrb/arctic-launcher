//#if MC < 1.9
package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.OldItemPose;
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.json.ModelTransformation;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.SkeletonEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.UseAction;

/**
 * 1.7 item position, 1.8.9: sets a held flat item the way 1.7.10 did (OldItemPose), in place of the item
 * model's own transform. Shared by the Fabric and the Forge hook (OldItemPositionMixin), which differ
 * only in where the game applies that transform.
 */
public final class LegacyOldItems {
	private LegacyOldItems() {}

	/** Not placed here: the model's own transform is to be applied. */
	public static final int VANILLA = 0;
	/** Placed the 1.7 way. */
	public static final int PLACED = 1;
	/** Placed the 1.7 way, flipped over (a negative size): its faces must be culled the other way round. */
	public static final int PLACED_MIRRORED = 2;

	/** The game's current matrix. */
	public static final OldItemPose.Matrix GL = new OldItemPose.Matrix() {
		@Override
		public void translate(float x, float y, float z) {
			GlStateManager.translate(x, y, z);
		}

		@Override
		public void rotate(float degrees, float x, float y, float z) {
			GlStateManager.rotate(degrees, x, y, z);
		}

		@Override
		public void scale(float x, float y, float z) {
			GlStateManager.scale(x, y, z);
		}
	};

	/**
	 * Sets the 1.7 position for this draw if it is one of ours: a flat item (what 1.7 drew as a picture; a
	 * block drawn as a block and a model of its own, like a banner's, keep theirs) in the first-person
	 * hand, or in the hand of a player or mob in third person. Dropped items, item frames, heads and the
	 * inventory are other modes and never come here.
	 *
	 * @param heldLayer the held-item layer of a player or mob is drawing (see OldHeldLayerMixin)
	 * @return {@link #VANILLA}, {@link #PLACED} or {@link #PLACED_MIRRORED}
	 */
	public static int place(ItemStack stack, BakedModel model, LivingEntity holder, ModelTransformation.Mode mode, boolean heldLayer) {
		ClientConfig config = ArcticClient.config();
		boolean first = mode == ModelTransformation.Mode.FIRST_PERSON && config.oldItemPosition;
		boolean third = mode == ModelTransformation.Mode.THIRD_PERSON && config.oldThirdPerson && heldLayer;
		if ((!first && !third) || stack == null || stack.getItem() == null || model == null || model.hasDepth() || model.isBuiltin()) {
			return VANILLA;
		}
		Item item = stack.getItem();
		if (first) {
			OldItemPose.firstPerson(GL, item.shouldRotate());
			return PLACED;
		}
		OldItemPose.Hold hold = item == Items.BOW ? OldItemPose.Hold.BOW : item.isHandheld() ? OldItemPose.Hold.TOOL : OldItemPose.Hold.OTHER;
		boolean blocking = holder instanceof PlayerEntity && ((PlayerEntity) holder).getItemUseTicks() > 0
				&& stack.getUseAction() == UseAction.BLOCK;
		OldItemPose.thirdPerson(GL, hold, item.shouldRotate(), blocking, holder instanceof SkeletonEntity);
		return OldItemPose.mirrors(hold) ? PLACED_MIRRORED : PLACED;
	}

	/**
	 * 1.7 showed a stick in the hand of a player whose fishing line is out (third person only). The stack
	 * the held-item layer is about to draw, or the stick in its place.
	 */
	public static ItemStack heldInThirdPerson(LivingEntity holder, ItemStack stack) {
		if (stack != null && stack.getItem() == Items.FISHING_ROD && holder instanceof PlayerEntity
				&& ((PlayerEntity) holder).fishHook != null && ArcticClient.config().oldThirdPerson) {
			return new ItemStack(Items.STICK);
		}
		return stack;
	}
}
//#endif
