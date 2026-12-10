package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyFrameStats;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** -Darctic.frameStats=true: frame boundaries, game ticks, Display.update and Display.sync. */
@Mixin(MinecraftClient.class)
abstract class FrameStatsMixin {
	@Inject(method = "runGameLoop", at = @At("HEAD"))
	private void arctic$statsFrame(CallbackInfo ci) {
		LegacyFrameStats.frame();
	}

	@Inject(method = "tick", at = @At("HEAD"))
	private void arctic$statsTickStart(CallbackInfo ci) {
		LegacyFrameStats.begin(LegacyFrameStats.TICK);
	}

	@Inject(method = "tick", at = @At("RETURN"))
	private void arctic$statsTickEnd(CallbackInfo ci) {
		LegacyFrameStats.end(LegacyFrameStats.TICK);
	}

	@Inject(method = "updateDisplay", at = @At("HEAD"))
	private void arctic$statsUpdateStart(CallbackInfo ci) {
		LegacyFrameStats.begin(LegacyFrameStats.UPDATE);
	}

	@Inject(method = "updateDisplay", at = @At("TAIL"))
	private void arctic$statsUpdateEnd(CallbackInfo ci) {
		LegacyFrameStats.end(LegacyFrameStats.UPDATE);
	}

	@Inject(method = "runGameLoop", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/Display;sync(I)V"), require = 0)
	private void arctic$statsSyncStart(CallbackInfo ci) {
		LegacyFrameStats.begin(LegacyFrameStats.SYNC);
	}

	@Inject(method = "runGameLoop", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/Display;sync(I)V", shift = At.Shift.AFTER), require = 0)
	private void arctic$statsSyncEnd(CallbackInfo ci) {
		LegacyFrameStats.end(LegacyFrameStats.SYNC);
	}
}
