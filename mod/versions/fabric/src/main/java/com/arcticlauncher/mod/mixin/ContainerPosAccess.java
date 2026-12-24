//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Where a container screen's panel starts on the screen (Fuel Info finds its icons from it). */
@Mixin(AbstractContainerScreen.class)
public interface ContainerPosAccess {
	@Accessor("leftPos")
	int arctic$left();

	@Accessor("topPos")
	int arctic$top();

	@Accessor("imageWidth")
	int arctic$imageWidth();
}
//#endif
