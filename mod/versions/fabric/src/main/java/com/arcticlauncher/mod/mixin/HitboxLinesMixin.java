//#if MC >= 1.15 && MC < 1.21.5
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.HitboxStyle;
import com.arcticlauncher.mod.HitboxHooks;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#if MC >= 1.21.3
import net.minecraft.client.renderer.ShapeRenderer;
//#elif MC >= 1.17
import net.minecraft.client.renderer.LevelRenderer;
//#else
import net.minecraft.client.renderer.LevelRenderer;
//#endif
//#if MC >= 1.21
import org.joml.Vector3f;
import net.minecraft.world.phys.Vec3;
//#endif

/**
 * The Hitboxes mod's colors and parts, 1.15 to 1.21.4: the game draws a box in white, the eye height in red and
 * the look direction in blue. While the options differ from that, its box gets the entity's color and a part
 * that is switched off is not drawn. The game's own drawing is otherwise untouched (vehicles, the dragon's
 * parts, the interpolation, which entities are drawn).
 */
@Mixin(EntityRenderDispatcher.class)
abstract class HitboxLinesMixin {
	//#if MC >= 1.21.3
	private static final String SHAPES = "Lnet/minecraft/client/renderer/ShapeRenderer;";
	//#else
	private static final String SHAPES = "Lnet/minecraft/client/renderer/LevelRenderer;";
	//#endif
	//#if MC >= 1.21.3
	private static final String VECTOR_OWNER = SHAPES;
	//#else
	private static final String VECTOR_OWNER = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;";
	//#endif
	private static final String BOX_OF_AABB = SHAPES + "renderLineBox(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;"
			+ "Lnet/minecraft/world/phys/AABB;FFFF)V";
	private static final String BOX_OF_COORDS = SHAPES + "renderLineBox(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;DDDDDDFFFF)V";

	//#if MC >= 1.21
	@Inject(method = "renderHitbox", at = @At("HEAD"), require = 1)
	private static void arctic$begin(PoseStack pose, VertexConsumer consumer, Entity entity, float partial, float r, float g, float b, CallbackInfo ci) {
		HitboxHooks.begin(entity);
	}

	@Inject(method = "renderHitbox", at = @At("RETURN"), require = 1)
	private static void arctic$end(PoseStack pose, VertexConsumer consumer, Entity entity, float partial, float r, float g, float b, CallbackInfo ci) {
		HitboxStyle.end();
	}
	//#elif MC >= 1.17
	@Inject(method = "renderHitbox", at = @At("HEAD"), require = 1)
	private static void arctic$begin(PoseStack pose, VertexConsumer consumer, Entity entity, float partial, CallbackInfo ci) {
		HitboxHooks.begin(entity);
	}

	@Inject(method = "renderHitbox", at = @At("RETURN"), require = 1)
	private static void arctic$end(PoseStack pose, VertexConsumer consumer, Entity entity, float partial, CallbackInfo ci) {
		HitboxStyle.end();
	}
	//#else
	@Inject(method = "renderHitbox", at = @At("HEAD"), require = 1)
	private void arctic$begin(PoseStack pose, VertexConsumer consumer, Entity entity, float partial, CallbackInfo ci) {
		HitboxHooks.begin(entity);
	}

	@Inject(method = "renderHitbox", at = @At("RETURN"), require = 1)
	private void arctic$end(PoseStack pose, VertexConsumer consumer, Entity entity, float partial, CallbackInfo ci) {
		HitboxStyle.end();
	}
	//#endif

