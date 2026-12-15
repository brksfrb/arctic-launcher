package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.legacy.LegacyNoteBlocks;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.dimension.Dimension;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Clear weather and your own time of day, on your screen only. */
@Mixin(World.class)
abstract class WorldMixin {
	@Shadow
	@Final
	public boolean isClient;
	@Shadow
	@Final
	public Dimension dimension;

	/** The client handles the block action on the game thread. Keep tuning even with the display off. */
	@Inject(method = "addBlockAction", at = @At("HEAD"))
	private void arctic$note(BlockPos pos, Block block, int instrument, int pitch, CallbackInfo ci) {
		if (isClient && block == Blocks.NOTEBLOCK && pitch >= 0 && pitch <= 24) {
			BlockEntity entity = ((World) (Object) this).getBlockEntity(pos);
			if (entity instanceof LegacyNoteBlocks.Pitch) ((LegacyNoteBlocks.Pitch) entity).arctic$played(pitch);
		}
	}

	@Inject(method = "getRainGradient", at = @At("RETURN"), cancellable = true)
	private void arctic$noRain(float delta, CallbackInfoReturnable<Float> cir) {
		if (isClient && ArcticClient.config().clearWeather) {
			cir.setReturnValue(0f);
		}
	}

	@Inject(method = "getThunderGradient", at = @At("RETURN"), cancellable = true)
	private void arctic$noThunder(float delta, CallbackInfoReturnable<Float> cir) {
		if (isClient && ArcticClient.config().clearWeather) {
			cir.setReturnValue(0f);
		}
	}

	@Inject(method = "getSkyAngle", at = @At("HEAD"), cancellable = true)
	private void arctic$time(float delta, CallbackInfoReturnable<Float> cir) {
		int lock = ArcticClient.config().timeLock;
		if (isClient && lock >= 0) {
			cir.setReturnValue(dimension.getSkyAngle(lock, 0f));
		}
	}
}
