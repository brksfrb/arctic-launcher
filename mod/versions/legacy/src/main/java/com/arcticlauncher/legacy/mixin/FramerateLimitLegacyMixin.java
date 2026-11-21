package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.DynamicFps;
import net.minecraft.client.MinecraftClient;
//#if MC < 1.9
import org.lwjgl.opengl.Display;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Dynamic FPS: the game's frame rate limit, lowered while the game isn't in use. */
@Mixin(MinecraftClient.class)
abstract class FramerateLimitLegacyMixin {
	@Inject(method = "getMaxFramerate", at = @At("RETURN"), cancellable = true, require = 0)
	private void arctic$dynamic(CallbackInfoReturnable<Integer> cir) {
		int limit = cir.getReturnValue();
//#if MC < 1.9
		MinecraftClient client = (MinecraftClient) (Object) this;
		if (client.world == null && client.currentScreen != null) {
			limit = client.options.maxFramerate;
			// 260 is the slider's "Unlimited" value. Leave Display's vsync alone.
			if (limit >= 260) {
				int refresh = Display.getDisplayMode().getFrequency();
				limit = refresh > 0 ? Math.min(refresh, 260) : 260;
			}
		}
//#endif
		cir.setReturnValue(DynamicFps.limit(limit));
	}

//#if MC < 1.9
	@Inject(method = "isFramerateValid", at = @At("HEAD"), cancellable = true)
	private void arctic$capMenus(CallbackInfoReturnable<Boolean> cir) {
		MinecraftClient client = (MinecraftClient) (Object) this;
		if (client.world == null && client.currentScreen != null) {
			// Vanilla treats 260 as unlimited and otherwise skips Display.sync,
			// including when an unknown/high refresh rate needs our 260 fallback.
			cir.setReturnValue(true);
		}
	}
//#endif
}
