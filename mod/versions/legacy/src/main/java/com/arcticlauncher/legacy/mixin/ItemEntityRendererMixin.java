package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.render.entity.ItemEntityRenderer;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.entity.ItemEntity;
import net.minecraft.util.math.MathHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Item physics: a dropped item lies flat on the ground at its own random angle (blocks stand on it), and
 * tumbles while it falls. In water it bobs as usual.
 *
 * <p>The game's item placement ({@code method_10221}) lifts the item by its bob and turns it by its spin;
 * with item physics on, the lift drops the bob and the turn is the fixed angle plus lying down or tumbling.
 */
@Mixin(ItemEntityRenderer.class)
abstract class ItemEntityRendererMixin {
	/** Degrees per second a falling item turns over. */
	@Unique
	private static final float TUMBLE_DEGREES = 400f;
	/** How fast a landed item settles flat (per second; about a third of a second to settle). */
	@Unique
	private static final float SETTLE_RATE = 12f;
	/** Longest frame gap the motion steps over at once. */
	@Unique
	private static final float MAX_STEP_S = 0.1f;
	/** The game lifts a flat item by a quarter of its ground scale (0.5) so it stands on the ground. */
	@Unique
	private static final float STANDING_LIFT = 0.125f;
	/** A flat item's height above the block it lies on, and per extra copy in its stack (half the game's spacing). */
	@Unique
	private static final float LYING_LIFT = 0.01f;
	@Unique
	private static final float COPY_SPACING = 0.0234375f;

	/** The item being placed with item physics (null: the game's own placement). Render thread only. */
	@Unique
	private static ItemEntity arctic$item;
	@Unique
	private static float arctic$tickDelta;
	@Unique
	private static boolean arctic$flat;
	/** The item's tilt this frame (degrees around its sideways axis; -90 is lying face up). */
	@Unique
	private static float arctic$tilt;
	/** How far it's lifted onto the top of thin snow (which has no height to stand on). */
	@Unique
	private static float arctic$lift;
	@Unique
	private static float arctic$scale = 1f;

	@Inject(method = "method_10221", at = @At("HEAD"))
	private void arctic$start(ItemEntity item, double x, double y, double z, float tickDelta, BakedModel model,
			CallbackInfoReturnable<Integer> cir) {
		ClientConfig config = ArcticClient.config();
		boolean on = config != null && config.itemPhysics && !config.items2d && !item.isTouchingWater();
		// Held in the air by a server (a display): drawn as the game draws it.
		arctic$item = on && !com.arcticlauncher.client.items.HeldItem.held((com.arcticlauncher.legacy.ItemPhysicsMotion) item,
				item.onGround, arctic$noGravity(item), item.y, System.nanoTime()) ? item : null;
		arctic$tickDelta = tickDelta;
		net.minecraft.util.Identifier key = item.getItemStack() != null && item.getItemStack().getItem() != null
				? com.arcticlauncher.legacy.LegacyCompat.itemId(item.getItemStack().getItem()) : null;
		arctic$scale = com.arcticlauncher.client.items.ItemScale.scaleFor(config, key != null ? key.toString() : null);
		arctic$flat = !model.hasDepth();
		if (arctic$item != null) {
			arctic$tilt = arctic$moveTilt((com.arcticlauncher.legacy.ItemPhysicsMotion) item, !item.onGround, arctic$flat);
			arctic$lift = item.onGround ? arctic$snowLift(item) : 0f;
		}
	}

	@Unique
	private static boolean arctic$noGravity(ItemEntity item) {
		//#if MC >= 1.10
		return item.hasNoGravity();
		//#else
		return false;
		//#endif
	}

	/** A single layer of snow has no height at all to stand on: a lying item is lifted onto the snow's top, not hidden in it. */
	@Unique
	private static float arctic$snowLift(ItemEntity item) {
		net.minecraft.util.math.BlockPos pos = new net.minecraft.util.math.BlockPos(MathHelper.floor(item.x), MathHelper.floor(item.y),
				MathHelper.floor(item.z));
		net.minecraft.block.BlockState block = item.world.getBlockState(pos);
		if (!(block.getBlock() instanceof net.minecraft.block.SnowLayerBlock)) {
			return 0f;
		}
		double top = pos.getY() + block.get(net.minecraft.block.SnowLayerBlock.LAYERS) / 8.0;
		double lift = top - item.y;
		return lift > 0 && lift < 1 ? (float) lift : 0f;
	}

