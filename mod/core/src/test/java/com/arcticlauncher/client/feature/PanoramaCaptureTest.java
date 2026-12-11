package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PanoramaCaptureTest {
	@TempDir Path dir;

	@Test
	void facesFollowVanillaOrderAndAngles() {
		// front, right, back, left, up, down (Minecraft#grabPanoramixScreenshot)
		float[] yaw = {30, 120, 210, -60, 30, 30};
		float[] pitch = {0, 0, 0, 0, -90, 90};
		for (int i = 0; i < PanoramaCapture.FACES; i++) {
			assertEquals(yaw[i], PanoramaCapture.yaw(30, i), 0.0001F, "yaw " + i);
			assertEquals(pitch[i], PanoramaCapture.pitch(i), 0.0001F, "pitch " + i);
		}
		// vanilla's own wrap: remainder, not normalisation
		assertEquals(80, PanoramaCapture.yaw(350, 1), 0.0001F);
		assertEquals(-100, PanoramaCapture.yaw(-10, 3), 0.0001F);
		assertEquals("panorama_5.png", PanoramaCapture.fileName(5));
		assertEquals(1024, PanoramaCapture.SIZE);
	}

	@Test
	void stampLooksLikeVanillaScreenshots() {
		Calendar c = Calendar.getInstance();
		c.clear();
		c.set(2026, Calendar.DECEMBER, 9, 17, 49, 5);
		assertEquals("2026-12-09_17.49.05", PanoramaCapture.stamp(c.getTime()));
	}

	@Test
	void foldersAreNeverReused() throws Exception {
		File a = PanoramaCapture.newFolder(dir.toFile(), "2026-12-09_17.49.05");
		File b = PanoramaCapture.newFolder(dir.toFile(), "2026-12-09_17.49.05");
		File c = PanoramaCapture.newFolder(dir.toFile(), "2026-12-09_17.49.05");
		assertEquals("2026-12-09_17.49.05", a.getName());
		assertEquals("2026-12-09_17.49.05_2", b.getName());
		assertEquals("2026-12-09_17.49.05_3", c.getName());
		assertTrue(a.isDirectory() && b.isDirectory() && c.isDirectory());
		assertEquals(new File(dir.toFile(), "screenshots/panoramas").getCanonicalFile(), a.getParentFile().getCanonicalFile());
		assertEquals("screenshots/panoramas/2026-12-09_17.49.05_2", PanoramaCapture.shownPath(b));
	}

	@Test
	void writerNameLandsInTheCaptureFolder() throws Exception {
		File folder = PanoramaCapture.newFolder(dir.toFile(), "x");
		File shots = new File(folder, "screenshots");
		shots.mkdir();
		File target = new File(shots, PanoramaCapture.writerName(2));
		assertEquals(new File(folder, "panorama_2.png").getCanonicalFile(), target.getCanonicalFile());
		PanoramaCapture.tidy(folder);
		assertFalse(shots.exists());
	}

	private static final class Log implements PanoramaCapture.Notifier {
		final List<String> events = new ArrayList<>();

		public void saved(File folder) {
			events.add("saved " + folder.getName());
		}

		public void failed() {
			events.add("failed");
		}
	}

	private void writeFaces(File folder, int count) throws Exception {
		for (int i = 0; i < count; i++) {
			Files.write(new File(folder, PanoramaCapture.fileName(i)).toPath(), new byte[] {1});
		}
	}

	@Test
	void ignoresPressesOutsideAWorldOrWithAScreen() {
		PanoramaCapture.Controller c = new PanoramaCapture.Controller();
		Log log = new Log();
		int[] renders = {0};
		PanoramaCapture.Renderer r = job -> renders[0]++;
		c.tick(true, false, false, false, dir.toFile(), 0, r, log);
		c.tick(true, false, true, true, dir.toFile(), 0, r, log);
		c.tick(false, false, true, false, dir.toFile(), 0, r, log);
		assertEquals(0, renders[0]);
		assertFalse(c.busy());
		assertFalse(new File(dir.toFile(), PanoramaCapture.ROOT).exists());
	}

	@Test
	void pressRendersOnceThenReportsWhenAllSixFilesExist() throws Exception {
		PanoramaCapture.Controller c = new PanoramaCapture.Controller();
		Log log = new Log();
		File[] folder = new File[1];
		PanoramaCapture.Renderer r = job -> folder[0] = job.folder();
		c.tick(true, false, true, false, dir.toFile(), 0, r, log);
		assertTrue(c.busy());
		// another press while the PNGs are still being written does nothing
		c.tick(true, false, true, false, dir.toFile(), 1, job -> fail("second capture"), log);
		writeFaces(folder[0], 5);
		new File(folder[0], "screenshots").mkdir();
		c.tick(false, false, true, false, dir.toFile(), 2, r, log);
		assertTrue(log.events.isEmpty());
		writeFaces(folder[0], 6);
		c.tick(false, false, true, false, dir.toFile(), 3, r, log);
		assertEquals(java.util.Arrays.asList("saved " + folder[0].getName()), log.events);
		assertFalse(c.busy());
		assertFalse(new File(folder[0], "screenshots").exists(), "vanilla's helper folder is removed");
		// ready for the next press
		c.tick(true, false, true, false, dir.toFile(), 4, r, log);
		assertTrue(c.busy());
	}

	@Test
	void renderErrorAndWriteTimeoutBothFailWithoutThrowing() throws Exception {
		PanoramaCapture.Controller c = new PanoramaCapture.Controller();
		Log log = new Log();
		c.tick(true, false, true, false, dir.toFile(), 0, job -> { throw new IllegalStateException("boom"); }, log);
		c.tick(false, false, true, false, dir.toFile(), 1, null, log);
		assertEquals(java.util.Arrays.asList("failed"), log.events);
		assertFalse(c.busy());

		c.tick(true, false, true, false, dir.toFile(), 10, job -> {}, log);
		c.tick(false, false, true, false, dir.toFile(), 10 + PanoramaCapture.WRITE_TIMEOUT_NANOS, null, log);
		assertTrue(c.busy(), "not yet timed out");
		c.tick(false, false, true, false, dir.toFile(), 11 + PanoramaCapture.WRITE_TIMEOUT_NANOS, null, log);
		assertEquals(java.util.Arrays.asList("failed", "failed"), log.events);
		assertFalse(c.busy());
	}

	@Test
	void aHeldKeyIsOnePressNotMany() throws Exception {
		PanoramaCapture.Controller c = new PanoramaCapture.Controller();
		Log log = new Log();
		int[] renders = {0};
		File[] folder = new File[1];
		PanoramaCapture.Renderer r = job -> {
			renders[0]++;
			folder[0] = job.folder();
		};
		c.tick(true, true, true, false, dir.toFile(), 0, r, log);
		writeFaces(folder[0], 6);
		// auto-repeat keeps "pressing" while the key is held, also after the capture has finished
		c.tick(true, true, true, false, dir.toFile(), 1, r, log);
		c.tick(true, true, true, false, dir.toFile(), 2, r, log);
		c.tick(true, true, true, false, dir.toFile(), 3, r, log);
		assertEquals(1, renders[0]);
		assertEquals(1, log.events.size());
		// let go, press again
		c.tick(false, false, true, false, dir.toFile(), 4, r, log);
		c.tick(true, true, true, false, dir.toFile(), 5, r, log);
		assertEquals(2, renders[0]);
	}
}
