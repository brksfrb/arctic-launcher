package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.Badge;
import com.arcticlauncher.client.feature.PingTags;
import com.arcticlauncher.client.feature.TotemPopCounter;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.looks.NametagStyle;
import com.arcticlauncher.client.tiers.Tiers;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;

/**
 * What goes in front of a player's name tag: the Arctic badge, the ping, the PvP tier,
 * and optional custom nametag styling.
 *
 * <p>Animated text rebuilds are quantized to {@link NametagStyle#QUANTIZE_MS} (~12 Hz) and cached
 * by {@code (playerUuid, rawName, styleHash, timeBucket)} so high-FPS rendering avoids per-frame
 * {@link Component} allocations and keeps glyph layouts steady.
 */
public final class NameTagDecor {
	private static final int MAX_KEPT = 512;
	private static final Map<UUID, Kept> KEPT = new HashMap<UUID, Kept>();

	private NameTagDecor() {}

	private static final class Kept {
		final Component name;
		final String rawText;
		final String made;
		final long timeBucket;
		final Component text;

		Kept(Component name, String rawText, String made, long timeBucket, Component text) {
			this.name = name;
			this.rawText = rawText;
			this.made = made;
			this.timeBucket = timeBucket;
			this.text = text;
		}
	}

	/** {@code name} with the decorations and any custom nametag styling. Game thread. */
	public static Component decorate(Player player, Component name) {
		UUID id = player.getUUID();
		boolean self = player == net.minecraft.client.Minecraft.getInstance().player;
		ClientConfig cfg = ArcticClient.config();
		Looks looks = ArcticClient.looks();
		Tiers.Tag tag = cfg.tierNametags ? ArcticClient.tiers().tag(id, player.getScoreboardName()) : null;
		String ping = self ? null : PingTags.prefix(id);
		String pops = TotemPopCounter.nametagSuffix(id, self);
		boolean badge = Badge.show(false, id);
		NametagStyle custom = cfg.customNametags && looks != null ? looks.nametag(id) : NametagStyle.DEFAULT;
		boolean hasCustomText = !custom.isDefault() && (custom.hasCustomTextStyle() || custom.hasBadgeShine());
		if (tag == null && ping == null && pops == null && !badge && !hasCustomText) {
			KEPT.remove(id);
			return name;
		}
		long now = System.currentTimeMillis();
		boolean anims = cfg.customNametagAnimations;
		long qTime = anims ? custom.quantizedTime(now) : 0L;
		long bucket = anims && (custom.hasNameAnimation() || (badge && custom.hasBadgeShine())) ? custom.timeBucket(now) : 0L;
		Integer teamRgb = Compat.teamRgb(player);
		boolean keepTeam = cfg.keepTeamNametagColors;
		String rawText = name.getString();
		String made = (tag == null ? "" : tag.tier + "\u0001" + tag.mode + "\u0001" + tag.rgb)
				+ "\u0002" + (ping == null ? "" : ping)
				+ "\u0002" + (badge ? "b" + Badge.style(id) + ":" + Badge.roleIndex(Badge.role(id)) : "")
				+ "\u0002" + (pops == null ? "" : pops)
				+ "\u0002" + custom.styleHash() + ":" + (anims ? 1 : 0) + ":" + (keepTeam ? 1 : 0) + ":" + (teamRgb == null ? -1 : teamRgb);
		Kept kept = KEPT.get(id);
		if (kept != null && kept.name == name && kept.rawText.equals(rawText) && kept.made.equals(made) && kept.timeBucket == bucket) {
			return kept.text;
		}
		Component text = custom.hasCustomTextStyle()
				? Compat.styledNametag(name, teamRgb, custom, qTime, anims, keepTeam)
				: name;
		if (pops != null) {
			text = Compat.empty().append(text).append(Compat.literal(pops));
		}
		if (tag != null) {
			text = Compat.empty().append(Compat.tierTag(tag)).append(text);
		}
		if (ping != null) {
			text = Compat.empty().append(Compat.literal(ping)).append(text);
		}
		if (badge) {
			text = Compat.empty().append(Compat.arcticBadgeWithGap(id, false, qTime)).append(text);
		}
		if (KEPT.size() >= MAX_KEPT) {
			KEPT.clear();
		}
		KEPT.put(id, new Kept(name, rawText, made, bucket, text));
		return text;
	}
}
