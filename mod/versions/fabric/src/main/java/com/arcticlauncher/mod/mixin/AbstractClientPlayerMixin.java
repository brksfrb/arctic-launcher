package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.looks.Look;
import com.arcticlauncher.mod.GfxImpl;
import com.arcticlauncher.mod.cosmetic.PlayerWings;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.resources.Identifier;
//#if MC >= 1.21.9
import net.minecraft.core.ClientAsset;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;
//#elif MC >= 1.20.2
import net.minecraft.client.resources.PlayerSkin;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Shows the player's Arctic look: skin (with arm model) and cape/elytra. */
@Mixin(AbstractClientPlayer.class)
abstract class AbstractClientPlayerMixin {
	@org.spongepowered.asm.mixin.Unique
	private Object arctic$lastSkinTex;
	/** Which default skin streamer mode shows (always the same one). */
	private static final java.util.UUID STREAMER_SKIN = new java.util.UUID(0L, 0L);

	/** Streamer mode: this is you. */
	private boolean streamerSelf() {
		return com.arcticlauncher.client.feature.Streamer.on()
				&& (Object) this == net.minecraft.client.Minecraft.getInstance().player;
	}

	//#if MC >= 1.20.2
	@Inject(method = "getSkin", at = @At("RETURN"), cancellable = true)
	private void arctic$look(CallbackInfoReturnable<PlayerSkin> cir) {
		// Streamer mode: your own skin (and cape) show as the default.
		if (streamerSelf()) {
			cir.setReturnValue(net.minecraft.client.resources.DefaultPlayerSkin.get(STREAMER_SKIN));
			return;
		}
		Look look = look();
		if (look != null) {
			Identifier skinTex = ready(look.skin);
			if (skinTex != arctic$lastSkinTex) {
				arctic$lastSkinTex = skinTex;
				com.arcticlauncher.mod.SkinLayersCompat.invalidate(this);
			}
			cir.setReturnValue(withLook(cir.getReturnValue(), look, PlayerWings.hasElytra((AbstractClientPlayer) (Object) this)));
		} else if (arctic$lastSkinTex != null) {
			arctic$lastSkinTex = null;
			com.arcticlauncher.mod.SkinLayersCompat.invalidate(this);
		}
	}

	//#if MC >= 1.21.9
	private static PlayerSkin withLook(PlayerSkin skin, Look look, boolean equipped) {
		ClientAsset.Texture body = skin.body();
		PlayerModelType model = skin.model();
		Identifier skinTexture = ready(look.skin);
		if (skinTexture != null) {
			body = new ClientAsset.ResourceTexture(skinTexture, skinTexture);
			model = look.slim ? PlayerModelType.SLIM : PlayerModelType.WIDE;
		}
		ClientAsset.Texture cape = skin.cape();
		ClientAsset.Texture elytra = skin.elytra();
		Identifier capeTexture = ready(look.cape);
		boolean external = ArcticClient.looks().externalCape(look.cape);
		if (capeTexture != null && (!equipped || external)) {
			cape = new ClientAsset.ResourceTexture(capeTexture, capeTexture);
			if (external) {
				elytra = cape;
			}
		}
		return new PlayerSkin(body, wearsCape(look) ? null : cape, elytra, model, skin.secure());
	}
	//#else
	private static PlayerSkin withLook(PlayerSkin skin, Look look, boolean equipped) {
		Identifier body = skin.texture();
		PlayerSkin.Model model = skin.model();
		Identifier skinTexture = ready(look.skin);
		if (skinTexture != null) {
			body = skinTexture;
			model = look.slim ? PlayerSkin.Model.SLIM : PlayerSkin.Model.WIDE;
		}
		Identifier cape = skin.capeTexture();
		Identifier elytra = skin.elytraTexture();
		Identifier capeTexture = ready(look.cape);
		boolean external = ArcticClient.looks().externalCape(look.cape);
		if (capeTexture != null && (!equipped || external)) {
			cape = capeTexture;
			if (external) {
				elytra = capeTexture;
			}
		}
		return new PlayerSkin(body, skin.textureUrl(), wearsCape(look) ? null : cape, elytra, model, skin.secure());
	}
	//#endif
	//#else
	// Before 1.20.2 there's no combined PlayerSkin: skin/cape/elytra/model are separate methods.
	@Inject(method = "getSkinTextureLocation", at = @At("RETURN"), cancellable = true)
	private void arctic$skin(CallbackInfoReturnable<Identifier> cir) {
		// Streamer mode: your own skin (and cape) show as the default.
		if (streamerSelf()) {
			cir.setReturnValue(net.minecraft.client.resources.DefaultPlayerSkin.getDefaultSkin(STREAMER_SKIN));
			return;
		}
		Look look = look();
		Identifier tex = look == null ? null : ready(look.skin);
		if (tex != null) {
			cir.setReturnValue(tex);
		}
	}

	@Inject(method = "getCloakTextureLocation", at = @At("RETURN"), cancellable = true)
	private void arctic$cape(CallbackInfoReturnable<Identifier> cir) {
		if (streamerSelf()) {
			cir.setReturnValue(null);
			return;
		}
		Look look = look();
		Identifier tex = look == null ? null : ready(look.cape);
		if (wearsCape(look)) {
			cir.setReturnValue(null);
		} else if (tex != null && (ArcticClient.looks().externalCape(look.cape)
				|| !PlayerWings.hasElytra((AbstractClientPlayer) (Object) this))) {
			cir.setReturnValue(tex);
		}
	}

	@Inject(method = "getElytraTextureLocation", at = @At("RETURN"), cancellable = true)
	private void arctic$elytra(CallbackInfoReturnable<Identifier> cir) {
		if (streamerSelf()) {
			cir.setReturnValue(null);
			return;
		}
		Look look = look();
		if (look != null && ArcticClient.looks().externalCape(look.cape)) {
			Identifier tex = ready(look.cape);
			if (tex != null) {
				cir.setReturnValue(tex);
			}
		}
	}

	@Inject(method = "getModelName", at = @At("RETURN"), cancellable = true)
	private void arctic$model(CallbackInfoReturnable<String> cir) {
		if (streamerSelf()) {
			cir.setReturnValue(net.minecraft.client.resources.DefaultPlayerSkin.getSkinModelName(STREAMER_SKIN));
			return;
		}
		Look look = look();
		if (look != null && ready(look.skin) != null) {
			cir.setReturnValue(look.slim ? "slim" : "default");
		}
	}
	//#endif

	private static boolean wearsCape(Look look) {
		return ArcticClient.looks() != null && ArcticClient.looks().cosmetics().wearsCape(look);
	}

	private Look look() {
		AbstractClientPlayer self = (AbstractClientPlayer) (Object) this;
		return ArcticClient.looks().lookFor(self.getUUID(), com.arcticlauncher.mod.Compat.profileName(self.getGameProfile()));
	}

	private static Identifier ready(String hash) {
		// Animated capes show the current frame.
		return ArcticClient.looks().texture(hash) ? GfxImpl.look(ArcticClient.looks().frame(hash)) : null;
	}
}
