//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.FuelTooltip;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
//#if MC >= 1.20.5
import net.minecraft.world.item.Item;
//#endif
import org.spongepowered.asm.mixin.Mixin;

/** Fuel Info: how many items a fuel smelts, as the last line of its tooltip. */
@Mixin(ItemStack.class)
abstract class FuelTooltipMixin {
	@WrapMethod(method = "getTooltipLines")
	//#if MC >= 1.20.5
	private List<Component> arctic$fuel(Item.TooltipContext context, Player player, TooltipFlag flags,
			Operation<List<Component>> original) {
		return FuelTooltip.with((ItemStack) (Object) this, original.call(context, player, flags));
	}
	//#else
	private List<Component> arctic$fuel(Player player, TooltipFlag flags, Operation<List<Component>> original) {
		return FuelTooltip.with((ItemStack) (Object) this, original.call(player, flags));
	}
	//#endif
}
//#endif
