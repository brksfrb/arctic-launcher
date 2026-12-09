package com.mojang.authlib.minecraft;

import com.mojang.authlib.SignatureState;

public final class MinecraftProfileTextures {
	public static final MinecraftProfileTextures EMPTY = new MinecraftProfileTextures(null, null, null, SignatureState.SIGNED);
	private final MinecraftProfileTexture skin;
	private final MinecraftProfileTexture cape;
	private final MinecraftProfileTexture elytra;
	private final SignatureState state;

	public MinecraftProfileTextures(MinecraftProfileTexture skin, MinecraftProfileTexture cape, MinecraftProfileTexture elytra,
			SignatureState state) {
		this.skin = skin;
		this.cape = cape;
		this.elytra = elytra;
		this.state = state;
	}

	public MinecraftProfileTexture skin() {
		return skin;
	}

	public MinecraftProfileTexture cape() {
		return cape;
	}

	public MinecraftProfileTexture elytra() {
		return elytra;
	}

	public SignatureState signatureState() {
		return state;
	}
}
