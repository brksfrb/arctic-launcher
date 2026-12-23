package com.arcticlauncher.legacy.mixin;

import java.util.List;
import net.minecraft.client.gui.hud.ChatHud;
import net.minecraft.client.gui.hud.ChatHudLine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The wrapped chat rows and the scroll, for the chat translator's button. */
@Mixin(ChatHud.class)
public interface ChatTranslateLegacyAccess {
	@Accessor("visibleMessages")
	List<ChatHudLine> arctic$lines();

	@Accessor("scrolledLines")
	int arctic$scroll();
}
