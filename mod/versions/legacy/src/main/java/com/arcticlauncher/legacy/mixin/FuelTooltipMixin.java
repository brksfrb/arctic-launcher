package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.LegacyFuel;
import java.util.List;
import net.minecraft.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Fuel Info: how many items a fuel smelts, as the last line of its tooltip. */
@Mixin(ItemStack.class)
abstract class FuelTooltipMixin {
	@Inject(method = "getTooltip", at = @At("RETURN"))
	private void arctic$fuel(CallbackInfoReturnable<List<String>> cir) {
		if (!com.arcticlauncher.client.feature.FuelInfo.tooltipActive()) {
			return;
		}
		List<String> lines = cir.getReturnValue();
		String line = lines == null ? null : LegacyFuel.tooltipLine((ItemStack) (Object) this);
		if (line != null) {
			try {
				lines.add(line);
			} catch (UnsupportedOperationException e) {
				// Another mod's immutable list: leave the tooltip as it is.
			}
		}
	}
}
