//#if MC >= 26.3
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.WindowsCapsLock;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.SDLEventHandler;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLScancode;
import org.lwjgl.sdl.SDL_Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SDLEventHandler.class)
abstract class SdlCapsLockEventsMixin {
	// The bytecode names Minecraft as the owner of the inherited execute method for both key edges.
	@WrapOperation(method = "handleKeyEvent", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/Minecraft;execute(Ljava/lang/Runnable;)V"))
	private void arctic$discardStaleCapsLock(Minecraft game, Runnable dispatch, Operation<Void> original, SDL_Event event) {
		if (!WindowsCapsLock.supported() || event.key().scancode() != SDLScancode.SDL_SCANCODE_CAPSLOCK) {
			original.call(game, dispatch);
			return;
		}
		// SDL can have handed the event to Minecraft's task queue before focus changes.
		int generation = WindowsCapsLock.focusGeneration();
		Runnable focusedDispatch = () -> {
			if (generation == WindowsCapsLock.focusGeneration() && WindowsCapsLock.windowFocused()) {
				dispatch.run();
			}
		};
		original.call(game, focusedDispatch);
	}
}
//#endif
