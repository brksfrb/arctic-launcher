package com.arcticlauncher.client.feature;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ScreenshotChatTest {
	@TempDir Path directory;

	private final List<String> notes = new ArrayList<>();
	private int refreshes;

	private ScreenshotChat.Line line(File file) {
		ScreenshotChat.host(new ScreenshotChat.Host() {
			public Object create(ScreenshotChat.Line line) { return new Object(); }
			public void refresh(ScreenshotChat.Line line) { refreshes++; }
			public void note(String text) { notes.add(text); }
		});
		return ScreenshotChat.forFile(file);
	}

	private static ScreenshotChat.Part button(ScreenshotChat.Line line, String key) {
		for (ScreenshotChat.Part part : line.parts()) {
			if (key.equals(part.key)) return part;
		}
		return null;
	}

	private static void waitUntil(java.util.function.BooleanSupplier done) throws Exception {
		long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
		assertTrue(done.getAsBoolean());
	}

	@Test
	void deleteNeedsASecondClickAndThenReplacesTheLine() throws Exception {
		File file = directory.resolve("a.png").toFile();
		Files.write(file.toPath(), new byte[] {1});
		ScreenshotChat.Line line = line(file);
		assertEquals("[Delete]", button(line, "delete").text);
		button(line, "delete").click.run();
		assertTrue(file.exists(), "the first click deletes nothing");
		assertEquals("[Confirm?]", button(line, "delete").text);
		button(line, "delete").click.run();
		waitUntil(() -> !file.exists());
		waitUntil(() -> line.parts().size() == 1);
		assertEquals("Screenshot deleted", line.parts().get(0).text);
		assertNull(line.parts().get(0).click);
	}

	@Test
	void confirmGoesBackAfterTheWindow() throws Exception {
		File file = directory.resolve("b.png").toFile();
		Files.write(file.toPath(), new byte[] {1});
		ScreenshotChat.Line line = line(file);
		button(line, "delete").click.run();
		assertEquals("[Confirm?]", button(line, "delete").text);
		Thread.sleep(ScreenshotChat.CONFIRM_MS + 300);
		assertEquals("[Delete]", button(line, "delete").text);
		assertTrue(refreshes >= 2, "the line is redrawn when the window passes");
		// A click after the window is a first click again.
		button(line, "delete").click.run();
		assertTrue(file.exists());
		assertEquals("[Confirm?]", button(line, "delete").text);
	}

	@Test
	void copyWithoutAClipboardSaysSoInsteadOfFailingSilently() throws Exception {
		File file = directory.resolve("c.png").toFile();
		Files.write(file.toPath(), new byte[] {1});
		ScreenshotChat.Line line = line(file);
		button(line, "copy").click.run();
		assertEquals(1, notes.size());
		assertTrue(notes.get(0).contains("path"));
	}

	@Test
	void aMissingFileIsReportedNotOpened() {
		ScreenshotChat.Line line = line(directory.resolve("gone.png").toFile());
		button(line, "open").click.run();
		button(line, "folder").click.run();
		assertEquals(2, notes.size());
	}

	@Test
	void everyButtonOfEveryLineHasItsOwnId() {
		ScreenshotChat.Line one = line(directory.resolve("1.png").toFile());
		ScreenshotChat.Line two = line(directory.resolve("2.png").toFile());
		java.util.Set<String> ids = new java.util.HashSet<>();
		int buttons = 0;
		for (ScreenshotChat.Line l : new ScreenshotChat.Line[] {one, two}) {
			for (ScreenshotChat.Part p : l.parts()) {
				if (p.click != null) { buttons++; ids.add(l.id(p)); }
			}
		}
		assertEquals(buttons, ids.size());
		assertEquals(8, buttons, "Open, Copy, Folder, Delete on a desktop, twice");
	}

	@Test
	void takeMatchesTheGamesMessageByFileName() throws Exception {
		File file = directory.resolve("2026-01-01_10.00.00.png").toFile();
		ScreenshotFiles.write(file, temp -> Files.write(temp.toPath(), new byte[] {1}));
		assertNull(ScreenshotFiles.take("Saved screenshot as other.png"));
		assertEquals(file.getAbsoluteFile(), ScreenshotFiles.take("Saved screenshot as 2026-01-01_10.00.00.png"));
		assertNull(ScreenshotFiles.take("Saved screenshot as 2026-01-01_10.00.00.png"), "each file is taken once");
	}
}
