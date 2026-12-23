//#if MC >= 1.21.11
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.HitboxStyle;
import com.arcticlauncher.mod.HitboxHooks;
import net.minecraft.client.renderer.debug.EntityHitboxDebugRenderer;
import net.minecraft.gizmos.GizmoProperties;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The Hitboxes mod's colors and parts, 1.21.11 and later: the game draws an entity's hitbox as gizmos: the box
 * (white), the passenger's seat (yellow), the eye height (red), the dragon's parts and the look direction (blue).
 * While the options differ from that, the entity's box takes its color and a part that is switched off is not
 * added. The server's own box (green) is left as it is. A gizmo the game adds is never given back, so a call
 * that is skipped just returns nothing (the game drops the value).
 */
@Mixin(EntityHitboxDebugRenderer.class)
abstract class HitboxGizmoMixin {
	private static final String STROKE = "Lnet/minecraft/gizmos/GizmoStyle;stroke(I)Lnet/minecraft/gizmos/GizmoStyle;";
	private static final String CUBOID = "Lnet/minecraft/gizmos/Gizmos;cuboid(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/gizmos/GizmoStyle;)"
			+ "Lnet/minecraft/gizmos/GizmoProperties;";
	private static final String POINT = "Lnet/minecraft/gizmos/Gizmos;point(Lnet/minecraft/world/phys/Vec3;IF)Lnet/minecraft/gizmos/GizmoProperties;";
	private static final String ARROW = "Lnet/minecraft/gizmos/Gizmos;arrow(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;I)"
			+ "Lnet/minecraft/gizmos/GizmoProperties;";
	/** The game's own color for a box: white (the server's is green). */
	private static final int WHITE = -1;

	/** The box being drawn is the server's own. */
	@Unique
	private boolean arctic$server;

	@Inject(method = "showHitboxes", at = @At("HEAD"), require = 1)
	private void arctic$begin(Entity entity, float partial, boolean serverSide, CallbackInfo ci) {
		arctic$server = serverSide;
		HitboxHooks.begin(entity);
	}

	@Inject(method = "showHitboxes", at = @At("RETURN"), require = 1)
	private void arctic$end(Entity entity, float partial, boolean serverSide, CallbackInfo ci) {
		HitboxStyle.end();
	}

	private static int arctic$color(int color) {
		return HitboxStyle.drawing() && color == WHITE ? 0xFF000000 | HitboxStyle.rgb() : color;
	}

	/** The entity's box, in its color. */
	@ModifyArg(method = "showHitboxes", at = @At(value = "INVOKE", target = STROKE, ordinal = 0), index = 0, require = 1)
	private int arctic$boxColor(int color) {
		return arctic$color(color);
	}

	/** The dot at the entity's feet goes with the box. */
	@ModifyArg(method = "showHitboxes", at = @At(value = "INVOKE", target = POINT, ordinal = 0), index = 1, require = 1)
	private int arctic$dotColor(int color) {
		return arctic$color(color);
	}

	@Redirect(method = "showHitboxes", at = @At(value = "INVOKE", target = CUBOID, ordinal = 0), require = 1)
	private GizmoProperties arctic$box(AABB box, GizmoStyle style) {
		return HitboxStyle.drawing() && !arctic$server && !HitboxStyle.box() ? null : Gizmos.cuboid(box, style);
	}

	@Redirect(method = "showHitboxes", at = @At(value = "INVOKE", target = POINT, ordinal = 0), require = 1)
	private GizmoProperties arctic$dot(Vec3 at, int color, float size) {
		return HitboxStyle.drawing() && !arctic$server && !HitboxStyle.box() ? null : Gizmos.point(at, color, size);
	}

	/** The red box at eye height. */
	@Redirect(method = "showHitboxes", at = @At(value = "INVOKE", target = CUBOID, ordinal = 2), require = 1)
	private GizmoProperties arctic$eye(AABB box, GizmoStyle style) {
		return HitboxStyle.eye() ? Gizmos.cuboid(box, style) : null;
	}

	/** The parts of the ender dragon. */
	@Redirect(method = "showHitboxes", at = @At(value = "INVOKE", target = CUBOID, ordinal = 3), require = 1)
	private GizmoProperties arctic$part(AABB box, GizmoStyle style) {
		return HitboxStyle.box() ? Gizmos.cuboid(box, style) : null;
	}

	/** The blue look direction line (the next arrow is the one for the entity's movement). */
	@Redirect(method = "showHitboxes", at = @At(value = "INVOKE", target = ARROW, ordinal = 0), require = 1)
	private GizmoProperties arctic$look(Vec3 from, Vec3 to, int color) {
		return HitboxStyle.look() ? Gizmos.arrow(from, to, color) : null;
	}
}
//#endif
