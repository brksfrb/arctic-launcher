package net.fabricmc.loader.api;
import java.nio.file.Path;
import java.util.Optional;
import net.fabricmc.loader.api.metadata.ModMetadata;
public interface ModContainer {
	ModMetadata getMetadata();
	default Optional<ModContainer> getContainingMod() { return Optional.empty(); }
	default Optional<Path> findPath(String file) { return Optional.empty(); }
}
