package com.arcticlauncher.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;

/** With the New entry the sidebar still fits above the Social/Cosmetics buttons at every window size and GUI scale. */
class NewCategoryLayoutTest {
	private static final int[][] WINDOWS = {{854, 480}, {1280, 720}, {1366, 768}, {1920, 1080}, {2560, 1440}, {1000, 600}};

	@Test
	void newEntryIsUnderAllAndOnlyWhenWanted() {
		MenuFrame with = new MenuFrame(427, 240, true);
		MenuFrame without = new MenuFrame(427, 240, false);
		assertEquals(Mod.Category.ALL, with.cats[0]);
		assertEquals(Mod.Category.NEW, with.cats[1]);
		assertEquals(without.cats.length + 1, with.cats.length);
		for (Mod.Category c : without.cats) assertTrue(c != Mod.Category.NEW);
	}

	@Test
	void sidebarFitsAtEveryScale() throws IOException {
		StringBuilder report = new StringBuilder("window scale gui sidebar rows pitch listTop..lastRow pagesTop fits\n");
		for (int[] w : WINDOWS) {
			for (int scale = 1; scale <= 4; scale++) {
				int gw = w[0] / scale, gh = w[1] / scale;
				MenuFrame f = new MenuFrame(gw, gh, true);
				int lastRow = f.listTop() + f.cats.length * f.pitch;
				boolean fits = !f.sidebar || lastRow <= f.pagesTop();
				report.append(String.format("%dx%d x%d %dx%d %b %d %d %d..%d %d %b%n", w[0], w[1], scale, gw, gh, f.sidebar, f.cats.length, f.pitch,
						f.listTop(), lastRow, f.pagesTop(), fits));
				assertTrue(fits, w[0] + "x" + w[1] + " at scale " + scale + ": rows end at " + lastRow + ", buttons start at " + f.pagesTop());
			}
		}
		Path out = Paths.get(System.getProperty("newcat.report", "build/newcat-layout.txt"));
		Files.createDirectories(out.toAbsolutePath().getParent());
		Files.write(out, report.toString().getBytes(StandardCharsets.UTF_8));
	}
}
