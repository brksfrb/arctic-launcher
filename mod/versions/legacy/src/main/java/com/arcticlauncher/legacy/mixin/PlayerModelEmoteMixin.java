package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.looks.Animation;
import com.arcticlauncher.client.looks.Cosmetics;
import com.arcticlauncher.client.looks.Rig;
import com.arcticlauncher.client.looks.SkinLimbs;
import net.minecraft.client.render.entity.model.EntityModel;
import net.minecraft.client.render.entity.model.PlayerEntityModel;
import net.minecraft.client.render.model.ModelPart;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Emotes pose the player (as on newer versions): bones named like Blockbench's player template take
 * the emote's rotation instead of the walking pose, plus any position offset; the outer skin layers
 * (sleeves, jacket, trousers, hat), copied from the parts at the end of setAngles, are copied again.
 * In these mappings a part's rotation is posX/posY/posZ and its pivot pivotX/pivotY/pivotZ.
 */
@Mixin(PlayerEntityModel.class)
abstract class PlayerModelEmoteMixin {
	private static final float DEG = (float) (Math.PI / 180);

	/**
	 * What the expressive rig changed last frame, to put back first: the game doesn't reset every
	 * part each frame, so the rig's moves would add up. Null when nothing to undo.
	 */
	@Unique
	private float[][] arctic$undo;

	@org.spongepowered.asm.mixin.Shadow
	@org.spongepowered.asm.mixin.Final
	private boolean thinArms;

	/** The emote the player posed last is playing, and how far in (for what the hand holds). */
	@Unique
	private Animation arctic$bending;
	@Unique
	private float arctic$bendingAt;

	//#if MC >= 1.9
	@Inject(method = "method_12221(FLnet/minecraft/client/gui/screen/options/HandOption;)V", at = @At("TAIL"))
	private void arctic$hand(float scale, net.minecraft.client.gui.screen.options.HandOption arm, CallbackInfo ci) {
		arctic$forearm(arm == net.minecraft.client.gui.screen.options.HandOption.RIGHT ? SkinLimbs.Limb.RIGHT_ARM : SkinLimbs.Limb.LEFT_ARM, scale);
	}
	//#else
	@Inject(method = "setArmAngle(F)V", at = @At("TAIL"))
	private void arctic$hand(float scale, CallbackInfo ci) {
		// Only the right hand holds things here.
		arctic$forearm(SkinLimbs.Limb.RIGHT_ARM, scale);
	}
	//#endif

	/**
	 * An emote that bends the arm at the elbow draws it in two halves (the game's arm is hidden): what
	 * the hand holds follows the forearm, turning around the elbow, instead of the straight arm.
	 */
	@Unique
	private void arctic$forearm(SkinLimbs.Limb limb, float scale) {
		float[] bend = SkinLimbs.bend(arctic$bending, limb, arctic$bendingAt);
		if (bend == null) {
			return;
		}
		float[] joint = SkinLimbs.joint(limb, thinArms);
		com.mojang.blaze3d.platform.GlStateManager.translate((joint[0] + bend[3]) * scale, (joint[1] + bend[4]) * scale, (joint[2] + bend[5]) * scale);
		float deg = 180f / (float) Math.PI;
		com.mojang.blaze3d.platform.GlStateManager.rotate(bend[2] * deg, 0f, 0f, 1f);
		com.mojang.blaze3d.platform.GlStateManager.rotate(bend[1] * deg, 0f, 1f, 0f);
		com.mojang.blaze3d.platform.GlStateManager.rotate(bend[0] * deg, 1f, 0f, 0f);
		com.mojang.blaze3d.platform.GlStateManager.translate(-joint[0] * scale, -joint[1] * scale, -joint[2] * scale);
	}

	@Inject(method = "setAngles(FFFFFFLnet/minecraft/entity/Entity;)V", at = @At("HEAD"))
	private void arctic$undoRig(float limbAngle, float limbDistance, float age, float headYaw, float headPitch, float scale, Entity entity,
			CallbackInfo ci) {
		if (arctic$undo != null) {
			apply(parts(), arctic$undo);
			arctic$undo = null;
		}
	}

