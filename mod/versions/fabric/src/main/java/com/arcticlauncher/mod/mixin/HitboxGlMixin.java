//#if MC >= 1.13 && MC < 1.15
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.HitboxStyle;
import com.arcticlauncher.mod.HitboxHooks;
import com.mojang.blaze3d.vertex.Tesselator;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The Hitboxes mod's colors and parts, 1.13 and 1.14: the game draws a box in white, the eye height in red and
 * the look direction in blue with plain OpenGL. While the options differ from that, its box gets the entity's
 * color and a part that is switched off is not drawn. The game's own drawing is otherwise untouched.
 */
@Mixin(EntityRenderDispatcher.class)
abstract class HitboxGlMixin {
	private static final String LINE_BOX = "Lnet/minecraft/client/renderer/LevelRenderer;renderLineBox(DDDDDDFFFF)V";

	@Inject(method = "renderHitbox", at = @At("HEAD"), require = 1)
	private static void arctic$begin(Entity entity, double x, double y, double z, float yaw, float partial, CallbackInfo ci) {
		HitboxHooks.begin(entity);
	}

	@Inject(method = "renderHitbox", at = @At("RETURN"), require = 1)
	private static void arctic$end(Entity entity, double x, double y, double z, float yaw, float partial, CallbackInfo ci) {
		HitboxStyle.end();
	}

	/** The entity's box. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = LINE_BOX, ordinal = 0), require = 1)
	private static void arctic$box(double x0, double y0, double z0, double x1, double y1, double z1, float r, float g, float b, float a) {
		if (!HitboxStyle.drawing()) {
			LevelRenderer.renderLineBox(x0, y0, z0, x1, y1, z1, r, g, b, a);
		} else if (HitboxStyle.box()) {
			LevelRenderer.renderLineBox(x0, y0, z0, x1, y1, z1, HitboxStyle.red(), HitboxStyle.green(), HitboxStyle.blue(), a);
		}
	}

	/** The parts of the ender dragon. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = LINE_BOX, ordinal = 1), require = 1)
	private static void arctic$part(double x0, double y0, double z0, double x1, double y1, double z1, float r, float g, float b, float a) {
		if (HitboxStyle.box()) {
			LevelRenderer.renderLineBox(x0, y0, z0, x1, y1, z1, r, g, b, a);
		}
	}

	/** The red box at eye height. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = LINE_BOX, ordinal = 2), require = 1)
	private static void arctic$eye(double x0, double y0, double z0, double x1, double y1, double z1, float r, float g, float b, float a) {
		if (HitboxStyle.eye()) {
			LevelRenderer.renderLineBox(x0, y0, z0, x1, y1, z1, r, g, b, a);
		}
	}

	/** The blue look direction line: drawn when the game ends the batch, so a hidden one is dropped there. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/Tesselator;end()V"), require = 1)
	private static void arctic$look(Tesselator tesselator) {
		if (HitboxStyle.look()) {
			tesselator.end();
		} else {
			tesselator.getBuilder().end();
			tesselator.getBuilder().clear();
		}
	}
}
//#endif
