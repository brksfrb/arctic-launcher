package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.HitboxStyle;
import com.arcticlauncher.legacy.LegacyHitboxes;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.entity.EntityRenderDispatcher;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#if MC >= 1.8
import net.minecraft.client.render.Tessellator;
//#endif
//#if MC < 1.10
import net.minecraft.util.math.Box;
//#endif

/**
 * The Hitboxes mod's colors and parts, 1.7.10 to 1.12.2: the game draws a box in white and, from 1.8, the eye
 * height in red and the look direction in blue. While the options differ from that, the box gets the entity's
 * color and a part that is switched off is not drawn. The game's own drawing is otherwise untouched.
 */
@Mixin(EntityRenderDispatcher.class)
abstract class HitboxLegacyMixin {
	@Inject(method = "renderHitbox", at = @At("HEAD"), require = 1)
	private static void arctic$begin(Entity entity, double x, double y, double z, float yaw, float partial, CallbackInfo ci) {
		LegacyHitboxes.begin(entity);
	}

	@Inject(method = "renderHitbox", at = @At("RETURN"), require = 1)
	private static void arctic$end(Entity entity, double x, double y, double z, float yaw, float partial, CallbackInfo ci) {
		HitboxStyle.end();
	}

	//#if MC < 1.8
	/** 1.7.10 draws only the box, in white (as one RGB number). */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/WorldRenderer;method_6886(Lnet/minecraft/util/math/Box;I)V"),
			require = 1)
	private static void arctic$box(Box box, int rgb) {
		if (!HitboxStyle.drawing()) {
			WorldRenderer.method_6886(box, rgb);
		} else if (HitboxStyle.box()) {
			WorldRenderer.method_6886(box, HitboxStyle.rgb());
		}
	}
	//#elif MC < 1.10
	/** The entity's box. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/WorldRenderer;drawBox(Lnet/minecraft/util/math/Box;IIII)V",
			ordinal = 0), require = 1)
	private static void arctic$box(Box box, int r, int g, int b, int a) {
		if (!HitboxStyle.drawing()) {
			WorldRenderer.drawBox(box, r, g, b, a);
		} else if (HitboxStyle.box()) {
			WorldRenderer.drawBox(box, HitboxStyle.rgb() >> 16 & 0xFF, HitboxStyle.rgb() >> 8 & 0xFF, HitboxStyle.rgb() & 0xFF, a);
		}
	}

	/** The red box at eye height. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/WorldRenderer;drawBox(Lnet/minecraft/util/math/Box;IIII)V",
			ordinal = 1), require = 1)
	private static void arctic$eye(Box box, int r, int g, int b, int a) {
		if (HitboxStyle.eye()) {
			WorldRenderer.drawBox(box, r, g, b, a);
		}
	}
	//#else
	/** The entity's box. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/WorldRenderer;method_13429(DDDDDDFFFF)V",
			ordinal = 0), require = 1)
	private static void arctic$box(double x0, double y0, double z0, double x1, double y1, double z1, float r, float g, float b, float a) {
		if (!HitboxStyle.drawing()) {
			WorldRenderer.method_13429(x0, y0, z0, x1, y1, z1, r, g, b, a);
		} else if (HitboxStyle.box()) {
			WorldRenderer.method_13429(x0, y0, z0, x1, y1, z1, HitboxStyle.red(), HitboxStyle.green(), HitboxStyle.blue(), a);
		}
	}

	//#if MC >= 1.11
	/** The parts of the ender dragon. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/WorldRenderer;method_13429(DDDDDDFFFF)V",
			ordinal = 1), require = 1)
	private static void arctic$part(double x0, double y0, double z0, double x1, double y1, double z1, float r, float g, float b, float a) {
		if (HitboxStyle.box()) {
			WorldRenderer.method_13429(x0, y0, z0, x1, y1, z1, r, g, b, a);
		}
	}
	//#endif

	/** The red box at eye height. */
	//#if MC >= 1.11
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/WorldRenderer;method_13429(DDDDDDFFFF)V",
			ordinal = 2), require = 1)
	//#else
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/WorldRenderer;method_13429(DDDDDDFFFF)V",
			ordinal = 1), require = 1)
	//#endif
	private static void arctic$eye(double x0, double y0, double z0, double x1, double y1, double z1, float r, float g, float b, float a) {
		if (HitboxStyle.eye()) {
			WorldRenderer.method_13429(x0, y0, z0, x1, y1, z1, r, g, b, a);
		}
	}
	//#endif

	//#if MC >= 1.8
	/** The blue look direction line: drawn when the game ends the batch, so a hidden one is dropped there. */
	@Redirect(method = "renderHitbox", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/Tessellator;draw()V"), require = 1)
	private static void arctic$look(Tessellator tessellator) {
		if (HitboxStyle.look()) {
			tessellator.draw();
		} else {
			tessellator.getBuffer().end();
			tessellator.getBuffer().reset();
		}
	}
	//#endif
}
