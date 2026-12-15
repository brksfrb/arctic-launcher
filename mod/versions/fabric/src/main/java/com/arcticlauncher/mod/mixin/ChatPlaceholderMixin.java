package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.feature.QuickMessages;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Also: a typed "/alias" from Auto Respond is swallowed (its answer is sent instead). {x} {y} {z} and friends are filled in when you send chat or a command (before signing). */
//#if MC >= 1.19.3
@Mixin(net.minecraft.client.multiplayer.ClientPacketListener.class)
abstract class ChatPlaceholderMixin {
	@ModifyVariable(method = "sendChat", at = @At("HEAD"), argsOnly = true)
	private String arctic$fillChat(String text) {
		return QuickMessages.fillTyped(text);
	}

	@Inject(method = "sendCommand", at = @At("HEAD"), cancellable = true)
	private void arctic$alias(String command, CallbackInfo ci) {
		if (com.arcticlauncher.client.ArcticClient.typedAlias("/" + command)) {
			ci.cancel();
		}
	}

	@ModifyVariable(method = "sendCommand", at = @At("HEAD"), argsOnly = true)
	private String arctic$fillCommand(String command) {
		return QuickMessages.fillTyped(command);
	}
}
//#elif MC >= 1.19.1
// 1.19.1-1.19.2: the player sent (and signed) chat and commands itself.
@Mixin(net.minecraft.client.player.LocalPlayer.class)
abstract class ChatPlaceholderMixin {
	@ModifyVariable(method = "chatSigned", at = @At("HEAD"), argsOnly = true)
	private String arctic$fillChat(String text) {
		return QuickMessages.fillTyped(text);
	}

	@Inject(method = "commandSigned", at = @At("HEAD"), cancellable = true)
	private void arctic$aliasSigned(String command, net.minecraft.network.chat.Component preview, CallbackInfo ci) {
		if (com.arcticlauncher.client.ArcticClient.typedAlias("/" + command)) {
			ci.cancel();
		}
	}

	@Inject(method = "commandUnsigned", at = @At("HEAD"), cancellable = true)
	private void arctic$aliasUnsigned(String command, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> cir) {
		if (com.arcticlauncher.client.ArcticClient.typedAlias("/" + command)) {
			cir.setReturnValue(true);
		}
	}

	@ModifyVariable(method = {"commandSigned", "commandUnsigned"}, at = @At("HEAD"), argsOnly = true)
	private String arctic$fillCommand(String command) {
		return QuickMessages.fillTyped(command);
	}
}
//#else
// Before 1.19 chat and commands ("/...") both went through chat().
@Mixin(net.minecraft.client.player.LocalPlayer.class)
abstract class ChatPlaceholderMixin {
	@Inject(method = "chat", at = @At("HEAD"), cancellable = true)
	private void arctic$alias(String text, CallbackInfo ci) {
		if (text.startsWith("/") && com.arcticlauncher.client.ArcticClient.typedAlias(text)) {
			ci.cancel();
		}
	}

	@ModifyVariable(method = "chat", at = @At("HEAD"), argsOnly = true)
	private String arctic$fillChat(String text) {
		return QuickMessages.fillTyped(text);
	}
}
//#endif
