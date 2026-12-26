//#if MC >= 1.18
package com.arcticlauncher.mod.startup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loads, on other cores, the classes the game is about to need. A start loads some ten thousand
 * classes one after another on a single thread; the same list loaded ahead of it by several
 * threads leaves the game's own thread finding them ready. Only loading (no static initializers
 * run), so nothing changes in what the game does or in what order.
 */
public final class Preloader {
	private Preloader() {}

	/** Start loading the classes named in the list file ({@code -Darctic.preload=<file>}). */
	public static void start(ClassLoader loader) {
		String file = System.getProperty("arctic.preload");
		// Only with the agent that makes class loading take turns (see ArcticAgent): loading from two threads without it can deadlock.
		if (file == null || file.isEmpty() || !"1".equals(System.getProperty("arctic.agent.lock"))) {
			return;
		}
		List<String> names;
		try {
			names = Files.readAllLines(Path.of(file));
		} catch (java.io.IOException | RuntimeException e) {
			return;
		}
		final List<String> wanted = onlyCached(withoutMixinPackages(names));
		final java.util.Set<String> illegal = java.util.concurrent.ConcurrentHashMap.newKeySet();
		final AtomicInteger running = new AtomicInteger(Math.max(threads0(), 0));
		int threads = threads0();
		if (threads > 0 && !wanted.isEmpty()) System.setProperty("arctic.diagnostics.preloader.started", "true");
		AtomicInteger next = new AtomicInteger();
		for (int i = 0; i < threads; i++) {
			Thread thread = new Thread(() -> {
				for (;;) {
					int at = next.getAndIncrement();
					if (at >= wanted.size()) {
						if (running.decrementAndGet() == 0 && !illegal.isEmpty()) dropFromList(Path.of(file), illegal);
						return;
					}
					try {
						Class.forName(wanted.get(at), false, loader);
					} catch (Throwable error) {
						if (isIllegalClassLoad(error)) illegal.add(wanted.get(at));
						// A class that isn't there (a list from other mods) or can't load yet: the game finds out itself.
					}
				}
			}, "arctic-preload-" + i);
			thread.setDaemon(true);
			thread.start();
		}
		Timeline.mark("preload x" + threads);
	}

	private static int threads0() {
		return Integer.getInteger("arctic.preload.threads", 2);
	}

	/** Mixin's refusal to load a mixin class directly: expected for a list that names one, not a failure. */
	static boolean isIllegalClassLoad(Throwable error) {
		for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
			if ("IllegalClassLoadError".equals(error.getClass().getSimpleName())) return true; // i18n-ignore: class name
		}
		return false;
	}

	/** Names in a mod's mixin package can never be preloaded; leave them out. */
	private static List<String> withoutMixinPackages(List<String> names) {
		try {
			return MixinPackages.without(names, MixinPackages.read(MixinPackages.modsDir()));
		} catch (RuntimeException | LinkageError e) {
			return names;
		}
	}

	/** Rewrite the class list without {@code drop}, so the next start does not retry them. */
	static void dropFromList(Path list, java.util.Set<String> drop) {
		try {
			List<String> kept = new java.util.ArrayList<>();
			for (String name : Files.readAllLines(list)) {
				if (!drop.contains(name)) kept.add(name);
			}
			Path temp = list.resolveSibling(list.getFileName() + ".tmp");
			Files.write(temp, kept);
			Files.move(temp, list, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		} catch (java.io.IOException | RuntimeException ignored) {
			// The list stays as it was; the next start skips them again.
		}
	}

	/**
	 * When Mixin's setup was replayed instead of done, a class the saved pack doesn't have would make Mixin
	 * do it after all; the list (made from the JVM's log) names a few such classes (the agent's own, ones the
	 * parent class loader provides), so those are left out. Without the saved pack the list is used whole.
	 */
	private static List<String> onlyCached(List<String> names) {
		try {
			Class<?> cache = Class.forName("com.arcticlauncher.mod.startup.MixinCache", true, ClassLoader.getSystemClassLoader());
			if (!(Boolean) cache.getMethod("active").invoke(null)) {
				return names;
			}
			java.lang.reflect.Method has = cache.getMethod("has", String.class);
			List<String> kept = new java.util.ArrayList<>(names.size());
			for (String name : names) {
				if ((Boolean) has.invoke(null, name)) {
					kept.add(name);
				}
			}
			return kept;
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			return names;
		}
	}

	/**
	 * With {@code -Darctic.classlog} (the JVM's log of every class it loaded) the launcher is
	 * asking for a list: turn the log into the list of classes that came from jars, in the
	 * order they were loaded, and note which mods and game version it belongs to.
	 */
	public static void record() {
		String log = System.getProperty("arctic.classlog");
		String list = System.getProperty("arctic.classlist");
		String key = System.getProperty("arctic.classkey");
		if (log == null || list == null || key == null) {
			return;
		}
		Thread thread = new Thread(() -> {
			try {
				// A moment for the first frames' classes too.
				Thread.sleep(1500);
				java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
				for (String line : Files.readAllLines(Path.of(log))) {
					int at = line.indexOf("[class,load] ");
					if (at < 0) {
						continue;
					}
					String rest = line.substring(at + "[class,load] ".length());
					int space = rest.indexOf(' ');
					if (space < 0 || rest.indexOf("source: file:", space) < 0) {
						continue;
					}
					String name = rest.substring(0, space);
					if (!name.contains("$$Lambda")) {
						names.add(name);
					}
				}
				java.util.List<String> kept;
				try {
					kept = MixinPackages.without(new java.util.ArrayList<>(names), MixinPackages.read(MixinPackages.modsDir()));
				} catch (RuntimeException | LinkageError e) {
					kept = new java.util.ArrayList<>(names);
				}
				Path out = Path.of(list);
				Path temp = out.resolveSibling(out.getFileName() + ".tmp");
				Files.write(temp, kept);
				Files.move(temp, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				Files.writeString(out.resolveSibling("classes.key"), key);
			} catch (java.io.IOException | RuntimeException | InterruptedException ignored) {
				// No list this time: the next start tries again.
			}
		}, "arctic-class-list");
		thread.setDaemon(true);
		thread.start();
	}
}
//#endif
