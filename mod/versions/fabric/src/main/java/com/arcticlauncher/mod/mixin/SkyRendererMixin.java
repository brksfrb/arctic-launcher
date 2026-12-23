package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.9
import com.arcticlauncher.client.SmoothSkies;
//#if MC >= 1.21.11
import net.minecraft.client.Camera;
//#else
import net.minecraft.client.renderer.DimensionSpecialEffects;
import net.minecraft.world.phys.Vec3;
//#endif
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SkyRenderer;
//#if MC >= 26.1
import net.minecraft.client.renderer.state.level.SkyRenderState;
//#else
import net.minecraft.client.renderer.state.SkyRenderState;
//#endif
//#if MC >= 1.21.11
import net.minecraft.world.level.dimension.DimensionType;
//#endif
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
	//#if MC >= 1.21.11
	@Inject(method = "SKY_EXTRACT_STATE", at = @At("HEAD"), cancellable = true, require = 1)
	private void arctic$noSkyInVoid(ClientLevel level, float partial, Camera camera, SkyRenderState state, CallbackInfo ci) {
		if (level != null && camera != null && SmoothSkies.hideSky(camera.position().y, level.getMinY())) {
			state.skybox = DimensionType.Skybox.NONE;
			//#if MC < 26.4
			state.shouldRenderDarkDisc = false;
			//#endif
			ci.cancel();
		}
	}
	//#else
	@Inject(method = "SKY_EXTRACT_STATE", at = @At("HEAD"), cancellable = true, require = 1)
	private void arctic$noSkyInVoid(ClientLevel level, float partial, Vec3 cameraPos, SkyRenderState state, CallbackInfo ci) {
		if (level != null && cameraPos != null && SmoothSkies.hideSky(cameraPos.y, level.getMinY())) {
			state.skyType = DimensionSpecialEffects.SkyType.NONE;
			state.shouldRenderDarkDisc = false;
			ci.cancel();
		}
	}
	//#endif
}
//#endif