	@Inject(method = "setAngles(FFFFFFLnet/minecraft/entity/Entity;)V", at = @At("TAIL"))
	private void arctic$emote(float limbAngle, float limbDistance, float age, float headYaw, float headPitch, float scale, Entity entity,
			CallbackInfo ci) {
		arctic$bending = null;
		if (entity == null || ArcticClient.looks() == null) {
			return;
		}
		Cosmetics.Playing playing = ArcticClient.looks().cosmetics().playingFor(entity.getUuid());
		Animation animation = playing == null ? null : playing.emote.animation;
		if (animation == null) {
			return;
		}
		float t = playing.seconds();
		arctic$bending = animation;
		arctic$bendingAt = t;
		PlayerEntityModel model = (PlayerEntityModel) (Object) this;
		if (Rig.expressive(animation)) {
			arctic$undo = rig(animation, t, parts());
			hideBentLimbs(animation, model);
		} else {
			// pose() moves pivots by the emote's offsets, and the game never resets some of them
			// (the legs' sideways pivot), so put them back next frame or they'd drift off.
			arctic$undo = snapshot(parts());
			pose(animation, "head", model.head, t);
			pose(animation, "body", model.body, t);
			pose(animation, "rightArm", model.rightArm, t);
			pose(animation, "leftArm", model.leftArm, t);
			pose(animation, "rightLeg", model.rightLeg, t);
			pose(animation, "leftLeg", model.leftLeg, t);
		}
		EntityModel.copyModelPart(model.head, model.hat);
		EntityModel.copyModelPart(model.body, model.jacket);
		EntityModel.copyModelPart(model.rightArm, model.rightSleeve);
		EntityModel.copyModelPart(model.leftArm, model.leftSleeve);
		EntityModel.copyModelPart(model.rightLeg, model.rightPants);
		EntityModel.copyModelPart(model.leftLeg, model.leftPants);
	}

	/** Pivot and rotation of each part, to put back with apply(). */
	private static float[][] snapshot(ModelPart[] parts) {
		float[][] values = new float[parts.length][];
		for (int i = 0; i < parts.length; i++) {
			ModelPart p = parts[i];
			values[i] = new float[] {p.pivotX, p.pivotY, p.pivotZ, p.posX, p.posY, p.posZ};
		}
		return values;
	}

	/** The expressive rig: the parts (in Rig's order) move together (see Rig); returns what they were. */
	private static float[][] rig(Animation animation, float t, ModelPart[] parts) {
		float[][] before = snapshot(parts);
		float[][] pivots = new float[Rig.PARTS][];
		float[][] rotations = new float[Rig.PARTS][];
		for (int i = 0; i < Rig.PARTS; i++) {
			ModelPart p = parts[i];
			pivots[i] = new float[] {p.pivotX, p.pivotY, p.pivotZ};
			rotations[i] = new float[] {p.posX, p.posY, p.posZ};
		}
		Rig.pose(animation, t, pivots, rotations);
		float[][] after = new float[Rig.PARTS][];
		for (int i = 0; i < Rig.PARTS; i++) {
			after[i] = new float[] {pivots[i][0], pivots[i][1], pivots[i][2], rotations[i][0], rotations[i][1], rotations[i][2]};
		}
		apply(parts, after);
		return before;
	}

	/**
	 * A limb the emote bends is drawn in two halves by the cosmetics layer; the game's own one and its
	 * outer layer are hidden meanwhile (the game shows every part again before the next player).
	 */
	private static void hideBentLimbs(Animation animation, PlayerEntityModel model) {
		ModelPart[][] limbs = {{model.rightArm, model.rightSleeve}, {model.leftArm, model.leftSleeve}, {model.rightLeg, model.rightPants},
				{model.leftLeg, model.leftPants}, {model.body, model.jacket}};
		for (SkinLimbs.Limb limb : SkinLimbs.Limb.values()) {
			if (SkinLimbs.bends(animation, limb)) {
				for (ModelPart part : limbs[limb.ordinal()]) {
					part.visible = false;
				}
			}
		}
	}

	private ModelPart[] parts() {
		PlayerEntityModel model = (PlayerEntityModel) (Object) this;
		return new ModelPart[] {model.head, model.body, model.rightArm, model.leftArm, model.rightLeg, model.leftLeg};
	}

	/** Pivot and rotation of each part: pivotX, pivotY, pivotZ, posX, posY, posZ (rotations here). */
	private static void apply(ModelPart[] parts, float[][] values) {
		for (int i = 0; i < parts.length; i++) {
			ModelPart p = parts[i];
			float[] v = values[i];
			p.pivotX = v[0];
			p.pivotY = v[1];
			p.pivotZ = v[2];
			p.posX = v[3];
			p.posY = v[4];
			p.posZ = v[5];
		}
	}

