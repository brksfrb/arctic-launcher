package com.arcticlauncher.client.ctm;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GlassTilesTest {
	@org.junit.jupiter.api.Test void bottlesAndPaneEdgesAreNotGlassFaces() {
		org.junit.jupiter.api.Assertions.assertFalse(GlassTiles.glass("minecraft:item/glass_bottle"));
		org.junit.jupiter.api.Assertions.assertFalse(GlassTiles.glass("minecraft:blocks/glass_pane_top"));
		org.junit.jupiter.api.Assertions.assertTrue(GlassTiles.glass("minecraft:blocks/glass_silver"));
		org.junit.jupiter.api.Assertions.assertTrue(GlassTiles.glass("minecraft:block/blue_stained_glass"));
	}

	@Test void tileRangesAreBoundedAndCannotOverflow() {
		for (String range : Arrays.asList("2147483647-2147483647", "0-2147483647", "4097-4097", "5-4"))
			assertThrows(IllegalArgumentException.class, () -> GlassPacks.expand(range));
		assertEquals(Arrays.asList("4095", "4096"), GlassPacks.expand("4095-4096"));
		assertEquals(4097, GlassPacks.expand("0-4096").size());
	}

	@Test void onlyNeighboursInAnotherChunkColumnCrossABorder() {
		// Inside a chunk nothing crosses, whatever the offset.
		for (int x : new int[]{1, 8, 14, -2, -15, 17}) for (int z : new int[]{1, 8, 14, -2, -15, 17})
			for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) assertFalse(GlassTiles.crossesChunk(x, z, dx, dz), x + "," + z + " " + dx + "," + dz);
		// The last and first block of a chunk, on both sides of zero: only the outward offsets cross.
		for (int edge : new int[]{15, 31, -1, -17}) {
			assertTrue(GlassTiles.crossesChunk(edge, 5, 1, 0));
			assertFalse(GlassTiles.crossesChunk(edge, 5, -1, 0));
			assertFalse(GlassTiles.crossesChunk(edge, 5, 0, 1));
			assertTrue(GlassTiles.crossesChunk(5, edge, 0, 1));
			assertFalse(GlassTiles.crossesChunk(5, edge, 0, -1));
		}
		for (int edge : new int[]{0, 16, -16, -32}) {
			assertTrue(GlassTiles.crossesChunk(edge, 5, -1, 0));
			assertFalse(GlassTiles.crossesChunk(edge, 5, 1, 0));
			assertTrue(GlassTiles.crossesChunk(5, edge, 0, -1));
			assertFalse(GlassTiles.crossesChunk(5, edge, 0, 1));
		}
		// A corner block: the diagonal neighbour is in a third chunk, and a diagonal along one border crosses too.
		assertTrue(GlassTiles.crossesChunk(15, 15, 1, 1));
		assertTrue(GlassTiles.crossesChunk(15, 8, 1, -1));
		assertTrue(GlassTiles.crossesChunk(-16, -16, -1, -1));
		assertFalse(GlassTiles.crossesChunk(15, 15, -1, -1));
		// The block itself never does.
		assertFalse(GlassTiles.crossesChunk(15, 0, 0, 0));
	}

	@Test void all256NeighbourPatternsReduceTo47DistinctTiles() {
		Set<Integer> distinct = new HashSet<>();
		for (int mask = 0; mask < 256; mask++) {
			int tile = GlassTiles.index(mask);
			assertTrue(tile >= 0 && tile < 47);
			assertEquals(GlassTiles.normalize(mask), GlassTiles.normalize(GlassTiles.mask(tile)));
			distinct.add(tile);
		}
		assertEquals(47, distinct.size());
		assertEquals(0, GlassTiles.index(0));
		assertEquals(26, GlassTiles.index(255));
	}

	@Test void paneVariantBankUsesTheSameTopologiesForSynthesis() {
		int[] source = framed(16, 1);
		for (int tile = 0; tile < GlassTiles.COUNT; tile++)
			assertArrayEquals(GlassTiles.generate(source, 16, 16, 16, 16, tile),
					GlassTiles.generate(source, 16, 16, 16, 16, tile + GlassTiles.COUNT));
	}

	@Test void diagonalOnlyConnectionsCannotRemoveAnyBorder() {
		assertEquals(0, GlassTiles.index(0xaa));
		assertEquals(GlassTiles.index(1), GlassTiles.index(1 | 0xaa));
	}

	@Test void removesOnlyConnectedEdgesAndPreservesInteriorArtwork() {
		int[] source = framed(16, 1);
		source[7 * 16 + 7] = 0x80aabbcc;
		int[] left = GlassTiles.generate(source, 16, 16, 16, 16, GlassTiles.index(1));
		assertEquals(0, left[8 * 16]);
		assertEquals(0xffffffff, left[8 * 16 + 15]);
		assertEquals(0xffffffff, left[0]);
		assertEquals(0x80aabbcc, left[7 * 16 + 7]);
		assertArrayEquals(source, GlassTiles.generate(source, 16, 16, 16, 16, 0));
	}

	@Test void diagonalControlsConcaveCorners() {
		int[] source = framed(16, 1);
		int[] corner = GlassTiles.generate(source, 16, 16, 16, 16, GlassTiles.index(1 | 64));
		assertEquals(0xffffffff, corner[0]);
		assertEquals(0, corner[8]);
		assertEquals(0, corner[8 * 16]);
		int[] joined = GlassTiles.generate(source, 16, 16, 16, 16, GlassTiles.index(1 | 64 | 128));
		assertEquals(0, joined[0]);
	}

	@Test void detectsScaledBordersAndProcessesEveryAnimationFrame() {
		int[] frame = framed(64, 4);
		int[] animation = new int[frame.length * 2];
		System.arraycopy(frame, 0, animation, 0, frame.length);
		System.arraycopy(frame, 0, animation, frame.length, frame.length);
		int[] all = GlassTiles.generate(animation, 64, 128, 64, 64, GlassTiles.index(255));
		assertEquals(0, all[32 * 64 + 2]);
		assertEquals(0, all[96 * 64 + 2]);
		assertEquals(0, all[0]);
		assertEquals(0xffffffff, animation[0]);
	}

	@Test void borderlessTintedGlassKeepsItsOpacity() {
		int[] tinted = new int[256]; Arrays.fill(tinted, 0xa0403050);
		assertArrayEquals(tinted, GlassTiles.generate(tinted, 16, 16, 16, 16, 26));
	}

	@Test void variantNamesRoundTripAcrossTextureLayouts() {
		for (String name : new String[]{"minecraft:blocks/glass_red", "minecraft:block/red_stained_glass", "minecraft:block/tinted_glass"}) for (int i = 0; i < GlassTiles.VARIANTS; i++) {
			String variant = GlassTiles.variant(name, i);
			assertEquals(name, GlassTiles.original(variant));
			assertEquals(i, GlassTiles.tile(variant));
		}
		assertFalse(GlassTiles.glass("minecraft:block/glass_pane_top"));
		assertFalse(GlassTiles.glass("example:block/glass"));
	}

	@Test void packFullMethodTilesOverrideSynthesisIncludingLegacyMetadata() throws Exception {
		Map<String, byte[]> resources = new HashMap<>();
		String properties = "minecraft:optifine/ctm/glass/red.properties";
		resources.put(properties, "method=ctm\nmatchBlocks=95:14\ntiles=0-46\n".getBytes(StandardCharsets.ISO_8859_1));
		for (int i = 0; i < 47; i++) {
			BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
			image.setRGB(0, 0, 0xff000000 | i);
			ByteArrayOutputStream png = new ByteArrayOutputStream(); ImageIO.write(image, "png", png);
			resources.put("minecraft:optifine/ctm/glass/" + i + ".png", png.toByteArray());
		}
		GlassPacks.Resources access = new GlassPacks.Resources() {
			@Override public java.util.Collection<String> properties() { return Arrays.asList(properties); }
			@Override public InputStream open(String name) throws java.io.IOException {
				byte[] data = resources.get(name);
				if (data == null) throw new java.io.FileNotFoundException(name);
				return new ByteArrayInputStream(data);
			}
		};
		GlassPacks packs = GlassPacks.load(access);
		int red = GlassTiles.bank("minecraft:red_stained_glass", 0) * GlassTiles.COUNT;
		assertEquals(0xff00001a, packs.tile("minecraft:block/red_stained_glass", red + 26).getRGB(0, 0));
		assertEquals(0xff000000, packs.tile("minecraft:blocks/glass_red", red).getRGB(0, 0));
		assertNull(packs.tile("minecraft:block/blue_stained_glass", GlassTiles.bank("minecraft:blue_stained_glass", 0) * 47 + 26));
		resources.remove("minecraft:optifine/ctm/glass/46.png");
		assertNull(GlassPacks.load(access).tile("minecraft:block/red_stained_glass", red + 26));
		assertEquals("minecraft:light_gray_stained_glass", GlassPacks.canonical("blocks/glass_silver"));
	}

	private static GlassPacks rules(String... selectors) throws Exception {
		Map<String, byte[]> resources = new java.util.LinkedHashMap<>();
		java.util.List<String> paths = new java.util.ArrayList<>();
		for (int i = 0; i < selectors.length; i++) {
			String base = "minecraft:optifine/ctm/r" + i + "/";
			paths.add(base + "rule.properties");
			resources.put(base + "rule.properties", ("tiles=0-46\n" + selectors[i] + "\n").getBytes(StandardCharsets.ISO_8859_1));
			BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
			image.setRGB(0, 0, 0xff000000 | i);
			ByteArrayOutputStream png = new ByteArrayOutputStream(); ImageIO.write(image, "png", png);
			for (int tile = 0; tile < 47; tile++) resources.put(base + tile + ".png", png.toByteArray());
		}
		return GlassPacks.load(new GlassPacks.Resources() {
			@Override public java.util.Collection<String> properties() { return paths; }
			@Override public InputStream open(String name) throws java.io.IOException {
				if (name.contains("BAD")) throw new RuntimeException("Minecraft identifier exception");
				if (!resources.containsKey(name)) throw new java.io.FileNotFoundException(name);
				return new ByteArrayInputStream(resources.get(name));
			}
		});
	}

	@Test void explicitNamespacesCannotSelectVanillaGlass() throws Exception {
		for (String selector : Arrays.asList("matchBlocks=example:glass", "matchBlocks=example:red_stained_glass_pane")) {
			GlassPacks packs = rules(selector);
			for (String sprite : Arrays.asList("minecraft:block/glass", "minecraft:block/red_stained_glass", "example:block/red_stained_glass")) {
				assertNull(packs.tile(sprite, 0), selector);
				assertNull(packs.tile(sprite, 47), selector);
			}
		}
		assertEquals("example:red_stained_glass", GlassPacks.canonical("example:block/red_stained_glass"));
		assertNotNull(rules("matchTiles=minecraft:block/red_stained_glass").tile("minecraft:block/red_stained_glass", 0));
	}

	@Test void blockAndPaneSelectorsRemainIndependentIncludingLegacyIds() throws Exception {
		for (String[] pair : new String[][]{{"glass", "glass_pane"}, {"20", "102"}, {"minecraft:red_stained_glass", "minecraft:red_stained_glass_pane"}, {"95:14", "160:14"}, {"stained_glass:14", "stained_glass_pane:14"}}) {
			String sprite = pair[0].equals("glass") || pair[0].equals("20") ? "minecraft:block/glass" : "minecraft:block/red_stained_glass";
			int bank = GlassTiles.bank(GlassPacks.canonical(sprite), 0) * 47;
			assertNull(rules("matchBlocks=" + pair[0]).tile(sprite, bank + 47));
			assertNull(rules("matchBlocks=" + pair[1]).tile(sprite, bank));
			for (boolean reverse : new boolean[]{false, true}) {
				GlassPacks packs = rules("matchBlocks=" + pair[reverse ? 1 : 0], "matchBlocks=" + pair[reverse ? 0 : 1]);
				assertEquals(0xff000000 | (reverse ? 1 : 0), packs.tile(sprite, bank).getRGB(0, 0));
				assertEquals(0xff000000 | (reverse ? 0 : 1), packs.tile(sprite, bank + 47).getRGB(0, 0));
			}
		}
		GlassPacks texture = rules("matchTiles=blocks/glass_red");
		assertNotNull(texture.tile("minecraft:block/red_stained_glass", 0));
		assertNotNull(texture.tile("minecraft:block/red_stained_glass", 47));
	}

	@Test void combinedSelectorsRequireBothRestrictions() throws Exception {
		for (String block : Arrays.asList("example:glass", "glass_pane", "glass", "102", "20")) {
			GlassPacks packs = rules("matchBlocks=" + block + "\nmatchTiles=glass");
			boolean pane = block.equals("glass_pane") || block.equals("102");
			assertEquals(block.equals("glass") || block.equals("20"), packs.tile("minecraft:block/glass", 0) != null, block);
			assertEquals(pane, packs.tile("minecraft:block/glass", 47) != null, block);
		}
		GlassPacks mismatch = rules("matchBlocks=red_stained_glass\nmatchTiles=glass");
		assertNull(mismatch.tile("minecraft:block/glass", 0));
		assertNull(mismatch.tile("minecraft:block/red_stained_glass", 0));
	}

	@Test void combinedSelectorsRetainRenderedBlockIdentity() throws Exception {
		GlassPacks packs = rules("matchBlocks=glass\nmatchTiles=glass");
		int red = GlassTiles.bank("minecraft:red_stained_glass", 0) * GlassTiles.COUNT;
		assertNull(packs.tile("minecraft:block/glass", red));
		assertNotNull(packs.tile("minecraft:block/glass", 0));
		GlassPacks custom = rules("matchBlocks=red_stained_glass\nmatchTiles=example:custom/window");
		assertNotNull(custom.tile("example:custom/window", red));
		assertNull(custom.tile("example:custom/window", 0));
		assertNull(custom.tile("minecraft:block/glass", red));
		assertTrue(custom.acceptsSprite("example:custom/window"));
		assertEquals(GlassTiles.bank("minecraft:red_stained_glass", 0), GlassTiles.bank("minecraft:stained_glass", 14));
	}

	@Test void blockBanksShareOnlyEquivalentAtlasPixelsAndKeepRulePriority() throws Exception {
		String sprite = "minecraft:block/glass";
		int red = GlassTiles.bank("minecraft:red_stained_glass", 0);
		assertEquals(0, GlassPacks.EMPTY.variantBanks(sprite)[red]);
		GlassPacks packs = rules("matchTiles=glass", "matchBlocks=red_stained_glass\nmatchTiles=glass");
		assertEquals(0xff000000, packs.tile(sprite, red * GlassTiles.COUNT).getRGB(0, 0));
		assertEquals(0, packs.variantBanks(sprite)[red]);
		GlassPacks distinct = rules("matchBlocks=red_stained_glass\nmatchTiles=glass");
		assertEquals(red, distinct.variantBanks(sprite)[red]);
		assertEquals(0, distinct.variantBanks(sprite)[1]);
		assertArrayEquals(new int[]{0, red * GlassTiles.COUNT}, distinct.atlasTiles(sprite, 1).toArray());
		assertEquals(2 * GlassTiles.COUNT, distinct.atlasTiles(sprite, GlassTiles.COUNT).count());
	}

	@Test void invalidTileIdentifierFallsBackAndContinuesReload() throws Exception {
		assertThrows(IllegalArgumentException.class, () -> GlassPacks.resolve("minecraft:optifine/ctm/rule.properties", "BAD"));
		GlassPacks packs = rules("matchBlocks=glass\ntiles=BAD 1-46", "matchBlocks=glass");
		assertEquals(0xff000001, packs.tile("minecraft:block/glass", 0).getRGB(0, 0));
	}

	@Test void explicitTexturePathsCannotAliasVanillaGlass() throws Exception {
		for (String texture : Arrays.asList("minecraft:optifine/ctm/custom/glass", "mcpatcher/ctm/glass", "custom/glass", "textures/custom/glass.png")) {
			GlassPacks packs = rules("matchTiles=" + texture);
			assertNull(packs.tile("minecraft:block/glass", 0), texture);
			assertNull(packs.tile("minecraft:block/glass", 47), texture);
			assertNotEquals("minecraft:glass", GlassPacks.canonical(texture));
		}
		for (String texture : Arrays.asList("glass", "minecraft:block/glass", "blocks/glass", "textures/blocks/glass.png")) {
			GlassPacks packs = rules("matchTiles=" + texture);
			assertNotNull(packs.tile("minecraft:block/glass", 0), texture);
			assertNotNull(packs.tile("minecraft:block/glass", 47), texture);
			assertNull(packs.tile("minecraft:optifine/ctm/custom/glass", 0), texture);
		}
	}

	@Test void uvRotationsAndMirrorsPreserveAll47Topologies() {
		for (int u = 0; u < 4; u++) for (int v = 0; v < 4; v++) if ((u & 1) != (v & 1)) {
			Set<Integer> tiles = new HashSet<>();
			for (int mask = 0; mask < 256; mask++) tiles.add(GlassTiles.index(GlassTiles.orient(mask, u | (v << 2))));
			assertEquals(47, tiles.size());
		}
		assertEquals(1, GlassTiles.orient(1, 6));
		assertEquals(16, GlassTiles.orient(1, 4));
	}

	@Test void compactTilesPreserveOutsideEdgesAndConcaveCorners() {
		BufferedImage[] compact = new BufferedImage[5];
		for (int i = 0; i < 5; i++) {
			compact[i] = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
			for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) compact[i].setRGB(x, y, 0xff000000 | i);
		}
		BufferedImage[] full = GlassPacks.compact(compact, new java.util.Properties());
		assertEquals(0xff000000, full[0].getRGB(0, 0));
		assertEquals(0xff000001, full[26].getRGB(0, 0));
		assertEquals(0xff000003, full[GlassTiles.index(1)].getRGB(0, 0));
		assertEquals(0xff000000, full[GlassTiles.index(1)].getRGB(15, 0));
		assertEquals(0xff000004, full[GlassTiles.index(1 | 64)].getRGB(0, 0));
	}

	@Test void detectsTheLegacyBrokenLineBorderAndColorOnlyPackBorders() {
		int[] legacy = framed(16, 1);
		for (int y : new int[]{6, 10}) legacy[y * 16] = 0;
		for (int y : new int[]{5, 9}) legacy[y * 16 + 8] = 0xffffffff;
		assertEquals(0, GlassTiles.generate(legacy, 16, 16, 16, 16, GlassTiles.index(1))[8 * 16]);
		int[] color = framed(16, 1);
		for (int i = 0; i < color.length; i++) color[i] = color[i] == 0 ? 0x80606060 : 0x80c0c0c0;
		assertEquals(0x80606060, GlassTiles.generate(color, 16, 16, 16, 16, 26)[8 * 16]);
	}

	private static int[] framed(int size, int border) {
		int[] pixels = new int[size * size];
		for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) if (x < border || y < border || x >= size - border || y >= size - border) pixels[y * size + x] = 0xffffffff;
		return pixels;
	}

	private static int[] framed() {
		int[] tile = new int[256];
		for (int i = 0; i < 16; i++) tile[i] = tile[240 + i] = tile[i * 16] = tile[i * 16 + 15] = 0xFFFFFFFF;
		return tile;
	}

	@Test
	void lineLevelZeroIsTheJoinedTileAndFullKeepsEveryBorder() {
		int[] source = framed();
		for (int tile = 0; tile < GlassTiles.COUNT; tile++) {
			assertArrayEquals(GlassTiles.generate(source, 16, 16, 16, 16, tile), GlassTiles.generate(source, 16, 16, 16, 16, tile, 0));
			assertArrayEquals(source, GlassTiles.generate(source, 16, 16, 16, 16, tile, 100));
		}
	}

	@Test
	void lineLevelKeepsThatShareOfASharedBorderGrowingFromTheCorners() {
		int[] source = framed();
		int previous = -1;
		for (int level = 0; level <= 100; level += 5) {
			int[] inner = GlassTiles.generate(source, 16, 16, 16, 16, GlassTiles.index(255), level);
			int left = 0;
			for (int y = 0; y < 16; y++) if (inner[y * 16] != 0) left++;
			assertTrue(left >= previous, "more level never removes border");
			if (level == 0) assertEquals(0, left);
			if (level == 25) { assertEquals(4, left); assertTrue(inner[0] != 0 && inner[16] != 0 && inner[2 * 16] == 0 && inner[15 * 16] != 0); }
			if (level == 50) assertEquals(8, left);
			if (level == 100) assertEquals(16, left);
			for (int i = 0; i < 256; i++) if (inner[i] != 0) assertEquals(source[i], inner[i]);
			previous = left;
		}
	}

	@Test
	void lineLevelLeavesTheOuterFrameOfAClusterAlone() {
		int[] source = framed();
		// Joined to the right only: the left, top and bottom borders are the cluster's frame at every level.
		for (int level = 0; level <= 100; level += 25) {
			int[] tile = GlassTiles.generate(source, 16, 16, 16, 16, GlassTiles.index(16), level);
			for (int i = 0; i < 16; i++) { assertEquals(0xFFFFFFFF, tile[i * 16]); if (i < 15) { assertEquals(0xFFFFFFFF, tile[i]); assertEquals(0xFFFFFFFF, tile[240 + i]); } }
		}
	}

	@Test
	void onlyPlainGlassIsClear() {
		assertTrue(GlassTiles.clear("minecraft:blocks/glass"));
		assertTrue(GlassTiles.clear("minecraft:block/glass"));
		assertFalse(GlassTiles.clear("minecraft:blocks/glass_blue"));
		assertFalse(GlassTiles.clear("minecraft:block/blue_stained_glass"));
		assertFalse(GlassTiles.clear("minecraft:block/tinted_glass"));
		assertFalse(GlassTiles.clear("minecraft:blocks/glass_pane_top"));
	}

	@Test
	void previewIsAFramedWallWhoseStreaksFollowTheLevel() {
		for (int level : new int[]{0, 25, 100}) {
			int[] wall = GlassTiles.preview(3, level);
			// Joined neighbours lose the shared border at every level; the outer frame stays.
			for (int i = 0; i < 48; i++) assertTrue(wall[i] != 0 && wall[i * 48] != 0 && wall[47 * 48 + i] != 0 && wall[i * 48 + 47] != 0);
			for (int y = 1; y < 47; y++) { assertEquals(0, wall[y * 48 + 15]); assertEquals(0, wall[y * 48 + 16]); }
		}
		// Inside the middle block (no frame left on any side) only the streaks differ with the level.
		assertEquals(0, streaks(GlassTiles.preview(3, 0)));
		assertEquals(5, streaks(GlassTiles.preview(3, 100)));
		assertEquals(1, streaks(GlassTiles.preview(3, 25)));
	}

	private static int streaks(int[] wall) {
		int n = 0;
		for (int y = 16; y < 32; y++) for (int x = 16; x < 32; x++) if (wall[y * 48 + x] != 0) n++;
		return n;
	}

	/** The game's own glass.png (alpha, grey): light frame, shaded right and bottom edges, a diagonal streak and a fleck. */
	private static int[] vanillaGlass() {
		int[] t = new int[256];
		for (int i = 0; i < 16; i++) t[i] = t[i * 16] = 0xFFD0D0D0;
		for (int i = 0; i < 16; i++) { t[15 * 16 + i] = 0xFF8B8B8B; t[i * 16 + 15] = 0xFF8B8B8B; }
		t[2 * 16 + 4] = t[3 * 16 + 3] = t[4 * 16 + 2] = t[12 * 16 + 13] = t[13 * 16 + 12] = 0xFFD0D0D0;
		return t;
	}

	@Test
	void clarityFadesTheStreaksOfTheTextureItselfFromVanillaToClear() {
		int[] glass = vanillaGlass();
		assertEquals(5, GlassTiles.marks(glass, 16, 16, 16, 16));
		assertArrayEquals(glass, GlassTiles.clarity(glass, 16, 16, 16, 16, 100));
		int previous = 5;
		for (int level = 100; level >= 0; level -= 5) {
			int[] faded = GlassTiles.clarity(glass, 16, 16, 16, 16, level);
			int marks = GlassTiles.marks(faded, 16, 16, 16, 16);
			assertTrue(marks <= previous, "level " + level);
			previous = marks;
			// Frame untouched at every level.
			for (int i = 0; i < 16; i++) assertEquals(glass[i], faded[i]);
			for (int i = 0; i < 16; i++) assertEquals(glass[15 * 16 + i], faded[15 * 16 + i]);
		}
		int[] clear = GlassTiles.clarity(glass, 16, 16, 16, 16, 0);
		assertEquals(0, GlassTiles.marks(clear, 16, 16, 16, 16));
		for (int y = 1; y < 15; y++) for (int x = 1; x < 15; x++) assertEquals(0, clear[y * 16 + x]);
		assertEquals(1, GlassTiles.marks(GlassTiles.clarity(glass, 16, 16, 16, 16, 25), 16, 16, 16, 16));
		// A lone tile (no neighbours) is the faded texture itself.
		assertArrayEquals(clear, GlassTiles.generate(clear, 16, 16, 16, 16, 0));
	}

	@Test
	void clarityTreatsEveryAnimationFrameAndLeavesFramelessArtAlone() {
		int[] strip = new int[16 * 32];
		System.arraycopy(vanillaGlass(), 0, strip, 0, 256);
		System.arraycopy(vanillaGlass(), 0, strip, 256, 256);
		int[] clear = GlassTiles.clarity(strip, 16, 32, 16, 16, 0);
		assertEquals(0, GlassTiles.marks(clear, 16, 32, 16, 16));
		for (int i = 0; i < 15; i++) assertEquals(0xFFD0D0D0, clear[256 + i]);
		int[] noisy = new int[256];
		for (int i = 0; i < 256; i++) noisy[i] = 0x80000000 | (i * 2654435) & 0xFFFFFF;
		assertArrayEquals(noisy, GlassTiles.clarity(noisy, 16, 16, 16, 16, 0));
		int[] plain = new int[256];
		assertArrayEquals(plain, GlassTiles.clarity(plain, 16, 16, 16, 16, 0));
	}

	@Test
	void aChangedLineLevelIsAppliedOnceAfterItRests() {
		GlassLines.reset();
		assertFalse(GlassLines.due(25));
		for (int i = 0; i < 100; i++) assertFalse(GlassLines.due(25));
		// Dragging: every new value starts the wait again.
		for (int level = 30; level <= 60; level += 5) assertFalse(GlassLines.due(level));
		for (int i = 0; i < GlassLines.REST - 1; i++) assertFalse(GlassLines.due(60));
		assertTrue(GlassLines.due(60));
		assertEquals(60, GlassLines.stitched());
		for (int i = 0; i < 100; i++) assertFalse(GlassLines.due(60));
		// Back to where it was before it rested: nothing to do.
		assertFalse(GlassLines.due(40));
		for (int i = 0; i < 100; i++) assertFalse(GlassLines.due(60));
		GlassLines.reset();
	}

	@Test
	void noReloadWhereOurGlassIsNotInUseAndItCatchesUpWhenAvailable() {
		GlassLines.reset();
		assertFalse(GlassLines.due(25, true));
		for (int i = 0; i < 100; i++) assertFalse(GlassLines.due(80, false));
		assertEquals(25, GlassLines.stitched());
		for (int i = 0; i < GlassLines.REST; i++) assertFalse(GlassLines.due(80, true));
		assertTrue(GlassLines.due(80, true));
		assertEquals(80, GlassLines.stitched());
		GlassLines.reset();
	}
}
