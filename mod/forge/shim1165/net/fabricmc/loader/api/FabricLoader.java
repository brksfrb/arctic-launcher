package net.fabricmc.loader.api;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Optional;
public interface FabricLoader {
	static FabricLoader getInstance() { return ForgeFabricLoader.INSTANCE; }
	boolean isModLoaded(String id);
	Path getConfigDir();
	Optional<ModContainer> getModContainer(String id);
	Collection<ModContainer> getAllMods();
}
