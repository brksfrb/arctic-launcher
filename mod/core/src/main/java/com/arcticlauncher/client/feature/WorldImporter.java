package com.arcticlauncher.client.feature;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.arcticlauncher.client.gfx.RenderWork;

/**
 * Imports singleplayer Minecraft worlds from {@code .zip} archives or folders
 * into {@code saves/}. Mirrors the launcher's world importer: detects {@code level.dat}
 * at the root or one subfolder deep, avoids zip-slip and name collisions, skips
 * {@code session.lock}, and renames atomically from a temporary {@code .importing} dir.
 */
public final class WorldImporter {
	private static final long MAX_UNPACKED_BYTES = 2L * 1024L * 1024L * 1024L;
	private static final AtomicBoolean BUSY = new AtomicBoolean(false);

	private WorldImporter() {}

	public static final class Result {
		public final List<String> imported;
		public final String error;

		public Result(List<String> imported, String error) {
			this.imported = imported;
			this.error = error;
		}
	}

	public static boolean isCandidate(Path path) {
		if (path == null) {
			return false;
		}
		if (Files.isDirectory(path)) {
			return true;
		}
		String name = path.getFileName() != null ? path.getFileName().toString().toLowerCase(Locale.ROOT) : "";
		return Files.isRegularFile(path) && name.endsWith(".zip");
	}

	/** Import one or more dropped/picked paths off the render thread. */
	public static boolean importAsync(final List<Path> paths, final Path savesDir, final Consumer<Result> onDone) {
		if (paths == null || paths.isEmpty() || savesDir == null || !BUSY.compareAndSet(false, true)) {
			return false;
		}
		final List<Path> copy = new ArrayList<>(paths);
		Thread worker = new Thread(() -> {
			List<String> imported = new ArrayList<>();
			String error = null;
			try {
				Files.createDirectories(savesDir);
				for (Path path : copy) {
					try {
						if (Files.isDirectory(path)) {
							imported.add(importFolder(path, savesDir));
						} else if (isCandidate(path)) {
							imported.add(importZip(path, savesDir));
						}
					} catch (Exception e) {
						error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
					}
				}
			} catch (Exception e) {
				error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
			} finally {
				BUSY.set(false);
			}
			final Result res = new Result(imported, error);
			if (onDone != null) {
				RenderWork.post(() -> onDone.accept(res));
			}
		}, "Arctic World Import");
		worker.setDaemon(true);
		worker.start();
		return true;
	}

