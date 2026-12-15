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
		BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				// Slim skins leave the outer arm columns see-through.
				boolean outerArm = slim && (x == 54 || x == 55) && y >= 16 && y < 32;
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
		assertFalse(SkinFiles.isSkin(png(128, 128, false)));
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
	void findsSkinFilesNewestFirstAndReadsOnlyThose(@TempDir Path dir) throws Exception {
		File game = dir.toFile();
		File old = new File(game, "old-knight.png");
		Files.write(old.toPath(), png(64, 64, false));
		old.setLastModified(1_000_000L);
		File fresh = new File(new File(game, "skins"), "Ice_Fox.PNG");
		fresh.getParentFile().mkdirs();
		Files.write(fresh.toPath(), png(64, 32, false));
		fresh.setLastModified(2_000_000L);
		Files.write(new File(game, "screenshot.png").toPath(), png(128, 64, false));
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
