//#if MC >= 1.21.6
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.CommandConfirm;
import com.arcticlauncher.mod.Compat;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Chat > Skip command confirmation: from 1.21.6 a clicked chat command the client does not know
 * (most server plugin commands, e.g. a party invite) or that needs operator rights opens a
 * "Confirm Command Execution" screen first. With the setting on it is sent as if "Run Command" had been
 * pressed there. Only for a click in chat ({@link ChatCommandClickMixin}): commands from books and dialogs
 * come through here too and keep the screen. Commands that would sign a chat message in the player's name
 * keep Minecraft's own handling: it never runs those from a click.
 */
@Mixin(ClientPacketListener.class)
abstract class CommandConfirmMixin {
	@Inject(method = "openCommandSendConfirmationWindow", at = @At("HEAD"), cancellable = true)
	private void arctic$skipConfirm(String command, String messageKey, Screen screenAfter, CallbackInfo ci) {
		if (!CommandConfirm.skip(ArcticClient.config(), screenAfter instanceof ChatScreen)) {
			return;
		}
		((ClientPacketListener) (Object) this).send(new ServerboundChatCommandPacket(command));
		Compat.setScreen(screenAfter);
		ci.cancel();
	}
}
//#endif
