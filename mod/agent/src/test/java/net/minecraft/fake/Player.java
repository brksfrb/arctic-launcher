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

	/** Like PlayerTabOverlay.getNameForDisplay(PlayerInfo): a method with parameters. */
	public Component tabName(Object row) {
		return Component.literal(profile.getName());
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
