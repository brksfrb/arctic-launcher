package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GalleryViewTest {
	@Test
	void savesNeverOverwriteAndStopAtTheLimit(@TempDir File dir) throws IOException {
		byte[] a = {1};
		assertEquals("Ice.png", GalleryView.write(dir, "Ice.png", a).getName());
		assertEquals("Ice-2.png", GalleryView.write(dir, "Ice.png", new byte[] {2}).getName());
		assertArrayEquals(a, Files.readAllBytes(new File(dir, "Ice.png").toPath()));
		for (int i = 3; i < 100; i++) {
			GalleryView.write(dir, "Ice.png", a);
		}
		assertThrows(IOException.class, () -> GalleryView.write(dir, "Ice.png", a));
	}
}
