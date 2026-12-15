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

	/**
	 * Forge is asked about before Fabric: the Forge build of this client carries a
	 * stand-in {@code FabricLoader} class (mod/forge/shim), so that class being there says nothing,
	 * while a Fabric game never has Forge's own classes.
	 */
	static String name(boolean neoForge, boolean fabric, boolean forge, String minecraftVersion) {
		if (neoForge) {
			return "neoforge";
		}
		if (forge) {
			return "forge";
		}
		if (fabric) {
			return legacy(minecraftVersion) ? "legacy-fabric" : "fabric";
		}
		return "";
	}

	/**
	 * The loader names a Modrinth file may be listed under to run on {@code loader}. Legacy Fabric
	 * (1.13.2 and older) also takes files listed under plain "fabric" for its game version, the
	 * same as the launcher does (crates/arctic-core/src/mods/modrinth.rs, compatible_loaders).
	 */
	public static java.util.List<String> accepted(String loader) {
		if (loader == null || loader.isEmpty()) {
			return java.util.Collections.emptyList();
		}
		if ("legacy-fabric".equals(loader)) {
			return java.util.Collections.unmodifiableList(java.util.Arrays.asList("legacy-fabric", "fabric"));
		}
		return java.util.Collections.singletonList(loader);
	}

	/** Whether a file listed under {@code fileLoaders} runs on {@code loader}. */
	public static boolean runsOn(java.util.Collection<String> fileLoaders, String loader) {
		for (String name : accepted(loader)) {
			if (fileLoaders.contains(name)) {
				return true;
			}
		}
		return false;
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
