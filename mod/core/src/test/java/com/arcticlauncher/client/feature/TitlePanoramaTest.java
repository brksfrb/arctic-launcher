package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import java.io.File;
import java.io.InputStream;
import javax.imageio.ImageIO;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TitlePanoramaTest {
	@TempDir
	Path dir;

	private File capture(File root, String name, int faces) throws Exception {
		File folder = new File(root, name);
		folder.mkdirs();
		for (int i = 0; i < faces; i++) {
			Files.write(new File(folder, PanoramaCapture.fileName(i)).toPath(), new byte[] {1});
		}
		return folder;
	}

	@Test
	void bundledFacesLoadWithTheSameDimensions() throws Exception {
		for (int i = 0; i < PanoramaCapture.FACES; i++) {
			try (InputStream in = TitlePanorama.openFace(null, i)) {
				java.awt.image.BufferedImage face = ImageIO.read(in);
				assertEquals(768, face.getWidth());
				assertEquals(768, face.getHeight());
			}
		}
	}

	@Test
	void enabledPanoramaUsesTheBackdropUntilTexturesAreReady() {
		boolean[] uploaded = {false};
		int[] requests = {0};
		TitlePanorama.Textures textures = new TitlePanorama.Textures() {
			@Override
			public boolean ready(File folder, int generation) {
				requests[0]++;
				return uploaded[0];
			}

			@Override
			public boolean failed(int generation) {
				return false;
			}
		};

		assertEquals(TitlePanorama.Background.VANILLA, TitlePanorama.background(textures, false, null));
		assertEquals(0, requests[0]);
		assertEquals(TitlePanorama.Background.BACKDROP, TitlePanorama.background(null, true, null));
		assertEquals(TitlePanorama.Background.BACKDROP, TitlePanorama.background(textures, true, null));
		assertEquals(1, requests[0]);

		uploaded[0] = true;
		assertEquals(TitlePanorama.Background.PANORAMA, TitlePanorama.background(textures, true, null));
	}

	@Test
	void vanillaFaceIdsAreRecognised() {
		for (int i = 0; i < 6; i++) {
			assertEquals(i, TitlePanorama.vanillaFace("minecraft", "textures/gui/title/background/panorama_" + i + ".png"));
		}
		assertEquals(-1, TitlePanorama.vanillaFace("minecraft", "textures/gui/title/background/panorama_6.png"));
		assertEquals(-1, TitlePanorama.vanillaFace("minecraft", "textures/gui/title/background/panorama_overlay.png"));
		assertEquals(-1, TitlePanorama.vanillaFace("othermod", "textures/gui/title/background/panorama_0.png"));
		assertEquals(-1, TitlePanorama.vanillaFace("minecraft", null));
		assertTrue(TitlePanorama.isVanillaCube("minecraft", "textures/gui/title/background/panorama"));
		assertFalse(TitlePanorama.isVanillaCube("arctic", "textures/gui/title/background/panorama"));
		assertFalse(TitlePanorama.isVanillaCube("minecraft", "textures/gui/title/background/panorama_0.png"));
	}

	@Test
	void capturesAreCompleteFoldersNewestFirst() throws Exception {
		File root = dir.toFile();
		capture(root, "2026-12-09_17.49.05", 6);
		capture(root, "2026-12-10_08.00.00", 6);
		capture(root, "2026-12-10_08.00.00_2", 6);
		capture(root, "2026-12-10_09.00.00", 5);
		Files.write(new File(root, "stray.png").toPath(), new byte[] {1});
		List<File> found = TitlePanorama.captures(root);
		assertEquals(3, found.size());
		assertEquals("2026-12-10_08.00.00_2", found.get(0).getName());
		assertEquals("2026-12-09_17.49.05", found.get(2).getName());
		assertTrue(TitlePanorama.captures(new File(root, "missing")).isEmpty());
	}

	@Test
	void foldersInTheGameFolderAreSavedRelative() {
		File game = dir.toFile();
		File inside = new File(game, "screenshots/panoramas/2026-12-10_08.00.00");
		assertEquals("screenshots/panoramas/2026-12-10_08.00.00", TitlePanorama.stored(game, inside));
		File outside = new File(dir.getParent().toFile(), "other/screenshots/panoramas/x");
		assertEquals(outside.getAbsolutePath(), TitlePanorama.stored(game, outside));
	}

	@Test
	void theLaunchersChoiceAppliesOncePerChange() {
		ClientConfig c = new ClientConfig();
		int before = TitlePanorama.generation();
		TitlePanorama.fromLauncher(c, "/x/panoramas/a", 100);
		assertEquals("/x/panoramas/a", c.titlePanorama);
		assertEquals(before + 1, TitlePanorama.generation());
		// Picked in game afterwards: the same launcher choice doesn't come back.
		c.titlePanorama = "";
		TitlePanorama.fromLauncher(c, "/x/panoramas/a", 100);
		assertEquals("", c.titlePanorama);
		// A reset in the launcher is a newer choice: "" wins.
		c.titlePanorama = "screenshots/panoramas/b";
		TitlePanorama.fromLauncher(c, "", 200);
		assertEquals("", c.titlePanorama);
		TitlePanorama.fromLauncher(c, null, 300);
		assertEquals(200, c.titlePanoramaFromLauncher);
	}

	@Test
	void backgroundModeSwitchesBetweenPanoramaNightSkyAndVanilla() {
		TitlePanorama.Textures ready = new TitlePanorama.Textures() {
			@Override
			public boolean ready(File folder, int generation) {
				return true;
			}

			@Override
			public boolean failed(int generation) {
				return false;
			}
		};
		assertEquals(TitlePanorama.Background.PANORAMA, TitlePanorama.background(ready, true, null, ClientConfig.TITLE_BG_PANORAMA));
		assertEquals(TitlePanorama.Background.BACKDROP, TitlePanorama.background(ready, true, null, ClientConfig.TITLE_BG_BACKDROP));
		assertEquals(TitlePanorama.Background.VANILLA, TitlePanorama.background(ready, true, null, ClientConfig.TITLE_BG_VANILLA));
		File picked = new File(dir.toFile(), "capture");
		assertEquals(TitlePanorama.Background.PANORAMA, TitlePanorama.background(ready, true, picked, ClientConfig.TITLE_BG_VANILLA));
	}
}
