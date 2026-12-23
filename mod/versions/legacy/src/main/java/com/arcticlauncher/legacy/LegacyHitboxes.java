package com.arcticlauncher.legacy;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.HitboxStyle;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ExplosiveProjectileEntity;
import net.minecraft.entity.projectile.Projectile;

/** The Hitboxes mod's options (see {@link HitboxStyle}) for the game's hitbox drawing, 1.7.10 to 1.12.2. */
public final class LegacyHitboxes {
	private LegacyHitboxes() {}

	/** The game is about to draw this entity's box. */
	public static void begin(Entity entity) {
		ClientConfig c = ArcticClient.config();
		if (HitboxStyle.active(c)) {
			String name = entity instanceof PlayerEntity ? ((PlayerEntity) entity).getGameProfile().getName() : null;
			HitboxStyle.begin(c, kind(entity), name, teamColor(entity));
		} else {
			HitboxStyle.end();
		}
	}

	static HitboxStyle.Kind kind(Entity entity) {
		if (entity instanceof PlayerEntity) {
			return HitboxStyle.Kind.PLAYER;
		}
		if (entity instanceof ItemEntity) {
			return HitboxStyle.Kind.ITEM;
		}
		if (entity instanceof Projectile || entity instanceof ExplosiveProjectileEntity) {
			return HitboxStyle.Kind.PROJECTILE;
		}
		if (entity instanceof Monster) {
			return HitboxStyle.Kind.HOSTILE;
		}
		if (entity instanceof MobEntity) {
			return HitboxStyle.Kind.PASSIVE;
		}
		return HitboxStyle.Kind.OTHER;
	}

	/** The color of the entity's scoreboard team, or {@link HitboxStyle#NO_TEAM}. */
	static int teamColor(Entity entity) {
		if (!(entity instanceof LivingEntity)) {
			return HitboxStyle.NO_TEAM;
		}
		net.minecraft.scoreboard.AbstractTeam team = ((LivingEntity) entity).getScoreboardTeam();
		if (team == null) {
			return HitboxStyle.NO_TEAM;
		}
		//#if MC >= 1.9
		net.minecraft.util.Formatting color = team.method_12130();
		int rgb = color == null ? HitboxStyle.NO_TEAM : HitboxStyle.chatColor(color.getColorIndex());
		//#else
		// Before 1.9 a team's color is a color code in its prefix.
		int rgb = team instanceof net.minecraft.scoreboard.Team ? HitboxStyle.prefixColor(((net.minecraft.scoreboard.Team) team).getPrefix())
				: HitboxStyle.NO_TEAM;
		//#endif
		return rgb == 0xFFFFFF ? HitboxStyle.NO_TEAM : rgb;
	}
}
