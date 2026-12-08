package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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

	@Test
	void encodesWindowsPowerShellAndQuotesVbsSafelyWithSpecialCharacters() {
		String[] exts = {"mp3", "wav", "ogg"};
		String title = "Pick 'O\"Malley's & $Song";
		String filter = "Audio ' & \" Files";
		String initDir = "C:\\Users\\O'Neil & Friends\\Music";
		String outPath = "C:\\Temp\\arctic pick's \"out\".txt";

		String cmd = FilePicker.buildWindowsCommand(title, filter, initDir, exts, outPath);
		String prefix = "powershell -NoProfile -NonInteractive -STA -EncodedCommand ";
		assertTrue(cmd.startsWith(prefix));
		String encoded = cmd.substring(prefix.length());
		assertFalse(encoded.contains("\""));
		assertFalse(encoded.contains("'"));

		String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_16LE);
		assertTrue(decoded.contains("$d.Title = 'Pick ''O\"Malley''s & $Song';"));
		assertTrue(decoded.contains("$d.Filter = 'Audio '' & \" Files|*.mp3;*.wav;*.ogg|*.*|*.*';"));
		assertTrue(decoded.contains("$d.InitialDirectory = 'C:\\Users\\O''Neil & Friends\\Music';"));
		assertTrue(decoded.contains("[System.IO.File]::WriteAllText('C:\\Temp\\arctic pick''s \"out\".txt', $d.FileName, [System.Text.Encoding]::UTF8)"));

		String vbs = FilePicker.buildWindowsVbs("powershell -Command \"echo hi\"");
		assertEquals(
				"WScript.Quit CreateObject(\"WScript.Shell\").Run(\"powershell -Command \"\"echo hi\"\"\", 0, True)\r\n",
				vbs);
	}
}
