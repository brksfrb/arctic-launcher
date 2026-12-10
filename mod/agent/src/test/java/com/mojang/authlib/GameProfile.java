package com.mojang.authlib;

import java.util.UUID;

/** Stand-in for authlib's GameProfile (getters of authlib 1.5-6). */
public class GameProfile {
	private final UUID id;
	private final String name;

	public GameProfile(UUID id, String name) {
		this.id = id;
		this.name = name;
	}

	public UUID getId() {
		return id;
	}

	public String getName() {
		return name;
	}
}
