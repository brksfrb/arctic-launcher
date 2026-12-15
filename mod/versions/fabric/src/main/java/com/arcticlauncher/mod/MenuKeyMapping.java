package com.arcticlauncher.mod;

import com.arcticlauncher.mod.compat.KeyCodes;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

/**
 * The Arctic menu key as one of Minecraft's key mappings: Controls lists it
 * under "Arctic", options.txt keeps it, and Arctic's settings edit this same
 * mapping, so the two places always agree. Right Shift by default.
 */
public final class MenuKeyMapping {
	private static KeyMapping mapping;
	private static KeyMapping panorama;
	//#if MC >= 1.21.9
	private static KeyMapping.Category category;
	//#else
	private static String category;
	//#endif

	private MenuKeyMapping() {}

	private static synchronized KeyMapping mapping() {
		if (mapping == null) {
			category();
			//#if MC >= 26.3
			mapping = new KeyMapping("key.arctic.menu", InputConstants.Type.KEYBOARD, KeyCodes.RIGHT_SHIFT, category);
			//#else
			mapping = new KeyMapping("key.arctic.menu", InputConstants.Type.KEYSYM, KeyCodes.RIGHT_SHIFT, category);
			//#endif
		}
		return mapping;
	}

	/** Arctic's Controls category, registered once. */
	private static void category() {
		if (category == null) {
			//#if MC >= 1.21.9
			category = KeyMapping.Category.register(Compat.id("arctic", "menu"));
			//#else
			category = "key.categories.arctic";
			registerCategory(category);
			//#endif
		}
	}

	/** The "Capture panorama" key: in Controls under "Arctic", unbound until the player picks a key. */
	public static synchronized KeyMapping panoramaKey() {
		if (panorama == null) {
			category();
			//#if MC >= 26.3
			panorama = new KeyMapping("key.arctic.panorama", InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), category);
			//#else
			panorama = new KeyMapping("key.arctic.panorama", InputConstants.Type.KEYSYM, InputConstants.UNKNOWN.getValue(), category);
			//#endif
		}
		return panorama;
	}

	//#if MC < 1.21.9
	/** Gives the category a place in Controls' sort order, which Minecraft's constructor does not (compareTo would throw). */
	static void registerCategory(String category) {
		CategoryOrder.register(com.arcticlauncher.mod.mixin.KeyMappingAccess.arctic$categoryOrder(), category);
	}
	//#endif

	/** Minecraft's key bindings plus Arctic's (before the options file is read, so they are read too). */
	public static KeyMapping[] with(KeyMapping[] all) {
		KeyMapping[] extra = {mapping(), panoramaKey()};
		KeyMapping[] out = all;
		for (KeyMapping key : extra) {
			boolean present = false;
			for (KeyMapping k : out) {
				present |= k == key;
			}
			if (!present) {
				KeyMapping[] more = java.util.Arrays.copyOf(out, out.length + 1);
				more[out.length] = key;
				out = more;
			}
		}
		return out;
	}

	/** The bound key's Minecraft name ("key.keyboard.right.shift"). */
	public static String key() {
		return mapping().saveString();
	}

	/** Bind a key by its Minecraft name, and save the options. */
	public static void set(String name) {
		bind(mapping(), name);
	}

	/** The "Capture panorama" key's Minecraft name ("key.keyboard.unknown" while unbound). */
	public static String panoramaName() {
		return panoramaKey().saveString();
	}

	/** Bind the "Capture panorama" key by its Minecraft name, and save the options. */
	public static void setPanorama(String name) {
		bind(panoramaKey(), name);
	}

	private static void bind(KeyMapping key, String name) {
		if (key.saveString().equals(name)) {
			return;
		}
		key.setKey(InputConstants.getKey(name));
		KeyMapping.resetMapping();
		Minecraft.getInstance().options.save();
	}
}
