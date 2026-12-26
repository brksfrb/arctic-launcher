package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.WindowsCapsLock;
import com.arcticlauncher.mod.CapsLockInput;
import com.arcticlauncher.mod.Compat;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Before each client tick: Arctic reads its keys and applies toggles. */
@Mixin(Minecraft.class)
abstract class MinecraftTickMixin {
	@Inject(method = "tick", at = @At("RETURN"))
	private void arctic$finishTick(CallbackInfo ci) {
		ArcticClient.finishCameraTick();
		CapsLockInput.refresh();
	}

	@Inject(method = "stop", at = @At("HEAD"))
	private void arctic$stopCapsLockHook(CallbackInfo ci) {
		WindowsCapsLock.shutdown();
	}

	@Inject(method = "tick", at = @At("HEAD"))
	private void arctic$tick(CallbackInfo ci) {
		ArcticClient.beginCameraTick();
		com.arcticlauncher.client.feature.ArmorHider.tick(Minecraft.getInstance().player,
				Minecraft.getInstance().player == null ? 0 : Minecraft.getInstance().player.hurtTime);
		ArcticClient.tick(Compat.screen() != null);
		//#if MC >= 1.14
		com.arcticlauncher.mod.ContainerActionsOverlay.tick();
		//#endif
		com.arcticlauncher.mod.GlassCtm.tick();
		com.arcticlauncher.mod.ServerMenus.tick();
		com.arcticlauncher.mod.HitboxSync.tick();
		com.arcticlauncher.mod.ChunkBorderSync.tick();
		//#if MC >= 1.14
		com.arcticlauncher.mod.CursorGuard.tick();
		//#endif
		com.arcticlauncher.mod.DisconnectConfirm.tick();
		com.arcticlauncher.mod.PanoramaHost.tick();
		//#if MC >= 1.13
		com.arcticlauncher.mod.GlintTint.tick();
		//#endif
		//#if MC >= 1.13
		com.arcticlauncher.mod.replay.ReplayRecording.tick();
		com.arcticlauncher.mod.BadgeTexture.onTick();
		//#endif
		//#if MC >= 26.1
		com.arcticlauncher.mod.ArcticPacks.checkFontScale();
		//#else
		com.arcticlauncher.mod.SmoothFont.checkScale();
		//#endif
	}
}
