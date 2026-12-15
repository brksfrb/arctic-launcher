package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.NoteBlocks.Support;
import org.junit.jupiter.api.Test;

class NoteBlocksTest {
	@Test
	void twoOctavesStartingAtFSharp3() {
		String[] expected = ("F#3 G3 G#3 A3 A#3 B3 C4 C#4 D4 D#4 E4 F4 F#4 "
				+ "G4 G#4 A4 A#4 B4 C5 C#5 D5 D#5 E5 F5 F#5").split(" ");
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i] + "  (" + i + ")", NoteBlocks.note(i));
		}
		assertEquals("?", NoteBlocks.note(-1));
		assertEquals("?", NoteBlocks.note(25));
	}

	@Test
	void materialInstrumentsAnd112Overrides() {
		for (boolean extended : new boolean[] {false, true}) {
			assertEquals("harp", NoteBlocks.legacyInstrument(Support.OTHER, extended));
			assertEquals("basedrum", NoteBlocks.legacyInstrument(Support.STONE, extended));
			assertEquals("snare", NoteBlocks.legacyInstrument(Support.SAND, extended));
			assertEquals("hat", NoteBlocks.legacyInstrument(Support.GLASS, extended));
			assertEquals("bass", NoteBlocks.legacyInstrument(Support.WOOD, extended));
		}
		for (Support block : new Support[] {Support.CLAY, Support.GOLD, Support.WOOL, Support.PACKED_ICE, Support.BONE}) {
			assertEquals("harp", NoteBlocks.legacyInstrument(block, false));
		}
		assertEquals("flute", NoteBlocks.legacyInstrument(Support.CLAY, true));
		assertEquals("bell", NoteBlocks.legacyInstrument(Support.GOLD, true));
		assertEquals("guitar", NoteBlocks.legacyInstrument(Support.WOOL, true));
		assertEquals("chime", NoteBlocks.legacyInstrument(Support.PACKED_ICE, true));
		assertEquals("xylophone", NoteBlocks.legacyInstrument(Support.BONE, true));
	}

	@Test
	void unknownPitchStillShowsTheInstrumentAndLanguageChangesRefreshLabels() {
		String previous = Lang.code();
		try {
			Lang.init(null, "en");
			assertEquals("?  ·  Bass drum", NoteBlocks.label(-1, "basedrum"));
			Lang.use("de");
			assertEquals("?  ·  Große Trommel", NoteBlocks.label(-1, "basedrum"));
		} finally {
			Lang.use(previous);
		}
	}

	@Test
	void nearbySearchResetsOnWorldChangeAndFloorsNegativeCoordinates() {
		Object first = new Object();
		NoteBlocks.Nearby<Object, String> nearby = new NoteBlocks.Nearby<Object, String>() {
			@Override
			protected String find(Object world, int x, int y, int z) {
				return world == first && x == -9 && y == 64 && z == 0 ? "edge" : null;
			}
		};
		assertEquals(1, nearby.get(first, -0.1, 64, 0).size());
		assertTrue(nearby.get(new Object(), -0.1, 64, 0).isEmpty());
	}
}
