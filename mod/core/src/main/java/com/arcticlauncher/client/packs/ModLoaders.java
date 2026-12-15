package com.arcticlauncher.client.packs;

/** Which mod loader this game runs on, by the name Modrinth files are listed under. */
public final class ModLoaders {
	private ModLoaders() {}

	/** "fabric", "legacy-fabric", "neoforge", "forge", or "" when none is recognised. */
	public static String current(String minecraftVersion) {
		return name(present("net.neoforged.fml.common.Mod") || present("net.neoforged.fml.loading.FMLLoader"),
				present("net.fabricmc.loader.api.FabricLoader"),
				present("net.minecraftforge.fml.common.Mod") || present("cpw.mods.fml.common.Mod"), minecraftVersion);
	}

	static String name(boolean neoForge, boolean fabric, boolean forge, String minecraftVersion) {
		if (neoForge) {
			return "neoforge";
		}
		if (fabric) {
			return legacy(minecraftVersion) ? "legacy-fabric" : "fabric";
		}
		return forge ? "forge" : "";
	}

	/** 1.13.2 and older run on Legacy Fabric, whose mods Modrinth lists apart from Fabric's. */
	static boolean legacy(String version) {
		if (version == null || !version.startsWith("1.")) {
			return false;
		}
		String[] parts = version.split("[.\\-]");
		try {
			return parts.length > 1 && Integer.parseInt(parts[1]) <= 13;
		} catch (NumberFormatException e) {
			return false;
		}
	}

	/** How the loader is shown to the player. */
	public static String label(String loader) {
		switch (loader) {
			case "fabric": return "Fabric";
			case "legacy-fabric": return "Legacy Fabric"; // i18n-ignore
			case "neoforge": return "NeoForge";
			case "forge": return "Forge";
			default: return loader;
		}
	}

	private static boolean present(String className) {
		try {
			Class.forName(className, false, ModLoaders.class.getClassLoader());
			return true;
		} catch (ClassNotFoundException | LinkageError e) {
			return false;
		}
	}
}
