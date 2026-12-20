package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.PersistentChat;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.hud.ChatHud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Mixin applies lower priorities first. MixinExtras inserts each modifier directly after
// the constant, so default-priority expression modifiers run before Arctic at runtime.
@Mixin(value = ChatHud.class, priority = 900)
abstract class ChatHistoryLimitMixin {
	@ModifyExpressionValue(method = "addMessage(Lnet/minecraft/text/Text;IIZ)V", at = @At(value = "CONSTANT", args = "intValue=100"))
	private int arctic$history(int limit) {
		return FabricLoader.getInstance().isModLoaded("morechathistory")
				? limit : ((PersistentChat.Hud) this).arctic$historyLimit(limit);
	}

	//#if MC >= 1.8
	/** Keep a larger up-arrow history while chat is saved to disk (1.7.10 keeps every sent line anyway). */
	@ModifyExpressionValue(method = "addToMessageHistory", at = @At(value = "CONSTANT", args = "intValue=100"), require = 0)
	private int arctic$sentLimit(int limit) {
		ClientConfig c = ArcticClient.config();
		return limit == 100 && c != null && c.chatPersistent
				&& !FabricLoader.getInstance().isModLoaded("morechathistory")
				? PersistentChat.MAX_HUD_LINES : limit;
	}
	//#endif
}
