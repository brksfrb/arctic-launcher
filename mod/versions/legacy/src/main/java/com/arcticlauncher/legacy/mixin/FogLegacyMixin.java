package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.Fog;
//#if MC >= 1.8
import com.mojang.blaze3d.platform.GlStateManager;
//#else
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.render.GameRenderer;
import org.lwjgl.opengl.GL11;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
//#if MC >= 1.8
import org.spongepowered.asm.mixin.injection.ModifyVariable;
//#endif

/**
 * Fog: the distance where the (linear) fog starts and ends is stretched by the player's factor (or pushed out of
 * sight). The value the game is about to set is scaled, never the GL state read back, so nothing compounds, Fog
 * off is vanilla again the next frame, and the game's own cached fog state stays the truth (writing GL directly
 * behind its back left the cache saying "already 128" while GL kept the old value, so it never got reset).
 */
//#if MC >= 1.8
@Mixin(GlStateManager.class)
abstract class FogLegacyMixin {
	@ModifyVariable(method = "fogStart", at = @At("HEAD"), argsOnly = true)
	private static float arctic$start(float start) {
		return Fog.stretch(start);
	}

	@ModifyVariable(method = "fogEnd", at = @At("HEAD"), argsOnly = true)
	private static float arctic$end(float end) {
		return Fog.stretch(end);
	}
}
//#else
// 1.7.10 has no GlStateManager: the game renderer's fog setup calls glFogf itself, for the start and the end too.
@Mixin(GameRenderer.class)
abstract class FogLegacyMixin {
	@WrapOperation(method = "renderFog(IF)V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glFogf(IF)V", remap = false))
	private void arctic$fog(int name, float value, Operation<Void> original) {
		original.call(name, name == GL11.GL_FOG_START || name == GL11.GL_FOG_END ? Fog.stretch(value) : value);
	}
}
//#endif
