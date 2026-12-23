package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.class_482;
import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.scoreboard.AbstractTeam;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Slice;

/**
 * Forge 1.7.10's flavour of the 1.7.10 PlayerListHudMixin (src/main): the Arctic badge before the names of players
 * who are on Arctic too, their PvP tier, your own row marked, and the ping in milliseconds. Forge draws the tab list
 * itself (GuiIngameForge.renderPlayerList) instead of in the HUD's render. The icon's draw call is named by its SRG
 * name: Forge's class is not in the mappings, so the remapper can't rename a call made on it.
 */
@Mixin(targets = "net.minecraftforge.client.GuiIngameForge")
abstract class PlayerListHudMixin {
	/** The row's name with its team's prefix and suffix: the one string the row draws for the player. */
	@WrapOperation(method = "renderPlayerList", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/scoreboard/Team;decorateName(Lnet/minecraft/scoreboard/AbstractTeam;Ljava/lang/String;)Ljava/lang/String;"),
			slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=playerList")))
	private String arctic$badge(AbstractTeam team, String name, Operation<String> decorate) {
		return com.arcticlauncher.legacy.mc17.TabRow17.decorate(name, decorate.call(team, name));
	}

	/** The ping in milliseconds, green to red, in the place of the game's ping bars (the tab list's only icon). */
	@WrapWithCondition(method = "renderPlayerList", at = @At(value = "INVOKE",
			target = "Lnet/minecraftforge/client/GuiIngameForge;func_73729_b(IIIIII)V"),
			slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=playerList")))
	private boolean arctic$ping(@Coerce InGameHud hud, int x, int y, int u, int v, int width, int height, @Local class_482 row) {
		// The bars are 10 wide; the number ends where they end, as on 1.8+.
		return !(ArcticClient.config().tabPing && com.arcticlauncher.legacy.LegacyHooks.drawTabPing(width + 1, x, y, row.field_1680));
	}
}
