package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.WindowsCapsLock;
import com.arcticlauncher.legacy.LegacyCapsLock;
import com.arcticlauncher.legacy.LegacyHooks;
import com.arcticlauncher.legacy.LegacyPageScreen;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.world.ClientWorld;
import org.lwjgl.input.Keyboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The game tick drives Arctic; only a replay's pause screen is replaced by its playback controls. */
@Mixin(MinecraftClient.class)
abstract class MinecraftClientMixin {
	@Shadow
	public Screen currentScreen;
	@Shadow
	public ClientWorld world;

	@Inject(method = "tick", at = @At("HEAD"))
	private void arctic$beginCameraTick(CallbackInfo ci) {
		ArcticClient.beginCameraTick();
	}

	@Inject(method = "tick", at = @At("TAIL"))
	private void arctic$tick(CallbackInfo ci) {
		LegacyHooks.tick(currentScreen != null);
		com.arcticlauncher.legacy.LegacyGlassCtm.tick();
		com.arcticlauncher.legacy.LegacyFastLeaves.tick();
		com.arcticlauncher.legacy.ServerMenus.tick();
		LegacyCapsLock.refresh();
	}

	@Inject(method = "setScreen", at = @At("RETURN"))
	private void arctic$inputContext(CallbackInfo ci) {
		LegacyCapsLock.refresh();
		ArcticClient.screenChanged();
	}

	//#if MC < 1.9
	@Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lorg/lwjgl/input/Keyboard;next()Z"))
	//#else
	@Redirect(method = "tickKeyboard", at = @At(value = "INVOKE", target = "Lorg/lwjgl/input/Keyboard;next()Z"))
	//#endif
	private boolean arctic$nextKeyEvent() {
		return LegacyCapsLock.nextKeyEvent();
	}

	@Inject(method = "stop", at = @At("HEAD"))
	private void arctic$stopCapsLockHook(CallbackInfo ci) {
		WindowsCapsLock.shutdown();
	}

	@Inject(method = "handleKeyInput", at = @At("HEAD"), cancellable = true)
	private void arctic$capsLockShortcut(CallbackInfo ci) {
		if (Keyboard.getEventKey() == Keyboard.KEY_CAPITAL && LegacyCapsLock.blocksKeyEvent()) {
			ci.cancel();
		}
	}

	/** Durability Protect: no attack, mining or use click with a tool or weapon at or below the warning level. */
	@Inject(method = "doAttack", at = @At("HEAD"), cancellable = true)
	private void arctic$durabilityAttack(CallbackInfo ci) {
		if (com.arcticlauncher.client.feature.DurabilityWatch.useBlocked()) {
			ci.cancel();
		}
	}

	@Inject(method = "handleBlockBreaking", at = @At("HEAD"), cancellable = true)
	private void arctic$durabilityMine(boolean breaking, CallbackInfo ci) {
		if (com.arcticlauncher.client.feature.DurabilityWatch.useBlocked()) {
			ci.cancel();
		}
	}

	@Inject(method = "doUse", at = @At("HEAD"), cancellable = true)
	private void arctic$durabilityUse(CallbackInfo ci) {
		if (com.arcticlauncher.client.feature.DurabilityWatch.useBlocked()) {
			ci.cancel();
		}
	}

	@Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
	private void arctic$serverMenus(Screen screen, CallbackInfo ci) {
		if (com.arcticlauncher.legacy.ServerMenus.intercept(screen)) {
			ci.cancel();
		}
	}

	@ModifyVariable(method = "setScreen", at = @At("HEAD"), argsOnly = true)
	private Screen arctic$title(Screen screen) {
		if (screen instanceof net.minecraft.client.gui.screen.GameMenuScreen && com.arcticlauncher.client.replay.Replays.watching()) {
			// A replay's pause menu is its own controls.
			return new LegacyPageScreen(new com.arcticlauncher.client.replay.ReplayMenu(), null);
		}
		return screen;
	}
}
