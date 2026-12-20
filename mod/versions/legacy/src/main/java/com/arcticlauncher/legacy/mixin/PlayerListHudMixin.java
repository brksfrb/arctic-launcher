package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import net.minecraft.client.gui.hud.PlayerListHud;
import net.minecraft.client.network.PlayerListEntry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The Arctic badge (drawn over a blank mark, see TextRendererMixin) before the names of players who are on Arctic too, and their PvP tier. */
@Mixin(PlayerListHud.class)
abstract class PlayerListHudMixin {

	@Inject(method = "getPlayerName", at = @At("RETURN"), cancellable = true)
	private void arctic$badge(PlayerListEntry entry, CallbackInfoReturnable<String> cir) {
		if (ArcticClient.config().tierTab) {
			com.arcticlauncher.client.tiers.Tiers.Tag tag = ArcticClient.tiers().tag(entry.getProfile().getId(), entry.getProfile().getName());
			if (tag != null) {
				cir.setReturnValue(tag.formatted() + cir.getReturnValue());
			}
		}
		// Your own row, marked so it's easy to find in a long list.
		if (com.arcticlauncher.client.feature.TabGlow.applies(entry.getProfile().getId())) {
			cir.setReturnValue(com.arcticlauncher.client.feature.TabGlow.before() + cir.getReturnValue()
					+ com.arcticlauncher.client.feature.TabGlow.after());
		}
		java.util.UUID wearer = com.arcticlauncher.client.feature.TabBadge.byProfile(entry.getProfile().getId());
		if (wearer == null && com.arcticlauncher.client.feature.TabBadge.fallbackPossible()) {
			// Custom tab lists show the real name in the display name or team, on a made-up profile.
			java.util.UUID rowId = entry.getProfile().getId();
			wearer = com.arcticlauncher.client.feature.TabBadge.cachedByText(rowId);
			if (wearer == com.arcticlauncher.client.feature.TabBadge.UNKNOWN) {
				wearer = com.arcticlauncher.client.feature.TabBadge.byText(rowId, entry.getProfile().getName(), cir.getReturnValue());
			}
		}
		if (wearer != null) {
			cir.setReturnValue(com.arcticlauncher.client.feature.Badge.mark(true, wearer) + cir.getReturnValue());
		}
	}

	/** The ping in milliseconds, green to red, in the place of the game's ping bars (right end of the row). */
	@Inject(method = "renderLatencyIcon", at = @At("HEAD"), cancellable = true, require = 0)
	private void arctic$ping(int width, int x, int y, PlayerListEntry entry, CallbackInfo ci) {
		if (ArcticClient.config().tabPing && com.arcticlauncher.legacy.LegacyHooks.drawTabPing(width, x, y, entry.getLatency())) {
			ci.cancel();
		}
	}
}
//#else
import com.arcticlauncher.client.ArcticClient;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.class_482;
import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.scoreboard.AbstractTeam;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Slice;

/**
 * The Arctic badge (drawn over a blank mark, see TextRendererMixin) before the names of players who are on Arctic
 * too, their PvP tier, your own row marked, and the ping in milliseconds. 1.7.10 has no PlayerListHud: the HUD's
 * render draws the tab list itself, and a row is only a name and a latency (class_482). A row's player id comes
 * from you or the player's loaded entity (1.7.10's tab list carries none), so players out of view get no badge.
 */
@Mixin(InGameHud.class)
abstract class PlayerListHudMixin {
	/** The row's name with its team's prefix and suffix: the one string the row draws for the player. */
	@WrapOperation(method = "render", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/scoreboard/Team;decorateName(Lnet/minecraft/scoreboard/AbstractTeam;Ljava/lang/String;)Ljava/lang/String;"),
			slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=playerList")))
	private String arctic$badge(AbstractTeam team, String name, Operation<String> decorate) {
		String shown = decorate.call(team, name);
		UUID id = arctic$id(name);
		if (id == null) {
			return shown;
		}
		if (ArcticClient.config().tierTab) {
			com.arcticlauncher.client.tiers.Tiers.Tag tag = ArcticClient.tiers().tag(id, name);
			if (tag != null) {
				shown = tag.formatted() + shown;
			}
		}
		if (com.arcticlauncher.client.feature.TabGlow.applies(id)) {
			shown = com.arcticlauncher.client.feature.TabGlow.before() + shown + com.arcticlauncher.client.feature.TabGlow.after();
		}
		UUID wearer = com.arcticlauncher.client.feature.TabBadge.byProfile(id);
		return wearer == null ? shown : com.arcticlauncher.client.feature.Badge.mark(true, wearer) + shown;
	}

	/** The ping in milliseconds, green to red, in the place of the game's ping bars (the tab list's only icon). */
	@WrapWithCondition(method = "render", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/hud/InGameHud;drawTexture(IIIIII)V"),
			slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=playerList")))
	private boolean arctic$ping(InGameHud hud, int x, int y, int u, int v, int width, int height, @Local class_482 row) {
		// The bars are 10 wide; the number ends where they end, as on 1.8+.
		return !(ArcticClient.config().tabPing && com.arcticlauncher.legacy.LegacyHooks.drawTabPing(width + 1, x, y, row.field_1680));
	}

	private static UUID arctic$id(String name) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (name == null || mc.world == null) {
			return null;
		}
		if (mc.player != null && name.equals(mc.player.getGameProfile().getName())) {
			return ArcticClient.platform().worldPlayerId();
		}
		PlayerEntity seen = mc.world.getPlayerByName(name);
		return seen == null ? null : seen.getUuid();
	}
}
//#endif
