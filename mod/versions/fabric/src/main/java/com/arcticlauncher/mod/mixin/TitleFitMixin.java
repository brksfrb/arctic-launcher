package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.TitleFit;
import net.minecraft.client.Minecraft;
//#if MC >= 26.2
import net.minecraft.client.gui.Hud;
//#else
import net.minecraft.client.gui.Gui;
//#endif
import net.minecraft.client.gui.Font;
//#if MC >= 1.16
import net.minecraft.network.chat.Component;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * Title Fixer: the title (drawn at 4x) and subtitle (2x) shrink until they fit the screen. The game scales
 * with the constants 4.0 and 2.0 only in its title drawing, so those are the hook; the text is centred on
 * its own width, so a smaller scale stays centred, with the game's position, fade and colours.
 */
//#if MC >= 26.2
@Mixin(Hud.class)
//#else
@Mixin(Gui.class)
//#endif
abstract class TitleFitMixin {
	//#if MC >= 1.16
	@Shadow
	private Component title;
	@Shadow
	private Component subtitle;
	//#else
	@Shadow
	private String title;
	@Shadow
	private String subtitle;
	//#endif

	@Shadow
	public abstract Font getFont();

	//#if MC >= 26.1
	@ModifyConstant(method = "extractTitle", constant = @Constant(floatValue = 4.0F))
	//#elif MC >= 1.20.5
	@ModifyConstant(method = "renderTitle", constant = @Constant(floatValue = 4.0F))
	//#else
	@ModifyConstant(method = "render", constant = @Constant(floatValue = 4.0F))
	//#endif
	private float arctic$titleScale(float vanilla) {
		return arctic$fit(vanilla, title);
	}

	//#if MC >= 26.1
	@ModifyConstant(method = "extractTitle", constant = @Constant(floatValue = 2.0F))
	//#elif MC >= 1.20.5
	@ModifyConstant(method = "renderTitle", constant = @Constant(floatValue = 2.0F))
	//#else
	@ModifyConstant(method = "render", constant = @Constant(floatValue = 2.0F))
	//#endif
	private float arctic$subtitleScale(float vanilla) {
		return arctic$fit(vanilla, subtitle);
	}

	//#if MC >= 1.16
	private float arctic$fit(float vanilla, Component text) {
	//#else
	private float arctic$fit(float vanilla, String text) {
	//#endif
		if (text == null || !TitleFit.enabled()) {
			return vanilla;
		}
		return TitleFit.fit(vanilla, getFont().width(text), Minecraft.getInstance().getWindow().getGuiScaledWidth());
	}
}
