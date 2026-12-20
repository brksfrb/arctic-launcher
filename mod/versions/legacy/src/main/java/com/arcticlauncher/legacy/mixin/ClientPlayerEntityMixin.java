package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.feature.QuickMessages;
import net.minecraft.entity.player.ClientPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** {x} {y} {z} and friends are filled in when you send chat or a command. */
//#if MC >= 1.8
@Mixin(ClientPlayerEntity.class)
//#else
// 1.7.10 sends chat from the multiplayer player (ControllablePlayerEntity); its method_1262 is sendChatMessage.
@Mixin(net.minecraft.entity.player.ControllablePlayerEntity.class)
//#endif
abstract class ClientPlayerEntityMixin {
	@Inject(method = "sendChatMessage", at = @At("HEAD"), cancellable = true)
	private void arctic$alias(String text, CallbackInfo ci) {
		if (text.startsWith("/") && com.arcticlauncher.client.ArcticClient.typedAlias(text)) {
			ci.cancel();
		}
	}

	@ModifyVariable(method = "sendChatMessage", at = @At("HEAD"), argsOnly = true)
	private String arctic$fill(String text) {
		return QuickMessages.fillTyped(text);
	}
}
