package com.arcticlauncher.mod.mixin;

//#if MC >= 26.1
import com.arcticlauncher.mod.CustomSkyGpu;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.world.level.MoonPhase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Custom Sky on 26.1 and later: resource packs' sky layers go in where OptiFine puts them, after the sky's colour
 * and the sunrise and before the sun, moon and stars; the End's go over its own sky. The sky renderer is made anew
 * when resource packs reload, which is when the layers are read again.
 */
@Mixin(SkyRenderer.class)
abstract class CustomSkyGpuMixin {
	@Inject(method = "<init>", at = @At("RETURN"), require = 0)
	private void arctic$customSkyReload(CallbackInfo ci) {
		com.arcticlauncher.client.sky.CustomSky.invalidate();
	}

	/** The frame's layers are worked out (and their pictures loaded) with the rest of the sky's state, before any pass is open. */
	@Inject(method = "extractRenderState", at = @At("RETURN"), require = 0)
	private void arctic$customSkyPrepare(net.minecraft.client.multiplayer.ClientLevel level, float partialTicks, net.minecraft.client.Camera camera,
			net.minecraft.client.renderer.state.level.SkyRenderState state, CallbackInfo ci) {
		CustomSkyGpu.prepare(partialTicks, state.sunAngle);
	}

	//#if MC >= 26.3
	@Inject(method = "renderSunMoonAndStars", at = @At("HEAD"), require = 0)
	private void arctic$customSky(com.mojang.renderpearl.api.commands.RenderPass pass, PoseStack pose, float sunAngle, float moonAngle, float starAngle,
			MoonPhase moonPhase, float rainBrightness, float starBrightness, CallbackInfo ci) {
		CustomSkyGpu.draw(pass, true);
	}

	@Inject(method = "renderEndSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(com.mojang.renderpearl.api.commands.RenderPass pass, CallbackInfo ci) {
		CustomSkyGpu.draw(pass, false);
	}
	//#else
	//#if MC >= 26.2
	@org.spongepowered.asm.mixin.Shadow @org.spongepowered.asm.mixin.Final private com.mojang.blaze3d.pipeline.RenderTarget renderTarget;
	//#endif

	@Inject(method = "renderSunMoonAndStars", at = @At("HEAD"), require = 0)
	private void arctic$customSky(PoseStack pose, float sunAngle, float moonAngle, float starAngle, MoonPhase moonPhase, float rainBrightness,
			float starBrightness, CallbackInfo ci) {
		CustomSkyGpu.draw(arctic$target(), true);
	}

	@Inject(method = "renderEndSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(CallbackInfo ci) {
		CustomSkyGpu.draw(arctic$target(), false);
	}

	private com.mojang.blaze3d.pipeline.RenderTarget arctic$target() {
		//#if MC >= 26.2
		return renderTarget;
		//#else
		return net.minecraft.client.Minecraft.getInstance().getMainRenderTarget();
		//#endif
	}
	//#endif
}
//#endif
