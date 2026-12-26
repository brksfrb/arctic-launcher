package com.arcticlauncher.mod.startup;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MixinPackagesTest {
	private static void jar(Path file, String entry, String text) throws Exception {
		try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry(entry));
			zip.write(text.getBytes());
			zip.closeEntry();
		}
	}

	@Test
	void matchesThePackageAndItsSubPackagesInDotAndSlashForm() {
		Set<String> packages = Set.of("net.irisshaders.iris.mixin");
		assertTrue(MixinPackages.inPackage("net.irisshaders.iris.mixin.DimensionTypeAccessor", packages));
		assertTrue(MixinPackages.inPackage("net.irisshaders.iris.mixin.texture.ReloadableTextureAccessor", packages));
		assertTrue(MixinPackages.inPackage("net/irisshaders/iris/mixin/statelisteners/X", packages));
		assertFalse(MixinPackages.inPackage("net.irisshaders.iris.mixinextra.X", packages));
		assertFalse(MixinPackages.inPackage("net.irisshaders.iris.Iris", packages));
	}

	@Test
	void readsPackagesFromModJarsAndSkipsBrokenOnes(@TempDir Path mods) throws Exception {
		jar(mods.resolve("iris.jar"), "mixins.iris.json", "{\"package\": \"net.irisshaders.iris.mixin\"}");
		jar(mods.resolve("other.jar"), "other.mixins.json", "{\"package\":\"example/mixin/\"}");
		jar(mods.resolve("bad.jar"), "bad.mixins.json", "{not json");
		jar(mods.resolve("none.jar"), "fabric.mod.json", "{\"package\":\"example.ignored\"}");
		Files.writeString(mods.resolve("broken.jar"), "not a zip");
		Set<String> packages = MixinPackages.read(mods);
		assertEquals(Set.of("net.irisshaders.iris.mixin", "example.mixin"), packages);
		assertEquals(List.of("a.B"), MixinPackages.without(List.of("net.irisshaders.iris.mixin.texture.C", "a.B", "example/mixin/D"), packages));
		assertTrue(MixinPackages.read(mods.resolve("missing")).isEmpty());
	}

	@Test
	void illegalClassLoadIsRecognisedAndDroppedFromTheList(@TempDir Path dir) throws Exception {
		Throwable error = new RuntimeException(new Error("x") {
			@Override
			public String toString() { return "wrapped"; }
		});
		assertFalse(Preloader.isIllegalClassLoad(error));
		class IllegalClassLoadError extends Error {}
		assertTrue(Preloader.isIllegalClassLoad(new RuntimeException(new IllegalClassLoadError())));
		assertTrue(MixinFailureDiagnostics.isPreloaderIllegalLoad(new Thread(() -> {}, "arctic-preload-1"), new IllegalClassLoadError()));
		assertFalse(MixinFailureDiagnostics.isPreloaderIllegalLoad(new Thread(() -> {}, "main"), new IllegalClassLoadError()));
		assertFalse(MixinFailureDiagnostics.isPreloaderIllegalLoad(new Thread(() -> {}, "arctic-preload-0"), new NoClassDefFoundError("x")));
		Path list = dir.resolve("classes.txt");
		Files.write(list, List.of("a.B", "net.irisshaders.iris.mixin.X", "c.D"));
		Preloader.dropFromList(list, new LinkedHashSet<>(List.of("net.irisshaders.iris.mixin.X")));
		assertEquals(List.of("a.B", "c.D"), Files.readAllLines(list));
	}
}