	private static void pose(Animation animation, String bone, ModelPart part, float t) {
		float[] r = animation.rotation(bone, t);
		if (r != null) {
			part.posX = r[0] * DEG;
			part.posY = r[1] * DEG;
			part.posZ = r[2] * DEG;
		}
		float[] p = animation.position(bone, t);
		if (p != null) {
			part.pivotX += p[0];
			part.pivotY -= p[1];
			part.pivotZ += p[2];
		}
	}
}
//#else
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.looks.Animation;
import com.arcticlauncher.client.looks.Cosmetics;
import com.arcticlauncher.client.looks.Rig;
import com.arcticlauncher.client.looks.SkinLimbs;
import com.arcticlauncher.legacy.mc17.EmoteModel17;
import net.minecraft.client.render.entity.model.BiPedModel;
import net.minecraft.client.render.model.ModelPart;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Emotes pose the player on 1.7.10 as on 1.8 (above). The player model there is the plain biped model
 * (field_1476..field_1479 are the right arm, left arm, right leg, left leg) with no outer layers but the hat,
 * shared by zombies and armor: only the model the player renderer marks is posed. Nothing in 1.7.10 shows a
 * part again, so the limbs hidden for an expressive emote are shown again at the next pose.
 */
@Mixin(BiPedModel.class)
abstract class PlayerModelEmoteMixin implements EmoteModel17 {
	private static final float DEG = (float) (Math.PI / 180);

	@Unique
	private float[][] arctic$undo;
	@Unique
	private boolean arctic$player;
	/** The limbs (SkinLimbs order) hidden last frame. */
	@Unique
	private boolean[] arctic$hidden;
	@Unique
	private Animation arctic$bending;
	@Unique
	private float arctic$bendingAt;

	@Override
	public void arctic$markPlayer() {
		arctic$player = true;
	}

	@Override
	public void arctic$forearm(float scale) {
		SkinLimbs.Limb limb = SkinLimbs.Limb.RIGHT_ARM;
		float[] bend = SkinLimbs.bend(arctic$bending, limb, arctic$bendingAt);
		if (bend == null) {
			return;
		}
		ModelPart arm = ((BiPedModel) (Object) this).field_1476;
		if (!arm.visible) {
			// Hidden for the bend, so the renderer's preRender of it just now did nothing: move to the arm here.
			arm.visible = true;
			arm.preRender(scale);
			arm.visible = false;
		}
		float[] joint = SkinLimbs.joint(limb, false);
		com.mojang.blaze3d.platform.GlStateManager.translate((joint[0] + bend[3]) * scale, (joint[1] + bend[4]) * scale, (joint[2] + bend[5]) * scale);
		float deg = 180f / (float) Math.PI;
		com.mojang.blaze3d.platform.GlStateManager.rotate(bend[2] * deg, 0f, 0f, 1f);
		com.mojang.blaze3d.platform.GlStateManager.rotate(bend[1] * deg, 0f, 1f, 0f);
		com.mojang.blaze3d.platform.GlStateManager.rotate(bend[0] * deg, 1f, 0f, 0f);
		com.mojang.blaze3d.platform.GlStateManager.translate(-joint[0] * scale, -joint[1] * scale, -joint[2] * scale);
	}

	@Inject(method = "setAngles(FFFFFFLnet/minecraft/entity/Entity;)V", at = @At("HEAD"))
	private void arctic$undoRig(float limbAngle, float limbDistance, float age, float headYaw, float headPitch, float scale, Entity entity,
			CallbackInfo ci) {
		if (arctic$undo != null) {
			apply(parts(), arctic$undo);
			arctic$undo = null;
		}
		if (arctic$hidden != null) {
			ModelPart[] limbs = limbs();
			for (int i = 0; i < limbs.length; i++) {
				if (arctic$hidden[i]) {
					limbs[i].visible = true;
				}
			}
			arctic$hidden = null;
		}
	}

