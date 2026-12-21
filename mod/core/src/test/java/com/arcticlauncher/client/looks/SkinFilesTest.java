package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Adding a skin from inside the game: which files count, the arm model guessed from the file, the launcher request. */
class SkinFilesTest {
	static byte[] png(int w, int h, boolean slim) throws Exception {
		int scale = Math.max(1, w / 64);
		BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				// Slim skins leave the outer arm columns see-through.
				boolean outerArm = slim && x >= 54 * scale && x < 56 * scale && y >= 16 * scale && y < 32 * scale;
				image.setRGB(x, y, outerArm ? 0 : 0xFF336699);
			}
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(image, "png", out);
		return out.toByteArray();
	}

	@Test
	void onlySkinSizedPngsAreSkins() throws Exception {
		assertTrue(SkinFiles.isSkin(png(64, 64, false)));
		assertTrue(SkinFiles.isSkin(png(64, 32, false)));
		for (int w : new int[] {128, 256, 512}) {
			assertTrue(SkinFiles.isSkin(png(w, w, false)), "HD " + w);
			assertTrue(SkinFiles.isSkin(png(w, w / 2, false)), "legacy HD " + w);
		}
		assertFalse(SkinFiles.isSkin(png(1024, 1024, false)));
		assertFalse(SkinFiles.isSkin(png(192, 192, false)));
		assertFalse(SkinFiles.isSkin(png(128, 96, false)));
		assertFalse(SkinFiles.isSkin(png(64, 128, false)));
		assertFalse(SkinFiles.isSkin(png(32, 32, false)));
		assertFalse(SkinFiles.isSkin(png(64, 48, false)));
		assertFalse(SkinFiles.isSkin("not a png".getBytes(StandardCharsets.UTF_8)));
		assertFalse(SkinFiles.isSkin(null));
	}

	@Test
	void armsAreGuessedFromTheFileLikeTheLauncher() throws Exception {
		assertTrue(SkinFiles.guessSlim(png(64, 64, true)));
		assertFalse(SkinFiles.guessSlim(png(64, 64, false)));
		assertFalse(SkinFiles.guessSlim(png(64, 32, true)), "old 64x32 skins have classic arms");
		assertFalse(SkinFiles.guessSlim(new byte[] {1, 2, 3}));
	}

	@Test
	void armsAreGuessedOnHdSkinsByScalingTheCoordinates() throws Exception {
		for (int w : new int[] {128, 256, 512}) {
			assertTrue(SkinFiles.guessSlim(png(w, w, true)), "slim " + w);
			assertFalse(SkinFiles.guessSlim(png(w, w, false)), "classic " + w);
			assertFalse(SkinFiles.guessSlim(png(w, w / 2, true)), "legacy HD has classic arms " + w);
		}
		// One opaque pixel inside the block the 64-wide pixel (54, 20) covers: classic.
		BufferedImage image = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < 128; y++) {
			for (int x = 0; x < 128; x++) {
				image.setRGB(x, y, y < 64 && x < 64 || (x >= 108 && x < 112 && y >= 32 && y < 64) ? 0 : 0xFF336699);
			}
		}
		image.setRGB(109, 41, 0xFF336699);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(image, "png", out);
		assertFalse(SkinFiles.guessSlim(out.toByteArray()));
	}

	@Test
	void doubledHeightsThatWrapAreNotSkinSizes() {
		assertFalse(Looks.isSkinSize(512, 0x80000100));
		assertFalse(Looks.isSkinSize(64, 0x80000020));
		assertFalse(Looks.isSkinSize(64, -1));
		assertTrue(Looks.isSkinSize(512, 256));
		assertTrue(Looks.isSkinSize(512, 512));
	}

	@Test
	void theByteCapIsOneMiB() {
		assertEquals(1024 * 1024, SkinFiles.MAX_BYTES);
	}

	@Test
	void aSkinOverTheByteCapIsNotRead(@TempDir Path dir) throws Exception {
		File big = new File(dir.toFile(), "big.png");
		byte[] skin = png(512, 512, false);
		byte[] padded = java.util.Arrays.copyOf(skin, SkinFiles.MAX_BYTES + 1);
		Files.write(big.toPath(), padded);
		assertEquals("looks.not_a_skin_file", assertThrows(java.io.IOException.class, () -> SkinFiles.read(big)).getMessage());
		File hd = new File(dir.toFile(), "hd.png");
		Files.write(hd.toPath(), skin);
		assertTrue(java.util.Arrays.equals(skin, SkinFiles.read(hd)), "HD bytes are passed through untouched");
	}

	@Test
	void findsSkinFilesNewestFirstAndReadsOnlyThose(@TempDir Path dir) throws Exception {
		File game = dir.toFile();
		File old = new File(game, "old-knight.png");
		Files.write(old.toPath(), png(64, 64, false));
		old.setLastModified(1_000_000L);
		File fresh = new File(new File(game, "skins"), "Ice_Fox.PNG");
		fresh.getParentFile().mkdirs();
		Files.write(fresh.toPath(), png(64, 32, false));
		fresh.setLastModified(2_000_000L);
		Files.write(new File(game, "screenshot.png").toPath(), png(128, 96, false));
		Files.write(new File(game, "notes.txt").toPath(), new byte[] {1});
		Files.write(new File(game, "broken.png").toPath(), new byte[] {1, 2, 3});
		List<String> names = new ArrayList<String>();
		for (File f : SkinFiles.find(game)) {
			if (f.getPath().startsWith(game.getPath())) {
				names.add(f.getName());
			}
		}
		assertEquals(java.util.Arrays.asList("Ice_Fox.PNG", "old-knight.png"), names);
		assertEquals("Ice Fox", SkinFiles.nameOf(fresh));
		assertNotNull(SkinFiles.read(old));
		assertEquals("looks.not_a_skin_file", assertThrows(java.io.IOException.class, () -> SkinFiles.read(new File(game, "screenshot.png"))).getMessage());
		assertEquals("looks.no_such_file", assertThrows(java.io.IOException.class, () -> SkinFiles.read(new File(game, "nope.png"))).getMessage());
		assertEquals("looks.no_such_file", assertThrows(java.io.IOException.class, () -> SkinFiles.read(null)).getMessage());
		assertNull(SkinNames.problem(SkinFiles.nameOf(fresh)));
	}

	@Test
	void theLauncherIsSentTheNameTheFileAndTheArms() throws Exception {
		byte[] skin = png(64, 64, true);
		com.google.gson.JsonObject body = new com.google.gson.JsonParser().parse(LauncherSkins.addBody("  Ice Fox ", skin, true)).getAsJsonObject();
		assertEquals("Ice Fox", body.get("name").getAsString());
		assertTrue(body.get("slim").getAsBoolean());
		assertTrue(java.util.Arrays.equals(skin, Base64.getDecoder().decode(body.get("png").getAsString())));
	}

	@Test
	void ownMinecraftSkinComesOnlyFromMojangsTextureHost() {
		String textures = "{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/abc123def\",\"metadata\":{\"model\":\"slim\"}}}}";
		String profile = "{\"id\":\"x\",\"properties\":[{\"name\":\"textures\",\"value\":\"" + Base64.getEncoder().encodeToString(textures.getBytes(StandardCharsets.UTF_8)) + "\"}]}";
		MojangSkin.Found found = MojangSkin.parse(profile);
		assertNotNull(found);
		assertEquals("https://textures.minecraft.net/texture/abc123def", found.url);
		assertTrue(found.slim);
		String classic = "{\"textures\":{\"SKIN\":{\"url\":\"https://textures.minecraft.net/texture/0011\"}}}";
		assertFalse(MojangSkin.parse("{\"properties\":[{\"name\":\"textures\",\"value\":\"" + Base64.getEncoder().encodeToString(classic.getBytes(StandardCharsets.UTF_8)) + "\"}]}").slim);
		for (String url : new String[] {"http://evil.example/texture/abc", "https://textures.minecraft.net.evil.example/texture/abc", "https://textures.minecraft.net/texture/../x",
				"file:///etc/passwd"}) {
			String bad = "{\"textures\":{\"SKIN\":{\"url\":\"" + url + "\"}}}";
			assertNull(MojangSkin.parse("{\"properties\":[{\"name\":\"textures\",\"value\":\"" + Base64.getEncoder().encodeToString(bad.getBytes(StandardCharsets.UTF_8)) + "\"}]}"), url);
		}
		assertNull(MojangSkin.parse("{}"));
		assertNull(MojangSkin.parse("not json"));
		assertNull(MojangSkin.parse(""));
	}
}
