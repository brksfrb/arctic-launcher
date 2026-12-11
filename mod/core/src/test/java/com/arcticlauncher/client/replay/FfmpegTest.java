package com.arcticlauncher.client.replay;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FfmpegTest {
	@TempDir Path dir;

	@Test void bridgeStatusCannotChooseTheToolOrRunner() throws Exception {
		Path tool = Files.createFile(dir.resolve("configured-tool"));
		Path runner = Files.createFile(dir.resolve("configured-runner"));
		Path unexpected = Files.createFile(dir.resolve("another-file"));
		String oldTool = System.getProperty("arctic.ffmpeg");
		String oldRunner = System.getProperty("arctic.video.runner");
		try {
			System.setProperty("arctic.ffmpeg", tool.toString());
			System.setProperty("arctic.video.runner", runner.toString());
			Ffmpeg ffmpeg = new Ffmpeg(0, null);
			JsonObject status = new JsonObject();
			status.addProperty("state", "ready");
			status.addProperty("path", unexpected.toString());
			status.addProperty("runner", unexpected.toString());
			status.addProperty("builtin", true);
			ffmpeg.updateStatus(status);

			assertEquals(tool.toFile(), ffmpeg.get());
			assertFalse(ffmpeg.builtin(tool.toFile()));
			assertEquals(runner.toString(), ffmpeg.command(Collections.singletonList(tool.toString())).command().get(0));
		} finally {
			restore("arctic.ffmpeg", oldTool);
			restore("arctic.video.runner", oldRunner);
		}
	}

	private static void restore(String key, String value) {
		if (value == null) System.clearProperty(key);
		else System.setProperty(key, value);
	}
}