	@Inject(method = "setAngles(FFFFFFLnet/minecraft/entity/Entity;)V", at = @At("TAIL"))
	private void arctic$emote(float limbAngle, float limbDistance, float age, float headYaw, float headPitch, float scale, Entity entity,
			CallbackInfo ci) {
		arctic$bending = null;
		if (!arctic$player || entity == null || ArcticClient.looks() == null) {
			return;
		}
		Cosmetics.Playing playing = ArcticClient.looks().cosmetics().playingFor(entity.getUuid());
		Animation animation = playing == null ? null : playing.emote.animation;
		if (animation == null) {
			return;
		}
		float t = playing.seconds();
		arctic$bending = animation;
		arctic$bendingAt = t;
		BiPedModel model = (BiPedModel) (Object) this;
		if (Rig.expressive(animation)) {
			arctic$undo = rig(animation, t, parts());
			hideBentLimbs(animation);
		} else {
			arctic$undo = snapshot(parts());
			pose(animation, "head", model.head, t);
			pose(animation, "body", model.body, t);
			pose(animation, "rightArm", model.field_1476, t);
			pose(animation, "leftArm", model.field_1477, t);
			pose(animation, "rightLeg", model.field_1478, t);
			pose(animation, "leftLeg", model.field_1479, t);
		}
		ModelPart hat = model.hat;
		hat.posX = model.head.posX;
		hat.posY = model.head.posY;
		hat.posZ = model.head.posZ;
		hat.pivotX = model.head.pivotX;
		hat.pivotY = model.head.pivotY;
		hat.pivotZ = model.head.pivotZ;
	}

	@Unique
	private static float[][] snapshot(ModelPart[] parts) {
		float[][] values = new float[parts.length][];
		for (int i = 0; i < parts.length; i++) {
			ModelPart p = parts[i];
			values[i] = new float[] {p.pivotX, p.pivotY, p.pivotZ, p.posX, p.posY, p.posZ};
		}
		return values;
	}

	@Unique
	private static float[][] rig(Animation animation, float t, ModelPart[] parts) {
		float[][] before = snapshot(parts);
		float[][] pivots = new float[Rig.PARTS][];
		float[][] rotations = new float[Rig.PARTS][];
		for (int i = 0; i < Rig.PARTS; i++) {
			ModelPart p = parts[i];
			pivots[i] = new float[] {p.pivotX, p.pivotY, p.pivotZ};
			rotations[i] = new float[] {p.posX, p.posY, p.posZ};
		}
		Rig.pose(animation, t, pivots, rotations);
		float[][] after = new float[Rig.PARTS][];
		for (int i = 0; i < Rig.PARTS; i++) {
			after[i] = new float[] {pivots[i][0], pivots[i][1], pivots[i][2], rotations[i][0], rotations[i][1], rotations[i][2]};
		}
		apply(parts, after);
		return before;
	}

	/** A limb the emote bends is drawn in two halves by the cosmetics layer; the game's own one is hidden meanwhile. */
	@Unique
	private void hideBentLimbs(Animation animation) {
		ModelPart[] limbs = limbs();
		boolean[] hidden = new boolean[limbs.length];
		for (SkinLimbs.Limb limb : SkinLimbs.Limb.values()) {
			if (SkinLimbs.bends(animation, limb) && limbs[limb.ordinal()].visible) {
				limbs[limb.ordinal()].visible = false;
				hidden[limb.ordinal()] = true;
			}
		}
		arctic$hidden = hidden;
	}

	/** The parts SkinLimbs.Limb names, in its order. */
	@Unique
	private ModelPart[] limbs() {
		BiPedModel model = (BiPedModel) (Object) this;
		return new ModelPart[] {model.field_1476, model.field_1477, model.field_1478, model.field_1479, model.body};
	}

	@Unique
	private ModelPart[] parts() {
		BiPedModel model = (BiPedModel) (Object) this;
		return new ModelPart[] {model.head, model.body, model.field_1476, model.field_1477, model.field_1478, model.field_1479};
	}

	@Unique
	private static void apply(ModelPart[] parts, float[][] values) {
		for (int i = 0; i < parts.length; i++) {
			ModelPart p = parts[i];
			float[] v = values[i];
			p.pivotX = v[0];
			p.pivotY = v[1];
			p.pivotZ = v[2];
			p.posX = v[3];
			p.posY = v[4];
			p.posZ = v[5];
		}
	}

	@Unique
	private static void pose(Animation animation, String bone, ModelPart part, float t) {
		float[] r = animation.rotation(bone, t);
		if (r != null) {
			part.posX = r[0] * DEG;
			part.posY = r[1] * DEG;
			part.posZ = r[2] * DEG;
		}
		float[] p = animation.position(bone, t);
		if (p != null) {
			part.pivotX += p[0];
			part.pivotY -= p[1];
			part.pivotZ += p[2];
		}
	}
}
//#endif
