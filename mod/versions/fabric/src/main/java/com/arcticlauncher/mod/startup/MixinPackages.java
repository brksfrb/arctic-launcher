//#if MC >= 1.18
package com.arcticlauncher.mod.startup;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The packages mods declare in their mixin configs. Mixin refuses to load a class from one of them
 * directly ("Illegal classload request"), so the startup class list must not name them.
 */
final class MixinPackages {
	private static final Pattern PACKAGE = Pattern.compile("\"package\"\\s*:\\s*\"([^\"]*)\"");
	private static final long MAX_CONFIG_BYTES = 4L * 1024 * 1024;

	private MixinPackages() {}

	/** The mods folder of this game ({@code fabric.gameDir}, else the working directory). */
	static Path modsDir() {
		return Path.of(System.getProperty("fabric.gameDir", ".")).resolve("mods");
	}

	/** Packages declared by every mixin config in the jars of {@code modsDir}; never throws. */
	static Set<String> read(Path modsDir) {
		Set<String> packages = new LinkedHashSet<>();
		try (Stream<Path> files = Files.walk(modsDir, 2)) {
			List<Path> jars = new ArrayList<>();
			files.filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")).forEach(jars::add);
			for (Path jar : jars) {
				try (ZipFile zip = new ZipFile(jar.toFile())) {
					Enumeration<? extends ZipEntry> entries = zip.entries();
					while (entries.hasMoreElements()) {
						ZipEntry entry = entries.nextElement();
						if (entry.isDirectory() || entry.getName().indexOf('/') >= 0 || !isMixinConfig(entry.getName())) continue;
						try (InputStream in = zip.getInputStream(entry)) {
							String text = new String(in.readNBytes((int) MAX_CONFIG_BYTES), StandardCharsets.UTF_8);
							addPackage(packages, text);
						} catch (IOException | RuntimeException ignored) {
							// A malformed config only means its package stays on the list.
						}
					}
				} catch (IOException | RuntimeException ignored) {
					// An unreadable jar: skip it.
				}
			}
		} catch (IOException | RuntimeException ignored) {
			// No mods folder: nothing to exclude.
		}
		return packages;
	}

	static boolean isMixinConfig(String fileName) {
		String name = fileName.toLowerCase(java.util.Locale.ROOT);
		return name.endsWith(".json") && (name.endsWith(".mixins.json") || name.startsWith("mixins.") || name.equals("mixins.json"));
	}

	/** Add the config's "package" value (dot form) to {@code into}; ignores configs without one. */
	static void addPackage(Set<String> into, String configText) {
		Matcher match = PACKAGE.matcher(configText);
		if (!match.find()) return;
		String pkg = match.group(1).trim().replace('/', '.');
		while (pkg.endsWith(".")) pkg = pkg.substring(0, pkg.length() - 1);
		if (!pkg.isEmpty()) into.add(pkg);
	}

	/** Whether the class (dot or slash form) is in one of the packages or their sub-packages. */
	static boolean inPackage(String className, Set<String> packages) {
		String name = className.replace('/', '.');
		for (String pkg : packages) {
			if (name.startsWith(pkg + ".")) return true;
		}
		return false;
	}

	static List<String> without(List<String> names, Set<String> packages) {
		if (packages.isEmpty()) return names;
		List<String> kept = new ArrayList<>(names.size());
		for (String name : names) {
			if (!inPackage(name, packages)) kept.add(name);
		}
		return kept;
	}
}
//#endif
