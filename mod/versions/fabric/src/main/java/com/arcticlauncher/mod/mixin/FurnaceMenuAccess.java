//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The numbers a furnace, smoker or blast furnace syncs to its screen: lit time, lit duration, cook time, cook total. */
@Mixin(AbstractFurnaceMenu.class)
public interface FurnaceMenuAccess {
	@Accessor("data")
	ContainerData arctic$data();
}
//#endif
