package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.nbt.NbtTabCompletion;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * NBT Autocomplete before 1.13: Tab inside a command's NBT ({@code /summon Zombie ~ ~ ~ {No}) puts in the
 * matching tag, and each further Tab the next one. Anywhere else Tab is the game's (player names, commands).
 */
@Mixin(ChatScreen.class)
abstract class NbtTabLegacyMixin {
	@Shadow
	protected TextFieldWidget chatField;

	@Unique
	private final NbtTabCompletion arctic$nbtTab = new NbtTabCompletion();

	@Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
	private void arctic$nbtTab(char typed, int key, CallbackInfo ci) {
		// 15: LWJGL 2's Keyboard.KEY_TAB.
		if (key != 15 || chatField == null) {
			return;
		}
		NbtTabCompletion.Result r = arctic$nbtTab.tab(chatField.getText(), chatField.getCursor());
		if (r != null) {
			chatField.setText(r.text);
			chatField.setCursor(r.cursor);
			ci.cancel();
		}
	}
}
