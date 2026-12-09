package net.minecraft.fake;

import com.mojang.authlib.GameProfile;

/** Call sites like the game's. */
public class Player {
	private final GameProfile profile;

	public Player(GameProfile profile) {
		this.profile = profile;
	}

	/** 1.19+ Player.getName(). */
	public Component getName() {
		return Component.literal(profile.getName());
	}

	/** Like PlayerTabOverlay.getNameForDisplay(PlayerInfo): the profile of a parameter. */
	public Component tabName(PlayerRow row) {
		return Component.literal(row.getProfile().getName());
	}

	/** Like the spectator menu: a method with the profile as a parameter, not a player list row. */
	public Component spectatorName(GameProfile other) {
		return Component.literal(other.getName());
	}

	/** 1.16-1.18 Player.getName(). */
	public Component getOldName() {
		return new TextComponent(profile.getName());
	}

	/** 1.13-1.15 Player.getName(). */
	public FlatTextComponent getFlatName() {
		return new FlatTextComponent(profile.getName());
	}

	/** Creative pick-block of a head: NBT, sent to the server. */
	public StringTag skullOwner() {
		return new StringTag(profile.getName());
	}

	/** Scoreboard / suggestions: the raw name. */
	public String scoreboardName() {
		return profile.getName();
	}
}