	/**
	 * Turning over while it falls, easing to its resting angle once it lands (flat items face up or
	 * down, whichever is nearer; blocks onto their nearest side) instead of snapping.
	 */
	@Unique
	private static float arctic$moveTilt(com.arcticlauncher.legacy.ItemPhysicsMotion motion, boolean falling, boolean flat) {
		long now = System.nanoTime();
		long last = motion.arctic$tiltAt();
		float step = last == 0 ? 0f : Math.min(MAX_STEP_S, (now - last) / 1e9f);
		float tilt = motion.arctic$tilt();
		if (last == 0 && !falling) {
			// Already lying there when first seen: no settling to watch.
			tilt = flat ? -90f : 0f;
		} else if (falling) {
			tilt = (tilt + TUMBLE_DEGREES * step) % 360f;
		} else {
			float rest = flat ? (Math.abs(MathHelper.wrapDegrees(tilt - 90f)) < Math.abs(MathHelper.wrapDegrees(tilt + 90f)) ? 90f : -90f)
					: Math.round(tilt / 90f) * 90f;
			tilt += MathHelper.wrapDegrees(rest - tilt) * (1f - (float) Math.exp(-SETTLE_RATE * step));
		}
		motion.arctic$setTilt(tilt, now);
		return tilt;
	}

