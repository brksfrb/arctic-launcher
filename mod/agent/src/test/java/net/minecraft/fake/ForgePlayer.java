package net.minecraft.fake;

import com.mojang.authlib.GameProfile;

/** Like Forge's patched Player (1.15.2/1.16.5): getDisplayName() makes its value once from getName() and keeps it. */
public class ForgePlayer {
	private final GameProfile profile;
	private Component displayname;
	public int made;

	public ForgePlayer(GameProfile profile) {
		this.profile = profile;
	}

	public Component getName() {
		return Component.literal(profile.getName());
	}

	public Component getDisplayName() {
		if (this.displayname == null) {
			this.displayname = this.getName();
			made++;
		}
		return this.displayname;
	}

	/** Not a cache: no field. */
	public Component getOtherName() {
		return getName();
	}
}
