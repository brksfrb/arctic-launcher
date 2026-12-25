package com.arcticlauncher.client.loading;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.style.Style;
import org.junit.jupiter.api.Test;

class LoadingArtTest {
	@Test
	void everyPictureIsMadeAndFitsAtAnyWindowSize() {
		int[][] sizes = {{320, 240}, {854, 480}, {1920, 1080}, {3440, 1440}, {600, 1400}};
		for (int[] size : sizes) {
			LoadingArt art = new LoadingArt(size[0], size[1], new LoadingPalette(Style.ARCTIC));
			assertEquals(art.atlasW * art.atlasH, art.atlas.length);
			for (int id = 0; id < LoadingArt.CELLS; id++) {
				assertTrue(art.cellX[id] >= 1 && art.cellX[id] + art.cellW[id] < art.atlasW, "cell " + id);
				assertTrue(art.cellY[id] >= 1 && art.cellY[id] + art.cellH[id] < art.atlasH, "cell " + id);
				assertTrue(art.cellW[id] % 2 == 0 && art.cellH[id] % 2 == 0, "cell " + id);
				boolean drawn = false;
				for (int y = 0; y < art.cellH[id]; y++) for (int x = 0; x < art.cellW[id]; x++) {
					drawn |= art.atlas[(art.cellY[id] + y) * art.atlasW + art.cellX[id] + x] >>> 24 > 60;
				}
				assertTrue(drawn, "cell " + id + " is empty at " + size[0]);
			}
			for (int layer = 0; layer < LoadingArt.RIDGES; layer++) {
				int w = art.ridgeW[layer], h = art.ridgeH[layer];
				for (int x = 0; x < w; x++) {
					// Peaks stay below the picture's top (no flat tops), and it is solid at the bottom.
					assertTrue(art.ridge[layer][x] >>> 24 == 0, "ridge " + layer + " cut off at " + x);
					assertEquals(255, art.ridge[layer][(h - 1) * w + x] >>> 24);
				}
			}
		}
	}

	@Test
	void theSkyIsNeverRedInAnyStyle() {
		int[] sky = new int[AuroraSky.W * AuroraSky.H];
		for (Style style : Style.ALL) {
			AuroraSky aurora = new AuroraSky(new LoadingPalette(style));
			for (int t = 0; t < 60; t += 7) {
				aurora.paint(t, sky);
				for (int c : sky) {
					assertEquals(255, c >>> 24);
					assertTrue((c >> 16 & 255) <= (c & 255) + 12, style.id + " " + Integer.toHexString(c));
				}
			}
		}
	}
}
