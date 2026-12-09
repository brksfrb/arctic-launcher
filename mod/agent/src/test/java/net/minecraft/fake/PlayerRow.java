package net.minecraft.fake;

import com.mojang.authlib.GameProfile;

/** Like PlayerInfo: a player list row with the profile. */
public class PlayerRow {
	private final GameProfile profile;

	public PlayerRow(GameProfile profile) {
		this.profile = profile;
	}

	public GameProfile getProfile() {
		return profile;
	}
}
