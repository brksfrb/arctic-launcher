package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.legacy.LegacyHooks;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Zoom narrows the view; Freelook turns the camera, not the player. */
@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
	@Inject(method = "getFov", at = @At("RETURN"), cancellable = true)
	private void arctic$zoom(float tickDelta, boolean changing, CallbackInfoReturnable<Float> cir) {
		if (com.arcticlauncher.legacy.LegacyPanorama.capturing) {
			cir.setReturnValue(90.0F);
			return;
		}
		float replay = com.arcticlauncher.legacy.replay.LegacyReplayView.fov;
		if (replay > 0 && changing) {
			cir.setReturnValue(replay);
		}
		if (ArcticClient.features() != null) {
			cir.setReturnValue(cir.getReturnValue() * ArcticClient.features().fovMultiplier());
		}
		if (changing) {
			LegacyHooks.worldFov = cir.getReturnValue();
		}
	}

	@Inject(method = "transformCamera", at = @At("HEAD"))
	private void arctic$freelookStart(float tickDelta, CallbackInfo ci) {
		LegacyHooks.freelookCamera(true);
		LegacyHooks.noteCamera(tickDelta);
	}

	@Inject(method = "transformCamera", at = @At("RETURN"))
	private void arctic$freelookEnd(float tickDelta, CallbackInfo ci) {
		LegacyHooks.freelookCamera(false);
		LegacyHooks.refreshVisibleChunks();
	}

	/** Motion blur: after the world, before the HUD. */
	//#if MC >= 1.8
	@Inject(method = "render(FJ)V", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/render/WorldRenderer;drawEntityOutlineFramebuffer()V", shift = At.Shift.AFTER))
	private void arctic$motionBlur(float tickDelta, long nanoTime, CallbackInfo ci) {
	//#else
	// 1.7.10 has no entity outline pass: right after the world (both of renderGui's renderWorld calls), before its
	// own post shader and the HUD.
	@Inject(method = "renderGui(F)V", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/render/GameRenderer;renderWorld(FJ)V", shift = At.Shift.AFTER))
	private void arctic$motionBlur(float tickDelta, CallbackInfo ci) {
	//#endif
		com.arcticlauncher.legacy.LegacyMotionBlur.apply();
	}
}
