package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldImporterTest {
	@Test
	void importsFlatAndNestedZipAndAvoidsCollisions(@TempDir Path tmp) throws IOException {
		Path saves = tmp.resolve("saves");
		Path zip1 = tmp.resolve("Adventure.zip");
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip1))) {
			out.putNextEntry(new ZipEntry("Adventure/level.dat"));
			out.write(new byte[] { 1, 2, 3 });
			out.closeEntry();
			out.putNextEntry(new ZipEntry("Adventure/session.lock"));
			out.write(new byte[] { 9 });
			out.closeEntry();
			out.putNextEntry(new ZipEntry("../evil.txt"));
			out.write(new byte[] { 4 });
			out.closeEntry();
		}
		String first = WorldImporter.importZip(zip1, saves);
		assertEquals("Adventure", first);
		assertTrue(Files.isRegularFile(saves.resolve("Adventure/level.dat")));
		assertFalse(Files.exists(saves.resolve("Adventure/session.lock")));
		assertFalse(Files.exists(tmp.resolve("evil.txt")));

		String second = WorldImporter.importZip(zip1, saves);
		assertEquals("Adventure (2)", second);
		assertTrue(Files.isRegularFile(saves.resolve("Adventure (2)/level.dat")));
	}

	@Test
	void importsFolderAndSingleWrapperSubfolder(@TempDir Path tmp) throws IOException {
		Path saves = tmp.resolve("saves");
		Path wrapper = tmp.resolve("Extracted");
		Path inner = wrapper.resolve("SkyBlock");
		Files.createDirectories(inner);
		Files.write(inner.resolve("level.dat"), new byte[] { 7 });
		Files.createDirectories(wrapper.resolve("__MACOSX"));

		String imported = WorldImporter.importFolder(wrapper, saves);
		assertEquals("SkyBlock", imported);
		assertTrue(Files.isRegularFile(saves.resolve("SkyBlock/level.dat")));
	}

	@Test
	void rejectsArchiveWithoutLevelDat(@TempDir Path tmp) throws IOException {
		Path saves = tmp.resolve("saves");
		Path bad = tmp.resolve("NotAWorld.zip");
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(bad))) {
			out.putNextEntry(new ZipEntry("readme.txt"));
			out.write(new byte[] { 65 });
			out.closeEntry();
		}
		assertThrows(IOException.class, () -> WorldImporter.importZip(bad, saves));
	}
}
