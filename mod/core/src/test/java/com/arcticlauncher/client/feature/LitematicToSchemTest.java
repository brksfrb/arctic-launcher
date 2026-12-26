package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.feature.LitematicToSchem.*;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class LitematicToSchemTest {
	@Test
	void convertsNegativeSizeRegionWithPropertiesAndTileEntities() throws Exception {
		CompoundTag root = new CompoundTag();
		root.entries.put("MinecraftDataVersion", new IntTag(3953));
		root.entries.put("Version", new IntTag(6));

		CompoundTag region = new CompoundTag();
		CompoundTag pos = new CompoundTag();
		pos.entries.put("x", new IntTag(10));
		pos.entries.put("y", new IntTag(64));
		pos.entries.put("z", new IntTag(20));
		region.entries.put("Position", pos);

		// Negative X size (-2): covers x=9..10 (width=2), y=64..65 (height=2), z=20 (length=1) -> 4 blocks
		CompoundTag size = new CompoundTag();
		size.entries.put("x", new IntTag(-2));
		size.entries.put("y", new IntTag(2));
		size.entries.put("z", new IntTag(1));
		region.entries.put("Size", size);

		CompoundTag air = new CompoundTag();
		air.entries.put("Name", new StringTag("minecraft:air"));

		CompoundTag stairs = new CompoundTag();
		stairs.entries.put("Name", new StringTag("minecraft:oak_stairs"));
		CompoundTag props = new CompoundTag();
		props.entries.put("half", new StringTag("bottom"));
		props.entries.put("facing", new StringTag("north"));
		stairs.entries.put("Properties", props);

		CompoundTag chest = new CompoundTag();
		chest.entries.put("Name", new StringTag("minecraft:chest"));

		region.entries.put("BlockStatePalette", new ListTag(10, Arrays.asList(air, stairs, chest)));
		// 3 palette entries -> 2 bits per entry: [1, 2, 0, 1] -> bits: 01 | 10<<2 | 00<<4 | 01<<6 = 0b01_00_10_01 = 73
		region.entries.put("BlockStates", new LongArrayTag(new long[] { 0b01_00_10_01L }));

		CompoundTag te = new CompoundTag();
		te.entries.put("x", new IntTag(1));
		te.entries.put("y", new IntTag(0));
		te.entries.put("z", new IntTag(0));
		te.entries.put("id", new StringTag("minecraft:chest"));
		te.entries.put("CustomName", new StringTag("\"Loot\""));
		region.entries.put("TileEntities", new ListTag(10, Arrays.asList(te)));

		CompoundTag regions = new CompoundTag();
		regions.entries.put("Main", region);
		root.entries.put("Regions", regions);

		byte[] litematic = LitematicToSchem.writeNbt("", root);
		byte[] schemBytes = LitematicToSchem.convert(litematic);
		CompoundTag schem = LitematicToSchem.readNbt(schemBytes);

		assertEquals(2, schem.getInt("Version", 0));
		assertEquals(3953, schem.getInt("DataVersion", 0));
		assertEquals((short) 2, schem.getShort("Width", (short) 0));
		assertEquals((short) 2, schem.getShort("Height", (short) 0));
		assertEquals((short) 1, schem.getShort("Length", (short) 0));
		assertArrayEquals(new int[] { 9, 64, 20 }, schem.getIntArray("Offset"));

		CompoundTag pal = schem.getCompound("Palette");
		assertNotNull(pal);
		assertEquals(0, pal.getInt("minecraft:air", -1));
		assertEquals(1, pal.getInt("minecraft:oak_stairs[facing=north,half=bottom]", -1));
		assertEquals(2, pal.getInt("minecraft:chest", -1));
		assertArrayEquals(new byte[] { 1, 2, 0, 1 }, schem.getByteArray("BlockData"));

		ListTag bes = schem.getList("BlockEntities");
		assertNotNull(bes);
		assertEquals(1, bes.items.size());
		CompoundTag be = (CompoundTag) bes.items.get(0);
		assertArrayEquals(new int[] { 1, 0, 0 }, be.getIntArray("Pos"));
		assertEquals("minecraft:chest", be.getString("Id"));
		assertEquals("\"Loot\"", be.getString("CustomName"));
	}
}
