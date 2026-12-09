package com.mojang.authlib;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import com.mojang.authlib.minecraft.MinecraftProfileTexture;
import com.mojang.authlib.minecraft.MinecraftProfileTextures;
import com.mojang.authlib.properties.Property;

/**
 * Shaped like authlib's session services: both generations' texture lookups, plus a login method
 * the agent must never touch. Transformed and loaded fresh by the tests.
 */
public class FakeSessionService {
	public static final String MOJANG_SKIN = "https://textures.minecraft.net/texture/mojangskin";
	public static final String MOJANG_CAPE = "https://textures.minecraft.net/texture/mojangcape";
	public int joins;

	/** authlib 1.5-5. */
	public Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> getTextures(GameProfile profile, boolean requireSecure) {
		Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> out = new HashMap<MinecraftProfileTexture.Type, MinecraftProfileTexture>();
		if (profile.getName().startsWith("mojang")) {
			out.put(MinecraftProfileTexture.Type.SKIN, new MinecraftProfileTexture(MOJANG_SKIN, null));
			out.put(MinecraftProfileTexture.Type.CAPE, new MinecraftProfileTexture(MOJANG_CAPE, null));
		}
		return out;
	}

	/** authlib 6+: only "mojang…" players have textures. */
	public Property getPackedTextures(GameProfile profile) {
		if (!profile.getName().startsWith("mojang")) {
			return null;
		}
		String json = "{\"profileId\":\"" + profile.getId().toString().replace("-", "") + "\",\"textures\":{}}";
		return new Property("textures", Base64.getEncoder().encodeToString(json.getBytes()), "signed-by-mojang");
	}

	/** authlib 6+: "signed-by-mojang" counts as signed; textures only for signed ones. */
	public MinecraftProfileTextures unpackTextures(Property packed) {
		if (packed.signature() == null) {
			return MinecraftProfileTextures.EMPTY;
		}
		SignatureState state = packed.signature().equals("signed-by-mojang") ? SignatureState.SIGNED : SignatureState.INVALID;
		return new MinecraftProfileTextures(new MinecraftProfileTexture(MOJANG_SKIN, null), new MinecraftProfileTexture(MOJANG_CAPE, null),
				null, state);
	}

	/** Login: must come out unchanged. */
	public void joinServer(GameProfile profile, String token, String serverId) {
		joins++;
	}
}
