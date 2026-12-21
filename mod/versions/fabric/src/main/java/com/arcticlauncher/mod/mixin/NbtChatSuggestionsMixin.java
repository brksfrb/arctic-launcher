//#if MC < 1.15
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.NbtSuggestionBridge;
import com.mojang.brigadier.suggestion.Suggestions;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * NBT Autocomplete on 1.13 and 1.14, where the chat screen still worked out command suggestions itself
 * (1.15 moved that into CommandSuggestions, see NbtSuggestionsMixin).
 */
@Mixin(ChatScreen.class)
abstract class NbtChatSuggestionsMixin {
	@Shadow
	protected EditBox input;
	@Shadow
	private CompletableFuture<Suggestions> pendingSuggestions;
	@Shadow
	private boolean keepSuggestions;

	@Shadow
	public abstract void showSuggestions();

	@Inject(method = "updateCommandInfo", at = @At("TAIL"))
	private void arctic$nbtSuggestions(CallbackInfo ci) {
		if (keepSuggestions) {
			return;
		}
		final Object[] mine = new Object[1];
		CompletableFuture<Suggestions> merged = NbtSuggestionBridge.wrap(pendingSuggestions, input.getValue(), input.getCursorPosition(), false, () -> {
			if (pendingSuggestions == mine[0] && Minecraft.getInstance().options.autoSuggestions) {
				showSuggestions();
			}
		});
		if (merged != null) {
			mine[0] = merged;
			pendingSuggestions = merged;
			if (merged.isDone() && Minecraft.getInstance().options.autoSuggestions) {
				showSuggestions();
			}
		}
	}
}
//#endif
