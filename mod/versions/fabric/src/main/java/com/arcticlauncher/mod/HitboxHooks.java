//#if MC >= 1.13
package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.HitboxStyle;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
//#if MC < 1.17
import net.minecraft.world.entity.projectile.AbstractHurtingProjectile;
//#endif

/**
 * The Hitboxes mod's options (see {@link HitboxStyle}) for the game's hitbox drawing: the hooks tell it which
 * entity is about to be drawn, and ask for its color and parts while it is.
 */
public final class HitboxHooks {
	private HitboxHooks() {}

	/** The game is about to draw this entity's box. */
	public static void begin(Entity entity) {
		ClientConfig c = ArcticClient.config();
		if (HitboxStyle.active(c)) {
			HitboxStyle.begin(c, kind(entity), entity.getScoreboardName(), teamColor(entity));
		} else {
			HitboxStyle.end();
		}
	}

	/** The color (RGB) the options give this entity's box. */
	public static int color(ClientConfig c, Entity entity) {
		return HitboxStyle.color(c, kind(entity), entity.getScoreboardName(), teamColor(entity));
	}

	static HitboxStyle.Kind kind(Entity entity) {
		if (entity instanceof Player) {
			return HitboxStyle.Kind.PLAYER;
		}
		if (entity instanceof ItemEntity) {
			return HitboxStyle.Kind.ITEM;
		}
		//#if MC < 1.17
		if (entity instanceof Projectile || entity instanceof AbstractHurtingProjectile) {
		//#else
		if (entity instanceof Projectile) {
		//#endif
			return HitboxStyle.Kind.PROJECTILE;
		}
		if (entity instanceof Enemy) {
			return HitboxStyle.Kind.HOSTILE;
		}
		if (entity instanceof Mob) {
			return HitboxStyle.Kind.PASSIVE;
		}
		return HitboxStyle.Kind.OTHER;
	}

	/** The color of the entity's scoreboard team, or {@link HitboxStyle#NO_TEAM} (no team, or one with no color). */
	static int teamColor(Entity entity) {
		//#if MC >= 1.15
		if (entity.getTeam() == null) {
			return HitboxStyle.NO_TEAM;
		}
		int rgb = entity.getTeamColor() & 0xFFFFFF;
		//#else
		if (entity.getTeam() == null || entity.getTeam().getColor().getColor() == null) {
			return HitboxStyle.NO_TEAM;
		}
		int rgb = entity.getTeam().getColor().getColor() & 0xFFFFFF;
		//#endif
		// A team with no color of its own reads as white.
		return rgb == 0xFFFFFF ? HitboxStyle.NO_TEAM : rgb;
	}
}
//#endif
