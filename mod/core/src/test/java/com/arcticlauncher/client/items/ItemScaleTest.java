package com.arcticlauncher.client.items;

import com.arcticlauncher.client.config.ClientConfig;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ItemScaleTest {
	@Test
	void offReturnsOne() {
		ClientConfig c = new ClientConfig();
		c.itemScale = false;
		c.itemScaleFactor = 2.5;
		assertEquals(1.0f, ItemScale.scaleFor(c, "minecraft:diamond"));
	}

	@Test
	void globalScaleClamped() {
		ClientConfig c = new ClientConfig();
		c.itemScale = true;
		c.itemScaleFactor = 2.0;
		assertEquals(2.0f, ItemScale.scaleFor(c, "minecraft:stone"));
		c.itemScaleFactor = 0.1;
		assertEquals(0.5f, ItemScale.scaleFor(c, "minecraft:stone"));
		c.itemScaleFactor = 9.0;
		assertEquals(3.0f, ItemScale.scaleFor(c, "minecraft:stone"));
	}

	@Test
	void perItemExactAndSubstringMatch() {
		ClientConfig c = new ClientConfig();
		c.itemScale = true;
		c.itemScaleFactor = 1.0;
		c.itemScaleCustom = "netherite=2.5, netherite_sword=3.0x, totem_of_undying=2.0, bad_entry";
		assertEquals(2.5f, ItemScale.scaleFor(c, "minecraft:netherite_chestplate"));
		assertEquals(3.0f, ItemScale.scaleFor(c, "minecraft:netherite_sword"));
		assertEquals(2.0f, ItemScale.scaleFor(c, "totem_of_undying"));
		assertEquals(1.0f, ItemScale.scaleFor(c, "minecraft:cobblestone"));
	}
}
