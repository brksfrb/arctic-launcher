package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.NoteBlocks;
import com.arcticlauncher.mod.FabricNoteBlocks;
import net.minecraft.client.renderer.debug.DebugRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#if MC >= 1.21.11
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.world.phys.Vec3;
//#elif MC >= 1.15
import com.mojang.blaze3d.vertex.PoseStack;
//#if MC >= 1.19.4
import net.minecraft.client.renderer.MultiBufferSource;
//#else
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
//#if MC >= 1.19.3
import org.joml.Matrix4f;
//#else
import com.mojang.math.Matrix4f;
//#endif
//#endif
//#endif

/** Use the game's camera-facing text in the depth-tested world pass. On 1.13/14 the
 * debug renderer itself runs only when enabled, so draw just before that check. */
//#if MC >= 1.19.4
@Mixin(DebugRenderer.class)
//#elif MC >= 1.15
@Mixin(LevelRenderer.class)
//#else
@Mixin(net.minecraft.client.renderer.GameRenderer.class)
//#endif
abstract class NoteBlockDisplayMixin {
	//#if MC >= 1.21.11
	@Inject(method = "emitGizmos", at = @At("HEAD"))
	private void arctic$notes(CallbackInfo ci) {
		FabricNoteBlocks.draw((text, x, y, z) ->
				Gizmos.billboardText(text, new Vec3(x, y, z), TextGizmo.Style.whiteAndCentered().withScale(16 * NoteBlocks.LABEL_SCALE)));
	}
	//#elif MC >= 1.19.4
	@Inject(method = "render", at = @At("HEAD"))
	//#if MC >= 1.21.9
	private void arctic$notes(PoseStack poses, net.minecraft.client.renderer.culling.Frustum frustum, MultiBufferSource.BufferSource buffers,
			double cx, double cy, double cz, boolean late, CallbackInfo ci) {
		if (late) return;
	//#elif MC >= 1.21.2
	private void arctic$notes(PoseStack poses, net.minecraft.client.renderer.culling.Frustum frustum, MultiBufferSource.BufferSource buffers,
			double cx, double cy, double cz, CallbackInfo ci) {
	//#else
	private void arctic$notes(PoseStack poses, MultiBufferSource.BufferSource buffers, double cx, double cy, double cz, CallbackInfo ci) {
	//#endif
		FabricNoteBlocks.draw((text, x, y, z) -> DebugRenderer.renderFloatingText(poses, buffers, text, x, y, z, -1, NoteBlocks.LABEL_SCALE, true, 0f, false));
	}
	//#elif MC >= 1.15
	// After the debug pass pops its model-view transform, before vanilla flushes the world buffers.
	@Inject(method = "renderLevel", at = @At(value = "INVOKE", ordinal = 0,
			target = "Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;endBatch()V"))
	private void arctic$notes(PoseStack poses, float tickDelta, long time, boolean outline, Camera camera,
			GameRenderer renderer, LightTexture light, Matrix4f projection, CallbackInfo ci) {
		FabricNoteBlocks.draw(poses, camera, projection);
	}
	//#elif MC >= 1.14
	@Inject(method = "render(FJ)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/debug/DebugRenderer;shouldRender()Z"))
	private void arctic$notes(CallbackInfo ci) {
		FabricNoteBlocks.draw((text, x, y, z) -> DebugRenderer.renderFloatingText(text, x, y, z, -1, NoteBlocks.LABEL_SCALE, true, 0f, false));
	}
	//#else
	@Inject(method = "render(FJ)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/debug/DebugRenderer;isEnabled()Z"))
	private void arctic$notes(CallbackInfo ci) {
		FabricNoteBlocks.draw();
	}
	//#endif
}
