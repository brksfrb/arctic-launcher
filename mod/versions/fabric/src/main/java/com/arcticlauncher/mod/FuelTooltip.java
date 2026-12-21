//#if MC >= 1.14
package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.FuelInfo;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

/** The "Smelts 8 items" line under a fuel item's tooltip (see {@link FuelInfo}). */
public final class FuelTooltip {
	private FuelTooltip() {}

	/** The tooltip with the fuel line added when the option is on and the item burns; else the same list. */
	public static List<Component> with(ItemStack stack, List<Component> lines) {
		try {
			if (lines == null || !FuelInfo.tooltipActive() || stack.isEmpty()) {
				return lines;
			}
			String text = FuelInfo.itemLine(FuelHover.burnTicks(stack));
			if (text == null) {
				return lines;
			}
			List<Component> out = new ArrayList<>(lines);
			out.add(literal(text).withStyle(ChatFormatting.GRAY));
			return out;
		} catch (RuntimeException | LinkageError e) {
			return lines;
		}
	}

	private static net.minecraft.network.chat.MutableComponent literal(String text) {
		//#if MC >= 1.19
		return Component.literal(text);
		//#else
		return new net.minecraft.network.chat.TextComponent(text);
		//#endif
	}
}
//#endif