	//#if MC >= 1.17
	/** The entity's box (the white one: the server's own box, in green, stays as it is). */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = BOX_OF_AABB, ordinal = 0), require = 1)
	private static void arctic$box(PoseStack pose, VertexConsumer consumer, AABB box, float r, float g, float b, float a) {
		if (HitboxStyle.drawing() && HitboxStyle.isWhite(r, g, b)) {
			if (!HitboxStyle.box()) {
				return;
			}
			r = HitboxStyle.red();
			g = HitboxStyle.green();
			b = HitboxStyle.blue();
		}
		//#if MC >= 1.21.3
		ShapeRenderer.renderLineBox(pose, consumer, box, r, g, b, a);
		//#else
		LevelRenderer.renderLineBox(pose, consumer, box, r, g, b, a);
		//#endif
	}

	/** The parts of the ender dragon. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = BOX_OF_AABB, ordinal = 1), require = 1)
	private static void arctic$part(PoseStack pose, VertexConsumer consumer, AABB box, float r, float g, float b, float a) {
		if (!HitboxStyle.box()) {
			return;
		}
		//#if MC >= 1.21.3
		ShapeRenderer.renderLineBox(pose, consumer, box, r, g, b, a);
		//#else
		LevelRenderer.renderLineBox(pose, consumer, box, r, g, b, a);
		//#endif
	}

	/** The red box at eye height. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = BOX_OF_COORDS, ordinal = 0), require = 1)
	private static void arctic$eye(PoseStack pose, VertexConsumer consumer, double x0, double y0, double z0, double x1, double y1, double z1,
			float r, float g, float b, float a) {
		if (!HitboxStyle.eye()) {
			return;
		}
		//#if MC >= 1.21.3
		ShapeRenderer.renderLineBox(pose, consumer, x0, y0, z0, x1, y1, z1, r, g, b, a);
		//#else
		LevelRenderer.renderLineBox(pose, consumer, x0, y0, z0, x1, y1, z1, r, g, b, a);
		//#endif
	}
	//#else
	@Shadow
	private void renderBox(PoseStack pose, VertexConsumer consumer, Entity entity, float r, float g, float b) {}

	/** The entity's box, and then the parts of the ender dragon. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;renderBox"
			+ "(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/entity/Entity;FFF)V", ordinal = 0), require = 1)
	private void arctic$box(EntityRenderDispatcher self, PoseStack pose, VertexConsumer consumer, Entity entity, float r, float g, float b) {
		if (HitboxStyle.drawing() && HitboxStyle.isWhite(r, g, b)) {
			if (!HitboxStyle.box()) {
				return;
			}
			r = HitboxStyle.red();
			g = HitboxStyle.green();
			b = HitboxStyle.blue();
		}
		renderBox(pose, consumer, entity, r, g, b);
	}

	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;renderBox"
			+ "(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/entity/Entity;FFF)V", ordinal = 1), require = 1)
	private void arctic$part(EntityRenderDispatcher self, PoseStack pose, VertexConsumer consumer, Entity entity, float r, float g, float b) {
		if (HitboxStyle.box()) {
			renderBox(pose, consumer, entity, r, g, b);
		}
	}

	/** The red box at eye height. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = BOX_OF_COORDS, ordinal = 0), require = 1)
	private static void arctic$eye(PoseStack pose, VertexConsumer consumer, double x0, double y0, double z0, double x1, double y1, double z1,
			float r, float g, float b, float a) {
		if (HitboxStyle.eye()) {
			LevelRenderer.renderLineBox(pose, consumer, x0, y0, z0, x1, y1, z1, r, g, b, a);
		}
	}
	//#endif

	//#if MC >= 1.21
	/** The blue look direction line. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = VECTOR_OWNER + "renderVector(Lcom/mojang/blaze3d/vertex/PoseStack;"
			+ "Lcom/mojang/blaze3d/vertex/VertexConsumer;Lorg/joml/Vector3f;Lnet/minecraft/world/phys/Vec3;I)V"), require = 1)
	private static void arctic$look(PoseStack pose, VertexConsumer consumer, Vector3f from, Vec3 to, int color) {
		if (!HitboxStyle.look()) {
			return;
		}
		//#if MC >= 1.21.3
		ShapeRenderer.renderVector(pose, consumer, from, to, color);
		//#else
		renderVector(pose, consumer, from, to, color);
		//#endif
	}

	//#if MC < 1.21.3
	@Shadow
	private static void renderVector(PoseStack pose, VertexConsumer consumer, Vector3f from, Vec3 to, int color) {}
	//#endif
	//#else
	/**
	 * The blue look direction line: both its ends are drawn with this call. A hidden line gets no alpha, which
	 * the game's line layer draws as nothing.
	 */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexConsumer;color(IIII)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
			require = 1)
	private static VertexConsumer arctic$look(VertexConsumer consumer, int r, int g, int b, int a) {
		return consumer.color(r, g, b, HitboxStyle.look() ? a : 0);
	}
	//#endif
}
//#endif
