package com.arcticlauncher.mod.mixin;

import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Before 1.17 the window's size has no setters; the panorama's square views need it (projection aspect). */
@Mixin(Window.class)
public interface WindowSizeAccess {
	@Accessor("framebufferWidth")
	void arctic$width(int width);

	@Accessor("framebufferHeight")
	void arctic$height(int height);

	/** 1.13 has no setGuiScale: the scale and the scaled size are set one by one (1.14 and later have the setter). */
	@Accessor("guiScale")
	void arctic$guiScale(double scale);

	@Accessor("guiScaledWidth")
	void arctic$guiScaledWidth(int width);

	@Accessor("guiScaledHeight")
	void arctic$guiScaledHeight(int height);
}
