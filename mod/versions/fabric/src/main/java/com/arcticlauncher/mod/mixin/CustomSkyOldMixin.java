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
 * right there). The End's go over its own sky, right after the game has drawn it: when it leaves the sky out (the
 * camera in lava or powder snow, a blinded player) the layers stay out with it.
 */
@Mixin(LevelRenderer.class)
abstract class CustomSkyOldMixin {
	private static final String RAIN = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F";
	/** The frame's partial tick, kept from the sky's start for the End's layers. */
	@org.spongepowered.asm.mixin.Unique
	private static float arctic$partialTick;

	@Inject(method = "renderEndSky", at = @At("RETURN"), require = 0)
	private void arctic$customEndSky(CallbackInfo ci) {
		CustomSkyGL.draw(arctic$partialTick, false);
	}

	//#if MC >= 1.20.5
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(org.joml.Matrix4f view, org.joml.Matrix4f projection, float partialTick, net.minecraft.client.Camera camera,
			boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(view);
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("HEAD"), require = 0)
	private void arctic$customSkyStart(org.joml.Matrix4f view, org.joml.Matrix4f projection, float partialTick, net.minecraft.client.Camera camera,
			boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(view);
		CustomSkyGL.projection(projection);
		arctic$partialTick = partialTick;
	}
	//#elif MC >= 1.19.3
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, org.joml.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("HEAD"), require = 0)
	private void arctic$customSkyStart(com.mojang.blaze3d.vertex.PoseStack pose, org.joml.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		arctic$partialTick = partialTick;
	}
	//#elif MC >= 1.18
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("HEAD"), require = 0)
	private void arctic$customSkyStart(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			net.minecraft.client.Camera camera, boolean foggy, Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		arctic$partialTick = partialTick;
	}
	//#elif MC >= 1.17
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("HEAD"), require = 0)
	private void arctic$customSkyStart(com.mojang.blaze3d.vertex.PoseStack pose, com.mojang.math.Matrix4f projection, float partialTick,
			Runnable fog, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.projection(projection);
		arctic$partialTick = partialTick;
	}
	//#elif MC >= 1.15
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(com.mojang.blaze3d.vertex.PoseStack pose, float partialTick, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("HEAD"), require = 0)
	private void arctic$customSkyStart(com.mojang.blaze3d.vertex.PoseStack pose, float partialTick, CallbackInfo ci) {
		CustomSkyGL.view(pose.last().pose());
		arctic$partialTick = partialTick;
	}
	//#else
	@Inject(method = "renderSky", at = @At(value = "INVOKE", target = RAIN, ordinal = 0), require = 0)
	private void arctic$customSky(float partialTick, CallbackInfo ci) {
		CustomSkyGL.draw(partialTick, true);
	}

	@Inject(method = "renderSky", at = @At("HEAD"), require = 0)
	private void arctic$customSkyStart(float partialTick, CallbackInfo ci) {
		arctic$partialTick = partialTick;
	}
	//#endif
}
//#endif