	public static String importFolder(Path world, Path savesDir) throws IOException {
		Path source = resolveWorldFolder(world);
		if (source == null) {
			throw new IOException("No level.dat found in folder");
		}
		Files.createDirectories(savesDir);
		String wanted = source.getFileName() != null ? source.getFileName().toString() : "World"; // i18n-ignore
		String name = freeName(savesDir, wanted);
		Path partial = savesDir.resolve("." + name + ".importing");
		deleteQuietly(partial);
		try {
			copyDir(source, partial);
			Files.move(partial, savesDir.resolve(name), StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException atomicFail) {
			if (Files.exists(partial)) {
				Files.move(partial, savesDir.resolve(name));
			} else {
				throw atomicFail;
			}
		}
		return name;
	}

	public static String importZip(Path zipPath, Path savesDir) throws IOException {
		Files.createDirectories(savesDir);
		try (ZipFile zip = new ZipFile(zipPath.toFile())) {
			String prefix = findWorldPrefix(zip);
			if (prefix == null) {
				throw new IOException("No Minecraft world (level.dat) in this archive");
			}
			String wanted;
			String trimmed = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
			if (trimmed.isEmpty()) {
				String fn = zipPath.getFileName() != null ? zipPath.getFileName().toString() : "World"; // i18n-ignore
				wanted = fn.toLowerCase(Locale.ROOT).endsWith(".zip") ? fn.substring(0, fn.length() - 4) : fn;
			} else {
				int slash = trimmed.lastIndexOf('/');
				wanted = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
			}
			String name = freeName(savesDir, wanted);
			Path partial = savesDir.resolve("." + name + ".importing").toAbsolutePath().normalize();
			deleteQuietly(partial);
			Files.createDirectories(partial);
			long total = 0L;
			byte[] buf = new byte[16384];
			try {
				Enumeration<? extends ZipEntry> entries = zip.entries();
				while (entries.hasMoreElements()) {
					ZipEntry entry = entries.nextElement();
					String rawName = entry.getName().replace('\\', '/');
					if (!rawName.startsWith(prefix)) {
						continue;
					}
					String rel = rawName.substring(prefix.length());
					while (rel.startsWith("/")) {
						rel = rel.substring(1);
					}
					if (rel.isEmpty() || rel.endsWith("session.lock") || rel.startsWith("__MACOSX/")) {
						continue;
					}
					Path out = partial.resolve(rel).normalize();
					if (!out.startsWith(partial)) {
						continue; // reject zip-slip
					}
					if (entry.isDirectory()) {
						Files.createDirectories(out);
						continue;
					}
					if (out.getParent() != null) {
						Files.createDirectories(out.getParent());
					}
					try (InputStream in = zip.getInputStream(entry); OutputStream os = Files.newOutputStream(out)) {
						int n;
						while ((n = in.read(buf)) >= 0) {
							total += n;
							if (total > MAX_UNPACKED_BYTES) {
								throw new IOException("Archive is too large");
							}
							os.write(buf, 0, n);
						}
					}
				}
				Path target = savesDir.resolve(name);
				try {
					Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
				} catch (IOException atomicFail) {
					Files.move(partial, target);
				}
				return name;
			} catch (IOException e) {
				deleteQuietly(partial);
				throw e;
			}
		}
	}

	private static Path resolveWorldFolder(Path world) {
		if (world == null || !Files.isDirectory(world)) {
			return null;
		}
		if (Files.isRegularFile(world.resolve("level.dat"))) {
			return world;
		}
		Path single = null;
		try (java.util.stream.Stream<Path> s = Files.list(world)) {
			for (Path child : (Iterable<Path>) s::iterator) {
				String fn = child.getFileName() != null ? child.getFileName().toString() : "";
				if (fn.startsWith(".") || "__MACOSX".equals(fn)) {
					continue;
				}
				if (Files.isDirectory(child)) {
					if (single != null) {
						return null;
					}
					single = child;
				}
			}
		} catch (IOException e) {
			return null;
		}
		return (single != null && Files.isRegularFile(single.resolve("level.dat"))) ? single : null;
	}

	private static String findWorldPrefix(ZipFile zip) {
		String best = null;
		Enumeration<? extends ZipEntry> entries = zip.entries();
		while (entries.hasMoreElements()) {
			ZipEntry entry = entries.nextElement();
			if (entry.isDirectory()) {
				continue;
			}
			String name = entry.getName().replace('\\', '/');
			if (name.startsWith("__MACOSX/") || !name.endsWith("level.dat")) {
				continue;
			}
			String dir = name.substring(0, name.length() - "level.dat".length());
			if (!dir.isEmpty() && !dir.endsWith("/")) {
				continue;
			}
			int depth = 0;
			for (int i = 0; i < dir.length(); i++) {
				if (dir.charAt(i) == '/') {
					depth++;
				}
			}
			if (depth <= 1 && (best == null || dir.length() < best.length())) {
				best = dir;
			}
		}
		return best;
	}

	private static String freeName(Path savesDir, String wanted) {
		String base = wanted == null ? "" : wanted.replaceAll("[<>:\"/\\\\|?*]", "").trim();
		if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
			base = "World";
		}
		if (!Files.exists(savesDir.resolve(base))) {
			return base;
		}
		for (int i = 2; i < 1000; i++) {
			String candidate = base + " (" + i + ")";
			if (!Files.exists(savesDir.resolve(candidate))) {
				return candidate;
			}
		}
		return base + "-" + System.currentTimeMillis();
	}

	private static void copyDir(final Path from, final Path to) throws IOException {
		Files.walkFileTree(from, new SimpleFileVisitor<Path>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
				Files.createDirectories(to.resolve(from.relativize(dir)));
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				if (file.getFileName() != null && "session.lock".equals(file.getFileName().toString())) {
					return FileVisitResult.CONTINUE;
				}
				Files.copy(file, to.resolve(from.relativize(file)), StandardCopyOption.REPLACE_EXISTING);
				return FileVisitResult.CONTINUE;
			}
		});
	}

	private static void deleteQuietly(Path dir) {
		if (!Files.exists(dir)) {
			return;
		}
		try {
			Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
					Files.deleteIfExists(file);
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
					Files.deleteIfExists(d);
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException ignored) {
		}
	}
}
