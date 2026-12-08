package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import org.junit.jupiter.api.Test;

class FilePickerTest {
	@Test
	void parsesToolOutputHandlingCancelBomAndMultiLine() {
		assertNull(FilePicker.parsePickedPath(null).file);
		assertFalse(FilePicker.parsePickedPath(null).unavailable);
		assertNull(FilePicker.parsePickedPath("   \n ").file);
		assertEquals(
				new File("/tmp/song.mp3"),
				FilePicker.parsePickedPath("\uFEFF/tmp/song.mp3\n/tmp/ignored.wav\n").file);
	}

	@Test
	void buildsFiltersAcrossPlatforms() {
		String[] exts = {"mp3", ".wav", "OGG"};
		assertEquals("*.mp3 *.MP3 *.wav *.WAV *.ogg *.OGG", FilePicker.buildGlobList(exts));
		assertEquals("Audio files | *.mp3 *.MP3 *.wav *.WAV *.ogg *.OGG", FilePicker.buildZenityFilter("Audio files", exts));
		assertEquals("Audio files|*.mp3;*.wav;*.OGG|*.*|*.*", FilePicker.buildWindowsFilter("Audio files", exts));
	}
}
