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
//#endif