	@Redirect(method = "method_10221",
			at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;translate(FFF)V", ordinal = 0))
	private void arctic$height(float x, float y, float z) {
		ItemEntity item = arctic$item;
		if (item != null) {
			y -= MathHelper.sin((item.getAge() + arctic$tickDelta) / 10.0F + item.hoverHeight) * 0.1F + 0.1F;
			y += arctic$lift;
			if (arctic$flat) {
				// Standing up the sprite's half height holds it off the ground; lying down, its stack does.
				float radians = arctic$tilt * ((float) Math.PI / 180f);
				float lying = LYING_LIFT + COPY_SPACING * (arctic$copies(item) - 1);
				y += STANDING_LIFT * Math.abs(MathHelper.cos(radians)) + lying * Math.abs(MathHelper.sin(radians)) - STANDING_LIFT;
			}
		}
		GlStateManager.translate(x, y, z);
	}

	@Redirect(method = "method_10221",
			at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/GlStateManager;rotate(FFFF)V", ordinal = 0))
	private void arctic$angle(float angle, float axisX, float axisY, float axisZ) {
		float scale = arctic$scale;
		ItemEntity item = arctic$item;
		if (item == null) {
			ClientConfig c = ArcticClient.config();
			net.minecraft.entity.Entity eye = net.minecraft.client.MinecraftClient.getInstance().getCameraEntity();
			if (c != null && c.items2d && eye != null) {
				// 2D Items: a flat sprite that faces you.
				GlStateManager.rotate(180f - eye.yaw, 0F, 1F, 0F);
				if (scale != 1F) {
					GlStateManager.scale(scale, scale, scale);
				}
				GlStateManager.scale(1F, 1F, 0.01F);
				return;
			}
			GlStateManager.rotate(angle, axisX, axisY, axisZ);
			if (scale != 1F) {
				GlStateManager.scale(scale, scale, scale);
			}
			return;
		}
		GlStateManager.rotate(item.hoverHeight * (180F / (float) Math.PI), 0F, 1F, 0F);
		if (scale != 1F) {
			GlStateManager.scale(scale, scale, scale);
		}
		// Lying face up (-90): the copies of a stack, spread along the model's depth, pile up from the ground.
		GlStateManager.rotate(arctic$tilt, 1F, 0F, 0F);
	}

	/** How many copies the game draws for this stack (as its own method_10222). */
	@Unique
	private static int arctic$copies(ItemEntity item) {
		//#if MC >= 1.11
		int count = item.getItemStack().getCount();
		//#else
		int count = item.getItemStack().count;
		//#endif
		return count > 48 ? 5 : count > 32 ? 4 : count > 16 ? 3 : count > 1 ? 2 : 1;
	}
}
//#else
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import net.minecraft.block.Block;
import net.minecraft.client.BlockRenderer;
import net.minecraft.client.render.item.ItemRenderer;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.MathHelper;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Item physics and 2D Items on 1.7.10, whose item renderer draws a dropped block in {@code render} and a flat
 * item (a sprite with depth, or with fast graphics a camera-facing one) in {@code method_4335}. An item's
 * origin is a quarter of its own height (0.125) off the ground, so an upright sprite or a block already stands
 * on it: item physics drops the bob, turns the item by its fixed angle, and lays a sprite down or tumbles it
 * while it falls (as on 1.8, above).
 */
@Mixin(ItemRenderer.class)
abstract class ItemEntityRendererMixin {
	@Unique
	private static final float TUMBLE_DEGREES = 400f;
	@Unique
	private static final float SETTLE_RATE = 12f;
	@Unique
	private static final float MAX_STEP_S = 0.1f;
	@Unique
	private static final float STANDING_LIFT = 0.125f;
	@Unique
	private static final float LYING_LIFT = 0.01f;
	/** Half the depth one copy adds to a fancy sprite stack (0.084375 at half scale, centred). */
	@Unique
	private static final float COPY_SPACING = 0.0211f;

	@Unique
	private static ItemEntity arctic$item;
	@Unique
	private static float arctic$tickDelta;
	@Unique
	private static boolean arctic$flat;
	@Unique
	private static float arctic$tilt;
	@Unique
	private static float arctic$lift;
	/** 2D Items for this one (item physics off). */
	@Unique
	private static boolean arctic$sprite;
	@Unique
	private static float arctic$scale = 1f;

	@Inject(method = "render(Lnet/minecraft/entity/ItemEntity;DDDFF)V", at = @At("HEAD"))
	private void arctic$start(ItemEntity item, double x, double y, double z, float yaw, float tickDelta, CallbackInfo ci) {
		ClientConfig config = ArcticClient.config();
		// In an item frame (field_5197) the item is drawn as the frame wants it.
		boolean frame = ItemRenderer.field_5197;
		ItemStack stack = item.getItemStack();
		boolean on = config != null && config.itemPhysics && !config.items2d && !frame && !item.isTouchingWater();
		arctic$item = on && !com.arcticlauncher.client.items.HeldItem.held((com.arcticlauncher.legacy.ItemPhysicsMotion) item,
				item.onGround, false, item.y, System.nanoTime()) ? item : null;
		arctic$sprite = config != null && config.items2d && !frame;
		net.minecraft.util.Identifier key7 = !frame && stack != null && stack.getItem() != null
				? com.arcticlauncher.legacy.LegacyCompat.itemId(stack.getItem()) : null;
		arctic$scale = frame ? 1f : com.arcticlauncher.client.items.ItemScale.scaleFor(config, key7 != null ? key7.toString() : null);
		arctic$tickDelta = tickDelta;
		arctic$flat = stack == null || stack.getItem() == null || !(stack.method_3429() == 0 && stack.getItem() instanceof BlockItem
				&& BlockRenderer.method_1455(Block.getBlockFromItem(stack.getItem()).getBlockType()));
		if (arctic$item != null) {
			arctic$tilt = arctic$moveTilt((com.arcticlauncher.legacy.ItemPhysicsMotion) item, !item.onGround, arctic$flat);
			arctic$lift = item.onGround ? arctic$snowLift(item) : 0f;
		}
	}

	/** A single layer of snow has no height at all to stand on: a lying item is lifted onto the snow's top. */
	@Unique
	private static float arctic$snowLift(ItemEntity item) {
		int x = MathHelper.floor(item.x);
		int y = MathHelper.floor(item.boundingBox.minY);
		int z = MathHelper.floor(item.z);
		if (!(item.world.getBlock(x, y, z) instanceof net.minecraft.block.SnowLayerBlock)) {
			return 0f;
		}
		double top = y + ((item.world.getBlockData(x, y, z) & 7) + 1) / 8.0;
		double lift = top - item.boundingBox.minY;
		return lift > 0 && lift < 1 ? (float) lift : 0f;
	}

	@Unique
	private static float arctic$moveTilt(com.arcticlauncher.legacy.ItemPhysicsMotion motion, boolean falling, boolean flat) {
		long now = System.nanoTime();
		long last = motion.arctic$tiltAt();
		float step = last == 0 ? 0f : Math.min(MAX_STEP_S, (now - last) / 1e9f);
		float tilt = motion.arctic$tilt();
		if (last == 0 && !falling) {
			tilt = flat ? -90f : 0f;
		} else if (falling) {
			tilt = (tilt + TUMBLE_DEGREES * step) % 360f;
		} else {
			float rest = flat ? (Math.abs(MathHelper.wrapDegrees(tilt - 90f)) < Math.abs(MathHelper.wrapDegrees(tilt + 90f)) ? 90f : -90f)
					: Math.round(tilt / 90f) * 90f;
			tilt += MathHelper.wrapDegrees(rest - tilt) * (1f - (float) Math.exp(-SETTLE_RATE * step));
		}
		motion.arctic$setTilt(tilt, now);
		return tilt;
	}

	/** The item's place: without the bob, and a lying sprite lowered onto the ground. */
	@Redirect(method = "render(Lnet/minecraft/entity/ItemEntity;DDDFF)V",
			at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glTranslatef(FFF)V", ordinal = 0, remap = false))
	private void arctic$height(float x, float y, float z) {
		ItemEntity item = arctic$item;
		if (item != null) {
			y -= MathHelper.sin((item.age + arctic$tickDelta) / 10.0F + item.hoverHeight) * 0.1F + 0.1F;
			y += arctic$lift;
			if (arctic$flat) {
				float radians = arctic$tilt * ((float) Math.PI / 180f);
				float lying = LYING_LIFT + COPY_SPACING * arctic$copies(item);
				y += STANDING_LIFT * Math.abs(MathHelper.cos(radians)) + lying * Math.abs(MathHelper.sin(radians)) - STANDING_LIFT;
			}
		}
		GL11.glTranslatef(x, y, z);
	}

	/** A dropped block's spin. */
	@Redirect(method = "render(Lnet/minecraft/entity/ItemEntity;DDDFF)V",
			at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glRotatef(FFFF)V", ordinal = 0, remap = false))
	private void arctic$blockAngle(float angle, float axisX, float axisY, float axisZ) {
		arctic$turn(angle, axisX, axisY, axisZ);
	}

	/** A fancy sprite's spin. */
	@Redirect(method = "method_4335(Lnet/minecraft/entity/ItemEntity;Lnet/minecraft/client/Texture;IFFFF)V",
			at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glRotatef(FFFF)V", ordinal = 1, remap = false))
	private void arctic$spriteAngle(float angle, float axisX, float axisY, float axisZ) {
		arctic$turn(angle, axisX, axisY, axisZ);
	}

	/** Fast graphics: each copy faces the camera; with item physics it lies down instead. */
	@Redirect(method = "method_4335(Lnet/minecraft/entity/ItemEntity;Lnet/minecraft/client/Texture;IFFFF)V",
			at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glRotatef(FFFF)V", ordinal = 4, remap = false))
	private void arctic$fastAngle(float angle, float axisX, float axisY, float axisZ) {
		float scale = arctic$scale;
		ItemEntity item = arctic$item;
		if (item == null) {
			GL11.glRotatef(angle, axisX, axisY, axisZ);
			if (scale != 1F) {
				GL11.glScalef(scale, scale, scale);
			}
			return;
		}
		GL11.glRotatef(item.hoverHeight * (180F / (float) Math.PI), 0F, 1F, 0F);
		if (scale != 1F) {
			GL11.glScalef(scale, scale, scale);
		}
		GL11.glRotatef(arctic$tilt, 1F, 0F, 0F);
	}

	@Unique
	private static void arctic$turn(float angle, float axisX, float axisY, float axisZ) {
		float scale = arctic$scale;
		ItemEntity item = arctic$item;
		if (item == null) {
			net.minecraft.entity.Entity eye = net.minecraft.client.MinecraftClient.getInstance().getCameraEntity();
			if (arctic$sprite && eye != null) {
				// 2D Items: a flat sprite that faces you.
				GL11.glRotatef(180f - eye.yaw, 0F, 1F, 0F);
				if (scale != 1F) {
					GL11.glScalef(scale, scale, scale);
				}
				GL11.glScalef(1F, 1F, 0.01F);
				return;
			}
			GL11.glRotatef(angle, axisX, axisY, axisZ);
			if (scale != 1F) {
				GL11.glScalef(scale, scale, scale);
			}
			return;
		}
		GL11.glRotatef(item.hoverHeight * (180F / (float) Math.PI), 0F, 1F, 0F);
		if (scale != 1F) {
			GL11.glScalef(scale, scale, scale);
		}
		GL11.glRotatef(arctic$tilt, 1F, 0F, 0F);
	}

	/** How many copies a fancy sprite stack has (as {@code method_4335}). */
	@Unique
	private static int arctic$copies(ItemEntity item) {
		int count = item.getItemStack().count;
		return count < 2 ? 1 : count < 16 ? 2 : count < 32 ? 3 : 4;
	}
}
//#endif
