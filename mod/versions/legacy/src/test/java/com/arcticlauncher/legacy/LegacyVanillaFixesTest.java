package com.arcticlauncher.legacy;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LegacyVanillaFixesTest {
	@Test
	void serverPackAddressesStayOnTheWebOrInsideOneWorld(@TempDir Path game) throws Exception {
		File saves = Files.createDirectories(game.resolve("saves").resolve("World 1")).getParent().toFile();
		Files.write(game.resolve("options.txt"), new byte[0]);

		assertTrue(LegacyVanillaFixes.packUrlAllowed("https://example.com/pack.zip", saves));
		assertTrue(LegacyVanillaFixes.packUrlAllowed("HTTP://example.com/pack.zip", saves));
		assertTrue(LegacyVanillaFixes.packUrlAllowed("level://World 1/resources.zip", saves));

		assertFalse(LegacyVanillaFixes.packUrlAllowed(null, saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("level://../options.txt", saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("level://../resources.zip", saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("level://World 1/../../resources.zip", saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("level:///etc/resources.zip", saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("level://C:\\Users/resources.zip", saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("level://resources.zip", saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("file:///etc/passwd", saves));
		assertFalse(LegacyVanillaFixes.packUrlAllowed("ftp://example.com/pack.zip", saves));
	}
}
