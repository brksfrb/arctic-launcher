package com.arcticlauncher.mod.mixin;

//#if MC < 1.21.2
import com.arcticlauncher.mod.CustomSkyGL;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Custom Sky up to 1.21.1 (the sky is one method of the level renderer): resource packs' sky layers go in where
 * OptiFine puts them, after the sky's colour and the sunrise and just before the sun (the rain strength is read
 * right there). The End's go over its own sky.
 */
@Mixin(LevelRenderer.class)
abstract class CustomSkyOldMixin {
	private static final String RAIN = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F";

	//#if MC >= 1.20.5
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(org.joml.Matrix4f view, org.joml.Matrix4f projection, float partialTick, net.minecraft.client.Camera camera,
			boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(view);
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(org.joml.Matrix4f view, org.joml.Matrix4f projection, float partialTick, net.minecraft.client.Camera camera,
			boolean foggy, Runnable fog, CallbackInfo ci) {
		if (!foggy) {
			CustomSkyGL.view(view);
			CustomSkyGL.projection(projection);
			CustomSkyGL.draw(partialTick, false);
		}
	}
	//#elif MC >= 1.19.3
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, org.joml.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(com.mojang.blaze3d.vertex.PoseStack pose, org.joml.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		if (!foggy) {
			CustomSkyGL.view(pose.last().pose());
			CustomSkyGL.projection(projection);
			CustomSkyGL.draw(partialTick, false);
		}
	}
	//#elif MC >= 1.18
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		if (!foggy) {
			CustomSkyGL.view(pose.last().pose());
			CustomSkyGL.projection(projection);
			CustomSkyGL.draw(partialTick, false);
		}
	}
	//#elif MC >= 1.17
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, false);
	}
	//#elif MC >= 1.15
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, float partialTick, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(com.mojang.blaze3d.vertex.PoseStack pose, float partialTick, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.draw(partialTick, false);
	}
	//#else
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(float partialTick, CallbackInfo ci) {
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(float partialTick, CallbackInfo ci) {
		CustomSkyGL.draw(partialTick, false);
	}
	//#endif
}
//#endif
