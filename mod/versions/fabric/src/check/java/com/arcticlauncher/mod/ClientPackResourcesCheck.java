package com.arcticlauncher.mod;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Standalone check: no game, display, Fabric API, server, or production account is started. */
public final class ClientPackResourcesCheck {
	private static final byte[] FONT = "{\"providers\":[]}".getBytes(StandardCharsets.UTF_8);

	private ClientPackResourcesCheck() {}

	public static void main(String[] args) throws Exception {
		Path temp = Files.createTempDirectory("arctic-client-pack-check");
		try {
			check(temp.resolve("directory"));
			URI uri = URI.create("jar:" + temp.resolve("pack.jar").toUri());
			try (FileSystem zip = FileSystems.newFileSystem(uri, Collections.singletonMap("create", "true"))) {
				check(zip.getPath("/client"));
				ensure(zip.isOpen(), "closing a pack closed Fabric's jar filesystem");
			}
			System.out.println("clientPackCheck: directory and jar resources OK");
		} finally {
			try (Stream<Path> paths = Files.walk(temp)) {
				for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
			}
		}
	}

	private static void check(Path root) throws Exception {
		Files.createDirectories(root.resolve("assets/arctic/font/nested"));
		Files.write(root.resolve("assets/arctic/font/badge.json"), FONT);
		Files.write(root.resolve("assets/arctic/font/badge.json.mcmeta"), FONT);
		Files.write(root.resolve("assets/arctic/font/nested/extra.json"), FONT);
		Files.write(root.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":6,\"description\":\"Arctic test\"}}".getBytes(StandardCharsets.UTF_8));
		Class<?> adapter = Class.forName("com.arcticlauncher.mod.ClientPackResources");
		Constructor<?> ctor = adapter.getDeclaredConstructor(Path.class);
		ctor.setAccessible(true);
		Object pack = ctor.newInstance(root);
		Class<?> packType = Class.forName("net.minecraft.server.packs.PackType");
		Object client = packType.getField("CLIENT_RESOURCES").get(null);
		Object server = packType.getField("SERVER_DATA").get(null);
		Class<?> idType = Class.forName("net.minecraft.resources.ResourceLocation");
		Constructor<?> id = idType.getConstructor(String.class, String.class);
		Object font = id.newInstance("arctic", "font/badge.json");
		Method namespaces = adapter.getMethod("getNamespaces", packType);
		ensure(namespaces.invoke(pack, client).equals(Collections.singleton("arctic")), "missing Arctic namespace");
		ensure(((Set<?>) namespaces.invoke(pack, server)).isEmpty(), "client resources leaked into server data packs");
		ensure((Boolean) adapter.getMethod("hasResource", packType, idType).invoke(pack, client, font), "missing badge font");
		ensure(!(Boolean) adapter.getMethod("hasResource", packType, idType).invoke(pack, client, id.newInstance("arctic", "missing")), "missing file reported present");
		try (InputStream in = (InputStream) adapter.getMethod("getResource", packType, idType).invoke(pack, client, font)) {
			byte[] bytes = new byte[FONT.length];
			int read = 0;
			while (read < bytes.length) {
				int n = in.read(bytes, read, bytes.length - read);
				ensure(n > 0, "short font stream");
				read += n;
			}
			ensure(Arrays.equals(FONT, bytes), "changed font bytes");
		}
		Method list = Arrays.stream(adapter.getMethods()).filter(m -> m.getName().equals("getResources")).findFirst().get();
		Predicate<Object> json = name -> name.toString().endsWith(".json");
		Collection<?> found = (Collection<?>) (list.getParameterCount() == 5
				? list.invoke(pack, client, "arctic", "font", Integer.MAX_VALUE, json)
				: list.invoke(pack, client, "arctic", "font", json));
		ensure(found.size() == 2 && found.contains(font), "font discovery missed files or included metadata: " + found);
		if (list.getParameterCount() == 5) {
			Collection<?> shallow = (Collection<?>) list.invoke(pack, client, "arctic", "font", 0, json);
			ensure(shallow.size() == 1 && shallow.contains(font), "resource search ignored depth");
		}
		try {
			adapter.getMethod("getRootResource", String.class).invoke(pack, "../outside");
			throw new AssertionError("root traversal was accepted");
		} catch (InvocationTargetException expected) {
			ensure(expected.getCause() instanceof IllegalArgumentException, "unexpected traversal failure");
		}
		Class<?> metadata = Class.forName("net.minecraft.server.packs.metadata.MetadataSectionSerializer");
		Object serializer = Class.forName("net.minecraft.server.packs.metadata.pack.PackMetadataSection").getField("SERIALIZER").get(null);
		ensure(adapter.getMethod("getMetadataSection", metadata).invoke(pack, serializer) != null, "pack metadata not readable");
		adapter.getMethod("close").invoke(pack);
		ensure(Files.exists(root.resolve("assets/arctic/font/badge.json")), "closing a pack closed its root");
	}

	private static void ensure(boolean ok, String message) {
		if (!ok) throw new AssertionError(message);
	}
}
