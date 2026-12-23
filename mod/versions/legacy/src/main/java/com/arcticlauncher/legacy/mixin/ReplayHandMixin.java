package com.arcticlauncher.legacy.mixin;
//#if MC < 1.8
import com.arcticlauncher.legacy.replay.LegacyReplayPlayback;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A replay's free camera shows no hand. 1.8 and newer put that camera in spectator mode, which
 * draws none; 1.7.10 has no spectator mode, so the camera flies in creative and this leaves the
 * hand out instead (only while a replay's free camera is the view).
 */
@Mixin(GameRenderer.class)
abstract class ReplayHandMixin {
	@Inject(method = "renderHand", at = @At("HEAD"), cancellable = true)
	private void arctic$noReplayCameraHand(float tickDelta, int anaglyphOffset, CallbackInfo ci) {
		if (LegacyReplayPlayback.freeCamera && com.arcticlauncher.client.replay.Replays.watching()) {
			ci.cancel();
		}
	}
}
//#endif
