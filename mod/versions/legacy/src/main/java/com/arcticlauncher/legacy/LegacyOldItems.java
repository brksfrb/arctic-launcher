//#if MC < 1.9
package com.arcticlauncher.legacy;
//#if MC >= 1.8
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
 * model's own transform (OldItemPositionMixin, the same under Legacy Fabric, Forge and OptiFine).
 */
public final class LegacyOldItems {
	private LegacyOldItems() {}

	/**
	 * OldItemPositionMixin's two hooks have both run: the 1.7 position really is being set. They are
	 * optional (another mod can leave them no place), and what goes with the 1.7 position (the blocking
	 * arm, where the fishing line starts, the stick for a cast rod) must not be put on the game's own
	 * position when they are missing. See {@link #placing()}.
	 */
	private static boolean savedOnce;
	private static boolean placedOnce;

	/** OldItemPositionMixin: its hook before the model transform ran. */
	public static void sawSave() {
		savedOnce = true;
	}

	/** OldItemPositionMixin: its hook before the model is drawn ran. */
	public static void sawPlace() {
		placedOnce = true;
	}

	/**
	 * Whether held items can get the 1.7 position in this game. False until the first item has been drawn
	 * through both hooks (a frame at most), and for good if either hook found no place.
	 */
	public static boolean placing() {
		return savedOnce && placedOnce;
	}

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
	 * Whether this draw gets the 1.7 position: a flat item (what 1.7 drew as a picture; a block drawn as a
	 * block and a model of its own, like a banner's, keep theirs) in the first-person hand, or in the hand
	 * of a player or mob in third person. Dropped items, item frames, heads and the inventory are other
	 * modes and never get it.
	 *
	 * @param heldLayer the held-item layer of a player or mob is drawing (see OldHeldLayerMixin)
	 */
	public static boolean wanted(ItemStack stack, BakedModel model, ModelTransformation.Mode mode, boolean heldLayer) {
		ClientConfig config = ArcticClient.config();
		boolean first = mode == ModelTransformation.Mode.FIRST_PERSON && config.oldItemPosition;
		boolean third = mode == ModelTransformation.Mode.THIRD_PERSON && config.oldThirdPerson && heldLayer;
		return (first || third) && stack != null && stack.getItem() != null && model != null && !model.hasDepth() && !model.isBuiltin();
	}

	/**
	 * Sets the 1.7 position on the current matrix, which must be the one from before the item model's own
	 * transform (see OldItemPositionMixin). Only for a draw that is {@link #wanted}.
	 *
	 * @return the item is flipped over (a negative size): its faces must be culled the other way round
	 */
	public static boolean place(ItemStack stack, LivingEntity holder, ModelTransformation.Mode mode) {
		Item item = stack.getItem();
		if (mode == ModelTransformation.Mode.FIRST_PERSON) {
			OldItemPose.firstPerson(GL, item.shouldRotate());
			return false;
		}
		OldItemPose.Hold hold = item == Items.BOW ? OldItemPose.Hold.BOW : item.isHandheld() ? OldItemPose.Hold.TOOL : OldItemPose.Hold.OTHER;
		boolean blocking = holder instanceof PlayerEntity && ((PlayerEntity) holder).getItemUseTicks() > 0
				&& stack.getUseAction() == UseAction.BLOCK;
		OldItemPose.thirdPerson(GL, hold, item.shouldRotate(), blocking, holder instanceof SkeletonEntity);
		return OldItemPose.mirrors(hold);
	}

	/**
	 * 1.7 showed a stick in the hand of a player whose fishing line is out (third person only). The stack
	 * the held-item layer is about to draw, or the stick in its place.
	 */
	public static ItemStack heldInThirdPerson(LivingEntity holder, ItemStack stack) {
		if (stack != null && stack.getItem() == Items.FISHING_ROD && holder instanceof PlayerEntity
				&& ((PlayerEntity) holder).fishHook != null && ArcticClient.config().oldThirdPerson && placing()) {
			return new ItemStack(Items.STICK);
		}
		return stack;
	}
}
//#endif
//#endif
