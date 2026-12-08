package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KillAudioTest {
	@TempDir
	Path temp;

	@Test
	void listsWavMp3AndOggTracksSortedIgnoringUnsupportedAndHiddenFiles() throws Exception {
		Files.write(temp.resolve("zeta.WAV"), new byte[] {1});
		Files.write(temp.resolve("beta.mp3"), new byte[] {2});
		Files.write(temp.resolve("alpha.ogg"), new byte[] {3});
		Files.write(temp.resolve("notes.txt"), new byte[] {4});
		Files.write(temp.resolve(".hidden.mp3"), new byte[] {5});
		Files.createDirectory(temp.resolve("sub.wav"));

		assertArrayEquals(
				new String[] {"alpha.ogg", "beta.mp3", "zeta.WAV"},
				KillAudio.listTracks(temp.toFile()));
		assertTrue(KillAudio.isSupportedAudioFile("Victory.OGG"));
		assertTrue(KillAudio.isSupportedAudioFile("Theme.MP3"));
		assertTrue(KillAudio.isSupportedAudioFile("Effect.wav"));
		assertFalse(KillAudio.isSupportedAudioFile("song.txt"));
	}

	@Test
	void resolvesExactRandomAndRejectsTraversalPaths() throws Exception {
		Files.write(temp.resolve("boss.mp3"), new byte[] {1});
		Files.write(temp.resolve("fanfare.wav"), new byte[] {2});
		File dir = temp.toFile();

		assertNull(KillAudio.resolveTrack(dir, "", new Random(0)));
		assertNull(KillAudio.resolveTrack(dir, "../boss.mp3", new Random(0)));
		assertNull(KillAudio.resolveTrack(dir, "missing.wav", new Random(0)));
		assertNull(KillAudio.resolveTrack(dir, "..", new Random(0)));
		assertNull(KillAudio.resolveTrack(dir, "sub/boss.mp3", new Random(0)));
		assertNull(KillAudio.resolveTrack(dir, "..\\boss.mp3", new Random(0)));
		assertNull(KillAudio.resolveTrack(dir, new File(dir, "boss.mp3").getAbsolutePath(), new Random(0)));
		Files.write(dir.toPath().resolve("a..b.mp3"), new byte[] {1});
		assertEquals("a..b.mp3", KillAudio.resolveTrack(dir, "a..b.mp3", new Random(0)).getName());
		assertEquals("boss.mp3", KillAudio.resolveTrack(dir, "boss.mp3", new Random(0)).getName());

		File picked = KillAudio.resolveTrack(dir, KillAudio.RANDOM_TRACK, new Random(42));
		assertNotNull(picked);
		assertTrue(KillAudio.isSupportedAudioFile(picked.getName()));
	}

	@Test
	void importsValidAudioAndRejectsUnsupportedExtensions() throws Exception {
		Path external = temp.resolve("downloads");
		Files.createDirectory(external);
		Path src = external.resolve("win.mp3");
		Files.write(src, new byte[] {1, 2, 3, 4});
		File targetDir = temp.resolve("kill-sounds").toFile();

		File imported = KillAudio.importTrack(src.toFile(), targetDir);
		assertEquals("win.mp3", imported.getName());
		assertEquals(targetDir, imported.getParentFile());
		assertArrayEquals(new byte[] {1, 2, 3, 4}, Files.readAllBytes(imported.toPath()));

		// Uploading the same file already inside kill-sounds keeps its bytes intact.
		File same = KillAudio.importTrack(imported, targetDir);
		assertEquals(imported.getCanonicalFile(), same.getCanonicalFile());
		assertArrayEquals(new byte[] {1, 2, 3, 4}, Files.readAllBytes(same.toPath()));

		Path bad = external.resolve("image.png");
		Files.write(bad, new byte[] {9});
		assertThrows(IllegalArgumentException.class, () -> KillAudio.importTrack(bad.toFile(), targetDir));
	}

	@Test
	void refusesSilentOverwriteAndRejectsOversizedImports() throws Exception {
		Path external = temp.resolve("downloads");
		Files.createDirectory(external);
		Path src = external.resolve("theme.wav");
		Files.write(src, new byte[] {10, 20});
		File targetDir = temp.resolve("kill-sounds").toFile();
		Files.createDirectories(targetDir.toPath());
		Files.write(targetDir.toPath().resolve("theme.wav"), new byte[] {99});

		assertThrows(KillAudio.TrackExistsException.class, () -> KillAudio.importTrack(src.toFile(), targetDir));
		assertArrayEquals(new byte[] {99}, Files.readAllBytes(targetDir.toPath().resolve("theme.wav")));

		File overwritten = KillAudio.importTrack(src.toFile(), targetDir, true);
		assertArrayEquals(new byte[] {10, 20}, Files.readAllBytes(overwritten.toPath()));

		File huge = external.resolve("huge.mp3").toFile();
		try (RandomAccessFile raf = new RandomAccessFile(huge, "rw")) {
			raf.setLength(KillAudio.MAX_IMPORT_BYTES + 1L);
		}
		assertThrows(KillAudio.FileTooLargeException.class, () -> KillAudio.importTrack(huge, targetDir));
	}

	@Test
	void capsPlaybackLengthAndDetectsMissingAudioLinkageErrors() {
		assertEquals(KillAudio.MAX_SONG_SECONDS, KillAudio.effectiveMaxSeconds(0));
		assertEquals(KillAudio.MAX_SONG_SECONDS, KillAudio.effectiveMaxSeconds(-5));
		assertEquals(KillAudio.MAX_SONG_SECONDS, KillAudio.effectiveMaxSeconds(999));
		assertEquals(15, KillAudio.effectiveMaxSeconds(15));

		assertTrue(KillAudio.isMissingAudioBackend(new NoClassDefFoundError("javax/sound/sampled/AudioSystem")));
		assertTrue(KillAudio.isMissingAudioBackend(new RuntimeException("wrap", new UnsatisfiedLinkError("no sound"))));
		assertFalse(KillAudio.isMissingAudioBackend(new IllegalStateException("ordinary error")));
	}
}
