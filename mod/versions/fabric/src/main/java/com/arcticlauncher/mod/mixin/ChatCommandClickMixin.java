//#if MC >= 1.21.6
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.CommandConfirm;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Style;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Marks the time the chat screen spends on a click on a chat line, so {@link CommandConfirmMixin} can tell a
 * command clicked in chat from one a book or a dialog runs.
 */
@Mixin(ChatScreen.class)
abstract class ChatCommandClickMixin {
	//#if MC >= 1.21.11
	@WrapOperation(method = "mouseClicked", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/screens/ChatScreen;handleComponentClicked(Lnet/minecraft/network/chat/Style;Z)Z"))
	private boolean arctic$chatClick(ChatScreen screen, Style style, boolean insertion, Operation<Boolean> original) {
		CommandConfirm.chatClickStart();
		try {
			return original.call(screen, style, insertion);
		} finally {
			CommandConfirm.chatClickEnd();
		}
	}
	//#else
	@WrapOperation(method = "mouseClicked", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/screens/ChatScreen;handleComponentClicked(Lnet/minecraft/network/chat/Style;)Z"))
	private boolean arctic$chatClick(ChatScreen screen, Style style, Operation<Boolean> original) {
		CommandConfirm.chatClickStart();
		try {
			return original.call(screen, style);
		} finally {
			CommandConfirm.chatClickEnd();
		}
	}
	//#endif
}
//#endif
