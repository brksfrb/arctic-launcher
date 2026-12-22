package com.arcticlauncher.mod.mixin;

import java.util.List;
import net.minecraft.client.gui.components.ChatComponent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** What the chat translator needs to find the message under the mouse: the lines, the scroll and the box. */
@Mixin(ChatComponent.class)
public interface ChatTranslateChatAccess {
	@Accessor("trimmedMessages")
	List<?> arctic$lines();

	@Accessor("chatScrollbarPos")
	int arctic$scroll();

	@Invoker("getScale")
	double arctic$scale();

	@Invoker("getWidth")
	int arctic$width();

	//#if MC >= 1.19
	@Invoker("getLineHeight")
	int arctic$lineHeight();
	//#endif
}
