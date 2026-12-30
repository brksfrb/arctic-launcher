package com.arcticlauncher.client.looks;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * A change to your published look, as the Cosmetics screen makes them: a skin, a cape, the worn
 * cosmetics, or several at once. It knows what you look like once it is saved (shown at once,
 * before the server answers) and the {@code PUT /v1/look} body that saves it: the same request the
 * launcher sends, where a part that is left out is taken off, so the parts a change doesn't touch
 * are sent as they are.
 */
public final class LookEdit {
	private final boolean setsSkin;
	/** A skin the server has (by hash), or a new image; both null with {@link #setsSkin}: back to the Minecraft skin. */
	private final String skinHash;
	private final byte[] skinPng;
	private final boolean slim;
	private final boolean setsCape;
	/** A preset cape by id, or an image the server has by hash; both null with {@link #setsCape}: no cape. */
	private final String capePreset;
	private final String capeHash;
	/** The cape's texture, for showing it before the server answers. */
	private final String capeShown;
	/** Null: the worn cosmetics stay. */
	private final List<String> cosmetics;
	private final boolean setsNametag;
	private final NametagStyle nametag;

	private LookEdit(boolean setsSkin, String skinHash, byte[] skinPng, boolean slim, boolean setsCape, String capePreset, String capeHash,
			String capeShown, List<String> cosmetics) {
		this(setsSkin, skinHash, skinPng, slim, setsCape, capePreset, capeHash, capeShown, cosmetics, false, null);
	}

	private LookEdit(boolean setsSkin, String skinHash, byte[] skinPng, boolean slim, boolean setsCape, String capePreset, String capeHash,
			String capeShown, List<String> cosmetics, boolean setsNametag, NametagStyle nametag) {
		this.setsSkin = setsSkin;
		this.skinHash = skinHash;
		this.skinPng = skinPng;
		this.slim = slim;
		this.setsCape = setsCape;
		this.capePreset = capePreset;
		this.capeHash = capeHash;
		this.capeShown = capeShown;
		this.cosmetics = cosmetics;
		this.setsNametag = setsNametag;
		this.nametag = nametag == null ? NametagStyle.DEFAULT : nametag;
	}

	/** Wear a skin the server already has, with classic or slim arms. */
	public static LookEdit skin(String hash, boolean slim) {
		return new LookEdit(true, hash, null, slim, false, null, null, null, null);
	}

	/** Upload a skin and wear it. */
	public static LookEdit skinPng(byte[] png, boolean slim) {
		return new LookEdit(true, AssetCache.sha1(png), png, slim, false, null, null, null, null);
	}

	/** Back to the Minecraft skin. */
	public static LookEdit noSkin() {
		return new LookEdit(true, null, null, false, false, null, null, null, null);
	}

	/** Wear a preset cape; {@code texture} is its image, shown until the server answers. */
	public static LookEdit capePreset(String id, String texture) {
		return new LookEdit(false, null, null, false, true, id, null, texture, null);
	}

	/** Wear a cape image the server already has (your own cape, an animated cape's still). */
	public static LookEdit capeHash(String hash) {
		return new LookEdit(false, null, null, false, true, null, hash, hash, null);
	}

	public static LookEdit noCape() {
		return new LookEdit(false, null, null, false, true, null, null, null, null);
	}

	/** Wear exactly these cosmetics (catalog ids, one per slot). */
	public static LookEdit cosmetics(List<String> ids) {
		return new LookEdit(false, null, null, false, false, null, null, null, Collections.unmodifiableList(new ArrayList<String>(ids)));
	}

	/** Set or reset the custom nametag style (`null` or default resets via `"nametag": null`). */
	public static LookEdit nametag(NametagStyle style) {
		return new LookEdit(false, null, null, false, false, null, null, null, null, true, style);
	}

	/** This change and then {@code later}: where both set the same part, the later one counts. */
	public LookEdit then(LookEdit later) {
		boolean skinLater = later.setsSkin;
		boolean capeLater = later.setsCape;
		boolean nametagLater = later.setsNametag;
		return new LookEdit(setsSkin || later.setsSkin, skinLater ? later.skinHash : skinHash, skinLater ? later.skinPng : skinPng,
				skinLater ? later.slim : slim, setsCape || later.setsCape, capeLater ? later.capePreset : capePreset,
				capeLater ? later.capeHash : capeHash, capeLater ? later.capeShown : capeShown,
				later.cosmetics != null ? later.cosmetics : cosmetics,
				setsNametag || later.setsNametag, nametagLater ? later.nametag : nametag);
	}

	public boolean setsSkin() {
		return setsSkin;
	}

	public boolean setsCape() {
		return setsCape;
	}

	/** The image being uploaded, or null. */
	public byte[] skinPng() {
		return skinPng;
	}

	public boolean setsNametag() {
		return setsNametag;
	}

	/** The look once this is saved, from the look before it ({@code null}: nothing published yet). */
	public Look applyTo(Look before, long now) {
		String skin = setsSkin ? skinHash : before == null ? null : before.skin;
		boolean slimArms = setsSkin ? slim : before != null && before.slim;
		String cape = setsCape ? capeShown : before == null ? null : before.cape;
		List<String> worn = cosmetics != null ? cosmetics : before == null ? Collections.<String>emptyList() : before.cosmetics;
		NametagStyle tag = setsNametag ? nametag : before == null ? NametagStyle.DEFAULT : before.nametag;
		return before == null ? new Look(skin, slimArms, cape, worn, true, now, java.util.Collections.<String, Fit>emptyMap(), 0, null, tag)
				: new Look(skin, slimArms, cape, worn, before.arctic, now, before.fits, before.badgeStyle, before.badgeRole, tag);
	}

	/** The request that saves this on top of {@code published} (what the server has now; null: nothing). */
	public JsonObject body(Look published) {
		JsonObject body = new JsonObject();
		if (setsSkin) {
			if (skinPng != null || skinHash != null) {
				JsonObject skin = new JsonObject();
				if (skinPng != null) {
					skin.addProperty("png", Base64.getEncoder().encodeToString(skinPng));
				} else {
					skin.addProperty("hash", skinHash);
				}
				skin.addProperty("model", slim ? "slim" : "classic");
				body.add("skin", skin);
			}
		} else if (published != null && published.skin != null) {
			JsonObject skin = new JsonObject();
			skin.addProperty("hash", published.skin);
			skin.addProperty("model", published.slim ? "slim" : "classic");
			body.add("skin", skin);
		}
		if (setsCape) {
			if (capePreset != null || capeHash != null) {
				JsonObject cape = new JsonObject();
				cape.addProperty(capePreset != null ? "preset" : "hash", capePreset != null ? capePreset : capeHash);
				body.add("cape", cape);
			}
		} else if (published != null && published.cape != null) {
			JsonObject cape = new JsonObject();
			cape.addProperty("hash", published.cape);
			body.add("cape", cape);
		}
		if (cosmetics != null) {
			JsonArray list = new JsonArray();
			for (String id : cosmetics) {
				list.add(new JsonPrimitive(id));
			}
			body.add("cosmetics", list);
		}
		if (setsNametag) {
			if (published != null && published.badgeStyle != 0) {
				body.addProperty("badge_style", published.badgeStyle);
			}
			if (nametag == null || nametag.isDefault()) {
				body.add("nametag", JsonNull.INSTANCE);
			} else {
				body.add("nametag", nametag.toJson());
			}
		}
		return body;
	}
}
