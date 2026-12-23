package com.arcticlauncher.legacy.mc17;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.feature.Badge;
import com.arcticlauncher.client.feature.TabBadge;
import com.arcticlauncher.client.feature.TabGlow;
import com.arcticlauncher.client.tiers.Tiers;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.PlayerEntity;

/**
 * What Arctic adds to a name in 1.7.10's tab list, the same for the game's own list and Forge's (each has its
 * PlayerListHudMixin). A row's player id comes from you or the player's loaded entity (1.7.10's tab list carries
 * none), so players out of view get no badge.
 */
public final class TabRow17 {
	private TabRow17() {
	}

	/** {@code shown} (the player's name in the team's colors) with the tier, your own row's mark and the badge. */
	public static String decorate(String name, String shown) {
		UUID id = id(name);
		if (id == null) {
			return shown;
		}
		if (ArcticClient.config().tierTab) {
			Tiers.Tag tag = ArcticClient.tiers().tag(id, name);
			if (tag != null) {
				shown = tag.formatted() + shown;
			}
		}
		if (TabGlow.applies(id)) {
			shown = TabGlow.before() + shown + TabGlow.after();
		}
		UUID wearer = TabBadge.byProfile(id);
		return wearer == null ? shown : Badge.mark(true, wearer) + shown;
	}

	private static UUID id(String name) {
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
