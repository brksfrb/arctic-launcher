//#if MC < 1.20.2
package com.arcticlauncher.mod.mixin;

import net.minecraft.client.gui.components.AbstractWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** A widget's height can't be set before 1.20.2 (nor read before 1.16). */
@Mixin(AbstractWidget.class)
public interface WidgetHeightAccess {
	@Accessor("height")
	int arctic$height();

	@Accessor("height")
	void arctic$setHeight(int height);
}
//#endif
