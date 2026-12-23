package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.replay.Replays;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Each frame: queued game-thread work runs, a replay moves on, and the frame
 * is grabbed (for video) just before it's shown.
 */
@Mixin(MinecraftClient.class)
abstract class MinecraftClientReplayMixin {
	@Shadow
	private boolean paused;

	/** This tick runs with the replay's clock standing still: input only, the world stays as it is. */
	@Unique
	private boolean arctic$frozenTick;

    @Inject(method = "stop", at = @At("HEAD"), require = 0)
    private void arctic$stopStarted(CallbackInfo ci) {
        com.arcticlauncher.client.CrashDiagnostics.stopStarted();
    }

    //#if FABRIC || MC >= 1.8
    @Inject(method = "stop", at = @At(value = "INVOKE", target = "Ljava/lang/System;exit(I)V"), require = 0)
    //#else
    // Forge's class transformer has put its own call in the place of System.exit.
    @Inject(method = "stop", at = @At(value = "INVOKE", remap = false,
            target = "Lcpw/mods/fml/common/asm/transformers/TerminalTransformer$ExitVisitor;systemExitCalled(I)V"))
    //#endif
    private void arctic$stopComplete(CallbackInfo ci) {
        com.arcticlauncher.client.CrashDiagnostics.stopComplete();
    }

	@Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
	private void arctic$keepReplayView(net.minecraft.client.gui.screen.Screen screen, CallbackInfo ci) {
		if (com.arcticlauncher.legacy.replay.LegacyReplayPlayback.INSTANCE.suppressSeekScreen(screen)) ci.cancel();
	}

	@Inject(method = "runGameLoop", at = @At("HEAD"))
	private void arctic$replayFrame(CallbackInfo ci) {
		com.arcticlauncher.client.CrashDiagnostics.frame();
		// Outside a tick the hold is never on: let go of one a throwing tick left behind.
		arctic$releaseHold();
		com.arcticlauncher.legacy.LegacyHooks.runQueued();
		com.arcticlauncher.legacy.LegacyGlintTint.tick();
		Replays.frame(((MinecraftClient) (Object) this).currentScreen != null);
		// A game controller moves the player and the pointer each frame.
		com.arcticlauncher.client.ArcticClient.frame(((net.minecraft.client.MinecraftClient) (Object) this).currentScreen != null);
	}

	/**
	 * A paused or finished replay still ticks (keys, mouse, chat and screens are read only in
	 * a tick here), held like the singleplayer pause menu: no entity, world, particle or
	 * renderer ticks, so the scene stays exactly where the replay stopped.
	 *
	 * <p>The hold lasts one tick. A tick that throws skips RETURN, so it is also let go at the
	 * next tick's HEAD and at the start of every frame; and it is only taken while a replay is
	 * open and frozen, so once a replay ends normal play can never stay paused.
	 */
	@Inject(method = "tick", at = @At("HEAD"))
	private void arctic$holdReplayWorld(CallbackInfo ci) {
		arctic$releaseHold();
		if (!paused && com.arcticlauncher.client.replay.ReplayClock.frozen()) {
			arctic$frozenTick = true;
			paused = true;
		}
	}

	@Inject(method = "tick", at = @At("RETURN"))
	private void arctic$releaseReplayWorld(CallbackInfo ci) {
		arctic$releaseHold();
	}

	/** Undo a hold this mixin took (never a pause the game set itself). */
	@Unique
	private void arctic$releaseHold() {
		if (arctic$frozenTick) {
			arctic$frozenTick = false;
			paused = false;
		}
	}

	//#if MC >= 1.8
	@Inject(method = "updateDisplay", at = @At("HEAD"))
	//#else
	// 1.7.10's updateDisplay (Display.update and the frame limit) is unnamed.
	@Inject(method = "method_6648", at = @At("HEAD"))
	//#endif
	private void arctic$replayFrameDone(CallbackInfo ci) {
		Replays.afterFrame();
	}
}
