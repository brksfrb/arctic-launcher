package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.legacy.LegacyGlassCtm;
import net.minecraft.world.BlockView;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.block.BlockModelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
@Mixin(BlockModelRenderer.class)
abstract class GlassLegacyRenderMixin {
	//#if MC >= 1.9
	@Inject(method = "method_9963", at = @At("HEAD"))
	private void arctic$begin(BlockView world, BakedModel model, BlockState state, BlockPos pos, BufferBuilder buffer, boolean cull, long seed, CallbackInfoReturnable<Boolean> ci) {
	//#else
	@Inject(method = "render(Lnet/minecraft/world/BlockView;Lnet/minecraft/client/render/model/BakedModel;Lnet/minecraft/block/BlockState;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/client/render/BufferBuilder;Z)Z", at = @At("HEAD"))
	private void arctic$begin(BlockView world, BakedModel model, BlockState state, BlockPos pos, BufferBuilder buffer, boolean cull, CallbackInfoReturnable<Boolean> ci) {
	//#endif
		LegacyGlassCtm.begin(world, state, pos);
	}
	//#if MC >= 1.9
	@Inject(method = "method_9963", at = @At("RETURN"))
	//#else
	@Inject(method = "render(Lnet/minecraft/world/BlockView;Lnet/minecraft/client/render/model/BakedModel;Lnet/minecraft/block/BlockState;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/client/render/BufferBuilder;Z)Z", at = @At("RETURN"))
	//#endif
	private void arctic$end(CallbackInfoReturnable<Boolean> ci) { LegacyGlassCtm.end(); }
}
//#else
import com.arcticlauncher.legacy.LegacyGlassCtm;
import net.minecraft.block.Block;
import net.minecraft.client.BlockRenderer;
import net.minecraft.client.Texture;
import net.minecraft.client.render.Tessellator;
import net.minecraft.world.BlockView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 1.7.10 draws blocks without models: a glass block's faces take the joined tile from the renderer's per-face
 * texture lookup, and a glass pane's sheet vertices are moved onto it. A breaking overlay sets the renderer's
 * override texture, which both paths leave alone.
 */
@Mixin(BlockRenderer.class)
abstract class GlassLegacyRenderMixin {
	@Shadow public BlockView world;

	@Shadow public abstract boolean method_5165();

	@Inject(method = "method_5163", at = @At("RETURN"), cancellable = true)
	private void arctic$face(Block block, BlockView view, int x, int y, int z, int side, CallbackInfoReturnable<Texture> cir) {
		Texture original = cir.getReturnValue();
		Texture joined = LegacyGlassCtm.face(view, block, x, y, z, side, original);
		if (joined != original) cir.setReturnValue(joined);
	}

	@Inject(method = "method_6872", at = @At("HEAD"))
	private void arctic$paneBegin(Block block, int x, int y, int z, CallbackInfoReturnable<Boolean> cir) {
		if (!method_5165()) LegacyGlassCtm.beginPane(world, block, x, y, z);
	}

	@Redirect(method = "method_6872", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/Tessellator;vertex(DDDDD)V"))
	private void arctic$paneVertex(Tessellator tessellator, double x, double y, double z, double u, double v) {
		LegacyGlassCtm.paneVertex(tessellator, x, y, z, u, v);
	}

	@Inject(method = "method_6872", at = @At("RETURN"))
	private void arctic$paneEnd(Block block, int x, int y, int z, CallbackInfoReturnable<Boolean> cir) {
		LegacyGlassCtm.endPane(Tessellator.INSTANCE);
	}
}
//#endif
