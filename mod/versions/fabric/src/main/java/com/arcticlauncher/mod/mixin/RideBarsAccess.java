package com.arcticlauncher.mod.mixin;

//#if MC >= 1.20.5
import net.minecraft.client.gui.GuiGraphicsExtractor;
//#if MC >= 26.2
import net.minecraft.client.gui.Hud;
//#else
import net.minecraft.client.gui.Gui;
//#endif
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Rideable HUD: the game's own hunger bar drawing (a method of its own from 1.20.5) and, 1.20.5 to 1.21.5, its
 * XP bar drawing, so VanillaBars can draw them higher up while riding.
 */
//#if MC >= 26.2
@Mixin(Hud.class)
//#else
@Mixin(Gui.class)
//#endif
public interface RideBarsAccess {
	//#if MC >= 26.1
	@Invoker("extractFood")
	//#else
	@Invoker("renderFood")
	//#endif
	void arctic$food(GuiGraphicsExtractor g, Player player, int top, int right);

	//#if MC < 1.21.6
	@Invoker("renderExperienceBar")
	void arctic$xpBar(GuiGraphicsExtractor g, int left);
	//#endif
}
//#endif
