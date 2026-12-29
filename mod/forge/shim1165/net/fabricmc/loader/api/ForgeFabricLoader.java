package net.fabricmc.loader.api;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import net.fabricmc.loader.api.metadata.ModMetadata;

/** Forge 1.16.5-backed FabricLoader shim (uses reflection so no Forge compile jar is needed). */
final class ForgeFabricLoader implements FabricLoader {
	static final ForgeFabricLoader INSTANCE = new ForgeFabricLoader();

	private ForgeFabricLoader() {}

	@Override
	public boolean isModLoaded(String id) {
		if ("arctic".equals(id) || "minecraft".equals(id)) return true;
		try {
			Class<?> ml = Class.forName("net.minecraftforge.fml.ModList");
			Object list = ml.getMethod("get").invoke(null);
			if (list != null) {
				return Boolean.TRUE.equals(ml.getMethod("isLoaded", String.class).invoke(list, id));
			}
		} catch (Throwable ignored) {}
		try {
			Class<?> ll = Class.forName("net.minecraftforge.fml.loading.LoadingModList");
			Object list = ll.getMethod("get").invoke(null);
			if (list != null) {
				return ll.getMethod("getModFileById", String.class).invoke(list, id) != null;
			}
		} catch (Throwable ignored) {}
		return false;
	}

	@Override
	public Path getConfigDir() {
		try {
			Class<?> fp = Class.forName("net.minecraftforge.fml.loading.FMLPaths");
			Object cfg = fp.getField("CONFIGDIR").get(null);
			return (Path) cfg.getClass().getMethod("get").invoke(cfg);
		} catch (Throwable ignored) {
			return Paths.get("config");
		}
	}

	@Override
	public Optional<ModContainer> getModContainer(String id) {
		if ("minecraft".equals(id)) return Optional.of(container("minecraft", "1.16.5"));
		if ("arctic".equals(id)) return Optional.of(container("arctic", "1.0.0"));
		if (isModLoaded(id)) return Optional.of(container(id, "1.0.0"));
		return Optional.empty();
	}

	@Override
	public Collection<ModContainer> getAllMods() {
		List<ModContainer> out = new ArrayList<ModContainer>();
		out.add(container("minecraft", "1.16.5"));
		out.add(container("arctic", "1.0.0"));
		try {
			Class<?> ml = Class.forName("net.minecraftforge.fml.ModList");
			Object list = ml.getMethod("get").invoke(null);
			if (list != null) {
				@SuppressWarnings("unchecked")
				List<Object> mods = (List<Object>) ml.getMethod("getMods").invoke(list);
				for (Object info : mods) {
					String modId = String.valueOf(info.getClass().getMethod("getModId").invoke(info));
					if ("minecraft".equals(modId) || "arctic".equals(modId)) continue;
					String ver = String.valueOf(info.getClass().getMethod("getVersion").invoke(info));
					out.add(container(modId, ver));
				}
			}
		} catch (Throwable ignored) {}
		return out;
	}

	private static ModContainer container(final String id, final String version) {
		final Version v = () -> version;
		final ModMetadata meta = new ModMetadata() {
			@Override public String getId() { return id; }
			@Override public Version getVersion() { return v; }
		};
		return () -> meta;
	}
}
