package com.arcticlauncher.forge.boot;

import cpw.mods.fml.relauncher.CoreModManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import net.minecraft.launchwrapper.Launch;
import net.minecraft.launchwrapper.LaunchClassLoader;

/** The jars kept inside Arctic's: taken out to a folder of the game's and put on the class path. */
final class NestedJars {
	private final Path folder;

	NestedJars(File gameDir) {
		folder = gameDir.toPath().resolve(".arctic-forge");
	}

	/** The jar at {@code resource} as a file: the one an earlier start left if it is whole, else a new one. */
	URL take(String resource, String name) throws Exception {
		byte[] jar = read(resource);
		// Its contents in its name: an update never has to replace a file a running game holds open.
		Path file = folder.resolve(name + "-" + hash(jar) + ".jar");
		if (!whole(file, jar)) {
			Files.createDirectories(folder);
			Path part = Files.createTempFile(folder, name, ".part");
			try {
				Files.write(part, jar);
				Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
			} finally {
				Files.deleteIfExists(part);
			}
			removeOlder(name, file);
		}
		return file.toUri().toURL();
	}

	/** The same jar from before an update. One a running game holds open may stay. */
	private void removeOlder(String name, Path current) {
		try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
			for (Path file : files) {
				if (!file.equals(current) && file.getFileName().toString().matches(name + "-[0-9a-f]{12}\\.jar")) {
					Files.deleteIfExists(file);
				}
			}
		} catch (IOException e) {
			// Only takes room.
		}
	}

	private static boolean whole(Path file, byte[] jar) {
		try {
			return Files.size(file) == jar.length && Arrays.equals(Files.readAllBytes(file), jar);
		} catch (IOException e) {
			return false;
		}
	}

	private static String hash(byte[] jar) throws Exception {
		byte[] digest = MessageDigest.getInstance("SHA-1").digest(jar);
		StringBuilder hex = new StringBuilder();
		for (int i = 0; i < 6; i++) {
			hex.append(String.format("%02x", digest[i]));
		}
		return hex.toString();
	}

	private static byte[] read(String resource) throws IOException {
		try (InputStream in = NestedJars.class.getResourceAsStream(resource)) {
			if (in == null) {
				throw new IOException("the Arctic Client's jar lacks " + resource);
			}
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[65536];
			for (int n; (n = in.read(buffer)) > 0;) {
				out.write(buffer, 0, n);
			}
			return out.toByteArray();
		}
	}

	/** On the game's class path. FML also looks for mods in all jars there: this isn't one. */
	static void add(LaunchClassLoader loader, URL jar) throws Exception {
		loader.addURL(jar);
		CoreModManager.getLoadedCoremods().add(new File(jar.toURI()).getName());
	}

	/** On the class path LaunchWrapper itself was started from, where Mixin has to be; false if that can't be added to. */
	static boolean addToParent(LaunchClassLoader loader, URL jar) {
		ClassLoader parent = Launch.class.getClassLoader();
		if (!(parent instanceof URLClassLoader)) {
			return false;
		}
		try {
			// As FML does for the tweakers in the mods folder.
			Method add = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
			add.setAccessible(true);
			add.invoke(parent, jar);
			return true;
		} catch (Exception e) {
			return false;
		}
	}
}
