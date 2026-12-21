//#if MC >= 1.15
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.NbtSuggestionBridge;
import com.mojang.brigadier.suggestion.Suggestions;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.CommandSuggestions;
import net.minecraft.client.gui.components.EditBox;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * NBT Autocomplete (1.15+): after the game worked out its suggestions for the command line (chat or a
 * command block), the NBT tags at the cursor take the place of an empty list. Vanilla's own suggestions,
 * when it has any, stay as they are.
 */
@Mixin(CommandSuggestions.class)
abstract class NbtSuggestionsMixin {
	@Shadow
	@Final
	private EditBox input;
	@Shadow
	@Final
	private boolean commandsOnly;
	@Shadow
	private CompletableFuture<Suggestions> pendingSuggestions;
	@Shadow
	private boolean keepSuggestions;
	@Shadow
	private boolean allowSuggestions;

	@Shadow
	public abstract void showSuggestions(boolean narrateFirstSuggestion);

	@Inject(method = "updateCommandInfo", at = @At("TAIL"))
	private void arctic$nbtSuggestions(CallbackInfo ci) {
		// Moving through the open list re-runs this with the list kept: leave it be.
		if (keepSuggestions) {
			return;
		}
		final Object[] mine = new Object[1];
		CompletableFuture<Suggestions> merged = NbtSuggestionBridge.wrap(pendingSuggestions, input.getValue(), input.getCursorPosition(), commandsOnly,
				() -> {
					if (pendingSuggestions == mine[0] && allowSuggestions && arctic$autoSuggest()) {
						showSuggestions(false);
					}
				});
		if (merged != null) {
			mine[0] = merged;
			pendingSuggestions = merged;
			if (merged.isDone() && allowSuggestions && arctic$autoSuggest()) {
				showSuggestions(false);
			}
		}
	}

	/** The "Command Suggestions" option: off, the list opens on Tab only. */
	private static boolean arctic$autoSuggest() {
		//#if MC >= 1.19
		return Minecraft.getInstance().options.autoSuggestions().get();
		//#else
		return Minecraft.getInstance().options.autoSuggestions;
		//#endif
	}
}
//#endif
