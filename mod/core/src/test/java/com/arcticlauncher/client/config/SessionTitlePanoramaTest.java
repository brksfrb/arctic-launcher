package com.arcticlauncher.client.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The title panorama the launcher puts in the session file (crates/arctic-core cosmetics::write_mod_session). */
class SessionTitlePanoramaTest {
	@TempDir
	Path dir;

	private Session read(String json) throws Exception {
		File file = new File(dir.toFile(), "arctic-session.json");
		Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
		Session s = Session.read(dir.toFile());
		assertFalse(file.exists(), "read once, then deleted");
		return s;
	}

	@Test
	void theLaunchersChoiceAndItsTimeAreRead() throws Exception {
		Session s = read("{\"title_panorama\":{\"dir\":\"/g/screenshots/panoramas/a\",\"set\":42}}");
		assertEquals("/g/screenshots/panoramas/a", s.titlePanorama);
		assertEquals(42, s.titlePanoramaSet);
		Session reset = read("{\"title_panorama\":{\"dir\":\"\",\"set\":43}}");
		assertEquals("", reset.titlePanorama);
		assertEquals(43, reset.titlePanoramaSet);
	}

	@Test
	void nothingPickedInTheLauncherIsNoChoice() throws Exception {
		Session s = read("{\"title_panorama\":null,\"style\":\"arctic\"}");
		assertNull(s.titlePanorama);
		assertEquals(0, s.titlePanoramaSet);
	}
}
