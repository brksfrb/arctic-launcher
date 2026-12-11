package com.arcticlauncher.mod;

//#if MC >= 1.16 && MC < 1.19.3
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.AbstractPackResources;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.MetadataSectionSerializer;

/**
 * Read-only client pack for versions before PathPackResources. Fabric's root may be inside a
 * jar filesystem, so FolderPackResources and Path.toFile() cannot serve it. The loader owns
 * that filesystem; closing a resource pack must not close the mod jar.
 */
final class ClientPackResources implements PackResources {
	private final Path root;

	ClientPackResources(Path root) {
		this.root = root.toAbsolutePath().normalize();
	}

	private Path resolve(String path) {
		Path file = root.resolve(path).normalize();
		if (!file.startsWith(root)) throw new IllegalArgumentException("Resource outside client pack: " + path);
		return file;
	}

	@Override
	public InputStream getRootResource(String path) throws IOException {
		if (path.contains("/") || path.contains("\\")) throw new IllegalArgumentException("Not a root resource: " + path);
		return Files.newInputStream(resolve(path));
	}

	@Override
	public InputStream getResource(PackType type, Identifier id) throws IOException {
		return Files.newInputStream(resolve(type.getDirectory() + "/" + id.getNamespace() + "/" + id.getPath()));
	}

	@Override
	public boolean hasResource(PackType type, Identifier id) {
		return Files.isRegularFile(resolve(type.getDirectory() + "/" + id.getNamespace() + "/" + id.getPath()));
	}

	@Override
	public Collection<Identifier> getResources(PackType type, String namespace, String prefix,
			//#if MC >= 1.19
			Predicate<Identifier> filter
			//#else
			int depth, Predicate<String> filter
			//#endif
	) {
		if (type != PackType.CLIENT_RESOURCES || !"arctic".equals(namespace)) return Collections.emptyList();
		Path base = resolve(type.getDirectory() + "/" + namespace);
		Path directory = resolve(type.getDirectory() + "/" + namespace + "/" + prefix);
		List<Identifier> files = new ArrayList<>();
		if (!Files.isDirectory(directory)) return files;
		//#if MC >= 1.19
		int maxDepth = Integer.MAX_VALUE;
		//#else
		int maxDepth = depth == Integer.MAX_VALUE ? depth : Math.max(0, depth) + 1;
		//#endif
		try (Stream<Path> paths = Files.walk(directory, maxDepth)) {
			paths.filter(Files::isRegularFile).forEach(path -> {
				String relative = base.relativize(path).toString().replace('\\', '/');
				Identifier id = new Identifier(namespace, relative);
				if (relative.endsWith(".mcmeta")) return;
				//#if MC >= 1.19
				boolean accepted = filter.test(id);
				//#else
				boolean accepted = filter.test(path.getFileName().toString());
				//#endif
				if (accepted) files.add(id);
			});
		} catch (IOException e) {
			ArcticMod.LOG.warn("Cannot list Arctic client pack resources", e);
		}
		return files;
	}

	@Override
	public Set<String> getNamespaces(PackType type) {
		return type == PackType.CLIENT_RESOURCES ? Collections.singleton("arctic") : Collections.emptySet();
	}

	@Override
	public <T> T getMetadataSection(MetadataSectionSerializer<T> serializer) throws IOException {
		try (InputStream stream = getRootResource("pack.mcmeta")) {
			return AbstractPackResources.getMetadataFromStream(serializer, stream);
		}
	}

	@Override
	public String getName() {
		return "Arctic Client";
	}

	@Override
	public void close() {}
}
//#endif
