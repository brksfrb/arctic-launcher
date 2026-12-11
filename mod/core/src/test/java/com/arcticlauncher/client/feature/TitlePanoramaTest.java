package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.config.ClientConfig;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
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
				assertEquals(512, face.getWidth());
				assertEquals(512, face.getHeight());
			}
		}
	}

	@Test
	void missingModeDefaultsToPanoramaAndSavedModesSurvive() throws Exception {
		assertEquals(TitlePanorama.Background.PANORAMA, ClientConfig.load(dir.toFile()).titleBackground);
		assertEquals(TitlePanorama.Background.PANORAMA, config("{}").titleBackground);
		assertEquals(TitlePanorama.Background.STYLE, config("{\"titlePanorama\":\"\"}").titleBackground);
		ClientConfig captured = config("{\"titlePanorama\":\"screenshots/panoramas/a\"}");
		assertEquals(TitlePanorama.Background.PANORAMA, captured.titleBackground);
		assertEquals("screenshots/panoramas/a", captured.titlePanorama);
		for (TitlePanorama.Background mode : TitlePanorama.Background.values()) {
			ClientConfig c = config("{\"titleBackground\":\"" + mode.name() + "\",\"titlePanorama\":\"\"}");
			assertEquals(mode, c.titleBackground);
		}
	}

	private ClientConfig config(String json) throws Exception {
		Files.write(dir.resolve("arctic.json"), json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		return ClientConfig.load(dir.toFile());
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
		c.titleBackground = TitlePanorama.Background.STATIC;
		TitlePanorama.fromLauncher(c, "/x/panoramas/a", 100);
		assertEquals("", c.titlePanorama);
		assertEquals(TitlePanorama.Background.STATIC, c.titleBackground);
		// A reset in the launcher is a newer choice: "" wins.
		c.titlePanorama = "screenshots/panoramas/b";
		TitlePanorama.fromLauncher(c, "", 200);
		assertEquals("", c.titlePanorama);
		assertEquals(TitlePanorama.Background.PANORAMA, c.titleBackground);
		TitlePanorama.fromLauncher(c, null, 300);
		assertEquals(200, c.titlePanoramaFromLauncher);
	}
}
