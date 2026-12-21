package com.arcticlauncher.mod.mixin;

//#if MC >= 26.1
import com.arcticlauncher.client.SmoothSkies;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.world.level.dimension.DimensionType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Smooth Skies, Remove Sky in the Void: with the camera below the world's lowest block the sky state is left empty
 * (no skybox, no dark disc), so nothing of the sky is drawn.
 */
@Mixin(SkyRenderer.class)
abstract class SkyRendererMixin {
	@Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true, require = 0)
	private void arctic$noSkyInVoid(ClientLevel level, float partial, Camera camera, SkyRenderState state, CallbackInfo ci) {
		if (level != null && camera != null && SmoothSkies.hideSky(camera.position().y, level.getMinY())) {
			state.skybox = DimensionType.Skybox.NONE;
			state.shouldRenderDarkDisc = false;
			ci.cancel();
		}
	}
}
//#endif
