package com.arcticlauncher.client.sky;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CustomSkyTest {
	/** A resource pack in memory. */
	static final class Pack implements CustomSky.Host {
		final Map<String, byte[]> files = new HashMap<String, byte[]>();
		final List<String> warnings = new ArrayList<String>();
		final List<String> loaded = new ArrayList<String>();
		final List<Object> freed = new ArrayList<Object>();
		String biome;
		int biomeAsked;

		int maxTexture = 8192;

		/** A file with this text; "png" stands for a small picture. */
		Pack file(String path, String text) {
			if (text.equals("png")) {
				return picture(path, 96, 64);
			}
			files.put("minecraft:" + path, text.getBytes(StandardCharsets.ISO_8859_1));
			return this;
		}

		/** A PNG that is only its start: the header chunk with these sizes, which is as far as the shared code reads. */
		Pack picture(String path, int width, int height) {
			byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 13, 'I', 'H', 'D', 'R',
					(byte) (width >>> 24), (byte) (width >>> 16), (byte) (width >>> 8), (byte) width,
					(byte) (height >>> 24), (byte) (height >>> 16), (byte) (height >>> 8), (byte) height, 8, 6, 0, 0, 0};
			files.put("minecraft:" + path, png);
			return this;
		}

		@Override
		public int maxTextureSize() {
			return maxTexture;
		}

		@Override
		public InputStream open(String namespace, String path) throws IOException {
			byte[] data = files.get(namespace + ":" + path);
			if (path.contains("explodes")) {
				throw new IllegalStateException("pack broke");
			}
			return data == null ? null : new ByteArrayInputStream(data);
		}

		@Override
		public Object loadTexture(String namespace, String path) {
			if (path.contains("corrupt")) {
				return null;
			}
			loaded.add(namespace + ":" + path);
			return "tex:" + path;
		}

		@Override
		public void freeTexture(Object texture) {
			freed.add(texture);
		}

		@Override
		public String biome() {
			biomeAsked++;
			return biome;
		}

		String biomeName;

		@Override
		public String biomeName() {
			return biomeName;
		}

		@Override
		public void warn(String message) {
			warnings.add(message);
		}
	}

	@BeforeEach
	void reset() {
		CustomSky.invalidate();
	}

	@Test
	void aWorldWithoutSkiesCostsNothing() {
		Pack pack = new Pack();
		assertNull(CustomSky.frame(pack, 0, 1000, 0f, 0f, 0f, 64));
		assertNull(CustomSky.frame(pack, 0, 1001, 0f, 0f, 0f, 64));
		assertEquals(0, CustomSky.loadedLayers());
		assertTrue(pack.warnings.isEmpty());
		assertEquals(0, pack.biomeAsked);
		// Once read, the game's side is told so before it gathers anything for a frame.
		assertTrue(CustomSky.idle(0));
		CustomSky.invalidate();
		assertTrue(!CustomSky.idle(0));
	}

	@Test
	void layersLoadInNumberOrderAndBadOnesAreSkippedWithOneLine() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "source=./day.png\nblend=replace\n")
				.file("optifine/sky/world0/day.png", "png")
				.file("optifine/sky/world0/sky2.properties", "blend=nonsense\n")
				.file("optifine/sky/world0/sky3.properties", "source=./missing.png\n")
				.file("optifine/sky/world0/sky4.properties", "source=./corrupt.png\n")
				.file("optifine/sky/world0/corrupt.png", "not a png")
				.file("optifine/sky/world0/sky5.properties", "speed=\\u00zz\n")
				// Its own name is the default picture.
				.file("optifine/sky/world0/sky12.properties", "blend=add\nspeed=2\n")
				.file("optifine/sky/world0/sky12.png", "png")
				// Too far from the last number to be found.
				.file("optifine/sky/world0/sky400.properties", "")
				.file("optifine/sky/world0/sky400.png", "png");
		SkyLayer[] layers = CustomSky.frame(pack, 0, 1000, 0.25f, 0f, 0f, 64);
		assertNotNull(layers);
		assertEquals(2, layers.length);
		assertEquals(SkyBlend.REPLACE, layers[0].blend);
		assertEquals("tex:optifine/sky/world0/day.png", layers[0].texture);
		assertEquals("tex:optifine/sky/world0/sky12.png", layers[1].texture);
		assertEquals(4, pack.warnings.size(), pack.warnings.toString());
		assertTrue(pack.warnings.get(0).contains("sky2.properties") && pack.warnings.get(0).contains("unknown blend"), pack.warnings.get(0));
		assertTrue(pack.warnings.get(1).contains("sky3.properties") && pack.warnings.get(1).contains("missing"), pack.warnings.get(1));
		assertTrue(pack.warnings.get(2).contains("sky4.properties"), pack.warnings.get(2));
		assertTrue(pack.warnings.get(3).contains("sky5.properties"), pack.warnings.get(3));
		// Later frames don't read or warn again.
		int reads = pack.loaded.size();
		for (int i = 0; i < 50; i++) {
			CustomSky.frame(pack, 0, 1000 + i, 0.25f, 0f, 0f, 64);
		}
		assertEquals(reads, pack.loaded.size());
		assertEquals(4, pack.warnings.size());
		assertEquals(1f, layers[0].brightness);
		assertEquals(1f, layers[0].alpha);
	}

	@Test
	void aBrokenPackDoesNotStopTheGame() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "source=./explodes.png\n")
				.file("optifine/sky/world0/sky2.properties", "")
				.file("optifine/sky/world0/sky2.png", "png");
		SkyLayer[] layers = CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64);
		assertNotNull(layers);
		assertEquals(1, layers.length);
		assertEquals(1, pack.warnings.size());
	}

	@Test
	void eachWorldHasItsOwnFolderAndMcpatcherIsTheFallback() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "").file("optifine/sky/world0/sky1.png", "png")
				.file("optifine/sky/world1/sky1.properties", "").file("optifine/sky/world1/sky1.png", "png")
				.file("optifine/sky/world1/sky2.properties", "").file("optifine/sky/world1/sky2.png", "png")
				.file("mcpatcher/sky/world-1/sky1.properties", "source=~/sky/shared.png").file("mcpatcher/sky/shared.png", "png")
				// Hidden by the OptiFine folder of the same world.
				.file("mcpatcher/sky/world0/sky7.properties", "").file("mcpatcher/sky/world0/sky7.png", "png");
		assertEquals(1, CustomSky.frame(pack, CustomSky.OVERWORLD, 0, 0f, 0f, 0f, 64).length);
		assertEquals(2, CustomSky.frame(pack, CustomSky.END, 0, 0f, 0f, 0f, 64).length);
		SkyLayer[] nether = CustomSky.frame(pack, CustomSky.NETHER, 0, 0f, 0f, 0f, 64);
		assertEquals(1, nether.length);
		assertEquals("tex:mcpatcher/sky/shared.png", nether[0].texture);
		assertNull(CustomSky.frame(pack, 7, 0, 0f, 0f, 0f, 64));
	}

	@Test
	void theOldFlatMcpatcherLayoutIsTheOverworld() {
		Pack pack = new Pack().file("mcpatcher/sky/sky1.properties", "").file("mcpatcher/sky/sky1.png", "png");
		assertEquals(1, CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64).length);
		assertNull(CustomSky.frame(pack, 1, 0, 0f, 0f, 0f, 64));
	}

	@Test
	void reloadingFreesThePicturesAndReadsAgain() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "").file("optifine/sky/world0/sky1.png", "png")
				.file("optifine/sky/world0/sky2.properties", "source=sky1.png");
		SkyLayer[] before = CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64);
		assertEquals(2, before.length);
		// One picture shared by both layers.
		assertSame(before[0].texture, before[1].texture);
		assertEquals(1, pack.loaded.size());
		pack.files.remove("minecraft:optifine/sky/world0/sky2.properties");
		CustomSky.invalidate();
		SkyLayer[] after = CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64);
		assertEquals(1, after.length);
		assertEquals(Arrays.asList((Object) "tex:optifine/sky/world0/sky1.png"), pack.freed);
		assertEquals(2, pack.loaded.size());
	}

	@Test
	void fadesWeatherAndTurnAreWorkedOutEachFrame() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "startFadeIn=18:00\nendFadeIn=19:00\nendFadeOut=6:00\nblend=screen\nspeed=1\n")
				.file("optifine/sky/world0/sky1.png", "png")
				.file("optifine/sky/world0/sky2.properties", "weather=rain\nrotate=false\n")
				.file("optifine/sky/world0/sky2.png", "png");
		// Noon, clear: nothing at all.
		assertNull(CustomSky.frame(pack, 0, 6000, 0f, 0f, 0f, 64));
		// Half faded in at 18:30.
		SkyLayer[] layers = CustomSky.frame(pack, 0, 12500, 0.5f, 0f, 0f, 64);
		assertEquals(0.5f, layers[0].brightness, 1e-6f);
		assertEquals(0.5f, layers[0].red, 1e-6f);
		assertEquals(1f, layers[0].alpha);
		assertEquals(0f, layers[1].brightness);
		// The model turns the sky a quarter round first (as the game does before the sun), then by the sun's angle.
		float[] expected = new float[16];
		float[] tmp = new float[32];
		SkyMath.identity(expected);
		SkyMath.rotate(expected, -90f, 0f, 1f, 0f, tmp);
		SkyMath.rotate(expected, 180f, 1f, 0f, 0f, tmp);
		for (int i = 0; i < 16; i++) {
			assertEquals(expected[i], layers[0].model[i], 1e-5f);
		}
		// Rain at noon: only the rain layer, as strong as the rain.
		layers = CustomSky.frame(pack, 0, 6000, 0f, 0.4f, 0f, 64);
		assertEquals(0f, layers[0].brightness);
		assertEquals(0.4f, layers[1].brightness, 1e-6f);
		assertEquals(0.4f, layers[1].alpha, 1e-6f);
		assertEquals(1f, layers[1].red);
	}

	@Test
	void placedLayersFollowBiomeAndHeight() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "biomes=desert\ntransition=0\n")
				.file("optifine/sky/world0/sky1.png", "png")
				.file("optifine/sky/world0/sky2.properties", "heights=100-\ntransition=0\n")
				.file("optifine/sky/world0/sky2.png", "png");
		pack.biome = "minecraft:plains";
		assertNull(CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64));
		assertEquals(1, pack.biomeAsked);
		// The biome isn't asked for every frame.
		CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64);
		assertEquals(1, pack.biomeAsked);
		SkyLayer[] layers = CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 120);
		assertNotNull(layers);
		assertEquals(0f, layers[0].brightness);
		assertTrue(layers[1].brightness > 0f);
	}

	@Test
	void aBiomeIsMatchedByItsIdOrItsOldName() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "biomes=IcePlains\ntransition=0\n")
				.file("optifine/sky/world0/sky1.png", "png")
				.file("optifine/sky/world0/sky2.properties", "biomes=terralith:alps\ntransition=0\n")
				.file("optifine/sky/world0/sky2.png", "png")
				.file("optifine/sky/world0/sky3.properties", "biomes=alps\ntransition=0\n")
				.file("optifine/sky/world0/sky3.png", "png");
		// 1.12.2: the id is "ice_flats", the name is "Ice Plains", which packs list as IcePlains.
		pack.biome = "minecraft:ice_flats";
		pack.biomeName = "Ice Plains";
		SkyLayer[] layers = CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64);
		assertNotNull(layers);
		assertTrue(layers[0].brightness > 0f);
		assertEquals(0f, layers[1].brightness);
		// A mod's biome goes by its id, namespace and all; its bare name is the game's own biome of that name.
		CustomSky.invalidate();
		pack.biome = "terralith:alps";
		pack.biomeName = "Alps";
		layers = CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64);
		assertNotNull(layers);
		assertEquals(0f, layers[0].brightness);
		assertTrue(layers[1].brightness > 0f);
		assertEquals(0f, layers[2].brightness);
	}

	@Test
	void turningItOffOrReloadingFreesThePicturesAtOnce() throws Exception {
		Pack pack = new Pack().file("optifine/sky/world0/sky1.properties", "").file("optifine/sky/world0/sky1.png", "png");
		assertNotNull(CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64));
		assertEquals(1, CustomSky.loadedLayers());
		pack.freed.clear();
		// A reload heard off the render thread frees nothing there...
		Thread other = new Thread(CustomSky::invalidate);
		other.start();
		other.join();
		assertTrue(pack.freed.isEmpty());
		assertEquals(1, CustomSky.loadedLayers());
		// ...and one on it frees at once, with no frame drawn in between (the feature may be off, or no world open).
		CustomSky.invalidate();
		assertEquals(Arrays.asList((Object) "tex:optifine/sky/world0/sky1.png"), pack.freed);
		assertEquals(0, CustomSky.loadedLayers());

		java.lang.reflect.Field field = com.arcticlauncher.client.ArcticClient.class.getDeclaredField("config");
		field.setAccessible(true);
		Object before = field.get(null);
		com.arcticlauncher.client.config.ClientConfig config = new com.arcticlauncher.client.config.ClientConfig();
		field.set(null, config);
		try {
			assertNotNull(CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64));
			pack.freed.clear();
			// Off: the next look at it lets go of everything, though nothing is drawn any more.
			config.customSky = false;
			assertTrue(CustomSky.idle(0));
			assertEquals(1, pack.freed.size());
			assertEquals(0, CustomSky.loadedLayers());
			assertNull(CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64));
			assertEquals(1, pack.freed.size());
			// A reload while off has nothing left to free, and turning it on reads the packs again.
			CustomSky.invalidate();
			config.customSky = true;
			assertNotNull(CustomSky.frame(pack, 0, 0, 0f, 0f, 0f, 64));
			assertEquals(3, pack.loaded.size());
			// The switch itself frees (no frame needed).
			pack.freed.clear();
			CustomSky.invalidate();
			assertEquals(1, pack.freed.size());
		} finally {
			field.set(null, before);
		}
	}

	@Test
	void sourcesResolveLikeOptifine() {
		assertEquals(Arrays.asList("minecraft:optifine/sky/world0/sky3.png"), CustomSky.candidates(null, "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:optifine/sky/world0/a.png"), CustomSky.candidates("./a.png", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:optifine/sky/world0/a.png"), CustomSky.candidates("./a", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:optifine/sky/world0/a.png", "minecraft:a.png"), CustomSky.candidates("a.png", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:optifine/sky/world0/textures/a.png", "minecraft:textures/a.png"),
				CustomSky.candidates("textures/a.png", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:optifine/sky/stars.png"), CustomSky.candidates("~/sky/stars.png", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:mcpatcher/sky/stars.png"), CustomSky.candidates("/~/sky/stars.png", "mcpatcher", "mcpatcher/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:textures/environment/sun.png"),
				CustomSky.candidates("/assets/minecraft/textures/environment/sun.png", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("other:sky/a.png"), CustomSky.candidates("assets/other/sky/a.png", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("other:sky/a.png"), CustomSky.candidates("other:sky/a.png", "optifine", "optifine/sky/world0", "sky3"));
		assertEquals(Arrays.asList("minecraft:optifine/sky/shared/a.png"), CustomSky.candidates("./../shared/a.png", "optifine", "optifine/sky/world0", "sky3"));
		// Names the game refuses (capitals, spaces) and paths out of the pack give nothing rather than a crash.
		assertTrue(CustomSky.candidates("./My Sky.png", "optifine", "optifine/sky/world0", "sky3").isEmpty());
		assertTrue(CustomSky.candidates("./../../../../../a.png", "optifine", "optifine/sky/world0", "sky3").isEmpty());
		assertTrue(CustomSky.candidates("assets/", "optifine", "optifine/sky/world0", "sky3").isEmpty());
	}

	@Test
	void picturesTooLargeAreRefusedFromTheirHeaderAlone() {
		Pack pack = new Pack()
				.file("optifine/sky/world0/sky1.properties", "source=./huge.png\n").picture("optifine/sky/world0/huge.png", 60000, 60000)
				// Within every single limit but one: too many pixels in all.
				.file("optifine/sky/world0/sky2.properties", "source=./wide.png\n").picture("optifine/sky/world0/wide.png", 16384, 16384)
				.file("optifine/sky/world0/sky3.properties", "source=./card.png\n").picture("optifine/sky/world0/card.png", 8193, 16)
				// Sizes past two thousand million read as negative.
				.file("optifine/sky/world0/sky4.properties", "source=./wrapped.png\n").picture("optifine/sky/world0/wrapped.png", -16, 16)
				.file("optifine/sky/world0/sky5.properties", "source=./empty.png\n").picture("optifine/sky/world0/empty.png", 0, 16)
				.file("optifine/sky/world0/sky6.properties", "source=./short.png\n").file("optifine/sky/world0/short.png", "\u0089PNG")
				.file("optifine/sky/world0/sky7.properties", "source=./largest.png\n").picture("optifine/sky/world0/largest.png", 8192, 8192)
				.file("optifine/sky/world0/sky8.properties", "source=./fine.png\n").picture("optifine/sky/world0/fine.png", 3072, 2048);
		SkyLayer[] layers = CustomSky.frame(pack, 0, 1000, 0f, 0f, 0f, 64);
		assertNotNull(layers);
		assertEquals(2, layers.length);
		// Nothing but the two good ones was ever handed to the game to decode.
		assertEquals(Arrays.asList("minecraft:optifine/sky/world0/largest.png", "minecraft:optifine/sky/world0/fine.png"), pack.loaded);
		assertEquals(6, pack.warnings.size(), pack.warnings.toString());
		assertTrue(pack.warnings.get(0).contains("sky1.properties") && pack.warnings.get(0).contains("60000x60000")
				&& pack.warnings.get(0).contains("too large"), pack.warnings.get(0));
		assertTrue(pack.warnings.get(1).contains("16384x16384") && pack.warnings.get(1).contains("too large"), pack.warnings.get(1));
		assertTrue(pack.warnings.get(2).contains("8193x16") && pack.warnings.get(2).contains("graphics card"), pack.warnings.get(2));
		assertTrue(pack.warnings.get(3).contains("sky4.properties") && pack.warnings.get(3).contains("impossible"), pack.warnings.get(3));
		assertTrue(pack.warnings.get(4).contains("sky5.properties") && pack.warnings.get(4).contains("no size"), pack.warnings.get(4));
		assertTrue(pack.warnings.get(5).contains("sky6.properties") && pack.warnings.get(5).contains("not a picture"), pack.warnings.get(5));
	}

	@Test
	void aPictureSizeIsReadFromThePngHeader() throws IOException {
		Pack pack = new Pack().picture("a.png", 3072, 2048).file("b.png", "GIF89a, not a PNG at all, whatever its name says");
		int[] size = SkyPicture.size(pack.open("minecraft", "a.png"));
		assertEquals(3072, size[0]);
		assertEquals(2048, size[1]);
		assertNull(SkyPicture.size(pack.open("minecraft", "b.png")));
		assertNull(SkyPicture.size(new ByteArrayInputStream(new byte[0])));
		assertNotNull(SkyPicture.refusal(12288, 8192, 8192));
		assertNull(SkyPicture.refusal(12288, 8192, 16384));
		assertNull(SkyPicture.refusal(12288, 8192, 0));
		assertNotNull(SkyPicture.refusal(12289, 8192, 16384));
		assertNotNull(SkyPicture.refusal(16385, 1, 0));
		assertNotNull(SkyPicture.refusal(4096, 4096, 2048));
	}
}
