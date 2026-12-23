package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.9 && MC < 26.4
import com.arcticlauncher.client.SmoothSkies;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.world.level.LevelHeightAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Smooth Skies, Lower Sky Void Darkness: the dark disc under the horizon is drawn while the eye is below the
 * horizon height (sea level). It now starts just above the dimension's lowest block. (26.4 has no dark disc; 1.21.8 and older do this in SkyLevelRendererMixin.)
 */
@Mixin(SkyRenderer.class)
abstract class SkyVoidDiscMixin {
	@WrapOperation(method = "shouldRenderDarkDisc", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel$ClientLevelData;getHorizonHeight(Lnet/minecraft/world/level/LevelHeightAccessor;)D"), require = 1)
	private double arctic$voidHeight(ClientLevel.ClientLevelData data, LevelHeightAccessor level, Operation<Double> original) {
		return SmoothSkies.voidHorizon(original.call(data, level), level.getMinY());
	}
}
//#endif
